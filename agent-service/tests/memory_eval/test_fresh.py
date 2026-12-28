"""Offline checks for the first unseen run. Never invokes a provider."""
from datetime import datetime, timedelta
import pytest
from . import ablation as ab
from .fresh import inputs_for

EVENTS = ab.rows("fresh-events")
CASES = ab.rows("fresh-gold")


def test_independent_timelines():
    assert len(CASES) == len({q["id"] for q in CASES}) == 18
    assert len(EVENTS) == len({e["id"] for e in EVENTS}) == 26
    assert len({q["dimension"] for q in CASES}) == 7
    assert {q["level"] for q in CASES} == set(range(1, 6))
    assert not {q["query"] for q in CASES}.intersection(q["query"] for q in ab.rows("gold"))
    for q in CASES:
        ids = {"stable": q["evidence"], "recent": []}
        pool = inputs_for(q, EVENTS, ids)
        ab.make_request(q, pool, ids)
    with pytest.raises(ValueError, match="Cross-person"):
        inputs_for(CASES[0], EVENTS, {"stable": [14], "recent": []})


def test_archived_run():
    records = ab.rows("fresh-v1")
    for r,q in zip(records, CASES, strict=True):
        assert r["id"] == q["id"]
        assert r["level"] == q["level"]
        assert r["inputs"]["A"] == {"stable": [], "recent": []}
        for arm in ab.ARMS:
            ids = r["inputs"][arm]
            pool = inputs_for(q, EVENTS, ids)
            ab.make_request(q, pool, ids)
            assert all(pool[i]["durable"] for i in ids["stable"])
            for i in ids["recent"]:
                assert not pool[i]["durable"]
                assert (datetime.fromisoformat(q["at"]) - datetime.fromisoformat(pool[i]["at"])) < timedelta(days=7)
            assert r["answers"][arm].strip()
        for order, scores in (("order","scores"), ("second_order","rotated")):
            assert set(r[order].values()) == set(ab.ARMS)
            ab.validate({k:r[scores][a] for k,a in r[order].items()})
    rotated = [dict(r, order=r["second_order"], scores=r["rotated"]) for r in records]
    assert len(list(ab.paired(records, rotated))) == 18
