"""Tests for `npdev host export` (hosting analysis 2026-12-13, H-2).

The problem it solves: the .gitignore every generated app ships ignores `libs/` and `npdev-generated/`,
and Dockerfile.build needs both (`gradlew bootJar` reads libs/npdev-runtime; the final stage copies
/src/npdev-generated). A repository made "the obvious way" from the app folder therefore cannot build
on Render or Koyeb. The export copies an ALLOWLIST of what the build needs into a clean folder with its
own .gitignore -- and the tests below use a real `git add` to prove both halves: the build inputs go in,
no secret does.
"""

from __future__ import annotations

import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402
import npdev_host  # noqa: E402

_GIT = shutil.which("git")

# What Dockerfile.build / gradlew bootJar read: the build inputs the app folder's own .gitignore drops.
_BUILD_INPUTS = {"libs/npdev-runtime/adapters-0.1.0.jar", "libs/npdev-runtime/runtimehost-libs-manifest.json",
                 "npdev-generated/src/main/java/com/npdev/generated/A.java", "npdev-generated/b.json"}
_SECRETS = {"secrets/api-key.env", ".env", "SUPER_USER_KEY.txt", "_ops/SUPER_USER_KEY.txt",
            "data/app.mv.db", "logs/app.log", "src/main/resources/.env", "npdev-generated/api-key.env"}


def _write(path: Path, text: str = "x\n") -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8", newline="\n")


def _generated_app(root: Path, *, engine: str = "Postgres", target: str | None = "render-neon") -> Path:
    """A folder shaped like a generated FinalApp: build inputs, secrets, and the build/dev residue."""
    app = root / "myapp"
    _write(app / "_ops" / "resolved-db-plan.json",
           json.dumps({"appId": "myapp", "engine": engine, "serverPort": 8080,
                       "resolvedDatabaseName": "npdev_myapp", "physicalDatabase": True}))
    for name in ("build.gradle", "settings.gradle", "gradle.properties", "gradlew", "gradlew.bat",
                 "Dockerfile.build", "Dockerfile", "docker-compose.yml", "README.md"):
        _write(app / name, f"# {name}\n")
    _write(app / "gradle" / "wrapper" / "gradle-wrapper.properties")
    _write(app / "src" / "main" / "java" / "Main.java", "class Main {}\n")
    _write(app / "libs" / "npdev-runtime" / "adapters-0.1.0.jar", "jar\n")
    _write(app / "libs" / "npdev-runtime" / "runtimehost-libs-manifest.json", "{}\n")
    _write(app / "npdev-generated" / "src" / "main" / "java" / "com" / "npdev" / "generated" / "A.java", "class A {}\n")
    _write(app / "npdev-generated" / "b.json", "{}\n")
    # secrets and per-app state, at the root and hidden inside folders the export does copy
    for relative in _SECRETS:
        _write(app / relative, "not-a-real-key\n")
    _write(app / ".env.example", "K=\n")
    _write(app / "src" / "main" / "resources" / ".env.example", "K=\n")  # a template inside src: still copied
    # build residue that must never travel
    _write(app / "build" / "libs" / "FinalExec-0.1.0.jar", "big\n")
    _write(app / ".gradle" / "caches.bin")
    _write(app / "runtime-data" / "x")
    if target:
        rung = 4 if target == "vps" else 3
        reachable = {"kind": "domain", "provider": "caddy"} if target == "vps" else {"kind": "platform-edge"}
        npdev_host.write_definition(app, {"schemaVersion": "npdev-host-definition.v1", "rung": rung,
                                          "target": target, "reachableBy": reachable})
    return app


def _plan(app: Path) -> dict:
    return npdev_host.resolve_plan(app, npdev_host.read_definition(app))


def _files(root: Path) -> set[str]:
    return {p.relative_to(root).as_posix() for p in root.rglob("*") if p.is_file() and ".git" not in p.relative_to(root).parts}


def _git(cwd: Path, *args: str) -> str:
    done = subprocess.run(["git", "-C", str(cwd), *args], capture_output=True, check=True)
    return done.stdout.decode("utf-8", errors="replace")


def _add_all_would_take(repo: Path) -> set[str]:
    """What `git add -A` would put into the repository right now."""
    return {p for p in _git(repo, "ls-files", "-z", "--others", "--exclude-standard").split("\0") if p}


