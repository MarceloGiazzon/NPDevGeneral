#!/usr/bin/env python3
"""The validator answers the same in Java, JavaScript and Python -- or this fails.

NPDevContract/portable-validator turns the dsl's Java validator into one JavaScript file, which the npm package and the Python
package both use. This check builds that file and asks all three the same questions:

  1. builds the JavaScript validator and both packages;
  2. runs the dsl's own Java tests with a recorder that keeps every model they validate (a rule with a Java test is covered
     here by itself; there is no second list of cases to maintain);
  3. asks the Java validator about those models, about the repository's sample models, and about copies with something broken;
  4. asks the JavaScript and the Python packages the same, and compares whole reports: every finding, text, path and order;
  5. builds the one file that holds the validator and the change tools (NPDevContract/portable-change), asks its
     validator the same questions, lays out the Cloudflare version of the validation service and compares its answers
     with NPDevMcp/validation_service.py.

    python scripts/quality/run-validator-parity.py                    # about 3 minutes
    python scripts/quality/run-validator-parity.py --reuse-models     # about 1 minute: keep the models of the last run (skips step 2)

Needs Java 17, Node 22.3+ and, for the Python package, network access once (it installs mini-racer into a private folder).
Results, with every difference: <build root>/gradle/npdev-portable-validator/root/parity/.
"""
from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import venv
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
MODULE = REPO / "NPDevContract" / "portable-validator"
DSL = REPO / "NPDevContract" / "dsl"
MINI_RACER = "mini-racer==0.14.1"
# Far below what a normal run sees (thousands). Fewer means the recorder or the sample search broke, and "all equal" proves nothing.
FEWEST_ANSWERS = 3000
FEWEST_TEST_MODELS = 300


def build_root() -> Path:
    configured = os.environ.get("NPDEV_BUILD_ROOT", "").strip()
    return Path(configured) if configured else REPO.parent / "Build"


def gradle(project: Path, *arguments: str) -> None:
    wrapper = [str(DSL / "gradlew.bat")] if os.name == "nt" else ["bash", str(DSL / "gradlew")]
    command = [*wrapper, "-p", str(project), "--console=plain", *arguments]
    print("$ gradlew", " ".join(command[len(wrapper):]), flush=True)
    if subprocess.run(command, cwd=REPO).returncode:
        sys.exit(f"FAIL: gradle {' '.join(arguments)}")


def python_with_mini_racer(folder: Path) -> Path:
    interpreter = folder / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
    if not interpreter.is_file():
        venv.create(folder, with_pip=True)
    ready = subprocess.run([str(interpreter), "-c", "import py_mini_racer"], capture_output=True)
    if ready.returncode:
        subprocess.run([str(interpreter), "-m", "pip", "install", "--quiet", "--disable-pip-version-check", MINI_RACER], check=True)
    return interpreter


def compare(command: list[str]) -> dict:
    done = subprocess.run(command, capture_output=True, text=True, encoding="utf-8")
    try:
        return json.loads(done.stdout.strip().splitlines()[-1])
    except (IndexError, ValueError):
        return {"answers": 0, "same": 0, "problem": (done.stderr or done.stdout)[-2000:]}


