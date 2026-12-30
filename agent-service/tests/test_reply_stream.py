import json

import pytest

from app.provider import DeepSeekProvider, LlmUnavailable
from app.reply_stream import ReplyStream


def test_stream_decodes_only_public_text_across_chunk_boundaries():
    events = []
    stream = ReplyStream(events.append)
    prose = '你好\n**重点** "引用" \\ 📚'
    raw = json.dumps({"change": None, "answer": prose, "internal": "must stay private"})
    for char in raw:
        stream.feed(char)
    assert "".join(events) == prose
    stream.reset()
    assert events[-1] is None


def test_answer_first_object_streams_without_a_change_field():
    events = []
    stream = ReplyStream(events.append)
    raw = json.dumps({"answer": '先说结论，\n再补充 "依据"。', "local": {"confusion": "内部字段不出现"}}, ensure_ascii=False)
    for char in raw:
        stream.feed(char)
    assert "".join(events) == '先说结论，\n再补充 "依据"。'


def test_metadata_before_answer_streams_and_keeps_approach_stage():
    events = []
    stream = ReplyStream(events.append, events.append)
    raw = json.dumps({"approach": "先核对资料", "answer": "结论如下"}, ensure_ascii=False)
    for char in raw:
        stream.feed(char)
    assert "".join(item for item in events if not item.startswith("approach:")) == "结论如下"
    assert "approach:先核对资料" in events


def test_answer_after_unknown_first_field_is_not_exposed():
    events = []
    stream = ReplyStream(events.append)
    stream.feed('{"web_search":{"answer":"query"}}')
    assert events == []


def test_nested_reply_like_fields_in_tools_are_not_eagerly_exposed():
    events = []
    stream = ReplyStream(events.append)
    stream.feed('{"searchNotes":{"answer":"tool arguments"}}')
    stream.reset()
    assert events == []


def test_study_handoff_does_not_preview_a_provisional_answer():
    events = []
    stream = ReplyStream(events.append)
    stream.feed('{"change":{"kind":"study"},"answer":"only used if the proposal is declined"}')
    assert events == []


@pytest.mark.parametrize("kind", ["intent", "tension", "core_confusion", "progress", "new_topic"])
def test_ordinary_change_still_streams_the_answer_before_completion(kind):
    events = []
    stream = ReplyStream(events.append, events.append)
    header = json.dumps({
        "change": {"kind": kind, "evidence": "换个话题", "impact": "讨论新问题"},
        "local": {"confusion": '内部字段里的 "answer" 不属于正文'},
        "approach": None,
    }, ensure_ascii=False)
    for char in header[:-1] + ', "answer":"先说结论':
        stream.feed(char)
    assert "".join(events) == "先说结论"
    stream.feed('，再解释。","memorySignal":null}')
    assert "".join(events) == "先说结论，再解释。"


def test_provider_forwards_content_before_completion_and_preserves_usage(monkeypatch):
    events = []

    class Response:
        def __enter__(self):
            return self

        def __exit__(self, *exc):
            pass

        def raise_for_status(self):
            pass

        def iter_lines(self):
            yield 'data: {"choices":[{"delta":{"reasoning_content":"private"}}]}'
            yield 'data: {"choices":[{"delta":{"content":"public"}}]}'
            assert events == ["public"]
            yield 'data: {"usage":{"prompt_tokens":12,"completion_tokens":3,"prompt_cache_hit_tokens":4}}'
            yield "data: [DONE]"

    def request(*args, **kwargs):
        assert kwargs["json"]["stream"] is True
        return Response()

    monkeypatch.setattr("app.provider.httpx.stream", request)
    reply = DeepSeekProvider("key").stream_complete("system", "user", events.append)
    assert (reply.text, reply.tokens_in, reply.tokens_out, reply.cached_tokens) == ("public", 12, 3, 4)


def test_provider_rejects_interrupted_stream(monkeypatch):
    from contextlib import nullcontext

    import httpx

    response = httpx.Response(200, request=httpx.Request("POST", "https://example.test"),
                              text='data: {"choices":[{"delta":{"content":"partial"}}]}\n')
    monkeypatch.setattr("app.provider.httpx.stream", lambda *args, **kwargs: nullcontext(response))
    with pytest.raises(LlmUnavailable, match="提前结束"):
        DeepSeekProvider("key").stream_complete("system", "user", lambda _: None)


def test_public_approach_arrives_before_answer_even_with_fragmented_unicode():
    events = []
    stream = ReplyStream(events.append, events.append)
    prefix = json.dumps({"change": None, "approach": "先比较两种解释"})
    for char in prefix[:-1]:
        stream.feed(char)
    assert events == ["approach:先比较两种解释"]
    stream.feed(', "answer":"正文","local":{"private":"hidden"}}')
    assert events == ["approach:先比较两种解释", "正文"]
