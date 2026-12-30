"""Turn-local verification for both chat entry points. No additional personal data is stored."""
import json
from .agent_loop import advise
from .memory_signal import DIMENSIONS
from pydantic import BaseModel, ConfigDict, Field


class Clarification(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    known: str = Field(default="", max_length=600)
    question: str = Field(min_length=1, max_length=240)

    def render(self):
        text = "\n\n".join(filter(None, (self.known, self.question)))
        if "<schedule" in text.lower() or "</schedule" in text.lower():
            raise ValueError("A clarification cannot execute an action")
        return text


GAPS = {
    "applicability": "原判断这次是否适用",
    "repeatability": "一次经历还是反复出现",
    "reason": "影响选择的关键因素",
    "boundary": "什么条件会让选择改变",
}


def _inquiry(context, history, chief, stopped):
    if stopped or context.get("memoryScope") == "CONVERSATION":
        return None
    rows = list(context.get("confirmedProfile" if chief else "user_memory", []))
    for result in context.get("workspaceObservations" if chief else "context_results", []):
        if result.get("status") == "ok" and result.get("query", {}).get("source") in {"memory", "long_term", "contrast", "overview"}:
            rows.extend(result.get("records", []))
    # Refer to the actual exchange by position. A question about a different subject
    # (or punctuation inside a quotation) must not block this topic.
    exchanges = [i for i, turn in enumerate(history) if isinstance(turn, dict)
                 and (turn.get("answer") if chief else turn.get("role") == "agent")]
    gaps = {row.get("possibleGap") for row in rows if isinstance(row, dict)
            and not row.get("preliminary") and isinstance(row.get("possibleGap"), str)}
    options = {key: meaning for key, meaning in GAPS.items() if key in gaps}
    raw = context.get("profileCoverage")
    coverage = {}
    if context.get("memoryScope") == "PERSONAL" and isinstance(raw, dict):
        coverage = {label: raw[key] for key, label in DIMENSIONS.items()
                    if raw.get(key) in ("unknown", "limited")}
    if not options and not coverage:
        return None
    return {"possibleGap": options, "limit": 1,
            **({"coverage": coverage,
                "scope": "unknown 表示没有可用的稳定主题，limited 表示仅有一个。仅提示理解范围，不能据此推断用户。"
                         "结合当下话题语义判断缺少哪项依据。优先使用现有资料；只有能改变当前建议时才问。"
                         "不逐维盘问，不主动探询隐私，不展示覆盖统计。"} if coverage else {}),
            "recentReplyIndices": exchanges[-2:],
            "review": "按原对话语义检查最近两次回复和用户后续补充。只暂停已经问过、已回答或被略过的同一事项，换题不受影响。"
                      "用户纠正后撤回旧解释。实际结果、原因和例外分别核对，不用别的经历补全。",
            "use": "仅当用户在探讨自身选择，且答案会改变建议时，才顺着当前话题问一个具体问题。"
                   "先核对原文和对话，标记可能不准，已知或用户略过的内容不追问。"
                   "不为补画像而问，不提标记；倾诉、代写、查询或执行时跳过。"}


def finish_after_reads(context, reason, finish, fallback, *, chief=False):
    """One final text-only turn after a bounded lookup. No new reads on timeout."""
    observations = context.get("workspaceObservations" if chief else "context_results")
    if reason == "timeout" or not observations or (chief and not context.get("question")):
        return fallback(reason)
    final = {k: False if k.startswith("can_") else v for k, v in context.items()}
    final.pop("memory_lookup", None)
    verification(final, 0, chief=chief, stopped=reason)
    return finish(final)


def verification(context, remaining, *, chief=False, stopped=None):
    advise(context)
    context["remainingReads" if chief else "remaining_reads"] = remaining
    observations = context.get("workspaceObservations" if chief else "context_results", [])
    history = context.get("recentConversation" if chief else "recent", [])
    previous = history[-1] if history else {}
    continuing = isinstance(previous, dict) and (
        bool(previous.get("answer")) if chief else previous.get("role") == "agent")
    checked = [{"source": o.get("query", {}).get("source") or o.get("query", {}).get("action"),
                "status": o.get("status")} for o in observations]
    state = {"checked": checked, "readsLeft": remaining}
    inquiry = _inquiry(context, history, chief, stopped)
    if inquiry:
        state["inquiry"] = inquiry
    key = "confirmedProfile" if chief else "user_memory"
    if context.get(key):
        context[key] = [
            {k: v for k, v in row.items() if k != "possibleGap"}
            if isinstance(row, dict) and (not inquiry or row.get("preliminary")
                                         or row.get("possibleGap") not in tuple(GAPS))
            else row for row in context[key]
        ]
    if continuing:
        state["continuation"] = "若本轮回答了上轮问题，结合新事实修正判断，继续原任务。信息足够就收住，不追加新问题或擅自执行。换题或不愿回答时放下旧问题。"
    if stopped:
        state["stop"] = stopped
        state["finish"] = "只输出已有依据的答复或一个澄清问题。禁止工具、写入与成功声明。"
    elif remaining and (chief or context.get("can_search_context")):
        state["verify"] = "判断某次行为之前，先核对已知结果。结果缺失且可查时先读记录，再问用户才知道的原因。已有充分事实或用户刚补充结果时直接回答。"
        if chief and not checked:
            state["lookupFormat"] = '<schedule>{"tool":{"action":"searchContext","source":"recent","text":"相关事项"}}</schedule>'
        if context.get("memoryScope") == "ON_DEMAND":
            state["overview"] = ("只在用户泛问个人画像或整体近况、没有具体检索对象时，使用 searchContext，"
                                 "source=overview，text=profile 或 recent。最多六条已确认记录，不代表全部。")
    if checked:
        state["evidence"] = "按返回内容核实。空结果或失败不证明事情没发生。"
    example = {"askUser": {"known": "有依据的简短回应，可省略", "question": "一个会改变判断的具体问题"}}
    state["ifNeeded"] = "只有用户能补充且答案会改变建议时才问。已知、可直接回答或只需倾听时不问。"
    state["clarificationFormat"] = ("<schedule>" + json.dumps(example, ensure_ascii=False)
                                    + "</schedule>" if chief else example)
    context["verification"] = state
