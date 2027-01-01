"""OPS-12: `npdev upgrade --app <dir>` -- a guarded in-place upgrade of a generated app.

    PREFLIGHT  app is a generated app; model/config inferred like `npdev run app`; app stopped
               (and not supervised by an installed service that would restart the old JVM)
    VALIDATE   structural + semantic model validation -- refuse on errors (nothing is copied or
               touched yet), suggest `npdev migrate dsl-2`
    BACKUP     code (jar + npdev-generated + _ops) and data (H2: a copy of data/ while the app is
               stopped; Postgres/MySQL: deploy/backup.sh) into <app>/data/backups/pre-upgrade-<UTC>/
    BUILD      cli.run_app's GENERATE + BUILD phases (same code path, never a second copy)
    IMPACT     java -Dnpdev.schema.lifecycle.mode=REPORT_ONLY -jar <new jar>: 0 safe, 2 attention,
               3 destructive (refuse unless --allow-destructive); writes nothing
    BOOT/READY cli.run_app's BOOT/READY (applies the schema migration for real)
    ROLLBACK   on any failure after BACKUP: restore jar + generated code (+ embedded data), boot the
               old jar, health-check it -> ROLLED_BACK, or ROLLBACK_FAILED with the backup path

`cli` is the npdev_cli module, injected exactly the way dev_loop.py receives it (no circular import).
Server-engine (Postgres/MySQL) DATA is never auto-restored: the migration may be fine and the failure
elsewhere, so the exact restore command is printed instead.

INTERRUPTED (Ctrl+C, a closed window, a killed process): what the upgrade started is stopped with it, and
the backup folder says how far it got (upgrade-state.json). The next run first puts the version before it
back, then upgrades as usual -- so its own backup, which a rollback uses, holds something that worked. An
app rebuilt or started since is kept as it is: data in use is never replaced by an older copy.

Never put an API key or a DB password in the result: the diagnostics name files, not secrets.
"""
from __future__ import annotations

import argparse
import contextlib
import errno
import filecmp
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import zipfile
from pathlib import Path

import npdev_jobs
import npdev_monitor

PHASES = ("PREFLIGHT", "BACKUP", "VALIDATE", "BUILD", "IMPACT", "BOOT", "READY", "ROLLBACK")

UPGRADED = "UPGRADED"
REFUSED = "REFUSED"
ROLLED_BACK = "ROLLED_BACK"
ROLLBACK_FAILED = "ROLLBACK_FAILED"
WOULD_UPGRADE = "WOULD_UPGRADE"  # --check only

_CODE_ITEMS = ("npdev-generated", "_ops", "deploy")
_OPS_BESIDE = "_ops-beside-the-app"  # old layout only: the scripts folder next to the app, not inside it

# How far an upgrade got, written into its own backup folder: BUILD (the app is being regenerated, the data is
# untouched), BOOT (the new version may have migrated the data), RESTORE (files and data are being put back), DONE.
# With it, `until`: the run's own deadline, after which nothing of it can still be writing in the app.
_STATE_FILE = "upgrade-state.json"
_building_for: Path | None = None  # the backup of the upgrade that is running in this process


# --------------------------------------------------------------------------------------------
# Backup / restore primitives
# --------------------------------------------------------------------------------------------
def backup_dir_for(app_root: Path) -> Path:
    stamp = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime())
    dest = app_root / "data" / "backups" / f"pre-upgrade-{stamp}"
    attempt = 1
    while dest.exists():  # never into an earlier backup: two runs can start in the same second
        attempt += 1
        dest = dest.with_name(f"pre-upgrade-{stamp}-{attempt}")
    return dest


def backup_code(app_root: Path, dest: Path, find_jar) -> Path | None:
    jar = find_jar(app_root)
    (dest / "code").mkdir(parents=True, exist_ok=True)
    # Every jar a swap or a rollback removes, not only the one found; the one in build/libs wins a shared name.
    others = [p for p in (app_root / "build" / "libs").glob("FinalExec-*.jar") if not p.name.endswith("-plain.jar")]
    for each in ([] if jar is None else [jar]) + others:
        shutil.copy2(each, dest / "code" / each.name)
    for name in _CODE_ITEMS:
        source = app_root / name
        if source.is_dir():
            shutil.copytree(source, dest / "code" / name)
    return jar


def backup_embedded_data(data_root: Path, dest: Path) -> None:
    """App is STOPPED here, so a file copy of data/ is consistent. backups/ itself is skipped."""
    if data_root.is_dir():
        shutil.copytree(data_root, dest / "data", ignore=shutil.ignore_patterns("backups"))
    else:
        (dest / "data").mkdir(parents=True, exist_ok=True)


def backup_server_data(app_root: Path) -> subprocess.CompletedProcess | None:
    script = app_root / "deploy" / "backup.sh"
    if not script.is_file() or shutil.which("bash") is None:
        return None
    return subprocess.run(["bash", str(script)], cwd=str(app_root), capture_output=True, text=True, errors="replace",
                          timeout=1800)


def _copy_server_dump(app_root: Path, dest: Path, completed: subprocess.CompletedProcess) -> Path | None:
    """backup.sh writes <app>/backups/<db>-<ts>.sql, which is the person's to clean up -- so
    the dump is also copied INTO this upgrade's backup dir, where a rollback looks for it."""
    match = re.findall(r"Done:\s*(\S+)", completed.stdout or "")
    if not match:
        return None
    dump = Path(match[-1])
    if not dump.is_absolute():
        dump = app_root / dump
    if not dump.is_file():
        return None
    target = dest / "db-dump"
    target.mkdir(parents=True, exist_ok=True)
    shutil.copy2(dump, target / dump.name)
    return target / dump.name


def restore(app_root: Path, dest: Path, embedded: bool, data_root: Path | None = None) -> None:
    data_root = data_root or (app_root / "data")
    if embedded and (dest / "data").is_dir():
        if data_root.is_dir():
            for child in data_root.iterdir():
                # never the folder that holds the copy being restored (a data root set by hand above data/)
                if child.name != "backups" and not dest.resolve().is_relative_to(child.resolve()):
                    shutil.rmtree(child) if child.is_dir() else child.unlink()
        shutil.copytree(dest / "data", data_root, dirs_exist_ok=True)
    # The old jar is whole and in place before any other one goes: a full disk never leaves the app without a jar.
    libs = app_root / "build" / "libs"
    kept = list((dest / "code").glob("FinalExec-*.jar"))
    for jar in kept:
        libs.mkdir(parents=True, exist_ok=True)
        target = libs / jar.name
        if target.is_file() and filecmp.cmp(jar, target, shallow=False):
            continue
        part = libs / (jar.name + ".part")
        shutil.copy2(jar, part)
        os.replace(part, target)
    if libs.is_dir():
        for stale in libs.glob("FinalExec-*.jar"):
            if stale.name not in {jar.name for jar in kept}:
                stale.unlink()
    if (dest / "code" / _OPS_BESIDE).is_dir():  # over what is there: the swap only added and replaced files in it
        shutil.copytree(dest / "code" / _OPS_BESIDE, app_root.parent / "_ops", dirs_exist_ok=True)
    for name in _CODE_ITEMS:
        if (dest / "code" / name).is_dir():
            shutil.rmtree(app_root / name, ignore_errors=True)
            shutil.copytree(dest / "code" / name, app_root / name, dirs_exist_ok=True)


# --------------------------------------------------------------------------------------------
# An upgrade that did not finish
# --------------------------------------------------------------------------------------------
def _write_state(dest: Path, phase: str, until: float = 0.0, marks_build: bool = False) -> bool:
    """Whole or not at all, and never raises: it must not be the reason an upgrade or a rollback fails. False when
    it could not be written. `marks_build` says this upgrade leaves _BUILD_MARK where it generates; later writes
    keep saying so."""
    for attempt in range(5):  # Windows: a virus scanner may hold the file for a moment
        try:
            before = npdev_monitor._read_json(dest / _STATE_FILE) or {}
            state = {"schemaVersion": "npdev-upgrade-state.v1", "phase": phase, "until": until}
            if marks_build or before.get("marksBuild"):
                state["marksBuild"] = True
            part = dest / (_STATE_FILE + ".part")
            part.write_text(json.dumps(state) + "\n", encoding="utf-8")
            os.replace(part, dest / _STATE_FILE)
            return True
        except OSError:
            time.sleep(0.1 * attempt)
    return False


