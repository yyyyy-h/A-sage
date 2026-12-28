"""Chief chat. Read observations may continue a turn. Java owns every mutation."""
import json
import os

import httpx

from .context_search import ContextSearch
from .verification import Clarification, finish_after_reads, verification
from .agent_loop import Finish, Read, run_loop
from .context_budget import prepare_input
from .provider import LlmUnavailable, call_model


def query_from(text):
    text = text.strip()
    if not text.startswith("<schedule>") or not text.endswith("</schedule>"):
        return None
    try:
        obj = json.loads(text[len("<schedule>"):-len("</schedule>")])
    except ValueError:
        return None
    if not isinstance(obj, dict) or set(obj) != {"tool"}:
        return None
    tool = obj["tool"]
    if isinstance(tool, dict) and tool.get("action") in ("eventList", "taskList", "searchContext"):
        return tool


def run_workspace(provider, system, context, events, owner, capability):
    observations = []
    context["workspaceObservations"] = observations
    totals = {"model": provider.model, "tokensIn": 0, "tokensOut": 0}

    def observe(tool):
        if tool["action"] == "searchContext":
            try:
                query = ContextSearch.model_validate({k: v for k, v in tool.items() if k != "action"})
            except ValueError:
                observations.append({"status": "invalid"})
                return
            events.put({"reading": query.source})
            rows, info = query.lookup(owner, capability)
            observations.append({"query": tool, "status": info["status"], "records": rows})
            return
        events.put({"reading": tool["action"]})
        observation = {"query": tool}
        try:
            response = httpx.post(os.environ["STUDY_DATA_BASE_URL"].rstrip("/") + "/internal/workspace/read",
                                  json=tool, timeout=5, headers={"X-Owner-Id": owner, "X-Workspace-Read": capability})
            response.raise_for_status()
            result = response.json()["result"]
            if not isinstance(result, str):
                raise ValueError()
            observation.update(status="ok", result=result[:12000], truncated=len(result) > 12000)
        except (httpx.HTTPError, KeyError, TypeError, ValueError):
            observation.update(status="unavailable")
        observations.append(observation)

    def decide(remaining):
        verification(context, remaining, chief=True)
        return generate(context)

    def generate(payload_context, stopped=False):
        user, usage = prepare_input(system, payload_context)
        pending = ""
        prose = False

        def forward(fragment):
            nonlocal pending, prose
            if stopped:
                pending += fragment
                return
            if not prose:
                pending += fragment
                if len(pending) > 48000:
                    raise LlmUnavailable("结构化输出过长")
                prefix = pending.lstrip()
                if "<schedule>".startswith(prefix) or prefix.startswith("<schedule>"):
                    return
                prose = True
                fragment = pending
                pending = ""
            events.put({"delta": fragment})

        result = call_model(provider, system, user, on_delta=forward)
        totals["tokensIn"] += result.tokens_in
        totals["tokensOut"] += result.tokens_out
        totals["context"] = {**usage, "lastInput": result.tokens_in}
        text = pending.strip()
        if text.startswith("<schedule>") and text.endswith("</schedule>"):
            try:
                payload = json.loads(text[len("<schedule>"):-len("</schedule>")])
                if isinstance(payload, dict) and "askUser" in payload:
                    if set(payload) != {"askUser"}:
                        raise ValueError()
                    return Finish(Clarification.model_validate(payload["askUser"]).render())
            except ValueError:
                return Finish("本轮未执行更改。请补充需要核实的具体事项。")
        if stopped:
            if not text or "<schedule" in text.lower() or "</schedule" in text.lower():
                return Finish("本轮未执行更改。请补充需要核实的具体事项。")
            return Finish("本轮未执行更改。\n\n" + text)
        tool = query_from(pending)
        if tool is not None:
            return Read(json.dumps(tool, sort_keys=True), lambda: observe(tool))
        return Finish(pending)

    def stop(reason):
        if reason == "timeout":
            raise LlmUnavailable("本轮处理超时")
        return finish_after_reads(context, reason, lambda final: generate(final, stopped=True).value,
                                  lambda _: "本轮查询已停止，未执行更改。", chief=True)

    final = run_loop(decide, stop, max_reads=4)
    if final:
        events.put({"delta": final})
    events.put({"result": totals})
