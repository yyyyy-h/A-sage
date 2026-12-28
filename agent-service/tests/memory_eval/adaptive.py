"""Opt-in regression. A previous compact, B broad, C adaptive. Reuse identical inputs."""
import json
from . import ablation as ab


def run(fresh):
    prefix = "fresh-" if fresh else ""
    name = "fresh" if fresh else "ablation"
    events, cases = ab.rows(prefix+"events"), ab.rows(prefix+"gold")
    baseline = ab.rows("fresh-v1" if fresh else "recovery-v1")
    broad = ab.rows("fresh-v1" if fresh else "comparison-v1")
    original = ab.rows("fresh-v1" if fresh else "ablation-v1")
    selected = json.loads((ab.ROOT / f"adaptive-{name}.json").read_text())
    answers, inputs, jobs = {}, {}, {}
    for q, old, wide, source in zip(cases, baseline, broad, original, strict=True):
        k = q["id"]
        if not k == old["id"] == wide["id"] == source["id"]:
            raise ValueError(k)
        inputs[k] = dict(A=old["inputs"]["C"] if fresh else old["compact"],
                         B=source["inputs"]["B" if fresh else "C"], C=selected[k])
        answers[k+"A"] = old["answers"]["C"]
        answers[k+"B"] = wide["answers"]["B"]
        pool = {e["id"]:e for e in events if e.get("person")==q.get("person")}
        for ids in inputs[k].values():
            ab.make_request(q, pool, ids)
        for a in "BA":
            if selected[k] == inputs[k][a]:
                answers[k+"C"] = answers[k+a]
                break
        else:
            jobs[k] = (q, pool, selected[k])
    print(name, len(jobs), flush=True)
    cache = ab.cache_path("adaptive", [ab.MODEL, ab.GENERAL_VERSION, inputs, cases, events])
    updated = ab.batch(jobs, cache, lambda k: ab.answer(*jobs[k]))
    answers.update({k+"C":v for k,v in updated.items()})
    rounds = [ab.evaluate(answers, rotate, corpus=(events, cases)) for rotate in (False, True)]
    ab.report(list(ab.paired(*rounds)))
    with (ab.ROOT / f"results-{name}.jsonl").open("w", encoding="utf8") as f:
        for r,s in zip(*rounds, strict=True):
            r.update(inputs=inputs[r["id"]], rotated=s["scores"], second_order=s["order"],
                     reused=r["id"] not in jobs)
            print(json.dumps(r, ensure_ascii=False), file=f)


if __name__ == "__main__":
    if ab.GENERAL_VERSION != "conversation-v13":
        raise RuntimeError("v13 only")
    for fresh in (True, False):
        run(fresh)
