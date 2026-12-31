"""Validates NPDev models from Python. No Java and no Node: the validator is JavaScript generated from the Java one, run by the
small V8 engine of the `mini-racer` package.

    from npdev_validator import validate_file, validate_model
    report = validate_file("model.json")          # with its fragments and packs
    report["status"], report["diagnostics"]

A report is the same dict, with the same texts, that the Java validator writes (contract npdev-validation-report.v2).

Also, for a model that is only in memory: model_graph / files_graph (what points at what), compose_files (the model with its
fragments, modules and packs put in) and lock_files (the npdev.lock `npdev pack update` would write). Each of the four
answers {"graph" | "model" | "lock": ...}, or {"problem": text} when the model cannot be read.
"""
from __future__ import annotations

import atexit
import base64
import json
import os
import threading
from pathlib import Path

__all__ = ["compose_files", "files_graph", "lock_files", "model_graph", "validate_file", "validate_files", "validate_model"]

_lock = threading.Lock()
_engine = None

# The session object cannot cross into Python, so it stays in the engine and is driven by name.
_DRIVER = """
var npdevRun = null;
function npdevStart(path, options) { npdevRun = NPDevValidator.session(path, options); return true; }
function npdevStep(path, entry) { if (path !== null) npdevRun.give(path, entry); return JSON.stringify(npdevRun.next()); }
function npdevCall(name, args) { return JSON.stringify(NPDevValidator[name].apply(null, args)); }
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
        # Closed while Python is still whole. Left to the garbage collector at exit, the engine can wait for ever for its own
        # thread, which Python has already stopped: the program prints its answer and never ends.
        atexit.register(engine.close)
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


def _call(function: str, *args):
    with _lock:
        return json.loads(_get_engine().call("npdevCall", function, args))


def _texts(files: dict) -> dict:
    # Written here, not by the engine's own conversion, so a number such as 1.0 reaches the validator as it would from a file.
    return {name: value if isinstance(value, str) else json.dumps(value, ensure_ascii=False) for name, value in files.items()}


def validate_files(files: dict, model: str = "model.json") -> dict:
    """Validate files that are only in memory: {"model.json": text or dict, "packs/x/pack.json": ...}."""
    return _call("validateFiles", _texts(files), model)


def validate_model(model) -> dict:
    """Validate one model given as JSON text or as a dict."""
    return validate_files({"model.json": model})


def files_graph(files: dict, model: str = "model.json") -> dict:
    """What points at what in a model in several files: {"graph": {"nodes": [...], "edges": [...], ...}}."""
    return _call("filesGraph", _texts(files), model)


def model_graph(model) -> dict:
    """What points at what in one model given as JSON text or as a dict."""
    return files_graph({"model.json": model})


def compose_files(files: dict, model: str = "model.json") -> dict:
    """The model with its fragments, modules and packs put in: {"model": {...}}."""
    return _call("composeFiles", _texts(files), model)


def lock_files(files: dict, model: str = "model.json") -> dict:
    """The npdev.lock for a model whose packs are all among the files: {"lock": text}."""
    return _call("lockFiles", _texts(files), model)