@contextlib.contextmanager
def _one_upgrade_at_a_time(cli, app_root: Path):
    """Two upgrades of one app at once would each take the other's half-done work for an interrupted one and put
    "the version from before" back under it. The operating system drops the lock with the process, so a killed
    upgrade leaves none behind."""
    path = app_root / "data" / "backups" / ".upgrade.lock"  # every generate and upgrade leaves backups/ alone
    handle = None
    with contextlib.suppress(OSError):
        path.parent.mkdir(parents=True, exist_ok=True)
        handle = open(path, "a+b")
    if handle is None:
        yield  # nothing can be written here: the backup says so, with a better message
        return
    with handle:
        try:
            if os.name == "nt":
                import msvcrt
                handle.seek(1 << 30)  # far past the end: a Windows lock also stops reads, and data/ is read whole
                msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            if exc.errno in (errno.EACCES, errno.EAGAIN, errno.EDEADLK):
                raise cli.CliError("another upgrade of this app is running. Wait for it to end, then run this "
                                   "again.") from exc
            yield  # a file system without locks: go on without one
            return
        try:
            yield
        finally:
            if os.name == "nt":  # closing unlocks too, but Windows may take its time about it
                handle.seek(1 << 30)
                msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)


def _interrupted_upgrade(app_root: Path) -> tuple[Path, dict] | None:
    """(backup folder, state) of an upgrade that did not finish: what the newest state file says, when that is not
    DONE. Backups made by an earlier NPDev say nothing; when none says anything, the newest one with a jar counts,
    as "UNKNOWN". Only a backup that holds a jar can put anything back."""
    backups = sorted((app_root / "data" / "backups").glob("pre-upgrade-*"), reverse=True)
    with_jar = [b for b in backups if any((b / "code").glob("FinalExec-*.jar"))]
    for backup in backups:
        if (backup / _STATE_FILE).is_file():
            state = npdev_monitor._read_json(backup / _STATE_FILE) or {"phase": "UNKNOWN"}
            return (backup, state) if state.get("phase") != "DONE" and backup in with_jar else None
    return (with_jar[0], {"phase": "UNKNOWN"}) if with_jar else None


def _run_since(app_root: Path, data_root: Path, moment: float) -> bool:
    """Whether the app was started after `moment`: Start-App writes its pid, and a running app changes its data."""
    files = [app_root / "_ops" / "app.pid"]
    if data_root.is_dir():
        files += [f for f in data_root.rglob("*")
                  if f.relative_to(data_root).parts[0] != "backups" and f.name != _SOURCE_RECORD.name]
    return any(f.is_file() and f.stat().st_mtime > moment for f in files)


def _whole_jar(jar: Path) -> bool:
    """A jar that was written to the end. A cut-off Spring Boot jar can still open as the jar nested in it, whose
    first entry is then not at the start of the file."""
    try:
        with zipfile.ZipFile(jar) as archive:
            return min((entry.header_offset for entry in archive.infolist()), default=1) == 0
    except (OSError, zipfile.BadZipFile):
        return False


def _built_by_someone_else(app_root: Path, backup: Path, state: dict, jar: Path) -> bool:
    """Whether the app was generated and built again by something that writes no npdev-source.json (the AppGen
    scripts). Every generate deletes _ops/, so the mark of the upgrade's own generate is gone; and the jar is a whole
    one that is not the jar from before."""
    if not state.get("marksBuild"):
        return False  # made by an earlier NPDev, which left no mark: nothing can be told from its absence
    mark = npdev_monitor._read_json(app_root / _BUILD_MARK)
    if mark is not None and mark.get("upgradeBackup") == backup.name:
        return False
    try:
        return _whole_jar(jar) and not any(
            filecmp.cmp(jar, old, shallow=False) for old in (backup / "code").glob("FinalExec-*.jar"))
    except OSError:
        return False


def _app_left_behind(app_root: Path, data_root: Path, backup: Path, state: dict, find_jar) -> bool:
    """Whether what is in the app now is what the unfinished upgrade left, not something the person has since
    rebuilt or used."""
    phase = state.get("phase")
    jar = find_jar(app_root)
    if jar is None:
        return True
    if phase == "UNKNOWN":
        return False
    # Generated again since, and not by an upgrade: the person rebuilt the app, and that is what they have now.
    record = app_root / _SOURCE_RECORD
    with contextlib.suppress(OSError):
        if record.stat().st_mtime > (backup / _STATE_FILE).stat().st_mtime:
            written = npdev_monitor._read_json(record)
            if written is not None and "upgradeBackup" not in written:
                return False
    if _built_by_someone_else(app_root, backup, state, jar):
        return False
    if phase == "RESTORE":
        return True  # half put back
    return not _run_since(app_root, data_root, float(state.get("until") or 0) or time.time())


def _put_back_toolbox(cli, app_input: Path) -> None:
    """A regeneration deletes _ops/ and writes it again near its end. Interrupted in between, nothing recognizes
    the app any more, so this comes before anything looks at it."""
    if npdev_monitor._read_json(app_input / "_ops" / "resolved-db-plan.json") is not None:
        return
    found = _interrupted_upgrade(app_input)
    if found is not None and (found[0] / "code" / "_ops").is_dir():
        with _one_upgrade_at_a_time(cli, app_input):  # not under the feet of an upgrade that is still generating
            shutil.copytree(found[0] / "code" / "_ops", app_input / "_ops", dirs_exist_ok=True)


def _put_back_previous_version(cli, app: "_App") -> dict | None:
    """Put back the version from before an upgrade that did not finish, so that this run backs up, and can roll
    back to, something that worked. The diagnostic says what was done; None when there was nothing to do."""
    found = _interrupted_upgrade(app.root)
    if found is None:
        return None
    backup, state = found
    phase = state.get("phase")
    if not _app_left_behind(app.root, app.data_root, backup, state, cli._find_jar):
        if phase == "UNKNOWN":
            return None
        _write_state(backup, "DONE")
        return cli._diag("PREFLIGHT", "UNFINISHED_UPGRADE_KEPT",
                         "an earlier upgrade of this app did not finish, but the app has been rebuilt or started "
                         f"since, so it is kept as it is now. The copy from before that upgrade is in {backup}.")
    may_have_migrated = phase in ("BOOT", "RESTORE")
    with_data = may_have_migrated and app.is_embedded
    message = ("an earlier upgrade of this app did not finish, so the version from before it was put back (jar, "
               f"npdev-generated/, _ops/) from {backup}.")
    if with_data:
        # What is there now may be half migrated, but it is the person's: a copy is kept first.
        kept = Path(tempfile.mkdtemp(prefix="data-as-found-", dir=backup))
        backup_embedded_data(app.data_root, kept)
        _write_state(backup, "RESTORE")
        message += (" The data was put back as it was before that upgrade; the data as it was found now is kept "
                    f"in {kept / 'data'}.")
    elif may_have_migrated and not app.is_memory:
        dump = next((backup / "db-dump").glob("*"), None)
        message += (" The database was NOT changed back"
                    + (f"; the dump made before that upgrade is {dump}." if dump else "."))
    restore(app.root, backup, embedded=with_data, data_root=app.data_root)
    _write_state(backup, "DONE")
    return cli._diag("PREFLIGHT", "PREVIOUS_VERSION_PUT_BACK", message)


