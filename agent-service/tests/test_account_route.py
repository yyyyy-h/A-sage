from uuid import uuid4
from starlette.requests import Request
from app.model_api import request_provider


def test_account_route_is_preserved_in_both_transport_modes(monkeypatch):
    monkeypatch.setenv("TEACHING_SCENE_TOKEN", "test-token")
    headers = {"authorization": "Bearer test-token", "x-owner-id": str(uuid4()),
               "x-account-base-url": "http://host.docker.internal:8317/v1",
               "x-account-deepseek-model": "gpt-test", "x-account-deepseek-key": "test",
               "x-account-effort": "light"}
    req = Request({"type": "http", "headers": [(k.encode(), v.encode()) for k,v in headers.items()]})
    provider = request_provider(req)
    headers["x-account-deepseek-model"] = "gpt-6.3-astra"
    astra = request_provider(Request({"type": "http", "headers": [(k.encode(), v.encode()) for k,v in headers.items()]}))
    assert astra._payload("system", "hello", stream=True)["reasoning_effort"] == "low"
    assert provider.base_url == headers["x-account-base-url"]
    for stream in [True, False]:
        data = provider._payload("system", "hello", stream=stream)
        assert data["model"] == "gpt-test" and data["reasoning_effort"] == "light"
        assert "thinking" not in data and "temperature" not in data
