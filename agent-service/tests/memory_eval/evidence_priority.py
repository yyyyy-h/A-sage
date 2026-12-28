"""Opt-in regression. v17 uses frozen v15 and v13 answers for comparison. B adaptive v13. First compare C v14 with A compact, then C v15 with A v14."""
import json
from . import ablation as ab


def run(fresh):
    prefix = "fresh-" if fresh else ""
    name = "fresh" if fresh else "ablation"
    events, cases = ab.rows(prefix+"events"), ab.rows(prefix+"gold")
    current = ab.GENERAL_VERSION == "conversation-v17"
    scope = ab.GENERAL_VERSION == "conversation-v15" or current
    stage = "scope" if scope else "priority"
    if current:
        stage = "current-v17"
    baseline = ab.rows(f"adaptive-{name}-v1")
    if scope:
        for old, first in zip(baseline, ab.rows(f"{'scope' if current else 'priority'}-{name}-v1"), strict=True):
            if first["id"] != old["id"] or first["inputs"]["C"] != old["inputs"]["C"]:
                raise ValueError("Comparison inputs changed")
            old["inputs"]["A"] = first["inputs"]["C"]
            old["answers"]["A"] = first["answers"]["C"]
    selected = json.loads((ab.ROOT / f"adaptive-{name}.json").read_text()) if current else {}
    answers, inputs, jobs = {}, {}, {}
    for q, old in zip(cases, baseline, strict=True):
        k = q["id"]
        if not k == old["id"]:
            raise ValueError(k)
        inputs[k] = dict(A=old["inputs"]["A"], B=old["inputs"]["C"], C=selected[k] if current else old["inputs"]["C"])
        answers[k+"A"] = old["answers"]["A"]
        answers[k+"B"] = old["answers"]["C"]
        pool = {e["id"]:e for e in events if e.get("person")==q.get("person")}
        jobs[k] = (q, pool, inputs[k]["C"])
    print(name, len(jobs), flush=True)
    cache = ab.cache_path("priority", [ab.MODEL, ab.GENERAL_VERSION, inputs, cases, events])
    updated = ab.batch(jobs, cache, lambda k: ab.answer(*jobs[k]))
    answers.update({k+"C":v for k,v in updated.items()})
    rounds = [ab.evaluate(answers, rotate, corpus=(events, cases)) for rotate in (False, True)]
    ab.report(list(ab.paired(*rounds)))
    with (ab.ROOT / f"{stage}-{name}.jsonl").open("w", encoding="utf8") as f:
        for r,s in zip(*rounds, strict=True):
            r.update(inputs=inputs[r["id"]], rotated=s["scores"], second_order=s["order"],
                     prompt=ab.GENERAL_VERSION)
            print(json.dumps(r, ensure_ascii=False), file=f)


if __name__ == "__main__":
    if ab.GENERAL_VERSION not in {"conversation-v14", "conversation-v15", "conversation-v17"}:
        raise RuntimeError("Requires v14, v15 or v17")
    for fresh in (True, False):
        run(fresh)
