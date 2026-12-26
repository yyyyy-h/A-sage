import json
from uuid import uuid4

from fastapi.testclient import TestClient

from app.main import app
from app.provider import Completion, DeepSeekProvider


def test_general_dialogue_without_teaching_database(monkeypatch):
    monkeypatch.delenv("TEACHING_DB_HOST", raising=False)
    monkeypatch.delenv("TEACHING_DB_PASSWORD", raising=False)
    monkeypatch.setenv("TEACHING_SCENE_TOKEN", "gateway")
    headers = {"Authorization": "Bearer gateway", "X-Owner-Id": str(uuid4()),
               "X-Account-DeepSeek-Key": "test", "X-Account-DeepSeek-Model": "deepseek-flash"}
    body = {"planningRules": ["会议间隔十五分钟"], "text": "想学习写作", "conversationId": str(uuid4()), "topicId": str(uuid4()),
            "recent": [{"id": str(uuid4()), "role": "you", "text": "最近写得很慢"}]}

    def reply(self, system, prompt, **kwargs):
        assert "会议间隔十五分钟" in prompt
        assert "最近写得很慢" in prompt
        assert "不创建学习路径" in system
        return Completion('{"change":{"kind":"study","evidence":"想学习写作","impact":"写作","goal":"写作"},'
                          '"answer":"可以从短文开始。","local":{}}', 5, 10)

    def stream(self, system, prompt, on_delta, **kwargs):
        result = reply(self, system, prompt)
        on_delta(result.text)
        return result

    monkeypatch.setattr(DeepSeekProvider, "complete", reply)
    monkeypatch.setattr(DeepSeekProvider, "stream_complete", stream)
    url = "/internal/dialogue"
    with TestClient(app) as client:
        assert client.post(url, json=body).status_code == 401
        assert client.post(url, headers=headers, json={**body, "firstLesson": {}}).status_code == 422
        response = client.post(url, headers=headers, json=body)
        assert response.status_code == 200
        assert response.json()["action"] == "reply"
        data = client.post(url + "/stream", headers=headers, json=body)
        result = json.loads(data.text.splitlines()[-1])["result"]
        assert result["answer"] == "可以从短文开始。"
        assert result["usage"][0]["prompt_version"] == "conversation-v7"


def test_general_answer_needs_no_teaching_metadata():
    from app.dialogue import DialogueRequest, respond

    class Model:
        model = "fake"

        def complete(self, system, user):
            return Completion('{"answer":"可以。","newTerms":42,"declaredTerms":"invalid",'
                              '"change":{"kind":"study"},"resumeEvidence":42}', 3, 2)

    result = respond(DialogueRequest(text="能聊聊吗", general=True), Model())
    assert result.answer == "可以。"
    assert result.nodeContext is None
    assert result.action == "reply" and not result.newTerms and result.resumeEvidence is None
