import pytest

from .grade import summarize
from .understanding import request, read


def test_context_has_no_answer_key_or_future_explanation():
    cases = read("gold")
    events = read("events")
    for q in cases:
        req = request(q, events)
        assert req.general
        assert len(req.userMemory) <= len(q["evidence"]) + 4
        assert all(set(row) == {"observedOn", "content", "source"} for row in req.userMemory)
        assert "海岛" not in req.model_dump_json()
    assert "设备预算" not in request(cases[18], events).model_dump_json()
    assert "设备预算" in request(cases[19], events).model_dump_json()
    with pytest.raises(ValueError):
        request(dict(cases[0], evidence=[20]), events)


@pytest.mark.parametrize("snapshot", ["review-v1", "review-v2"])
def test_review_snapshot_is_complete(snapshot):
    reviews = read(snapshot)
    for row in reviews:
        assert bool(row.get("answer")) == (row["grade"] != "error")
    summarize(read("gold"), reviews)


def test_grade_requires_every_question_and_separates_errors():
    cases = read("gold")
    reviews = [dict(id=q["id"], grade="pass", reason="ok") for q in cases]
    reviews[3]["grade"] = "error"
    results = summarize(cases, reviews)
    assert results["all"] == {"pass": 26, "error": 1}
    assert results["L5/challenge"]["pass"] == 3
    for invalid in [reviews[:-1], reviews + reviews[:1]]:
        with pytest.raises(ValueError):
            summarize(cases, invalid)
