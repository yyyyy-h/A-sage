from collections import Counter
import pytest
from .ablation import blind, make_request, orders, rows, validate


def test_position_balance_and_blinding():
    gold = rows("gold")
    order = orders([q["id"] for q in gold])
    for position in "XYZ":
        assert Counter(m[position] for m in order.values()) == {"A": 9, "B": 9, "C": 9}
    q = gold[12]
    payload = blind(q, rows("events"), {q["id"]+a: "text" for a in "ABC"}, order[q["id"]])
    assert payload["回答"] == dict.fromkeys("XYZ", "text")
    assert "海岛" not in str(payload) and "巡演" not in str(payload)
    assert q["id"] not in str(payload)


def test_reject_unknown_and_future_context():
    events = {e["id"]: e for e in rows("events")}
    q = rows("gold")[12]
    for record in [20, 31]:
        with pytest.raises(ValueError):
            make_request(q, events, {"stable": [], "recent": [record]})
    req = make_request(q, events, {"stable": [1], "recent": [19]})
    assert len(req.userMemory) == len(req.recentStatus) == 1


def test_no_missing_invalid_or_boolean_scores():
    valid = dict(grounding=2, judgment=1, utility=0, reason="ok")
    assert validate(dict.fromkeys("XYZ", valid))
    with pytest.raises(ValueError):
        validate(dict.fromkeys("XY", valid))
    for invalid in [True, -1, 3, 1.5, None]:
        with pytest.raises(ValueError):
            validate(dict.fromkeys("XYZ", dict(valid, grounding=invalid)))
def test_paired_scores_require_same_answers_and_changed_positions():
    from .ablation import paired
    row = dict(id="Q1", level=1, answers={"A": "a", "B": "b", "C": "c"},
               order=dict(zip("XYZ", "ABC")), scores=dict.fromkeys("ABC",
               dict(grounding=2, judgment=1, utility=0)))
    other = dict(row, order=dict(zip("XYZ", "BCA")))
    assert list(paired([row], [other]))[0]["scores"]["A"]["grounding"] == 2
    for invalid in [[], [row], [dict(other, answers={})]]:
        with pytest.raises(ValueError):
            list(paired([row], invalid))

def test_archived_ablation_is_complete_and_blind_inputs_are_valid():
    from .ablation import paired
    runs = rows("ablation-v1")
    gold = rows("gold")
    assert [r["id"] for r in runs] == [q["id"] for q in gold]
    events = {e["id"]: e for e in rows("events")}
    for q, run in zip(gold, runs):
        contexts = run["inputs"]
        assert contexts["A"] == {"stable": [], "recent": []}
        assert not contexts["B"]["recent"]
        assert set(contexts["B"]["stable"]) == set(contexts["C"]["stable"])
        for ids in contexts.values():
            make_request(q, events, ids)
        first, second = [dict(**review, id=q["id"], level=q["level"], answers=run["answers"])
                         for review in run["reviews"]]
        for review in (first, second):
            validate({k: review["scores"][v] for k, v in review["order"].items()})
        assert len(list(paired([first], [second]))) == 1


@pytest.mark.parametrize("archive,limit", [("comparison-v1", 2), ("recovery-v1", 4)])
def test_policy_archive_is_paired_and_uses_only_visible_inputs(capsys, archive, limit):
    from .policy_comparison import summarize
    records = rows(archive)
    if archive == "recovery-v1":
        for r, old in zip(records, rows("comparison-v1"), strict=True):
            assert r["id"] == old["id"]
            assert r["answers"]["B"] == old["answers"]["C"]
    gold = {q["id"]: q for q in rows("gold")}
    events = {e["id"]: e for e in rows("events")}
    for row in records:
        assert set(row["order"].values()) == set(row["second_order"].values()) == set("ABC")
        assert row["level"] == gold[row["id"]]["level"]
        assert len(row["compact"]["stable"]) <= 4
        assert len(row["compact"]["recent"]) <= limit
        make_request(gold[row["id"]], events, row["compact"])
    summarize(records)
    assert "all 27" in capsys.readouterr().out