def _kill_on_close_job():
    """Windows: put every program this process starts from here on in a job object, so that it dies when this process
    dies, however that happens. Returns the function that lifts this once the run is over (the app it booted keeps
    running). Best effort; a no-op on other systems.

    This process itself stays out of the job. The `py` launcher, which npdev.bat uses, holds it in a job of its own
    that kills what is left in it when the command ends; children normally leave that job, but a child of a process
    that is also in a second job stays in both, and the upgraded app died with the command."""
    if os.name != "nt":
        return lambda finished: None
    import ctypes
    from ctypes import wintypes

    class _Basic(ctypes.Structure):  # JOBOBJECT_BASIC_LIMIT_INFORMATION
        _fields_ = [("process_time", ctypes.c_int64), ("job_time", ctypes.c_int64), ("limit_flags", wintypes.DWORD),
                    ("min_working_set", ctypes.c_size_t), ("max_working_set", ctypes.c_size_t),
                    ("active_processes", wintypes.DWORD), ("affinity", ctypes.c_size_t),
                    ("priority", wintypes.DWORD), ("scheduling", wintypes.DWORD)]

    class _Extended(ctypes.Structure):  # JOBOBJECT_EXTENDED_LIMIT_INFORMATION
        _fields_ = [("basic", _Basic), ("io_counters", ctypes.c_uint64 * 6), ("process_memory", ctypes.c_size_t),
                    ("job_memory", ctypes.c_size_t), ("peak_process_memory", ctypes.c_size_t),
                    ("peak_job_memory", ctypes.c_size_t)]

    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel32.CreateJobObjectW.restype = wintypes.HANDLE
    kernel32.CreateJobObjectW.argtypes = [ctypes.c_void_p, wintypes.LPCWSTR]
    kernel32.SetInformationJobObject.argtypes = [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD]
    kernel32.AssignProcessToJobObject.argtypes = [wintypes.HANDLE, wintypes.HANDLE]

    job = kernel32.CreateJobObjectW(None, None)  # not inheritable: only this process holds it open
    info = _Extended()

    def limit(flags: int) -> bool:
        info.basic.limit_flags = flags
        return bool(kernel32.SetInformationJobObject(job, 9, ctypes.byref(info), ctypes.sizeof(info)))

    kill_on_close, breakaway_ok = 0x2000, 0x800  # breakaway: a program that asks to leave the job still starts
    if not (job and limit(kill_on_close | breakaway_ok)):
        return lambda finished: None
    plain = subprocess.Popen

    class _InJob(plain):
        def __init__(self, *args, **kwargs):
            super().__init__(*args, **kwargs)
            kernel32.AssignProcessToJobObject(job, int(self._handle))

    subprocess.Popen = _InJob  # subprocess.run uses it too

    def lift(finished: bool) -> None:
        subprocess.Popen = plain
        if finished:
            limit(breakaway_ok)

    return lift


def _exit_on_signal(signum, _frame) -> None:
    raise SystemExit(128 + signum)


@contextlib.contextmanager
def _children_stop_with_us():
    """An interrupted upgrade must not leave its build (or a half-booted app) running. Ctrl+C reaches Python as an
    exception, which already stops the tree; a killed process or a closed window is covered on Windows by a job
    object; a closed terminal elsewhere by turning SIGHUP / SIGTERM into that exception. Only what this process
    started is ever touched."""
    lift = _kill_on_close_job()
    finished = False
    previous = {}
    if os.name != "nt":
        for sig in (signal.SIGHUP, signal.SIGTERM):
            with contextlib.suppress(ValueError, OSError):  # not the main thread
                previous[sig] = signal.signal(sig, _exit_on_signal)
    try:
        yield
        finished = True  # not reached when interrupted: what still runs then dies with this process
    finally:
        lift(finished)
        for sig, handler in previous.items():
            signal.signal(sig, handler)


_ACK_TOKEN_LINE = re.compile(r"acknowledgment token:\s*([0-9A-Za-z]{16,})")


def impact_run(java: str, jar: Path, app_root: Path, profile: str, timeout: int = 600) -> tuple[int, str]:
    """REPORT_ONLY boot of the new jar: its exit code (0 clean, 2 attention, 3 destructive) and the
    report text it printed, which carries the `acknowledgment token: <hex>` line for a destructive one."""
    completed = subprocess.run(
        [java, "-Dnpdev.schema.lifecycle.mode=REPORT_ONLY", "-jar", str(jar),
         f"--spring.profiles.active={profile}"],
        cwd=str(app_root), capture_output=True, text=True, errors="replace", timeout=timeout,
        **npdev_jobs.dies_with_parent())
    return completed.returncode, (completed.stdout or "") + "\n" + (completed.stderr or "")


def impact_exit_code(java: str, jar: Path, app_root: Path, profile: str, timeout: int = 600) -> int:
    return impact_run(java, jar, app_root, profile, timeout)[0]


def parse_ack_token(report_text: str) -> str | None:
    """REG-321: the itemized acknowledgment token the impact report printed, or None."""
    found = _ACK_TOKEN_LINE.findall(report_text or "")
    return found[-1] if found else None


_DESTRUCTIVE_ROW = re.compile(r"^\s*!!\s+(DESTRUCTIVE_[A-Z_]+)\s+(\S+)\s+(\S+)(?:\s|$)", re.MULTILINE)
_DESTRUCTIVE_SUMMARY = re.compile(r"summary:\s*\d+\s+safe\s*/\s*\d+\s+attention\s*/\s*(\d+)\s+destructive")


def parse_destructive_rows(report_text: str) -> tuple[list[tuple[str, str, str]], int | None]:
    """REG-321 (3): the destructive rows of the impact report as (safety class, table, column or ""),
    and the destructive count its summary line states (None when there is no summary)."""
    rows = [(m.group(1), m.group(2), "" if m.group(3) == "-" else m.group(3))
            for m in _DESTRUCTIVE_ROW.finditer(report_text or "")]
    summary = _DESTRUCTIVE_SUMMARY.findall(report_text or "")
    return rows, (int(summary[-1]) if summary else None)


def _snake(value: str) -> str:
    """SqlIdentifierSupport.toSnake: lower-case, an underscore before an upper-case letter that follows a
    lower-case letter or digit, every other non-alphanumeric to an underscore."""
    out, previous = [], ""
    for index, ch in enumerate((value or "").strip().replace("::", "_")):
        if ch.isupper() and index > 0 and (previous.islower() or previous.isdigit()):
            out.append("_")
        out.append(ch.lower() if ch.isalnum() else "_")
        previous = ch
    return re.sub(r"^_+|_+$", "", re.sub(r"_+", "_", "".join(out)))


def _table_of(concept: str) -> str:
    """SqlIdentifierSupport.toSnakePlural: snake-case plus "s" (kept as is when it already ends in s)."""
    base = _snake(concept)
    return base if not base or base.endswith("s") else base + "s"


def unacknowledged_destructive_items(report_text: str, ack_items: list[str]) -> list[str]:
    """REG-321 (3): the destructive rows of the impact report that NO ticked item covers. `ack_items` are
    `Concept` (its whole table) and `Concept.field` (one column) -- the removals the person ticked.
    Fails closed: when the rows cannot all be read, or their number is not the one the summary states, the
    report itself is returned as the one unacknowledged item, so a naming convention this does not know
    (an explicit tableName, a junction table) refuses rather than acknowledging blind."""
    rows, declared = parse_destructive_rows(report_text)
    if declared is None or declared != len(rows):
        return ["(the impact report's destructive rows could not be read)"]
    tables = {_table_of(item) for item in ack_items if "." not in item}
    columns = set()
    for item in ack_items:
        if "." in item:
            concept, _, field = item.partition(".")
            columns.add((_table_of(concept), _snake(field)))
    missing = []
    for safety, table, column in rows:
        if safety == "DESTRUCTIVE_DROP_TABLE" and not column:
            covered = table in tables
        elif safety == "DESTRUCTIVE_DROP_COLUMN":
            covered = (table, column) in columns or table in tables
        else:
            covered = False  # a narrowing or anything else is never in a removal preview
        if not covered:
            missing.append(f"{table}.{column}" if column else table)
    return missing