def show(differences: list[str], how_many: int) -> None:
    for line in differences[:how_many]:
        one = json.loads(line)
        print(f"\n  {one['id']}\n    {one['model']}")
        if "crashed" in one["other"]:
            print("    crashed:", one["other"]["crashed"][:600])
            continue
        java, other = one["java"]["diagnostics"], one["other"]["diagnostics"]
        for at in range(max(len(java), len(other))):
            left, right = java[at] if at < len(java) else None, other[at] if at < len(other) else None
            if left != right:
                print("    Java :", json.dumps(left, ensure_ascii=False)[:500])
                print("    other:", json.dumps(right, ensure_ascii=False)[:500])
                break


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--reuse-models", action="store_true", help="keep the test models recorded by the last run")
    parser.add_argument("--broken", type=int, default=1, help="damaged copies of each model (default 1; GitHub runs 3)")
    parser.add_argument("--show", type=int, default=5, help="differences to print per language (default 5)")
    options = parser.parse_args()
    sys.stdout.reconfigure(encoding="utf-8")

    out = build_root() / "gradle" / "npdev-portable-validator" / "root"
    parity, models = out / "parity", out / "parity" / "test-models"
    gradle(MODULE, "packageValidator", "recorderJar")

    if not (options.reuse_models and models.is_dir()):
        shutil.rmtree(models, ignore_errors=True)
        gradle(DSL, "test", f"-PmodelRecorder={parity / 'model-recorder.jar'}", f"-PrecordedModels={models}")
    recorded = sum(1 for _ in models.glob("*/model.txt"))
    skipped = models / "not-recorded.log"
    if skipped.is_file():
        print("models that could not be recorded:\n" + skipped.read_text(encoding="utf-8"))

    work, answers = parity / "work", parity / "answers.ndjson"
    shutil.rmtree(work, ignore_errors=True)
    work.mkdir(parents=True)
    arguments = parity / "arguments.txt"
    sources = [models, REPO / "NPDevSamples", REPO / "NPDevContract" / "dsl" / "resources" / "Models"]
    arguments.write_text("\n".join(map(str, [answers, work, options.broken, *sources])) + "\n", encoding="utf-8")
    gradle(MODULE, "expectedAnswers", f"-PparityArgs={arguments}")

    interpreter = python_with_mini_racer(parity / "python")
    languages = {"JavaScript": ["node", str(MODULE / "parity" / "compare.js"), str(out / "packages" / "npm" / "npdev-validator.js")],
                 "Python": [str(interpreter), "-B", str(MODULE / "parity" / "compare.py"), str(out / "packages" / "python")]}
    parts = max(1, min(4, (os.cpu_count() or 2) // 2))
    jobs = [(language, parity / f"differences-{language.lower()}-{part}.ndjson",
             [*command, str(answers), str(parity / f"differences-{language.lower()}-{part}.ndjson"), str(part), str(parts)])
            for language, command in languages.items() for part in range(parts)]
    for _, differences, _ in jobs:
        differences.unlink(missing_ok=True)
    with ThreadPoolExecutor(2 * parts) as pool:
        done = list(pool.map(lambda job: compare(job[2]), jobs))

    failed, results = False, []
    for language in languages:
        mine = [(result, job[1]) for result, job in zip(done, jobs) if job[0] == language]
        total = {"language": language, "answers": sum(r["answers"] for r, _ in mine), "same": sum(r["same"] for r, _ in mine),
                 "medianMs": max(r.get("medianMs", 0) for r, _ in mine), "slowestMs": max(r.get("slowestMs", 0) for r, _ in mine)}
        results.append(total)
        print(json.dumps(total))
        for result, _ in mine:
            if "problem" in result:
                failed = True
                print(result["problem"])
        if total["same"] != total["answers"]:
            failed = True
            show([line for _, file in mine if file.is_file() for line in file.read_text(encoding="utf-8").splitlines()], options.show)
    total = results[0]["answers"]
    if results[1]["answers"] != total:
        print("FAIL: the two languages did not answer the same number of models")
        failed = True
    if total < FEWEST_ANSWERS or recorded < FEWEST_TEST_MODELS:
        print(f"FAIL: only {total} answers and {recorded} models from the Java tests; expected at least {FEWEST_ANSWERS} and "
              f"{FEWEST_TEST_MODELS}. The recorder or the sample search is broken.")
        failed = True
    # A program that used the Python package must end by itself: the engine is closed at exit, not by the garbage collector.
    ask = "import sys; sys.path.insert(0, sys.argv[1]); from npdev_validator import validate_model; validate_model({})"
    for _ in range(6):
        try:
            failed |= subprocess.run([str(interpreter), "-B", "-c", ask, str(out / "packages" / "python")], timeout=120).returncode != 0
        except subprocess.TimeoutExpired:
            print("FAIL: a Python program that used the package did not end")
            failed = True
            break
    # The Worker's file also holds the change tools; NPDevContract/portable-change/parity/run.py compares those with Java.
    # Its validator is the one people reach online, so it gets the same questions as the two packages.
    gradle(REPO / "NPDevContract" / "portable-change", "packageChange", "-Pcombined")
    worker_file = build_root() / "gradle" / "npdev-portable-change" / "combined" / "dist" / "npdev-combined.js"
    differences = parity / "differences-worker.ndjson"
    differences.unlink(missing_ok=True)
    whole = compare(["node", str(MODULE / "parity" / "compare.js"), str(worker_file), str(answers), str(differences), "0", "1"])
    print(json.dumps({"file": worker_file.name, "answers": whole["answers"], "same": whole["same"]}))
    if "problem" in whole or whole["same"] != total:
        print(whole.get("problem", f"FAIL: {worker_file.name} does not answer as Java does; see {differences}"))
        failed = True
    for script in ("build.py", "check.py"):
        failed |= subprocess.run([sys.executable, "-B", str(MODULE / "cloudflare" / script)], cwd=REPO).returncode != 0
    print(("FAIL" if failed else "PASS") + f": validator parity, {total} models ({recorded} from the Java tests)")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
