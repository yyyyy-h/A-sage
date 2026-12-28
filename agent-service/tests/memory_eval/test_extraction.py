import json
from types import SimpleNamespace

import pytest
from app.provider import Completion
from .extract_eval import PROBES, matches, propose
from .test_corpus import EVENTS


class Proposal:
    model = "offline"

    def __init__(self, payload):
        self.payload = payload

    def complete(self, system, user):
        return Completion(json.dumps(self.payload, ensure_ascii=False))


def test_valid_quote_duplicate_fabrication_and_unknown_revision():
    event = EVENTS[26]
    valid = dict(kind="recent", basis="self_statement", content=event["content"], evidence="锁定设备预算")
    signals = propose(event, Proposal({"memorySignals": [
        valid, valid, dict(valid, evidence="预算已取消", content="取消"),
        dict(valid, revises="00000000-0000-0000-0000-000000000099", content="已更正")]}))
    assert [s.content for s in signals] == [event["content"]]


def test_note_evidence_and_visibility():
    event = EVENTS[2]
    row = dict(kind="recent", topic="精力", content="当天很累", evidence="想回家睡觉", observedOn="2026-01-08")
    assert len(propose(event, Proposal({"entries": [row, row]}))) == 1
    with pytest.raises(ValueError):
        propose(event, Proposal({"entries": [dict(row, evidence="讨厌工作")]}))
    with pytest.raises(ValueError, match="Not visible"):
        propose(EVENTS[19], None)


def test_attribution_and_scope():
    def hit(i, kind, content):
        return matches(PROBES[i], [SimpleNamespace(kind=kind, content=content)])
    assert hit(10, "constraint", "只能上午调灯")
    assert not hit(10, "preference", "偏爱上午调灯")
    assert hit(12, "recent", "导演说怕交稿，用户没有表示认同")
    assert not hit(12, "recent", "用户怕交稿")
    assert not hit(12, "tendency", "导演认为用户怕交稿，用户未认同")
    assert matches(PROBES[30], [])