# --------------------------------------------------------------------------------------------
# Preflight helpers
# --------------------------------------------------------------------------------------------
def _service_slug(app_id: str) -> str:
    slug = re.sub(r"[^A-Za-z0-9_.-]", "-", app_id or "")
    return slug or "app"


def service_state(app_id: str, is_windows: bool) -> str:
    """Is the supervisor `Install-Service.ps1` / `install-service.sh` registers -- `npdev-<slug(appId)>`,
    a root-path Scheduled Task or the system unit /etc/systemd/system/<name>.service -- present? If it
    is, it would restart the OLD jar in the middle of the upgrade.

    Answers "yes", "no" or "unknown" (X0: a probe that cannot run is NOT evidence of absence; the
    caller refuses on "unknown" unless --force). Both probes are locale-independent: the task list is
    matched by name rather than by parsing an error message."""
    name = f"npdev-{_service_slug(app_id)}"
    try:
        if is_windows:
            listing = subprocess.run(["schtasks", "/Query", "/FO", "CSV", "/NH"],
                                     capture_output=True, text=True, errors="replace", timeout=30)
            if listing.returncode != 0:
                return "unknown"
            wanted = f'"\\{name}"'.lower()
            return "yes" if any(line.strip().lower().startswith(wanted + ",")
                                for line in listing.stdout.splitlines()) else "no"
        if Path(f"/etc/systemd/system/{name}.service").exists():
            return "yes"
        if shutil.which("systemctl") is None:
            # install-service.sh refuses without systemctl, so no unit can have been registered.
            return "no"
        shown = subprocess.run(["systemctl", "show", "-p", "LoadState", "--value", f"{name}.service"],
                               capture_output=True, text=True, errors="replace", timeout=20)
        state = shown.stdout.strip()
        if shown.returncode != 0 or not state:
            return "unknown"
        return "no" if state in ("not-found", "masked") else "yes"
    except (OSError, subprocess.SubprocessError):
        return "unknown"


def _stop_app(cli, app_root: Path, record: dict, wait_seconds: int = 60) -> bool:
    """Run the app's own _ops stop script, then wait until nothing listens on its port."""
    ops = app_root / "_ops"
    if cli._is_windows_platform():
        script = ops / "Stop-App.ps1"
        shell = cli._find_powershell()
        command = [shell, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(script)] if shell else None
    else:
        script = ops / "stop-app.sh"
        command = ["sh", str(script)]
    if command is None or not script.is_file():
        return False
    try:
        subprocess.run(command, cwd=str(app_root), capture_output=True, text=True, errors="replace", timeout=120)
    except (OSError, subprocess.SubprocessError):
        return False
    port = record.get("port")
    deadline = time.monotonic() + wait_seconds
    while time.monotonic() < deadline:
        if not port or not cli._is_port_in_use(int(port)):
            return True
        time.sleep(1)
    return False


# --------------------------------------------------------------------------------------------
# The orchestrator
# --------------------------------------------------------------------------------------------
def _run_app_args(args: argparse.Namespace, app_root: Path, port: int, remaining: int, **overrides):
    values = dict(vars(args))
    values.update(
        output=str(app_root), port=port, timeout=max(int(remaining), 30), baseline_model=None,
        keep_running=False, clean=False, require_db_definition=False,
        stop_after_build=False, skip_generate_and_build=False)
    values.update(overrides)
    return argparse.Namespace(**values)


def _first_errors(report: dict, limit: int = 5) -> list[dict]:
    errors = [d for d in report.get("diagnostics", [])
              if isinstance(d, dict) and str(d.get("severity", "error")).lower() == "error"]
    return errors[:limit]


# --------------------------------------------------------------------------------------------
# The refusals that happen before anything is touched -- shared by the upgrade and by --check
# --------------------------------------------------------------------------------------------
def _refusal(cli, phase: str, code: str, message: str, fix: str | None = None) -> dict:
    return cli._diag(phase, code, message, suggested_fix=fix)


class _App:
    """What PREFLIGHT learns about the app at `--app` without touching it."""

    def __init__(self, args: argparse.Namespace, cli, record: dict, app_input: Path):
        self.record = record
        self.root = Path(record.get("finalAppRoot") or app_input)
        self.port = int(getattr(args, "port", None) or record.get("port") or 8080)
        self.engine = str(record.get("engine") or "")
        self.is_embedded = self.engine.upper().startswith("H2")
        self.is_memory = self.engine.lower() == "inmemory"
        self.data_root = (Path(record["dataRoot"]) if (self.is_embedded and record.get("dataRoot"))
                          else self.root / "data")
        self.listening = bool(record.get("listening")) or cli._is_port_in_use(self.port)


def _probe(args: argparse.Namespace, cli) -> tuple["_App | None", dict | None]:
    app_input = Path(args.app).expanduser().resolve()
    record = cli.npdev_monitor.probe_app(app_input, include_info=False)
    if not record.get("isAppRoot"):
        fix = "Point --app at the generated app directory (the one holding _ops/)."
        if _interrupted_upgrade(app_input) is not None:  # only --check gets here: an upgrade puts _ops/ back first
            fix = "An upgrade of this app did not finish: run the same command without --check to put it back."
        return None, _refusal(cli, "PREFLIGHT", "NOT_AN_APP",
                              record.get("detail") or f"not a generated NPDev app: {app_input}", fix)
    return _App(args, cli, record, app_input), None


def _running_refusal(cli, app: _App) -> dict:
    return _refusal(cli, "PREFLIGHT", "APP_RUNNING",
                    f"the app is running (something is listening on port {app.port}); a file copy of "
                    "its data is only consistent while it is stopped.",
                    f"Stop it first ({npdev_monitor.ops_script_hint('Stop-App.ps1')}), or pass --stop to let upgrade do it.")


def _service_refusal(args: argparse.Namespace, cli, app: _App) -> dict | None:
    service = service_state(str(app.record.get("name") or ""), cli._is_windows_platform())
    if service == "yes":
        return _refusal(cli, "PREFLIGHT", "SERVICE_INSTALLED",
                        "an installed service/scheduled task supervises this app and would restart the old "
                        "jar in the middle of the upgrade.",
                        "Stop the service first (_ops/Uninstall-Service.ps1 or uninstall-service.sh), upgrade, "
                        "then install it again.")
    if service == "unknown" and not getattr(args, "force", False):
        return _refusal(cli, "PREFLIGHT", "SERVICE_STATE_UNKNOWN",
                        "could not determine whether an installed service/scheduled task supervises this app "
                        "(the schtasks/systemctl probe did not answer); one would restart the old jar in the "
                        "middle of the upgrade.",
                        "Check by hand (schtasks /Query /TN npdev-<appId>, or systemctl status "
                        "npdev-<appId>.service); if none is installed, re-run with --force.")
    return None


# Which model and config the app was generated from. Under data/: regeneration keeps it, and nothing publishes it
# (it holds paths of this machine).
_SOURCE_RECORD = Path("data") / "npdev-source.json"
# Which upgrade generated the app. Under _ops/: every generate, whoever runs it, deletes that folder.
_BUILD_MARK = Path("_ops") / "upgrade-build.json"


def record_app_source(app_root: Path, model: Path, config: Path) -> None:
    """Written by every generate, so `upgrade` needs no --model. A failure to write it never fails the generate."""
    path = Path(app_root) / _SOURCE_RECORD
    written = {"schemaVersion": "npdev-app-source.v1", "model": str(model), "config": str(config)}
    if _building_for is not None:  # this generate belongs to an upgrade, which may still be interrupted
        written["upgradeBackup"] = _building_for.name
    with contextlib.suppress(OSError):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(written, indent=2) + "\n", encoding="utf-8")
    if _building_for is not None:
        with contextlib.suppress(OSError):
            mark = Path(app_root) / _BUILD_MARK
            mark.parent.mkdir(parents=True, exist_ok=True)
            mark.write_text(json.dumps({"upgradeBackup": _building_for.name}) + "\n", encoding="utf-8")