class ExportTreeTest(unittest.TestCase):

    def test_the_tree_holds_the_build_inputs_and_none_of_the_secrets_or_residue(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            out = Path(tmp) / "deploy-tree"
            report = npdev_host.export_deploy_tree(app, out, _plan(app))

            files = _files(out)
            self.assertTrue(_BUILD_INPUTS <= files, f"the host cannot build without: {_BUILD_INPUTS - files}")
            self.assertEqual(files & _SECRETS, set(), "a secret travelled")
            self.assertTrue({"build.gradle", "settings.gradle", "gradle.properties", "gradlew", "Dockerfile.build",
                             "gradle/wrapper/gradle-wrapper.properties", "src/main/java/Main.java",
                             "src/main/resources/.env.example", "render.yaml", ".env.render-neon.example",
                             ".gitignore", ".dockerignore", ".gitattributes", npdev_host.EXPORT_MARKER_FILENAME} <= files)
            # nothing the build does not read: the dev/compose files, the built jar, the caches, the app's own state
            for left_out in ("Dockerfile", "docker-compose.yml", "README.md", ".env.example", "_ops", "data", "logs",
                             "secrets", "build", ".gradle", "runtime-data"):
                self.assertFalse((out / left_out).exists(), f"{left_out} must not be exported")
            self.assertEqual(report["secretsCheck"]["status"], "ok", report["secretsCheck"])
            self.assertEqual(sorted(report["skipped"]),
                             ["npdev-generated/api-key.env", "src/main/resources/.env"])

    def test_dockerfile_build_travels_byte_for_byte(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            out = Path(tmp) / "t"
            npdev_host.export_deploy_tree(app, out, _plan(app))
            self.assertEqual((out / "Dockerfile.build").read_bytes(), (app / "Dockerfile.build").read_bytes())

    def test_an_older_dockerfile_build_gets_a_warning_and_a_current_one_does_not(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            _write(app / "Dockerfile.build", "FROM x AS build\nRUN ./gradlew --no-daemon bootJar\n")
            old = npdev_host.export_deploy_tree(app, Path(tmp) / "old", _plan(app))
            self.assertEqual(len(old["warnings"]), 1)
            self.assertIn("sh ./gradlew", old["warnings"][0])
            # the file itself stays what the generator wrote: one writer for that fact
            self.assertIn("RUN ./gradlew", (Path(tmp) / "old" / "Dockerfile.build").read_text(encoding="utf-8"))
            _write(app / "Dockerfile.build", "FROM x AS build\nRUN sh ./gradlew --no-daemon bootJar\n")
            current = npdev_host.export_deploy_tree(app, Path(tmp) / "current", _plan(app))
            self.assertEqual(current["warnings"], [])

    def test_the_manifest_is_the_targets_and_names_the_app_not_the_folder(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            out = Path(tmp) / "any-folder-name"
            npdev_host.export_deploy_tree(app, out, _plan(app))
            yaml = (out / "render.yaml").read_text(encoding="utf-8").splitlines()
            self.assertIn("    name: myapp", yaml)
            self.assertIn("    plan: free", yaml)  # H-1, through the same writer `host deploy` uses
            self.assertFalse((out / "koyeb.yaml").exists())

    def test_the_exports_gitignore_keeps_the_build_inputs_and_the_secret_lines(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            out = Path(tmp) / "t"
            npdev_host.export_deploy_tree(app, out, _plan(app))
            lines = (out / ".gitignore").read_text(encoding="utf-8").splitlines()
            self.assertNotIn("libs/", lines)
            self.assertNotIn("npdev-generated/", lines)
            for line in npdev_host._GITIGNORE_SECRET_LINES:
                self.assertIn(line, lines)
            self.assertLess(lines.index("/.env.*"), lines.index("!/.env.*.example"))
            # the same secret lines keep them out of the Docker build context too
            docker = (out / ".dockerignore").read_text(encoding="utf-8").splitlines()
            for name in (".env", "secrets/", "SUPER_USER_KEY.txt"):
                self.assertIn(name, docker)

    @unittest.skipUnless(_GIT, "git is not on PATH")
    def test_git_add_takes_the_build_inputs_and_no_secret(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            out = Path(tmp) / "t"
            npdev_host.export_deploy_tree(app, out, _plan(app))
            _git(out, "init", "-q")
            taken = _add_all_would_take(out)
            self.assertTrue(_BUILD_INPUTS <= taken, f"git add -A leaves out what the build needs: {_BUILD_INPUTS - taken}")
            self.assertEqual(taken & _SECRETS, set(), f"git add -A would take secrets: {taken & _SECRETS}")
            self.assertIn("render.yaml", taken)

    @unittest.skipUnless(_GIT, "git is not on PATH")
    def test_a_crlf_file_of_the_signed_tree_reaches_git_byte_for_byte_even_with_autocrlf(self):
        """Render, 2026-12-14: StrictExecutionValidator refused to boot ("content mismatch for ...Controller.java")
        because `core.autocrlf=true` stored the CRLF files of npdev-generated/ as LF, so the host built different
        bytes than the generator signed. The control proves the test can fail: without the attribute Git does convert."""
        crlf = b"class A {\r\n  int x;\r\n}\r\n"
        relative = "npdev-generated/src/main/java/com/npdev/generated/Crlf.java"

        def stored(repo: Path) -> bytes:
            _git(repo, "config", "core.autocrlf", "true")
            _git(repo, "add", "-A")
            return subprocess.run(["git", "-C", str(repo), "show", ":" + relative], capture_output=True, check=True).stdout

        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            (app / relative).write_bytes(crlf)
            out = Path(tmp) / "t"
            npdev_host.export_deploy_tree(app, out, _plan(app))
            self.assertEqual((out / relative).read_bytes(), crlf, "the export itself must not touch the bytes")
            _git(out, "init", "-q")
            self.assertEqual(stored(out), crlf, "Git changed the bytes of a file the host's validator hashes")

            control = Path(tmp) / "control"
            shutil.copytree(out, control, ignore=shutil.ignore_patterns(".git", ".gitattributes"))
            _git(control, "init", "-q")
            self.assertNotEqual(stored(control), crlf, "negative control: without the attribute autocrlf must convert")

    @unittest.skipUnless(_GIT, "git is not on PATH")
    def test_the_apps_own_gitignore_leaves_the_build_inputs_out_the_negative_control(self):
        """Red before H-2: a repository made straight from the app folder with the .gitignore every app ships."""
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            shutil.copyfile(npdev_host._repo_root() / "NPDevRuntimeHost" / ".gitignore", app / ".gitignore")
            _git(app, "init", "-q")
            taken = _add_all_would_take(app)
            self.assertEqual(taken & _BUILD_INPUTS, set(), "the app's .gitignore should drop libs/ and npdev-generated/")

    @unittest.skipUnless(hasattr(os, "symlink"), "no symlinks here")
    def test_a_link_is_left_out_never_followed(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            try:
                os.symlink(app / "secrets" / "api-key.env", app / "src" / "link.txt")
            except OSError:
                self.skipTest("this account may not create symlinks")
            out = Path(tmp) / "t"
            report = npdev_host.export_deploy_tree(app, out, _plan(app))
            self.assertFalse((out / "src" / "link.txt").exists())
            self.assertIn("src/link.txt", report["skipped"])


class ExportRefusalTest(unittest.TestCase):

    def test_an_app_that_lacks_what_the_build_needs_is_refused_and_nothing_is_written(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            shutil.rmtree(app / "libs" / "npdev-runtime")
            out = Path(tmp) / "t"
            with self.assertRaises(npdev_host.ExportError) as caught:
                npdev_host.export_deploy_tree(app, out, _plan(app))
            self.assertIn("libs/npdev-runtime/", str(caught.exception))
            self.assertFalse(out.exists())

    def test_a_folder_that_is_not_an_earlier_export_is_never_written_into(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            out = Path(tmp) / "t"
            _write(out / "mine.txt", "keep\n")
            with self.assertRaises(npdev_host.ExportError):
                npdev_host.export_deploy_tree(app, out, _plan(app))
            self.assertEqual(_files(out), {"mine.txt"})

    def test_out_may_not_be_the_app_or_inside_or_around_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            for out in (app, app / "export", Path(tmp)):
                with self.subTest(out=str(out)), self.assertRaises(npdev_host.ExportError):
                    npdev_host.export_deploy_tree(app, out, _plan(app))
            self.assertFalse((app / "export").exists())

    def test_a_folder_with_only_a_git_dir_is_fine(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            out = Path(tmp) / "t"
            _write(out / ".git" / "HEAD", "ref: refs/heads/main\n")
            npdev_host.export_deploy_tree(app, out, _plan(app))
            self.assertTrue((out / "render.yaml").is_file())
            self.assertTrue((out / ".git" / "HEAD").is_file())


class ExportAgainTest(unittest.TestCase):

    def test_a_second_export_refreshes_the_tree_and_leaves_git_and_foreign_files_alone(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            out = Path(tmp) / "t"
            npdev_host.export_deploy_tree(app, out, _plan(app))
            _write(out / ".git" / "HEAD", "ref: refs/heads/main\n")
            _write(out / "LICENSE", "mine\n")

            # a regeneration dropped one generated file and changed another; the target changed too
            (app / "npdev-generated" / "b.json").unlink()
            _write(app / "npdev-generated" / "c.json", "{\"new\": true}\n")
            npdev_host.write_definition(app, {"schemaVersion": "npdev-host-definition.v1", "rung": 3,
                                              "target": "koyeb-tidb", "reachableBy": {"kind": "platform-edge"}})
            _write(app / "_ops" / "resolved-db-plan.json",
                   json.dumps({"appId": "myapp", "engine": "MySQL", "serverPort": 8080,
                               "resolvedDatabaseName": "npdev_myapp", "physicalDatabase": True}))
            npdev_host.export_deploy_tree(app, out, _plan(app))

            files = _files(out)
            self.assertNotIn("npdev-generated/b.json", files, "a file the generator dropped must not linger")
            self.assertIn("npdev-generated/c.json", files)
            self.assertNotIn("render.yaml", files, "the earlier target's manifest must not linger")
            self.assertNotIn(".env.render-neon.example", files)
            self.assertIn("koyeb.yaml", files)
            self.assertTrue((out / ".git" / "HEAD").is_file())
            self.assertEqual((out / "LICENSE").read_text(encoding="utf-8"), "mine\n")

    def test_the_marker_names_no_machine_path(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            out = Path(tmp) / "t"
            npdev_host.export_deploy_tree(app, out, _plan(app))
            marker = (out / npdev_host.EXPORT_MARKER_FILENAME).read_text(encoding="utf-8")
            self.assertNotIn(str(app), marker)
            self.assertNotIn(tmp, marker)  # it is committed with the repository: no local path in it


class HostExportCliTest(unittest.TestCase):

    def _run(self, *argv: str) -> tuple[int, str, str]:
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = npdev_cli.main(["host", "export", *argv])
        return code, out.getvalue(), err.getvalue()

    def test_exports_and_reports_json(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            out = Path(tmp) / "t"
            code, stdout, _ = self._run("--app", str(app), "--out", str(out), "--json")
            self.assertEqual(code, 0)
            result = json.loads(stdout)
            self.assertTrue(result["ok"])
            self.assertEqual(result["target"], "render-neon")
            self.assertIn("render.yaml", result["manifests"])
            self.assertIn("libs/npdev-runtime", result["entries"])
            self.assertIn("npdev-generated", result["entries"])
            self.assertTrue((out / "libs" / "npdev-runtime" / "adapters-0.1.0.jar").is_file())

    def test_prints_the_next_steps_for_a_person(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp))
            code, stdout, _ = self._run("--app", str(app), "--out", str(Path(tmp) / "t"))
            self.assertEqual(code, 0)
            self.assertIn("git add -A", stdout)
            self.assertIn("PRIVATE", stdout)
            self.assertIn("render.yaml", stdout)

    def test_refuses_an_engine_mismatch_and_writes_nothing(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp), engine="H2Server")
            out = Path(tmp) / "t"
            code, stdout, _ = self._run("--app", str(app), "--out", str(out), "--json")
            self.assertEqual(code, 1)
            self.assertEqual(json.loads(stdout)["code"], "ENGINE_MISMATCH")
            self.assertFalse(out.exists())

    def test_refuses_a_target_that_is_not_built_from_a_repository(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp), target="vps")
            out = Path(tmp) / "t"
            code, _, _ = self._run("--app", str(app), "--out", str(out))
            self.assertNotEqual(code, 0)
            self.assertFalse(out.exists())

    def test_refuses_when_no_plan_or_no_target_exists(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(Path(tmp), target=None)
            out = Path(tmp) / "t"
            code, _, _ = self._run("--app", str(app), "--out", str(out))
            self.assertNotEqual(code, 0)
            self.assertFalse(out.exists())


if __name__ == "__main__":
    unittest.main()
