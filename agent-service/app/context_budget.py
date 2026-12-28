"""Budget natural-dialogue input using the DeepSeek V4 tokenizer when installed."""

import json
import os
from datetime import date
from functools import lru_cache
from pathlib import Path

WINDOW = 320_000
OUTPUT_RESERVE = 16_000
INPUT_BUDGET = WINDOW - OUTPUT_RESERVE
# Order is the eviction order. Current instructions, decisions, tasks and calendar stay intact.
OPTIONAL = ("recalled", "user_memory", "confirmedProfile", "notes", "recent_status", "recentStatus")
SOURCES = {"situation": "situation", "user_memory": "profile", "userMemory": "profile", "confirmedProfile": "profile",
           "recent_status": "status", "recentStatus": "status", "recalled": "recalled",
           "recent": "history", "recentConversation": "history", "notes": "notes",
           "tasks": "tasks", "calendar": "calendar", "attachments": "attachments",
           "planningRules": "rules", "dailyReviews": "reviews", "profileSources": "evidence",
           "library_results": "library"}


@lru_cache(maxsize=1)
def _tokenizer():
    path = Path(os.environ.get("DEEPSEEK_TOKENIZER_PATH", "tokenizer.json"))
    if not path.is_file():
        return None
    from tokenizers import Tokenizer
    return Tokenizer.from_file(str(path))


def _count(text: str) -> int:
    tokenizer = _tokenizer()
    return len(tokenizer.encode(text, add_special_tokens=False).ids) if tokenizer else len(text.encode("utf-8"))


def _json(value) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def turn_tokens(turn: dict) -> int:
    return _count(_json(turn)) + 1


def _date_priority(context: dict) -> dict:
    """Label observation dates only. Never infer an event, cause or completion from a timestamp."""
    fixed = dict(context)
    today = context.get("today")
    if not isinstance(today, str):
        return fixed
    try:
        day = date.fromisoformat(today)
    except ValueError:
        return fixed
    for key in ("recent_status", "recentStatus"):
        rows = context.get(key)
        if not isinstance(rows, list) or not rows:
            continue
        current, other = [], []
        for row in rows:
            if not isinstance(row, dict):
                other.append(row)
                continue
            item = dict(row)
            item.pop("recordDay", None)
            try:
                observed = date.fromisoformat(item.get("observedOn"))
            except (ValueError, TypeError):
                other.append(item)
                continue
            if observed == day:
                item["recordDay"] = "today"
                current.append(item)
            else:
                item["recordDay"] = "earlier" if observed < day else "later"
                other.append(item)
        # Preserve relative relevance within each group and keep IDs tied to source records.
        fixed = {key: current + other, **{k: v for k, v in fixed.items() if k != key}}
    return fixed


def prepare_input(system: str, context: dict) -> tuple[str, dict]:
    """Keep authoritative inputs intact. Optional layers share unused history capacity."""
    key = "recentConversation" if "recentConversation" in context else "recent"
    history = context.get(key, [])
    fixed = _date_priority(context)
    if key in fixed:
        fixed[key] = []
    limit = INPUT_BUDGET - _count(system) - 64
    fixed_cost = _count(_json(fixed))
    omitted = {}
    protected = min(max(limit // 3, 0), sum(turn_tokens(t) for t in history[-8:]))
    for name in OPTIONAL:
        items = fixed.get(name)
        if not isinstance(items, list) or fixed_cost + protected <= limit:
            continue
        kept = len(items)
        while kept and fixed_cost + protected > limit:
            kept -= 1
            fixed_cost -= turn_tokens(items[kept])
        fixed[name] = items[:kept]
        omitted[name] = len(items) - kept
        fixed_cost = _count(_json(fixed))
    if fixed_cost > limit:
        raise ValueError("Required context exceeds input budget")

    newest = []
    available = limit - fixed_cost
    for turn in reversed(history):
        cost = turn_tokens(turn)
        if cost > available:
            break
        available -= cost
        newest.append(turn)
    if key in fixed:
        fixed[key] = newest[::-1]
    user = _json(fixed)
    while fixed.get(key) and _count(user) > limit:
        fixed[key].pop(0)
        user = _json(fixed)
    usage = _breakdown(system, user, max(0, _count(user) - fixed_cost))
    usage["history_truncated"] = len(fixed.get(key, [])) < len(history)
    usage["sources"] = {label: len(fixed[k]) for k, label in SOURCES.items()
                        if isinstance(fixed.get(k), list) and fixed[k]}
    for k, field, label in (("note_search", "materials", "notes"), ("note_pages", "notes", "pages"),
                            ("web_results", "results", "web"), ("related_profile_evidence", "groups", "graph")):
        if isinstance(fixed.get(k), dict) and fixed[k].get(field):
            usage["sources"][label] = len(fixed[k][field])
    # The receipt can outlive a deleted source. Never copy private excerpts or titles.
    usage["observations"] = [
        {"date": str(item.get("observedOn", ""))[:10], "preliminary": bool(item.get("preliminary")),
         "source": "笔记" if item.get("noteId") else "对话" if item.get("sourceType") == "dialogue" else "个人记录"}
        for item in fixed.get("recent_status", []) if isinstance(item, dict)
    ]
    usage["omitted"] = sum(omitted.values()) + len(history) - len(fixed.get(key, []))
    return user, usage


def prepare_gateway_input(system: str, raw: str, *, workspace: bool) -> tuple[str, dict | None]:
    # Free text (including quoted JSON in permission checks) must remain byte-for-byte intact.
    if workspace and raw.lstrip().startswith("{"):
        try:
            data = json.loads(raw)
        except ValueError:
            data = None
        if isinstance(data, dict) and all(isinstance(data.get(k), list) for k in
                                          ("confirmedProfile", "calendar", "tasks", "notes")):
            return prepare_input(system, data)
    if _count(system) + _count(raw) + 64 > INPUT_BUDGET:
        raise ValueError("Required context exceeds input budget")
    return raw, None


def _breakdown(system: str, user: str, history_tokens: int) -> dict:
    return {
        "budget": INPUT_BUDGET, "window": WINDOW, "output_reserve": OUTPUT_RESERVE,
        "history_tokens": history_tokens,
        "system_tokens": _count(system),
        "context_tokens": max(0, _count(user) - history_tokens),
        "counting": "deepseek-v4" if _tokenizer() else "utf8-upper-bound",
    }