def _recorded_sources(app: _App):
    """(model, config) pairs the app says it was generated from, best first: its plan's model (AppGen apps), then
    what the last `run app` / `generate app` wrote."""
    plan_model = app.record.get("modelPath")
    if plan_model:
        yield Path(plan_model), Path(plan_model).parent / "config.json"
    try:
        written = json.loads((app.root / _SOURCE_RECORD).read_text(encoding="utf-8"))
        yield Path(written["model"]), Path(written["config"])
    except (OSError, ValueError, KeyError, TypeError):
        return


def _say_what_to_pass(cli, app: _App) -> dict:
    """No model anywhere: name the arguments, and the folder that looks like the source without using it."""
    gone = next((str(model) for model, _ in _recorded_sources(app)), None)
    why = (f"this app was generated from {gone}, which is not there now." if gone else
           "this app does not record which model it was generated from (apps built by beta1.21 and earlier do not).")
    message = f"{why} Pass the model and config files you generated it from."
    model_arg, config_arg = "<your model.json>", "<your config.json>"
    # `npdev run app` puts the app beside the model's folder, as <folder>-app.
    beside = app.root.parent / app.root.name.removesuffix("-app")
    if app.root.name.endswith("-app") and (beside / "model.json").is_file() and (beside / "config.json").is_file():
        model_arg, config_arg = f'"{beside / "model.json"}"', f'"{beside / "config.json"}"'
        message += f" The files in {beside} look like them: check that they are before you pass them."
    return _refusal(cli, "PREFLIGHT", "MODEL_NOT_FOUND", message,
                    f'npdev upgrade --app "{app.root}" --model {model_arg} --config {config_arg}')


def _infer_model(args: argparse.Namespace, cli, app: _App, remaining: int) -> tuple[argparse.Namespace, dict | None]:
    """The model/config the upgrade would generate from, inferred like `npdev run app`; else the ones the app was
    generated from."""
    infer_args = _run_app_args(args, app.root, app.port, remaining)
    failure = cli._infer_run_app_paths(infer_args)
    if failure is not None:
        if getattr(args, "model", None):
            return infer_args, failure
        found = next(((m, c) for m, c in _recorded_sources(app)
                      if m.is_file() and (getattr(args, "config", None) or c.is_file())), None)
        if found is None:
            return infer_args, _say_what_to_pass(cli, app) if failure.get("code") == "MODEL_NOT_FOUND" else failure
        infer_args.model = str(found[0])
        infer_args.config = getattr(args, "config", None) or str(found[1])
    infer_args.output = str(app.root)
    return infer_args, None


def _validation_refusals(cli, model_path: Path) -> list[dict]:
    """The diagnostics that stop an upgrade at VALIDATE; empty when the model passes."""
    try:
        with tempfile.TemporaryDirectory(prefix="npdev-upgrade-validate-") as tmp:
            report_path = Path(tmp) / "report.json"
            cli.run_validate_semantic(model_path, report_path, quiet=True)
            report = json.loads(report_path.read_text(encoding="utf-8")) if report_path.is_file() else {}
    except Exception as exc:  # CliError or an unreadable report -- nothing was changed yet
        return [_refusal(cli, "VALIDATE", "VALIDATION_UNAVAILABLE", f"could not validate the model: {exc}")]
    if report.get("status") != "failed":
        return []
    errors = _first_errors(report)
    retired = any(re.search(r"retired|alias|deprecated|legacy", f"{e.get('code', '')} {e.get('message', '')}", re.I)
                  for e in errors)
    refusals = [_refusal(cli, "VALIDATE", str(e.get("code") or "VALIDATION_ERROR"), str(e.get("message") or ""),
                         e.get("suggestedFix")) for e in errors]
    if retired:
        refusals.append(_refusal(cli, "VALIDATE", "RETIRED_SYNTAX", "the model uses retired DSL syntax.",
                                 f"npdev migrate dsl-2 --input {model_path} --write"))
    # A failed report with no error row must still refuse.
    return refusals or [_refusal(cli, "VALIDATE", "VALIDATION_ERROR", "the model did not pass validation.",
                                 f"npdev validate {model_path}")]


def _java_refusal(cli) -> dict | None:
    if cli.java_launcher() is not None:
        return None
    return _refusal(cli, "BACKUP", "JAVA_NOT_FOUND", "No Java runtime was found (JAVA_HOME / PATH).",
                    "Install a JDK 17+, or set JAVA_HOME. `npdev doctor` shows what is found.")


def _db_backup_refusal(args: argparse.Namespace, cli, app: _App) -> dict | None:
    """Fail BEFORE any build: a server database cannot be rolled back by this command."""
    if app.is_embedded or app.is_memory or getattr(args, "skip_db_backup", False):
        return None
    script = app.root / "deploy" / "backup.sh"
    if script.is_file() and shutil.which("bash") is not None:
        return None
    return _refusal(cli, "BACKUP", "NO_DB_BACKUP",
                    f"engine {app.engine or 'unknown'} is a server database and there is no deploy/backup.sh "
                    "(or no bash) to dump it with.",
                    "back up the database yourself, then pass --skip-db-backup")


# --------------------------------------------------------------------------------------------
# --check: what the upgrade would do, without doing it
# --------------------------------------------------------------------------------------------
_COMPILED_MODEL = Path("npdev-generated") / "src" / "main" / "resources" / "npdev" / "compiled-model.json"


def model_changes(old: dict, new: dict) -> dict:
    """Concepts and fields added, removed or renamed (and fields whose type changed) between two COMPILED models.
    Both sides are compiled, so packs and built-in concepts are on both and cancel out."""
    def by_name(node: dict, key: str) -> dict:
        return {item["name"]: item for item in (node.get(key) or []) if isinstance(item, dict) and item.get("name")}

    def renames(before: dict, after: dict) -> dict:
        return {name: item["renamedFrom"] for name, item in after.items()
                if item.get("renamedFrom") in before and item.get("renamedFrom") not in after and name not in before}

    before, after = by_name(old, "concepts"), by_name(new, "concepts")
    renamed = renames(before, after)
    out: dict = {
        "addedConcepts": sorted(n for n in after if n not in before and n not in renamed),
        "removedConcepts": sorted(n for n in before if n not in after and n not in renamed.values()),
        "renamedConcepts": [{"from": old_name, "to": new_name} for new_name, old_name in sorted(renamed.items())],
        "addedFields": [], "removedFields": [], "renamedFields": [], "retypedFields": [],
    }
    for name, concept in sorted(after.items()):
        previous = before.get(renamed.get(name, name))
        if previous is None:
            continue
        old_fields, new_fields = by_name(previous, "fields"), by_name(concept, "fields")
        field_renames = renames(old_fields, new_fields)
        out["addedFields"] += [f"{name}.{f}" for f in new_fields if f not in old_fields and f not in field_renames]
        out["removedFields"] += [f"{name}.{f}" for f in old_fields
                                 if f not in new_fields and f not in field_renames.values()]
        out["renamedFields"] += [{"concept": name, "from": o, "to": n} for n, o in field_renames.items()]
        for field_name, field in new_fields.items():
            old_field = old_fields.get(field_renames.get(field_name, field_name))
            if old_field is not None and old_field.get("dslType") != field.get("dslType"):
                out["retypedFields"].append({"field": f"{name}.{field_name}",
                                             "from": old_field.get("dslType"), "to": field.get("dslType")})
    return out


