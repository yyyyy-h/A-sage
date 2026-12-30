"""Select relevant authorized observations when the available profile exceeds the node budget."""
from .provider import DeepSeekProvider, LlmUnavailable
from .model_output import extract_json


def select_profile(request, harness):
    scores = {}
    pool = request.profilePool
    provider = harness.provider
    if isinstance(provider, DeepSeekProvider) and not provider.compatible:
        provider = DeepSeekProvider(provider.api_key, provider.model, provider.base_url, provider.timeout,
                                    thinking=False, temperature=0)
    for start in range(0, len(pool), 48):
        batch = pool[start:start + 48]
        context = {"question": request.text, "recent": [t.text[:320] for t in request.recent[-2:]],
                   "observations": [{"index": i, "kind": e.get("kind"), "content": e.get("content"),
                                     "observedOn": e.get("observedOn"), "preliminary": bool(e.get("preliminary"))}
                                    for i, e in enumerate(batch)]}

        def parse(raw):
            items = extract_json(raw).get("matches")
            if not isinstance(items, list):
                raise ValueError("Expected matches")
            selected = {}
            for item in items:
                if not isinstance(item, dict):
                    raise ValueError("Expected observation match")
                idx, score = item.get("index"), item.get("score")
                if type(idx) is not int or not 0 <= idx < len(batch) or score not in (1, 2, 3):
                    raise ValueError("Invalid match")
                selected[start + idx] = score
            return selected

        try:
            scores.update(harness.invoke("profile_recall", "profile-recall-v1", context, parse, provider=provider))
        except (LlmUnavailable, ValueError, AttributeError):
            return request.model_copy(update={"profilePool": []})
    selected = [pool[idx] for idx in sorted(scores, key=scores.get, reverse=True)]
    return request.model_copy(update={"profilePool": [],
        "userMemory": [e for e in selected if e.get("kind") != "recent"][:40],
        "recentStatus": [e for e in selected if e.get("kind") == "recent"][:8]})
