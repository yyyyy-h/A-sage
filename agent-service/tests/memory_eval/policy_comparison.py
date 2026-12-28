"""Opt-in synthetic 8.9.5 comparison. A archived C, B updated prompt, C default compact recall."""
import json
import random
from pathlib import Path
from . import ablation as ab


def main():
    if ab.GENERAL_VERSION != "conversation-v13":
        raise RuntimeError("Requires conversation-v13")
    archive = {r["id"]: r for r in ab.rows("ablation-v1")}
    compact = json.loads((ab.ROOT / "policy895.json").read_text())
    events = {r["id"]: r for r in ab.rows("events")}
    gold = {q["id"]: q for q in ab.rows("gold")}
    if set(gold) != set(archive) or set(gold) != set(compact):
        raise ValueError("Mismatched cases")
    inputs = {}
    answers = {}
    for key, old in archive.items():
        answers[key+"A"] = old["answers"]["C"]
        for arm, ids in (("B", old["inputs"]["C"]), ("C", compact[key])):
            ab.make_request(gold[key], events, ids)
            inputs[key+arm] = ids
    jobs = list(inputs)
    random.Random(895).shuffle(jobs)
    prompt = (Path(__file__).parents[2] / "app/prompts/conversation-v13.md").read_text(encoding="utf8")
    path = ab.cache_path("policy", [ab.MODEL, prompt, events, inputs, gold])
    answers.update(ab.batch(jobs, path, lambda k: ab.answer(gold[k[:-1]], events, inputs[k])))
    print("Answers complete", flush=True)
    rounds = [ab.evaluate(answers, rotate) for rotate in (False, True)]
    ab.report(list(ab.paired(*rounds)))
    out = ab.ROOT / "comparison895.jsonl"
    with out.open("w", encoding="utf8") as f:
        for first, second in zip(*rounds, strict=True):
            key = first["id"]
            if key != second["id"]:
                raise ValueError("Mismatched ratings")
            first["second_order"] = second["order"]
            first["rotated"] = second["scores"]
            first["compact"] = compact[key]
            print(json.dumps(first, ensure_ascii=False), file=f)


def summarize(records):
    gold = {q["id"]: q for q in ab.rows("gold")}
    archive = {row["id"]: row for row in ab.rows("ablation-v1")}
    if len(records) != len(gold) or {r["id"] for r in records} != set(gold):
        raise ValueError("Incomplete run")
    for r in records:
        if r["answers"]["A"] != archive[r["id"]]["answers"]["C"]:
            raise ValueError("Baseline mismatch")
        for k in ("scores", "rotated"):
            ab.validate(dict(zip("XYZ", [r[k][arm] for arm in ab.ARMS])))
    second = [dict(r, scores=r["rotated"], order=r["second_order"]) for r in records]
    combined = list(ab.paired(records, second))
    ab.report(combined)
    for arm in ab.ARMS:
        print(arm, {m: sum(r["scores"][arm][m] for r in combined) for m in ab.METRICS})
    for a,b in ("BA","CB","CA"):
        diff = {r["id"]:sum(r["scores"][a].values())-sum(r["scores"][b].values()) for r in combined}
        print(a,b, sum(d>0 for d in diff.values()),sum(d==0 for d in diff.values()),
              {k:v for k,v in diff.items() if v<0})
    for key in ("archive","compact"):
        selected = {r["id"]:r["compact"] if key=="compact" else archive[r["id"]]["inputs"]["C"]
                    for r in records}
        ids = {k:set(v["stable"]+v["recent"]) for k,v in selected.items()}
        print(key, sum(map(len,ids.values())),sum(len(v.intersection(gold[k]["evidence"])) for k,v in ids.items()))


if __name__ == "__main__":
    main()
