"""python compare.py <python package folder> <answers.ndjson> <differences.ndjson> <part> <parts>

The Python package against the Java validator; part 0 of 4 takes lines 0, 4, 8, ..."""
import json
import sys
import time

sys.path.insert(0, sys.argv[1])
from npdev_validator import validate_file  # noqa: E402

times, same, different = [], 0, []
part, parts = int(sys.argv[4]), int(sys.argv[5])
with open(sys.argv[2], encoding="utf-8") as answers:
    for at, line in enumerate(answers):
        if at % parts != part:
            continue
        one = json.loads(line)
        began = time.perf_counter()
        try:
            got = validate_file(one["model"], pack_cache=one["cache"], pack_mirrors=[])
        except Exception as problem:  # noqa: BLE001 -- a crash is a difference to report, not a reason to stop
            got = {"crashed": str(problem)[:1500]}
        times.append(1000 * (time.perf_counter() - began))
        if got == one["expected"]:
            same += 1
        else:
            different.append({"id": one["id"], "model": one["model"], "java": one["expected"], "other": got})
ordered = sorted(times)
print(json.dumps({"language": "Python", "answers": len(times), "same": same, "firstMs": round(times[0]),
                  "medianMs": round(ordered[len(ordered) // 2], 1), "slowestMs": round(ordered[-1])}))
with open(sys.argv[3], "w", encoding="utf-8") as out:
    out.write("\n".join(json.dumps(d) for d in different))
sys.exit(1 if different else 0)
