"""8.9.5.7: archived v10, previous compact v13, repaired compact v13."""
import json
from . import ablation as ab


def main():
    if ab.GENERAL_VERSION != "conversation-v13":
        raise RuntimeError("Requires v13")
    archive = ab.rows("comparison-v1")
    inputs = json.loads((ab.ROOT / "policy895.json").read_text())
    events = {e["id"]: e for e in ab.rows("events")}
    gold = {q["id"]: q for q in ab.rows("gold")}
    answers = {}
    jobs = []
    for row in archive:
        k = row["id"]
        answers[k+"A"] = row["answers"]["A"]
        answers[k+"B"] = row["answers"]["C"]
        if inputs[k] == row["compact"]:
            answers[k+"C"] = answers[k+"B"]
        else:
            jobs.append(k)
    cache = ab.cache_path("recovery", [ab.MODEL, ab.GENERAL_VERSION, events, inputs, gold, jobs])
    updated = ab.batch(jobs, cache, lambda k: ab.answer(gold[k], events, inputs[k]))
    answers.update({k+"C": value for k,value in updated.items()})
    rounds = [ab.evaluate(answers, rotate) for rotate in (False, True)]
    ab.report(list(ab.paired(*rounds)))
    with (ab.ROOT / "recovery.jsonl").open("w", encoding="utf8") as f:
        for r,s in zip(*rounds, strict=True):
            r.update(compact=inputs[r["id"]], rotated=s["scores"], second_order=s["order"])
            print(json.dumps(r, ensure_ascii=False), file=f)


if __name__ == "__main__":
    main()
