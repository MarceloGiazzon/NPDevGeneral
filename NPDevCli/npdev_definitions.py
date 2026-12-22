"""Where the definitions live (layer 2): the app definitions and the pack workshop.

Both are outside this repo, in `<workspace>/Definitions/<name>`, a git repository of their own; `<workspace>` is the
folder that holds this checkout and Build. This is the one place in Python that spells that layout; its PowerShell twin
is Get-NPDevDefinitionDir in scripts/npdev-common.ps1.
"""
from __future__ import annotations

import os
from pathlib import Path

DEFINITIONS_DIR = "Definitions"
ENV_APPGEN_APPS = "NPDEV_APPGEN_APPS"


def definition_dir(workspace: Path, name: str) -> Path:
    """`<workspace>/Definitions/<name>`; a workspace that was not moved yet still answers `<workspace>/<name>`."""
    moved = workspace / DEFINITIONS_DIR / name
    flat = workspace / name
    return flat if not moved.is_dir() and flat.is_dir() else moved


def appgen_apps(repo_root: Path) -> Path:
    """$NPDEV_APPGEN_APPS, else AppGen/apps of the workspace that holds `repo_root` (absent on a bare CI checkout)."""
    from_env = os.environ.get(ENV_APPGEN_APPS)
    if from_env:
        return Path(from_env).expanduser().resolve()
    return definition_dir(repo_root.parent, "AppGen") / "apps"


def workspace_sibling(workshop_root: Path, name: str) -> Path:
    """A folder beside the workshop, found from the workshop root: `Definitions/<name>` when it is a definition
    (SampleApps, SolutionApps), else `<workspace>/<name>` (NPR, or a workspace that was not moved yet)."""
    side = workshop_root.parent
    if side.name == DEFINITIONS_DIR:
        side = side.parent
    moved = side / DEFINITIONS_DIR / name
    return moved if moved.is_dir() else side / name