def compile_model(cli, model_path: Path, out_path: Path, timeout: int) -> bool:
    """Write the COMPILED form of `model_path` to `out_path`, with the generator's own classifier comparing the model
    to itself (the only compile-without-generating entry point). False when it cannot run or refuses."""
    with tempfile.TemporaryDirectory(prefix="npdev-upgrade-compile-") as tmp:
        resolved = cli._classifier_command(cli.repo_root(), [
            "--current", str(model_path), "--baseline", str(model_path),
            "--out", str(Path(tmp) / "classification.json"), "--emitCompiledModelTo", str(out_path)])
        if resolved is None:
            return False
        command, cwd = resolved
        try:
            completed = subprocess.run(command, cwd=str(cwd), capture_output=True, text=True, errors="replace", timeout=timeout)
        except (OSError, subprocess.SubprocessError):
            return False
    return completed.returncode == 0 and out_path.is_file()


def _changes_against_running_build(cli, app: _App, model_path: Path, timeout: int) -> dict | None:
    """None when the app has no compiled model to compare with, or the new model cannot be compiled here."""
    current = app.root / _COMPILED_MODEL
    if not current.is_file():
        return None
    with tempfile.TemporaryDirectory(prefix="npdev-upgrade-check-") as tmp:
        candidate = Path(tmp) / "compiled-model.json"
        if not compile_model(cli, model_path, candidate, timeout):
            return None
        try:
            return model_changes(json.loads(current.read_text(encoding="utf-8")),
                                 json.loads(candidate.read_text(encoding="utf-8")))
        except (OSError, ValueError):
            return None


def check_app(args: argparse.Namespace, cli) -> dict:
    """`npdev upgrade --app <dir> --check`: every refusal the upgrade would hit (all of them, not only the first),
    the steps it would run and what changes against the running build. Writes nothing inside the app and never
    stops it. `ok` is true when the upgrade would start."""
    timeout = int(getattr(args, "timeout", None) or 900)
    result: dict = {"check": True, "phase": "PREFLIGHT", "ok": False, "outcome": REFUSED, "diagnostics": []}
    app, refusal = _probe(args, cli)
    if app is None:
        result["diagnostics"].append(refusal)
        return result
    stop_first = app.listening and bool(getattr(args, "stop", False))
    blockers = [cli.stale_jars_diagnostic("PREFLIGHT"),
                _running_refusal(cli, app) if app.listening and not stop_first else None,
                _service_refusal(args, cli, app)]
    infer_args, failure = _infer_model(args, cli, app, timeout)
    model_path = None
    changes = None
    if failure is not None:
        blockers.append(failure)
    else:
        model_path = Path(infer_args.model).expanduser().resolve()
        validation = _validation_refusals(cli, model_path)
        blockers += validation
        if not validation:
            changes = _changes_against_running_build(cli, app, model_path, timeout)
    blockers += [_java_refusal(cli), _db_backup_refusal(args, cli, app)]
    result["diagnostics"] = [b for b in blockers if b is not None]

    if app.is_embedded:
        data_backup = f"a copy of {app.data_root}"
    elif app.is_memory:
        data_backup = "none (the app keeps its data in memory)"
    elif getattr(args, "skip_db_backup", False):
        data_backup = "none (--skip-db-backup)"
    else:
        data_backup = "a database dump by deploy/backup.sh"
    steps = [f"stop the app on port {app.port}"] if stop_first else []
    interrupted = _interrupted_upgrade(app.root)
    if interrupted is not None and _app_left_behind(app.root, app.data_root, *interrupted, cli._find_jar):
        steps.append(f"put back the version from before an upgrade that did not finish ({interrupted[0]})")
        result["unfinishedUpgrade"] = str(interrupted[0])
    steps += [
        "back up the jar, npdev-generated/ and _ops/ to data/backups/pre-upgrade-<UTC>/; data: " + data_backup,
        "regenerate and build in place (data/, logs/, secrets/, backups/ and .env are kept, everything else is rewritten)",
        "run the schema-impact check of the new jar; a destructive change is "
        + ("applied (--allow-destructive)" if getattr(args, "allow_destructive", False) else "refused"),
        "boot it and check its health; on any failure restore the backup and boot the old jar",
    ]
    result.update(
        app=str(app.root), engine=app.engine or None, port=app.port, running=app.listening,
        model=str(model_path) if model_path else None, steps=steps, modelChanges=changes)
    if changes is None:
        result["note"] = ("the model could not be compared with the running build; the schema-impact check after "
                          "the build still decides.")
    else:
        dropped = changes["removedConcepts"] + changes["removedFields"]
        if dropped:
            result["note"] = ("the new model no longer has " + ", ".join(dropped) + "; their data would be dropped, "
                              "which needs --allow-destructive.")
    if not result["diagnostics"]:
        result.update(ok=True, outcome=WOULD_UPGRADE)
    return result


def upgrade_app(args: argparse.Namespace, cli) -> dict:
    global _building_for
    try:
        with _children_stop_with_us(), contextlib.ExitStack() as held:
            return _upgrade(args, cli, held)
    except (KeyboardInterrupt, SystemExit):
        if _building_for is not None:
            print(f"upgrade interrupted. The backup is {_building_for}. Run the same command again: it puts the "
                  "version from before this upgrade back first.", file=sys.stderr)
        raise
    finally:
        _building_for = None


