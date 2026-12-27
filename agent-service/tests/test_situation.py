import json
from unittest.mock import Mock

import pytest

from app.provider import Completion
from app.situation import Snapshot, source_groups, synthesize


def snapshot():
    return Snapshot(today="2026-12-23", sources=[
        {"kind": "calendar", "day": "2026-12-22", "text": "机器学习 反馈：postponed"},
        {"kind": "reflection", "day": "2026-12-22", "text": "晚上全部完成了"},
    ])


def test_outcome_correction_preserves_both_sources():
    model = Mock(model="test")
    model.complete.return_value = Completion(json.dumps({"items": [
        {"kind": "change", "text": "机器学习原时段推迟，晚上补完。",
         "evidence": [{"index": 0, "quote": "反馈：postponed"}, {"index": 1, "quote": "晚上全部完成了"}]}
    ]}))
    result = synthesize(snapshot(), model)
    assert result.items[0].evidence[1].index == 1
    assert "明确补记" in model.complete.call_args.args[0]


@pytest.mark.parametrize("kind,index,quote", [
    ("open", -1, "晚上全部完成了"), ("focus", 1, "编造内容"), ("change", 1, "晚上全部完成了"),
    ("tension", 0, "机器学习"),
])
def test_rejects_unverified_conclusions(kind, index, quote):
    model = Mock(model="test")
    model.complete.return_value = Completion(json.dumps({"items": [
        {"kind": kind, "text": "没有足够的证据", "evidence": [{"index": index, "quote": quote}]}
    ]}))
    with pytest.raises(ValueError):
        synthesize(snapshot(), model)


def test_multiple_rows_from_one_event_do_not_corroborate_each_other():
    data = snapshot()
    data.sources[0].sourceRef = data.sources[1].sourceRef = "shared-event"
    model = Mock(model="test")
    model.complete.return_value = Completion(json.dumps({"items": [
        {"kind": "change", "text": "两条记录来自同一日程。",
         "evidence": [{"index": 0, "quote": "机器学习"}, {"index": 1, "quote": "晚上全部完成了"}]}
    ]}))
    with pytest.raises(ValueError):
        synthesize(data, model)
    assert "shared-event" not in str(model.complete.call_args)


@pytest.mark.parametrize("day,text,expected", [
    ("2026-12-22", "我今天9:30参加了星云公司面试，感觉紧张", 0),
    ("2026-12-22", "09:30 星云公司面试，聊了项目经历。", 0),
    ("2026-12-22", "14:30 星云公司面试，聊了项目经历。", 1),
    ("2026-12-22", "09:30 银河公司面试，聊了项目经历。", 1),
    ("2026-12-23", "09:30 星云公司面试，聊了项目经历。", 1),
    ("2026-12-22", "今天又面试了", 1),
])
def test_episode_match(day, text, expected):
    data = Snapshot(today="2026-12-23", sources=[
        {"kind": "note", "day": "2026-12-22", "text": "日记 · 09:30 星云公司面试，聊了项目经历。"},
        {"kind": "dialogue", "day": day, "text": text},
    ])
    assert source_groups(data) == [0, expected]
