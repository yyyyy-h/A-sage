"""Opt-in held-out comparison with a separate timeline per person."""
from . import ablation as ab
import json
import random


def inputs_for(q, events, ids):
    visible = {e["id"]: e for e in events if e["person"] == q["person"]}
    if not set(ids["stable"] + ids["recent"]) <= visible.keys():
        raise ValueError("Cross-person input")
    return visible


def main():
    inputs = json.loads((ab.ROOT / "fresh.json").read_text())
    events, cases = ab.rows("fresh-events"), ab.rows("fresh-gold")
    gold = {q["id"]: q for q in cases}
    jobs = [k+a for k in gold for a in ab.ARMS]
    random.Random(896).shuffle(jobs)

    def answer(job):
        q = gold[job[:-1]]
        ids = inputs[q["id"]][job[-1]]
        return ab.answer(q, inputs_for(q, events, ids), ids)

    cache = ab.cache_path("fresh", [ab.MODEL, ab.GENERAL_VERSION, events, cases, inputs])
    answers = ab.batch(jobs, cache, answer)
    rounds = [ab.evaluate(answers, rotate, corpus=(events, cases)) for rotate in (False, True)]
    ab.report(list(ab.paired(*rounds)))
    with (ab.ROOT / "fresh-results.jsonl").open("w", encoding="utf8") as f:
        for r,s in zip(*rounds, strict=True):
            r.update(inputs=inputs[r["id"]], rotated=s["scores"], second_order=s["order"],
                     prompt=ab.GENERAL_VERSION, model=ab.MODEL, judge=ab.JUDGE)
            print(json.dumps(r, ensure_ascii=False), file=f)


if __name__ == "__main__":
    main()