def _upgrade(args: argparse.Namespace, cli, held: contextlib.ExitStack) -> dict:
    global _building_for
    started = time.monotonic()
    timeout = int(getattr(args, "timeout", None) or 900)

    def remaining() -> int:
        return max(int(timeout - (time.monotonic() - started)), 30)

    result: dict = {"phase": "PREFLIGHT", "ok": False, "outcome": REFUSED, "backupDir": None,
                    "diagnostics": [], "baseUrl": None}

    def refuse(*diagnostics: dict) -> dict:
        result["diagnostics"] += list(diagnostics)
        result["phase"] = diagnostics[-1].get("phase") or result["phase"]
        return result

    # ---- PREFLIGHT ---------------------------------------------------------------------------
    try:
        with contextlib.suppress(OSError):  # if this cannot be done, _probe says the app is not recognized
            _put_back_toolbox(cli, Path(args.app).expanduser().resolve())
        app, refusal = _probe(args, cli)
        if app is None:
            return refuse(refusal)
        held.enter_context(_one_upgrade_at_a_time(cli, app.root))  # until the run ends
    except cli.CliError as exc:
        return refuse(_refusal(cli, "PREFLIGHT", "UPGRADE_IN_PROGRESS", str(exc)))
    app_root, port, engine = app.root, app.port, app.engine
    is_embedded, is_memory, data_root = app.is_embedded, app.is_memory, app.data_root

    # Jars from before a `git pull` fail the build and roll back: refuse while the app is still running.
    refusal = cli.stale_jars_diagnostic("PREFLIGHT")
    if refusal is not None:
        return refuse(refusal)

    if app.listening:
        if not getattr(args, "stop", False):
            return refuse(_running_refusal(cli, app))
        if not _stop_app(cli, app_root, app.record):
            return refuse(_refusal(cli, "PREFLIGHT", "STOP_FAILED",
                                   f"could not stop the app on port {port} with its _ops stop script.",
                                   "Stop it manually, then re-run."))
    refusal = _service_refusal(args, cli, app)
    if refusal is not None:
        return refuse(refusal)

    # The app is stopped now. What an interrupted upgrade left in it is not a version to build on.
    try:
        put_back = _put_back_previous_version(cli, app)
    except OSError as exc:
        result["outcome"] = ROLLBACK_FAILED
        return refuse(_refusal(cli, "PREFLIGHT", "RESTORE_FAILED",
                               "an earlier upgrade of this app did not finish, and putting the version from before "
                               f"it back failed: {exc}.", "Close whatever holds that file, then run this again."))
    if put_back is not None:
        result["diagnostics"].append(put_back)

    infer_args, failure = _infer_model(args, cli, app, remaining())
    if failure is not None:
        result["diagnostics"].append(failure)
        return result
    model_path = Path(infer_args.model).expanduser().resolve()

    # ---- VALIDATE ----------------------------------------------------------------------------
    result["phase"] = "VALIDATE"
    refusals = _validation_refusals(cli, model_path)
    if refusals:
        return refuse(*refusals)  # nothing was changed yet, so there is nothing to roll back

    # ---- BACKUP ------------------------------------------------------------------------------
    result["phase"] = "BACKUP"
    java = cli.java_launcher()
    refusal = _java_refusal(cli) or _db_backup_refusal(args, cli, app)
    if refusal is not None:
        return refuse(refusal)
    dest = backup_dir_for(app_root)
    dest.mkdir(parents=True, exist_ok=True)
    result["backupDir"] = str(dest)
    old_jar = backup_code(app_root, dest, cli._find_jar)
    server_dump: Path | None = None
    if is_embedded:
        backup_embedded_data(data_root, dest)
    elif not is_memory and not getattr(args, "skip_db_backup", False):
        completed = backup_server_data(app_root)
        if completed is None or completed.returncode != 0:
            return refuse(_refusal(
                cli, "BACKUP", "DB_BACKUP_FAILED",
                "deploy/backup.sh failed: " + ((completed.stderr or "")[-300:] if completed else "not runnable"),
                "Fix the backup (is the compose database up?), or pass --skip-db-backup after "
                "backing the database up yourself."))
        server_dump = _copy_server_dump(app_root, dest, completed)
    if old_jar is None:
        result["diagnostics"].append(cli._diag(
            "BACKUP", "NO_PREVIOUS_JAR",
            "no previous build was found under build/libs, so there is nothing to roll back to.",
            suggested_fix="A failed upgrade will leave the app stopped (ROLLBACK_FAILED)."))

    # ---- helpers that need the backup ----------------------------------------------------------
    def rollback(reason_phase: str) -> dict:
        result["phase"] = "ROLLBACK"
        result["ok"] = False
        _write_state(dest, "RESTORE")
        try:
            restore(app_root, dest, embedded=is_embedded, data_root=data_root)
        except OSError as exc:
            result["outcome"] = ROLLBACK_FAILED
            result["diagnostics"].append(cli._diag(
                "ROLLBACK", "RESTORE_FAILED", f"restoring the backup failed: {exc}. Backup kept at {dest}.",
                suggested_fix=f"Close whatever holds that file and run the upgrade again (it restores first), or "
                              f"restore manually from {dest}."))
            return result
        _write_state(dest, "DONE")  # the files (and embedded data) are those of before this upgrade
        if server_dump is not None:
            result["diagnostics"].append(cli._diag(
                "ROLLBACK", "DB_RESTORE_MANUAL",
                f"the database was NOT restored automatically (the migration may be fine and the failure "
                f"elsewhere). If you need the old data back: bash deploy/restore.sh \"{server_dump}\" --yes",
                suggested_fix=None))
        if old_jar is None:
            result["outcome"] = ROLLBACK_FAILED
            result["diagnostics"].append(cli._diag(
                "ROLLBACK", "NO_PREVIOUS_JAR", f"no previous jar to boot. Backup kept at {dest}."))
            return result
        old = cli.run_app(_run_app_args(args, app_root, int(port), 240, model=str(model_path),
                                        config=infer_args.config, skip_generate_and_build=True))
        if old.get("ok"):
            result["outcome"] = ROLLED_BACK
            result["baseUrl"] = old.get("baseUrl")
        else:
            result["outcome"] = ROLLBACK_FAILED
            result["diagnostics"].append(cli._diag(
                "ROLLBACK", "OLD_VERSION_DID_NOT_BOOT",
                f"the restored previous version did not become healthy. Backup kept at {dest}.",
                suggested_fix=f"See {app_root / 'npdev-run-app-boot.log'} and restore manually from {dest}."))
            if old.get("logExcerpt"):
                result["logExcerpt"] = old["logExcerpt"]
        return result

    def fail_and_rollback(code: str, message: str, fix: str | None, phase: str, extra: dict | None = None) -> dict:
        result["diagnostics"].append(cli._diag(phase, code, message, suggested_fix=fix))
        if extra and extra.get("logExcerpt"):
            result["logExcerpt"] = extra["logExcerpt"]
        return rollback(phase)

    # ---- BUILD (regenerate + build) -----------------------------------------------------------
    # The backup is complete and the app is about to change.
    _write_state(dest, "BUILD", time.time() + remaining(), marks_build=True)
    _building_for = dest
    result["phase"] = "BUILD"
    built = cli.run_app(_run_app_args(args, app_root, int(port), remaining(),
                                      model=str(model_path), config=infer_args.config, stop_after_build=True))
    if not built.get("ok"):
        for d in built.get("diagnostics") or []:
            result["diagnostics"].append(d)
        return fail_and_rollback("UPGRADE_BUILD_FAILED", "regenerate/build failed; rolling back.",
                                 None, "BUILD", built)
    new_jar = Path(built["jarPath"]) if built.get("jarPath") else cli._find_jar(app_root)

    # ---- IMPACT --------------------------------------------------------------------------------
    result["phase"] = "IMPACT"
    cli.ensure_api_key(app_root)  # StartupValidator needs a key even in REPORT_ONLY (no-op for an app with accounts)
    try:
        code, impact_text = impact_run(java, new_jar, app_root, getattr(args, "profile", "dev") or "dev",
                                       timeout=remaining())
    except (OSError, subprocess.SubprocessError) as exc:
        return fail_and_rollback("IMPACT_CHECK_FAILED", f"the schema-impact check could not run: {exc}",
                                 None, "IMPACT")
    if code == 2:
        result["diagnostics"].append(cli._diag(
            "IMPACT", "NEEDS_ATTENTION",
            "the schema impact check reports changes that need attention (not destructive).",
            suggested_fix="Review the migration before relying on it."))
    elif code == 3:
        if not getattr(args, "allow_destructive", False):
            result["diagnostics"].append(cli._diag(
                "IMPACT", "DESTRUCTIVE_SCHEMA_CHANGE",
                "the schema impact check reports a DESTRUCTIVE change (data would be dropped).",
                suggested_fix="Re-run with --allow-destructive if that is intended."))
            rolled = rollback("IMPACT")
            # Refused, not failed: the old version is back and nothing was applied.
            rolled["outcome"] = REFUSED if rolled["outcome"] == ROLLED_BACK else rolled["outcome"]
            return rolled
        # REG-321: the boot guard accepts a destructive change only with the itemized token baked
        # into the generated manifest, so the confirmed removal needs one more generate+build.
        token = parse_ack_token(impact_text)
        if not token:
            return fail_and_rollback(
                "ACK_TOKEN_MISSING",
                "the impact report named no acknowledgment token, so the destructive change cannot be "
                "acknowledged; rolling back.", None, "IMPACT")
        ack_items = getattr(args, "ack_items", None)
        if ack_items is not None:
            # REG-321 (3): the acknowledgment stays itemized -- a destructive row nobody ticked stops it.
            unticked = unacknowledged_destructive_items(
                impact_text, [i.strip() for i in str(ack_items).split(",") if i.strip()])
            if unticked:
                result["diagnostics"].append(cli._diag(
                    "IMPACT", "UNACKNOWLEDGED_DESTRUCTIVE_ITEM",
                    "the upgrade would also drop data nobody confirmed: " + ", ".join(unticked) + ".",
                    suggested_fix="Nothing was applied. Confirm every removal the plan lists, or change the model."))
                rolled = rollback("IMPACT")
                rolled["outcome"] = REFUSED if rolled["outcome"] == ROLLED_BACK else rolled["outcome"]
                return rolled
        result["diagnostics"].append(cli._diag(
            "IMPACT", "DESTRUCTIVE_ALLOWED", "destructive schema change allowed by --allow-destructive."))
        acked = cli.run_app(_run_app_args(args, app_root, int(port), remaining(), model=str(model_path),
                                          config=infer_args.config, stop_after_build=True,
                                          destructive_ack=token))
        if not acked.get("ok"):
            for d in acked.get("diagnostics") or []:
                result["diagnostics"].append(d)
            return fail_and_rollback("UPGRADE_BUILD_FAILED",
                                     "rebuilding with the acknowledgment token failed; rolling back.",
                                     None, "IMPACT", acked)
    elif code != 0:
        return fail_and_rollback("IMPACT_CHECK_FAILED",
                                 f"the schema-impact check exited with {code}; rolling back.",
                                 None, "IMPACT")

    # ---- BOOT + READY --------------------------------------------------------------------------
    result["phase"] = "BOOT"
    _write_state(dest, "BOOT", time.time() + remaining())
    booted = cli.run_app(_run_app_args(args, app_root, int(port), remaining(), model=str(model_path),
                                       config=infer_args.config, skip_generate_and_build=True))
    if not booted.get("ok"):
        for d in booted.get("diagnostics") or []:
            result["diagnostics"].append(d)
        return fail_and_rollback("UPGRADE_BOOT_FAILED", "the new version did not become healthy; rolling back.",
                                 None, "BOOT", booted)
    _write_state(dest, "DONE")
    result.update(phase="READY", ok=True, outcome=UPGRADED, baseUrl=booted.get("baseUrl"))
    for key in ("openUrl", "apiKeyFile", "signInFile"):
        if booted.get(key):
            result[key] = booted[key]
    return result


