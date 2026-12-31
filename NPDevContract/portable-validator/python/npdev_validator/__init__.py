"""Validates NPDev models from Python. No Java and no Node: the validator is JavaScript generated from the Java one, run by the
small V8 engine of the `mini-racer` package.

    from npdev_validator import validate_file, validate_model
    report = validate_file("model.json")          # with its fragments and packs
    report["status"], report["diagnostics"]

A report is the same dict, with the same texts, that the Java validator writes (contract npdev-validation-report.v2).
"""
from __future__ import annotations

import base64
import json
import os
import threading
from pathlib import Path

__all__ = ["validate_file", "validate_files", "validate_model"]

_lock = threading.Lock()
_engine = None

# The session object cannot cross into Python, so it stays in the engine and is driven by name.
_DRIVER = """
var npdevRun = null;
function npdevStart(path, options) { npdevRun = NPDevValidator.session(path, options); return true; }
function npdevStep(path, entry) { if (path !== null) npdevRun.give(path, entry); return JSON.stringify(npdevRun.next()); }
function npdevFiles(files, model) { return JSON.stringify(NPDevValidator.validateFiles(files, model)); }
"""


def _get_engine():
    global _engine
    if _engine is None:
        try:
            from py_mini_racer import MiniRacer
        except ImportError as missing:
            raise RuntimeError("npdev_validator needs the package mini-racer: pip install mini-racer") from missing
        engine = MiniRacer()
        engine.eval(Path(__file__).with_name("npdev-validator.js").read_text(encoding="utf-8") + ";0")
        engine.eval(_DRIVER + ";0")
        _engine = engine
    return _engine


def _read(path: str) -> dict | None:
    try:
        real = os.path.realpath(path, strict=True)
        if os.path.isdir(real):
            return {"children": os.listdir(real), "real": real}
        return {"base64": base64.b64encode(Path(real).read_bytes()).decode("ascii"), "real": real}
    except OSError:
        return None


def validate_file(path, *, pack_cache=None, pack_mirrors=None) -> dict:
    """Validate a model on disk, with the fragments and packs it names."""
    if pack_mirrors is None:
        pack_mirrors = [m for m in os.environ.get("NPDEV_PACK_MIRRORS", "").split(os.pathsep) if m.strip()]
    cache = pack_cache or os.environ.get("NPDEV_PACK_CACHE_ROOT") or Path.home() / ".npdev" / "packs"
    options = {"packCache": os.path.abspath(cache), "packMirrors": [os.path.abspath(m) for m in pack_mirrors]}
    with _lock:
        engine = _get_engine()
        engine.call("npdevStart", os.path.abspath(path), options)
        answer = json.loads(engine.call("npdevStep", None, None))
        while "report" not in answer:
            wanted = answer["needs"]
            answer = json.loads(engine.call("npdevStep", wanted, _read(wanted)))
        return answer["report"]


def validate_files(files: dict, model: str = "model.json") -> dict:
    """Validate files that are only in memory: {"model.json": text or dict, "packs/x/pack.json": ...}."""
    with _lock:
        return json.loads(_get_engine().call("npdevFiles", files, model))


def validate_model(model) -> dict:
    """Validate one model given as JSON text or as a dict."""
    return validate_files({"model.json": model})
