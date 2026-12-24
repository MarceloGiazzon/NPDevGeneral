"""`npdev db ...` with `--app` naming the model folder. `npdev init D:\\apps\\shop` generates into `shop-app`, so every
database command must work on that generated app when it is given `shop`.

Run with:
    python -m unittest NPDevCli.tests.test_db_model_folder -v
"""

from __future__ import annotations

import argparse
import contextlib
import io
import json
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402


def _model_folder_with_built_app(tmp: str) -> tuple[Path, Path]:
    """`shop` (the model folder) and `shop-app` beside it: generated, on a store with no physical database, so a
    command that finds it answers without Java."""
    model_dir = Path(tmp).resolve() / "shop"
    model_dir.mkdir()
    built = model_dir.parent / "shop-app"
    (built / "_ops").mkdir(parents=True)
    (built / "_ops" / "resolved-db-plan.json").write_text(json.dumps({"physicalDatabase": False}), encoding="utf-8")
    manifest_dir = built / "npdev-generated" / "src" / "main" / "resources" / "npdev" / "db"
    manifest_dir.mkdir(parents=True)
    (manifest_dir / "schema-realization-manifest.json").write_text("{}", encoding="utf-8")
    return model_dir, built


def _run(command, **args) -> tuple[int, str]:
    out = io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
        code = command(argparse.Namespace(**args))
    return code, out.getvalue()


class DbCommandsAcceptTheModelFolderTest(unittest.TestCase):
    def test_offline_commands_work_on_the_generated_app_beside_the_model_folder(self):
        connection = dict(url=None, db_user=None, db_password=None, json=False)
        cases = (
            (npdev_cli.run_db_verify, {}),
            (npdev_cli.run_db_schema_ahead, {}),
            (npdev_cli.run_db_mark_done, {}),
            (npdev_cli.run_db_reverse_migrate, {"preview": True, "ack_token": None}),
            (npdev_cli.run_db_promote, {}),
            (npdev_cli.run_db_explain_refusal, {}),
        )
        with TemporaryDirectory(prefix="npdev-db-model-") as tmp:
            model_dir, _ = _model_folder_with_built_app(tmp)
            for command, extra in cases:
                with self.subTest(command=command.__name__):
                    code, output = _run(command, app=str(model_dir), **connection, **extra)
                    self.assertEqual(0, code, output)
                    self.assertIn("no physical database", output)

    def test_commands_on_a_running_app_probe_the_generated_app_beside_the_model_folder(self):
        cases = (
            (npdev_cli.run_db_restore, {"snapshot": "s", "apply": False, "list": False, "tables": None}),
            (npdev_cli.run_db_adopt_ownership, {"apply": False}),
            (npdev_cli.run_db_surplus, {"apply": False, "drop": None}),
            (npdev_cli.run_admin_create, {"actor_id": "admin"}),
        )
        stopped = {"isAppRoot": True, "health": "stopped", "name": "shop", "healthDetail": "not running"}
        with TemporaryDirectory(prefix="npdev-db-model-") as tmp:
            model_dir, built = _model_folder_with_built_app(tmp)
            for command, extra in cases:
                with self.subTest(command=command.__name__), \
                     patch.object(npdev_cli.npdev_monitor, "probe_app", return_value=stopped) as probe:
                    _run(command, app=str(model_dir), timeout=1.0, json=True, **extra)
                    self.assertEqual(built, probe.call_args[0][0])

    def test_a_generated_app_folder_is_used_as_it_is(self):
        with TemporaryDirectory(prefix="npdev-db-model-") as tmp:
            app = Path(tmp).resolve() / "shop"
            (app / "_ops").mkdir(parents=True)
            (app.parent / "shop-app" / "_ops").mkdir(parents=True)
            self.assertEqual(app, npdev_cli._built_app_root(str(app)))


if __name__ == "__main__":
    unittest.main()
