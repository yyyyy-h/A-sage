"""Audit archived 8.9.7 inputs without contacting a provider."""
import pytest
from . import ablation as ab


@pytest.mark.parametrize("name,prefix", [("fresh","fresh-"), ("ablation","")])
def test_scope_and_rotation(name, prefix):
    rows = ab.rows("adaptive-"+name+"-v1")
    events = ab.rows(prefix+"events")
    cases = ab.rows(prefix+"gold")
    for q,r in zip(cases, rows, strict=True):
        assert r["id"] == q["id"]
        pool = {e["id"]:e for e in events if e.get("person")==q.get("person")}
        for arm in "ABC":
            ids = r["inputs"][arm]
            ab.make_request(q, pool, ids)
            if arm == "C":
                assert len(ids["stable"]) <= 32 and len(ids["recent"]) <= 16
        same = next((arm for arm in "BA" if r["inputs"][arm] == r["inputs"]["C"]), None)
        assert r["reused"] == bool(same)
        if same:
            assert r["answers"][same] == r["answers"]["C"]
        for order, scores in (("order","scores"), ("second_order","rotated")):
            assert set(r[order].values()) == set(ab.ARMS)
            ab.validate({k:r[scores][a] for k,a in r[order].items()})
    second = [dict(r, order=r["second_order"], scores=r["rotated"]) for r in rows]
    assert len(list(ab.paired(rows, second))) == len(cases)


@pytest.mark.parametrize("name", ["fresh", "ablation"])
@pytest.mark.parametrize("stage,version", [("priority", "conversation-v14"), ("scope","conversation-v15")])
def test_priority_compares_the_same_selected_records(name, stage, version):
    previous = ab.rows("adaptive-"+name+"-v1")
    first = ab.rows("priority-"+name+"-v1")
    records = ab.rows(stage+"-"+name+"-v1")
    for old, new, initial in zip(previous, records, first, strict=True):
        assert new["id"] == old["id"]
        assert new["inputs"]["C"] == new["inputs"]["B"] == old["inputs"]["C"]
        assert new["answers"]["B"] == old["answers"]["C"]
        if stage == "scope":
            assert new["inputs"]["A"] == new["inputs"]["C"]
            assert new["answers"]["A"] == initial["answers"]["C"]
        else:
            assert new["answers"]["A"] == old["answers"]["A"]
        assert new["answers"]["C"].strip() and new["prompt"] == version
        for order, scores in (("order", "scores"), ("second_order", "rotated")):
            assert set(new[order].values()) == set(ab.ARMS)
            ab.validate({k:new[scores][a] for k,a in new[order].items()})
    second = [dict(r, order=r["second_order"], scores=r["rotated"]) for r in records]
    assert len(list(ab.paired(records, second))) == len(previous)
