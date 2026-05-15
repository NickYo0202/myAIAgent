import re
import uuid
from dataclasses import dataclass
from typing import Any, Dict, List

from app.tools import TOOL_REGISTRY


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
    def run(self, user_input: str, mode: str, context: Dict[str, Any]) -> dict:
        steps = self._plan(user_input, context)
        if mode == "react":
            steps = steps[:1]

        for step in steps:
            tool = TOOL_REGISTRY.get(step.action)
            if not tool:
                raise ValueError(f"Unknown tool: {step.action}")
            step.observation = tool.call(step.action_input)

        return {
            "run_id": str(uuid.uuid4()),
            "mode": mode,
            "input": user_input,
            "steps": [step.as_dict() for step in steps],
            "final_answer": self._summarize(user_input, steps),
        }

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

    def _extract_city(self, text: str) -> str:
        match = re.search(r"([\u4e00-\u9fa5A-Za-z]+)(天气|weather)", text)
        return match.group(1) if match else "上海"

    def _extract_expression(self, text: str) -> str:
        match = re.search(r"(\d+(?:\.\d+)?\s*[\+\-\*/]\s*\d+(?:\.\d+)?)", text)
        return match.group(1) if match else ""

    def _summarize(self, user_input: str, steps: List[AgentStep]) -> str:
        observations = [step.observation for step in steps]
        return f"已完成任务：{user_input}。执行了 {len(steps)} 个步骤，结果摘要：{observations}"
