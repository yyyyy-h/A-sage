from fastapi.testclient import TestClient
from app.main import app


def test_retired_training_endpoints_are_absent():
    paths = app.openapi()["paths"]
    assert "/internal/dialogue" in paths
    assert "/v1/note" in paths
    assert not set(paths).intersection({"/v1/" + name for name in ("plan", "teach", "judge", "ask", "audit")})
    assert not any(path.startswith("/internal/teaching/") for path in paths)


def test_embed_endpoint_returns_vectors(monkeypatch) -> None:
    from app import main as main_module
    from app.embedding import EmbeddingResult

    class FakeEmbedding:
        model = "fake-embed"
        dim = 4

        def embed(self, texts):
            return EmbeddingResult(
                vectors=[[0.1, 0.2, 0.3, 0.4] for _ in texts],
                model=self.model,
                dim=self.dim,
            )

    monkeypatch.setattr(
        main_module.SiliconFlowEmbedding, "from_env", classmethod(lambda cls: FakeEmbedding())
    )
    client = TestClient(main_module.app)
    monkeypatch.delenv("SHARED_EMBEDDING_ENABLED", raising=False)
    assert client.post("/v1/embed", json={"texts": ["幂等"]}).status_code == 503
    monkeypatch.setenv("SHARED_EMBEDDING_ENABLED", "true")
    resp = client.post("/v1/embed", json={"texts": ["幂等", "线程"]})
    assert resp.status_code == 200
    body = resp.json()
    assert body["dim"] == 4
    assert len(body["vectors"]) == 2


def validate_payload(name, payload):
    from pathlib import Path
    from jsonschema import Draft202012Validator

    path = Path(__file__).resolve().parents[2] / "contracts" / "agent-v1.schema.json"
    definitions = json.loads(path.read_text(encoding="utf-8"))["$defs"]
    return list(Draft202012Validator({"$defs": definitions, **definitions[name]}).iter_errors(payload))


def test_file_parsing_and_traces_keep_gateway_and_owner_checks(monkeypatch):
    from uuid import uuid4
    from app import dialogue_api

    owner, request = uuid4(), uuid4()

    class Store:
        def read_dialogue_trace(self, user, key):
            return {"ok": True} if (user, key) == (owner, request) else None

    monkeypatch.setattr(dialogue_api, "configured_dialogue_store", Store)
    monkeypatch.setenv("TEACHING_SCENE_TOKEN", "test-only")
    client = TestClient(app)
    path = f"/internal/dialogue/traces/{request}"
    assert client.get(path).status_code == 401
    headers = {"Authorization": "Bearer test-only", "X-Owner-Id": str(owner)}
    assert client.get(path, headers=headers).json() == {"ok": True}
    assert client.get(path, headers={**headers, "X-Owner-Id": str(uuid4())}).status_code == 404
    file_headers = {"Content-Type": "application/octet-stream", "X-Library-File-Type": "text/plain"}
    url = "/internal/library/parse"
    assert client.post(url, headers=file_headers, content=b"hello").status_code == 401
    assert client.post(url, headers=headers | file_headers, content=b"hello").json()["pages"] == ["hello"]
