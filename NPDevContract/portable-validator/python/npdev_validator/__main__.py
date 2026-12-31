"""python -m npdev_validator <model.json> -- the report as JSON; exit 0 valid (warnings allowed), 2 invalid, 64 wrong use."""
import json
import sys

from . import validate_file


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: python -m npdev_validator <model.json>", file=sys.stderr)
        return 64
    sys.stdout.reconfigure(encoding="utf-8")
    report = validate_file(sys.argv[1])
    print(json.dumps(report, indent=2, ensure_ascii=False))
    return 2 if report["status"] == "failed" else 0


if __name__ == "__main__":
    sys.exit(main())
