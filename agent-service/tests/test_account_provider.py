from uuid import uuid4

import pytest
from fastapi import HTTPException, Request

from app.model_api import request_provider


def request(headers):
    return Request({"type": "http", "headers": [(name.encode(), value.encode()) for name, value in headers.items()]})


def test_personal_provider_requires_gateway_and_uses_fixed_origin(monkeypatch):
    monkeypatch.setenv("TEACHING_SCENE_TOKEN", "fake-gateway-token")
    monkeypatch.setenv("LLM_API_KEY", "fake-platform-key")
    monkeypatch.setenv("LLM_BASE_URL", "https://platform.example")
    headers = {"x-owner-id": str(uuid4()), "x-account-deepseek-key": "fake-personal-key",
               "x-account-deepseek-model": "deepseek-v4-pro", "x-account-deepseek-base-url": "https://other.example"}
    with pytest.raises(HTTPException) as error:
        request_provider(request(headers))
    assert error.value.status_code == 401
    provider = request_provider(request({**headers, "authorization": "Bearer fake-gateway-token"}))
    assert provider.api_key == "fake-personal-key"
    assert provider.model == "deepseek-v4-pro"
    assert provider.base_url == "https://api.deepseek.com"
    with pytest.raises(HTTPException) as no_key:
        request_provider(request({}))
    assert no_key.value.status_code == 403
