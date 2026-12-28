import json

from app.provider import Completion


def test_general_dates_and_observations_stay_separate_without_tools():
    from app.dialogue import DialogueRequest, respond

    class Model:
        model = "test"

        def complete(self, system, user):
            payload = json.loads(user)
            assert payload["today"] == "2026-05-13"
            assert payload["can_search_context"] is False
            assert payload["can_search_notes"] is False
            first, second = payload["user_memory"][0], payload["recent_status"][0]
            assert first["observationId"] != second["observationId"]
            assert first["content"] == "昨天的海报收到好评"
            assert second["content"] == "今天做了邀请函"
            assert "不得移借" in system
            assert second["recordDay"] == "today"
            assert "事件核对优先于画像解释" in system
            assert "本轮要交付什么" in system
            return Completion('{"answer":"邀请函的反馈还不清楚。"}')

    req = DialogueRequest(text="今天怎么样", general=True, localDate="2026-05-13",
                          userMemory=[{"content": "昨天的海报收到好评"}],
                          recentStatus=[{"content": "今天做了邀请函", "observedOn": "2026-05-13"}])
    respond(req, Model())
    assert "observationId" not in req.userMemory[0]


def test_model_can_request_scoped_memories_without_an_extra_classifier():
    from app.dialogue import DialogueRequest, respond

    for scope in ("recent", "long_term", "contrast"):
        seen = []

        class Model:
            model = "test"

            def complete(self, system, user):
                if not seen:
                    assert scope in json.loads(user)["memory_lookup"]["sources"]
                    assert "先查 recent" in json.loads(user)["memory_lookup"]["policy"]
                    return Completion(json.dumps({"searchContext": {"source": scope, "text": "取舍"}}))
                assert "memory_lookup" not in json.loads(user)
                assert "已确认的选择" in user
                return Completion('{"answer":"有不同的选择。"}')

        def lookup(query):
            seen.append(query.source)
            return [{"content": "已确认的选择"}], {"status": "ok", "resultCount": 1}

        respond(DialogueRequest(text="还有另一种可能吗", general=True), Model(), context_search=lookup)
        assert seen == [scope]


def test_revision_pair_reaches_model_with_distinct_confidence():
    from app.dialogue import DialogueRequest, respond

    class Model:
        model = "test"

        def complete(self, system, user):
            first, second = json.loads(user)["user_memory"]
            assert first["comparison"] == second["comparison"] == "revision-1"
            assert not first.get("preliminary") and second["preliminary"]
            assert "修正画像时" in system
            return Completion('{"answer":"这次先看数据。"}')

    respond(DialogueRequest(text="这次先看数据", general=True, userMemory=[
        {"content": "先看摘要", "comparison": "revision-1", "needsCheck": True},
        {"content": "先看数据", "comparison": "revision-1", "preliminary": True, "needsCheck": True},
    ]), Model())


def test_advice_boundaries_reach_dialogue_and_match_chief_when_co_located():
    from pathlib import Path
    from app.dialogue import DialogueRequest, respond

    class Model:
        model = "test"

        def complete(self, system, user):
            heading = "进谏与纠偏（"
            assert heading in system
            assert "未记录不等于没做" in system
            assert "主动撤回" in system
            assert "进谏不改变工具权限" in system
            root = Path(__file__).resolve().parents[2]
            chief = root / "backend/src/main/resources/workspace-chief-chat.md"
            if chief.is_file():
                from app.prompts import render_system
                rule = render_system(chief.read_text(encoding="utf-8"))
                assert heading in rule
                assert rule[rule.index(heading):].strip() in system
            return Completion('{"answer":"还缺实际完成情况。"}')

    respond(DialogueRequest(text="你怎么看这次取舍？", general=True), Model())
