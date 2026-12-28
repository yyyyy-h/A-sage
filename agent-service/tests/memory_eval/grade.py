"""Aggregate reviewer labels without turning missing answers into successes."""
import json
import sys
from collections import Counter
from pathlib import Path


def summarize(gold, reviews):
    index = {q["id"]: q for q in gold}
    seen = set()
    totals = {}
    for row in reviews:
        qid, grade = row["id"], row["grade"]
        if qid in seen or qid not in index or grade not in ("pass", "partial", "fail", "error"):
            raise ValueError(f"Invalid review: {qid}")
        if not row["reason"].strip():
            raise ValueError(qid)
        seen.add(qid)
        q = index[qid]
        groups = ["all", "L" + str(q["level"]), q["dimension"]]
        if q["level"] == 5:
            groups.append("L5/" + q["action"])
        for group in groups:
            totals.setdefault(group, Counter())[grade] += 1
    if seen != set(index):
        raise ValueError(f"Missing reviews: {set(index) - seen}")
    return totals


if __name__ == "__main__":
    def rows(path):
        return [json.loads(line) for line in path.read_text(encoding="utf8").splitlines()]

    print(json.dumps(summarize(rows(Path(__file__).with_name("gold.jsonl")),
                               rows(Path(sys.argv[1]))), indent=2, sort_keys=True))
