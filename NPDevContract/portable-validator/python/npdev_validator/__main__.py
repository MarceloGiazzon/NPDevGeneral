"""python -m npdev_validator <model.json> -- the report as JSON; exit 0 valid (warnings allowed), 2 invalid, 64 wrong use."""
import json
import sys
from importlib import metadata

from . import validate_file

USAGE = "usage: npdev-validate <model.json>\n       npdev-validate --help | --version"


def _version() -> str:
    try:
        return metadata.version("npdev-validator")
    except metadata.PackageNotFoundError:  # run from the folder, not installed
        return "not installed"


def main() -> int:
    args = sys.argv[1:]
    if args in (["--help"], ["-h"]):
        print(USAGE + "\nPrints the report as JSON. Exit 0 valid (warnings allowed), 2 invalid, 64 wrong use.")
        return 0
    if args in (["--version"], ["-v"]):
        print(_version())
        return 0
    if len(args) != 1:
        print(USAGE, file=sys.stderr)
        return 64
    sys.stdout.reconfigure(encoding="utf-8")
    report = validate_file(args[0])
    print(json.dumps(report, indent=2, ensure_ascii=False))
    return 2 if report["status"] == "failed" else 0


if __name__ == "__main__":
    sys.exit(main())
