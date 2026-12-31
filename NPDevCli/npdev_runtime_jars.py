"""Were the staged NPDev jars built from the sources this checkout holds now?

`git pull` changes the sources and leaves the jars `npdev setup` staged, so apps were generated and built with the old
ones and failed late ("cannot find symbol"), or ran old code. Every command that is about to use the jars asks here.

Three kinds of `runtimehost-libs-manifest.json`, most exact first:
  * `sourceFingerprint` -- written by `npdev setup`: a hash of what every jar source file holds.
  * `sourceTrees` -- written by scripts/runtimehost/sync-runtimehost-libs.ps1: a git tree id per source folder.
  * neither (beta1.21 and earlier) -- a source file written after `generatedAt` means the sources moved on.
Whatever cannot be proven (no git, no manifest, no date) counts as current: a wrong alarm teaches people to ignore it.
"""

from __future__ import annotations

import hashlib
import json
import os
import subprocess
from datetime import datetime, timezone
from pathlib import Path

# What the jars are built from: the trees Get-NPDevRuntimeHostLibsSourceDirs (scripts/npdev-common.ps1) lists,
# without the tests and the documentation, which change no jar.
SOURCES = (
    "NPDevContract", "NPDevGenerator", "NPDevKernel", "NPDevRuntimeHost/runtimehost-core",
    "NPDevCli/ai-providers.json",  # copied into the dsl and external-ai-http jars
    ":(exclude,glob)**/src/test/**",
    ":(exclude,glob)**/*.md",
    ":(exclude)NPDevContract/portable-validator",  # converted FROM the dsl; no jar comes out of these two
    ":(exclude)NPDevContract/portable-change",
)

MANIFEST = "runtimehost-libs-manifest.json"


def _git(root: Path, *args: str, stdin: str | None = None) -> str | None:
    """git's output, or None when git cannot answer."""
    try:
        done = subprocess.run(["git", *args], cwd=root, capture_output=True, timeout=60,
                              input=None if stdin is None else stdin.encode("utf-8"))
        if done.returncode != 0:
            return None
        return done.stdout.decode("utf-8", errors="replace")
    except (OSError, subprocess.SubprocessError):
        return None


def _listed(root: Path, *args: str) -> list[str] | None:
    out = _git(root, *args, "--", *SOURCES)
    return None if out is None else [item for item in out.split("\0") if item]


def fingerprint(root: Path) -> str | None:
    """One hash over what every jar source file holds on disk now. The same content gives the same value whether it
    is committed or not, on any system (git's own blob ids, line endings normalised). None without git."""
    staged = _listed(root, "ls-files", "-s", "-z")
    changed = _listed(root, "diff", "--relative", "--name-only", "-z")
    added = _listed(root, "ls-files", "--others", "--exclude-standard", "-z")
    if not staged or changed is None or added is None:
        return None
    blobs = {}
    for entry in staged:
        meta, path = entry.split("\t", 1)
        blobs[path] = meta.split()[1]
    present = []
    for path in changed + added:
        if (root / path).is_file():
            present.append(path)
        else:
            blobs.pop(path, None)
    if present:
        hashed = _git(root, "hash-object", "--stdin-paths", stdin="".join(f"{path}\n" for path in present))
        if hashed is None:
            return None
        blobs.update(zip(present, hashed.split()))
    lines = "".join(f"{path}\0{blob}\n" for path, blob in sorted(blobs.items()))
    return hashlib.sha256(lines.encode("utf-8")).hexdigest()


def record(libs_dir: Path, value: str | None) -> None:
    """Writes what the jars were built from into the manifest staged with them. Nothing to write without git."""
    path = Path(libs_dir) / MANIFEST
    if value is None or not path.is_file():
        return
    try:
        manifest = json.loads(path.read_text(encoding="utf-8-sig"))
        manifest["sourceFingerprint"] = value
        path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    except (OSError, ValueError, TypeError):
        return  # an unreadable manifest is judged by its date, or not at all


def _trees_match(recorded: object, root: Path) -> bool:
    """True only when the recorded folder trees are exactly the committed ones and nothing is edited."""
    if not isinstance(recorded, dict) or not recorded:
        return False
    for folder, tree in recorded.items():
        current = _git(root, "rev-parse", f"HEAD:{folder}")
        if current is None or current.strip() != tree:
            return False
    status = _git(root, "status", "--porcelain", "--", *SOURCES)
    return status is not None and not status.strip()


def _written_after(root: Path, moment: float) -> bool:
    for path in _listed(root, "ls-files", "-z", "--cached", "--others", "--exclude-standard") or []:
        try:
            if os.stat(root / path).st_mtime > moment:
                return True
        except OSError:
            continue
    return False


def is_stale(libs_dir: Path, root: Path) -> bool:
    """True when the jars in `libs_dir` were provably built from other sources than `root` holds now."""
    try:
        manifest = json.loads((Path(libs_dir) / MANIFEST).read_text(encoding="utf-8-sig"))
        recorded = manifest.get("sourceFingerprint")
    except (OSError, ValueError, AttributeError):
        return False
    if recorded:
        current = fingerprint(root)
        return current is not None and current != recorded
    if _trees_match(manifest.get("sourceTrees"), root):
        return False
    try:  # both writers use UTC: "2026-12-25T16:31:11Z", or the same with a fraction
        built = datetime.strptime(str(manifest.get("generatedAt"))[:19], "%Y-%m-%dT%H:%M:%S")
    except ValueError:
        return False
    return _written_after(root, built.replace(tzinfo=timezone.utc).timestamp() + 2)


def setup_command() -> str:
    """`npdev setup` as typed in the NPDev folder on this system."""
    if os.name == "nt" and not os.environ.get("MSYSTEM"):  # MSYSTEM: Git Bash, which runs the sh launcher
        return ".\\npdev.bat setup"
    return "./npdev setup"


def stale_message(libs_dir: Path, root: Path) -> str:
    return (f"The NPDev jars in {libs_dir} were not built from the sources now in {root} (usual after a "
            f"`git pull`). Run this first, in {root}:  {setup_command()}")