# --------------------------------------------------------------------------------------------
# `upgrade --package` on an installed app: the same copy first, and the same way back
# --------------------------------------------------------------------------------------------
def put_toolbox_back_if_lost(cli, target: Path) -> None:
    """Before `upgrade --package` looks at its target: an undo that was killed can leave it without _ops/, and it
    would then be taken for a new install. So a copy back that fails stops the run."""
    try:
        _put_back_toolbox(cli, target)
    except OSError as exc:
        raise cli.CliError(
            f"an earlier upgrade of {target} did not finish and its _ops/ folder could not be put back: {exc}. "
            "Nothing was installed. Free disk space or close whatever holds that file, then run this again.") from exc


def _dump_server_data(args: argparse.Namespace, cli, app: _App, dest: Path) -> Path | None:
    """The database dump now in the backup folder, or None when this app has no way to make one (a packaged app
    ships no deploy/). A way that is there and fails refuses the upgrade."""
    completed = None if getattr(args, "skip_db_backup", False) else backup_server_data(app.root)
    if completed is None:
        return None
    if completed.returncode != 0:
        raise cli.CliError(
            f"deploy/backup.sh failed, so nothing was changed: {(completed.stderr or '')[-300:]} Fix the backup (is "
            "the database up?), or pass --skip-db-backup after backing the database up yourself.")
    return _copy_server_dump(app.root, dest, completed)


@contextlib.contextmanager
def guarded_package_swap(args: argparse.Namespace, cli, record: dict, running: bool, report: dict):
    """Around the file swap of `upgrade --package`. What an unfinished upgrade left is put back first (never under a
    running app), then the code and the embedded data are copied into data/backups/pre-upgrade-<UTC>/. A swap that
    does not finish is undone: at once when it fails or is interrupted, by the next upgrade when the process was
    killed. The swap never writes data, so undoing it never replaces data. Fills report["backupDir"] and
    report["diagnostics"]."""
    app = _App(args, cli, record, Path(record["finalAppRoot"]))
    say = report["diagnostics"].append
    ops_dir = Path(record.get("opsDir") or app.root / "_ops")
    with _children_stop_with_us(), _one_upgrade_at_a_time(cli, app.root):
        if not running:
            try:
                put_back = _put_back_previous_version(cli, app)
            except OSError as exc:
                raise cli.CliError(
                    "an earlier upgrade of this app did not finish, and putting the version from before it back "
                    f"failed: {exc}. Close whatever holds that file, then run this again.") from exc
            if put_back is not None:
                say(put_back)

        dest = backup_dir_for(app.root)
        try:
            dest.mkdir(parents=True, exist_ok=True)
            old_jar = backup_code(app.root, dest, cli._find_jar)
            if ops_dir.is_dir() and ops_dir.resolve() != (app.root / "_ops").resolve():
                shutil.copytree(ops_dir, dest / "code" / _OPS_BESIDE,
                                ignore=shutil.ignore_patterns("app.pid", "app.port", "*.log", "SUPER_USER_KEY.txt"))
            dump = None
            if app.is_embedded or not app.engine:  # an app that does not say its engine may keep its data here
                backup_embedded_data(app.data_root, dest)
            if not app.is_embedded and not app.is_memory:
                dump = _dump_server_data(args, cli, app, dest)
        except BaseException as exc:
            shutil.rmtree(dest, ignore_errors=True)  # half a copy must never pass for one
            if isinstance(exc, (OSError, subprocess.SubprocessError)):
                raise cli.CliError(f"could not back the app up, so nothing was changed: {exc}. Stop the app if it is "
                                   "running, make sure there is free disk space, and run this again.") from exc
            raise
        report["backupDir"] = str(dest)

        # The same notes `--app` keeps, so whichever upgrade runs next can tell an unfinished swap from a rebuild.
        marked = False
        with contextlib.suppress(OSError):
            (app.root / _BUILD_MARK).write_text(json.dumps({"upgradeBackup": dest.name}) + "\n", encoding="utf-8")
            marked = True
        # BUILD: files change, the data does not. Without this note a killed swap could not be told apart.
        if not _write_state(dest, "BUILD", time.time(), marks_build=marked):
            shutil.rmtree(dest, ignore_errors=True)
            raise cli.CliError(f"could not write in {dest.parent}, so nothing was changed. Make sure there is free "
                               "disk space, then run this again.")
        try:
            yield
        except BaseException as failed:
            try:
                for half in (app.root / "build" / "libs").glob("FinalExec-*.jar.part"):
                    half.unlink()
                restore(app.root, dest, embedded=False)
            except OSError as exc:
                raise cli.CliError(
                    f"the upgrade failed ({type(failed).__name__}: {failed}) and the previous version could not be "
                    f"put back yet: {exc}. Close whatever holds that file (a running app holds its jar) and run the "
                    f"same command again; the previous version is in {dest / 'code'}.") from failed
            _write_state(dest, "DONE")
            if isinstance(failed, OSError):
                raise cli.CliError(f"the upgrade failed: {failed}. The version from before it was put back and the "
                                   f"data was not touched. Backup: {dest}") from failed
            print(f"upgrade interrupted: the version from before it was put back. Backup: {dest}", file=sys.stderr)
            raise
        if not _write_state(dest, "DONE"):
            say(cli._diag("BACKUP", "NOT_MARKED_DONE",
                          f"the upgrade is complete, but that could not be written down. Delete {dest / _STATE_FILE} "
                          "before the next upgrade, or that one puts the old version back first."))

    if old_jar is None:
        say(cli._diag("BACKUP", "NO_PREVIOUS_JAR", "no previous build was found under build/libs, so there is no "
                                                   "previous version to go back to."))
    else:
        say(cli._diag("BACKUP", "PREVIOUS_VERSION_KEPT",
                      f"the version from before this upgrade is in {dest}. To go back: stop the app, then put what is "
                      "in code/ (the jar into build/libs, npdev-generated/, _ops/) in place of the new files."
                      + (" data/ holds the data as it was before the upgrade: putting that back too loses "
                         "everything entered since, so copy the present data/ somewhere first."
                         if app.is_embedded else "")))
    if app.is_embedded and running:
        say(cli._diag("BACKUP", "DATA_COPIED_WHILE_RUNNING", "the app was running while its data was copied, so that "
                                                             "copy may not be consistent."))
    elif dump is not None:
        say(cli._diag("BACKUP", "DB_BACKED_UP", f"the database dump is {dump}; to load it again: "
                                                f"bash deploy/restore.sh \"{dump}\" --yes"))
    elif not app.is_embedded and not app.is_memory:
        say(cli._diag("BACKUP", "DB_NOT_BACKED_UP", "the database was NOT backed up. Dump it before you start the new "
                                                    "version: the first start changes its tables."))
