import re
import uuid
import json
import os
import time
import urllib.request
import urllib.error
from dataclasses import dataclass
from typing import Any, Dict, Generator, List, Optional

from app.tools import TOOL_REGISTRY, ToolExecutionError


@dataclass
class AgentStep:
    thought: str
    action: str
    action_input: Dict[str, Any]
    observation: Any = None

    def as_dict(self) -> dict:
        return {
            "thought": self.thought,
            "action": self.action,
            "action_input": self.action_input,
            "observation": self.observation,
        }


class AgentExecutor:
    def __init__(self, llm_client: Optional["OpenAiToolCallingClient"] = None):
        self.llm_client = llm_client or OpenAiToolCallingClient.from_env()

    def run(self, user_input: str, mode: str, context: Dict[str, Any], user_id: str = "demo-user", session_id: str = "frontend-demo", run_id: str | None = None) -> dict:
        run_id = run_id or str(uuid.uuid4())
        tool_calls: List[dict] = []
        status = "COMPLETED"
        final_answer = ""
        try:
            result = self._run_function_calling(user_input, context, tool_calls)
            final_answer = result["final_answer"]
            if any(step["status"] != "SUCCESS" for step in tool_calls):
                status = "FAILED"
        except Exception as exc:
            status = "FAILED"
            final_answer = "tool_call_failed" if tool_calls else str(exc)
        return {
            "run_id": run_id,
            "user_id": user_id or "demo-user",
            "session_id": session_id or "frontend-demo",
            "mode": mode,
            "provider": self.llm_client.provider,
            "model": self.llm_client.model,
            "status": status,
            "input": user_input,
            "tool_calls": tool_calls,
            "final_answer": final_answer,
        }

    def stream(self, user_input: str, mode: str, context: Dict[str, Any], user_id: str = "demo-user",
               session_id: str = "frontend-demo", run_id: str | None = None) -> Generator[dict, None, None]:
        run_id = run_id or str(uuid.uuid4())
        started = time.monotonic()
        tool_calls: List[dict] = []
        yield {"type": "meta", "run_id": run_id, "user_id": user_id, "session_id": session_id,
               "provider": self.llm_client.provider, "model": self.llm_client.model}
        try:
            result = self._run_function_calling(user_input, context, tool_calls, emit=True)
            for event in result["events"]:
                yield {"run_id": run_id, **event}
            final_answer = result["final_answer"]
            yield {"type": "final_answer", "run_id": run_id, "content": final_answer}
            for chunk in self._chunks(final_answer):
                yield {"type": "model_delta", "run_id": run_id, "content": chunk}
            yield {"type": "metrics", "run_id": run_id, "duration_ms": int((time.monotonic() - started) * 1000),
                   "tool_call_count": len(tool_calls)}
            status = "FAILED" if any(step["status"] != "SUCCESS" for step in tool_calls) else "COMPLETED"
            yield {"type": "done", "run_id": run_id, "status": status}
        except Exception as exc:
            yield {"type": "tool_error", "run_id": run_id,
                   "error": {"error_code": "AGENT_EXECUTION_FAILED", "message": str(exc), "retryable": False, "duration_ms": 0}}
            yield {"type": "done", "run_id": run_id, "status": "FAILED"}

    def _run_function_calling(self, user_input: str, context: Dict[str, Any], tool_calls: List[dict], emit: bool = False) -> dict:
        tools = [tool.describe() for tool in TOOL_REGISTRY.values()]
        messages = [
            {"role": "system", "content": "你是企业级 AI Agent 平台中的工具调用助手。需要外部信息或计算时必须调用工具，不要伪造工具结果。"},
            {"role": "user", "content": user_input},
        ]
        first = self.llm_client.complete(messages, tools)
        events: List[dict] = []
        requested_calls = first.get("tool_calls") or []
        if not requested_calls:
            return {"final_answer": first.get("content") or self._legacy_answer(user_input, context), "events": events}

        for requested in requested_calls:
            step = self._execute_tool_call(requested, context)
            tool_calls.append(step)
            if emit:
                events.append({"type": "tool_call_start", "tool_call": self._public_step(step, include_result=False)})
                events.append({
                    "type": "tool_call_end" if step["status"] == "SUCCESS" else "tool_error",
                    "tool_call": self._public_step(step),
                    "error": step.get("error"),
                })
            messages.append({"role": "assistant", "content": first.get("content") or "", "tool_calls": requested_calls})
            messages.append({
                "role": "tool",
                "tool_call_id": requested.get("id", step["tool_call_id"]),
                "name": step["tool_name"],
                "content": json.dumps(step.get("result") or step.get("error"), ensure_ascii=False),
            })

        if any(step["status"] != "SUCCESS" for step in tool_calls):
            return {"final_answer": "tool_call_failed", "events": events}
        final = self.llm_client.complete(messages, tools)
        return {"final_answer": final.get("content") or self._summarize(user_input, []), "events": events}

    def _execute_tool_call(self, requested: Dict[str, Any], context: Dict[str, Any]) -> dict:
        started = time.monotonic()
        function = requested.get("function") or {}
        name = function.get("name", "")
        call_id = requested.get("id") or str(uuid.uuid4())
        raw_arguments = function.get("arguments") or "{}"
        try:
            arguments = json.loads(raw_arguments) if isinstance(raw_arguments, str) else raw_arguments
        except Exception as exc:
            return self._failed_step(call_id, name, {}, "INVALID_ARGUMENTS", f"工具参数不是合法 JSON：{exc}", False, started)
        tool = TOOL_REGISTRY.get(name)
        if not tool:
            return self._failed_step(call_id, name, self._sanitize(arguments), "UNKNOWN_TOOL", f"未知工具：{name}", False, started)
        execution_arguments = self._execution_arguments(name, arguments, context)
        try:
            result = tool.call(execution_arguments)
            return {
                "tool_call_id": call_id,
                "tool_name": name,
                "arguments": self._sanitize(arguments),
                "result": self._sanitize(result),
                "status": "SUCCESS",
                "duration_ms": int((time.monotonic() - started) * 1000),
            }
        except ToolExecutionError as exc:
            return self._failed_step(call_id, name, self._sanitize(arguments), exc.error_code, exc.message, exc.retryable, started, exc.duration_ms)

    def _failed_step(self, call_id: str, name: str, arguments: Dict[str, Any], error_code: str, message: str,
                     retryable: bool, started: float, duration_ms: int | None = None) -> dict:
        return {
            "tool_call_id": call_id,
            "tool_name": name,
            "arguments": arguments,
            "status": "FAILED",
            "duration_ms": duration_ms if duration_ms is not None else int((time.monotonic() - started) * 1000),
            "error": {
                "error_code": error_code,
                "message": message,
                "retryable": retryable,
                "duration_ms": duration_ms if duration_ms is not None else int((time.monotonic() - started) * 1000),
            },
        }

    def _public_step(self, step: Dict[str, Any], include_result: bool = True) -> dict:
        data = {key: step[key] for key in ("tool_call_id", "tool_name", "arguments", "status", "duration_ms") if key in step}
        if include_result and "result" in step:
            data["result"] = step["result"]
        if include_result and "error" in step:
            data["error"] = step["error"]
        return data

    def _sanitize(self, value: Any) -> Any:
        text = json.dumps(value, ensure_ascii=False, default=str)
        if len(text) > 2000:
            text = text[:2000] + "...[truncated]"
        return json.loads(text)

    def _chunks(self, text: str) -> List[str]:
        if not text:
            return []
        return [text[index:index + 24] for index in range(0, len(text), 24)]

    def _legacy_answer(self, user_input: str, context: Dict[str, Any]) -> str:
        steps = self._plan(user_input, context)
        for step in steps:
            tool = TOOL_REGISTRY.get(step.action)
            if not tool:
                raise ValueError(f"Unknown tool: {step.action}")
            step.observation = tool.call(self._execution_arguments(step.action, step.action_input, context))

        return {
            "run_id": str(uuid.uuid4()),
            "mode": mode,
            "input": user_input,
            "steps": [step.as_dict() for step in steps],
            "final_answer": self._summarize(user_input, steps),
        }["final_answer"]

    def _plan(self, user_input: str, context: Dict[str, Any]) -> List[AgentStep]:
        lowered = user_input.lower()
        steps: List[AgentStep] = []

        if "天气" in user_input or "weather" in lowered:
            city = context.get("city") or self._extract_city(user_input)
            steps.append(AgentStep("需要先查询天气信息。", "weather", {"city": city}))

        expression = self._extract_expression(user_input)
        if expression:
            steps.append(AgentStep("发现可计算表达式，使用计算工具。", "calculator", {"expression": expression}))

        if not steps:
            steps.append(AgentStep("需要检索企业知识库以获得依据。", "knowledge_search", {"query": user_input}))

        return steps

    def _execution_arguments(self, tool_name: str, arguments: Any, context: Dict[str, Any]) -> Any:
        if tool_name != "knowledge_search" or not isinstance(arguments, dict):
            return arguments
        execution_arguments = dict(arguments)
        auth_token = context.get("authToken") or context.get("auth_token")
        if auth_token:
            execution_arguments["auth_token"] = auth_token
        return execution_arguments

    def _extract_city(self, text: str) -> str:
        match = re.search(r"([\u4e00-\u9fa5A-Za-z]+)(天气|weather)", text)
        return match.group(1) if match else "上海"

    def _extract_expression(self, text: str) -> str:
        match = re.search(r"(\d+(?:\.\d+)?\s*[\+\-\*/]\s*\d+(?:\.\d+)?)", text)
        return match.group(1) if match else ""

    def _summarize(self, user_input: str, steps: List[AgentStep]) -> str:
        observations = [step.observation for step in steps]
        return f"已完成任务：{user_input}。执行了 {len(steps)} 个步骤，结果摘要：{observations}"


class OpenAiToolCallingClient:
    def __init__(self, providers: List[dict]):
        self.providers = providers
        self.provider = providers[0]["name"] if providers else "local"
        self.model = providers[0]["model"] if providers else "local-tool-planner"

    @classmethod
    def from_env(cls) -> "OpenAiToolCallingClient":
        providers = []
        deepseek_key = os.getenv("DEEPSEEK_API_KEY", "").strip()
        if deepseek_key:
            providers.append({
                "name": "deepseek",
                "base_url": os.getenv("DEEPSEEK_BASE_URL", "https://api.deepseek.com").rstrip("/"),
                "api_key": deepseek_key,
                "model": os.getenv("DEEPSEEK_MODEL", "deepseek-chat"),
            })
        qwen_key = os.getenv("QWEN_API_KEY", "").strip()
        if qwen_key:
            providers.append({
                "name": "qwen",
                "base_url": os.getenv("QWEN_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1").rstrip("/"),
                "api_key": qwen_key,
                "model": os.getenv("QWEN_MODEL", "qwen3.6-plus"),
            })
        return cls(providers)

    def complete(self, messages: List[dict], tools: List[dict]) -> dict:
        if not self.providers:
            return self._local_complete(messages)
        last_error = None
        for provider in self.providers:
            try:
                self.provider = provider["name"]
                self.model = provider["model"]
                request = urllib.request.Request(
                    f"{provider['base_url']}/chat/completions",
                    data=json.dumps({"model": provider["model"], "messages": messages, "tools": tools, "tool_choice": "auto", "stream": False}).encode("utf-8"),
                    headers={"Authorization": f"Bearer {provider['api_key']}", "Content-Type": "application/json"},
                    method="POST",
                )
                with urllib.request.urlopen(request, timeout=60) as response:
                    body = json.loads(response.read().decode("utf-8"))
                message = body["choices"][0]["message"]
                return {"content": message.get("content") or "", "tool_calls": message.get("tool_calls") or []}
            except Exception as exc:
                last_error = exc
        raise RuntimeError(f"模型调用失败：{last_error}")

    def _local_complete(self, messages: List[dict]) -> dict:
        if any(message.get("role") == "tool" for message in messages):
            return {"content": "已根据工具结果完成回答。", "tool_calls": []}
        user_input = next((message.get("content", "") for message in reversed(messages) if message.get("role") == "user"), "")
        if re.search(r"\d+(?:\.\d+)?\s*[\+\-\*/]\s*\d+(?:\.\d+)?", user_input):
            expression = re.search(r"(\d+(?:\.\d+)?\s*[\+\-\*/]\s*\d+(?:\.\d+)?)", user_input).group(1)
            return {"content": "", "tool_calls": [{"id": str(uuid.uuid4()), "type": "function", "function": {"name": "calculator", "arguments": json.dumps({"expression": expression})}}]}
        if "天气" in user_input or "weather" in user_input.lower():
            city_match = re.search(r"([\u4e00-\u9fa5A-Za-z]+)(天气|weather)", user_input)
            city = city_match.group(1) if city_match else "上海"
            return {"content": "", "tool_calls": [{"id": str(uuid.uuid4()), "type": "function", "function": {"name": "weather", "arguments": json.dumps({"city": city}, ensure_ascii=False)}}]}
        return {"content": "", "tool_calls": [{"id": str(uuid.uuid4()), "type": "function", "function": {"name": "knowledge_search", "arguments": json.dumps({"query": user_input}, ensure_ascii=False)}}]}
