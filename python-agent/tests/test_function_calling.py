import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.executor import AgentExecutor
from app.tools import TOOL_REGISTRY, ToolExecutionError


class FakeToolCallingClient:
    def __init__(self, tool_call_name="calculator", arguments=None):
        self.provider = "fake"
        self.model = "fake-tool-model"
        self.calls = []
        self.tool_call_name = tool_call_name
        self.arguments = {"expression": "12 * 8"} if arguments is None else arguments

    def complete(self, messages, tools):
        self.calls.append({"messages": messages, "tools": tools})
        if len(self.calls) == 1:
            return {
                "content": "",
                "tool_calls": [
                    {
                        "id": "call-1",
                        "type": "function",
                        "function": {
                            "name": self.tool_call_name,
                            "arguments": json.dumps(self.arguments),
                        },
                    }
                ],
            }
        return {"content": "计算结果是 96。", "tool_calls": []}


class FunctionCallingTest(unittest.TestCase):
    def test_tools_expose_openai_compatible_schema(self):
        schemas = [tool.describe() for tool in TOOL_REGISTRY.values()]

        names = {schema["function"]["name"] for schema in schemas}
        self.assertIn("weather", names)
        self.assertIn("calculator", names)
        self.assertIn("knowledge_search", names)
        calculator = next(schema for schema in schemas if schema["function"]["name"] == "calculator")
        self.assertEqual("function", calculator["type"])
        self.assertEqual(["expression"], calculator["function"]["parameters"]["required"])

    def test_executor_runs_model_tool_call_and_final_answer(self):
        executor = AgentExecutor(llm_client=FakeToolCallingClient())

        result = executor.run("计算 12 * 8", "plan_execute", {}, "u-1", "s-1")

        self.assertEqual("fake", result["provider"])
        self.assertEqual("fake-tool-model", result["model"])
        self.assertEqual("COMPLETED", result["status"])
        self.assertEqual("计算结果是 96。", result["final_answer"])
        self.assertEqual(1, len(result["tool_calls"]))
        self.assertEqual("calculator", result["tool_calls"][0]["tool_name"])
        self.assertEqual("SUCCESS", result["tool_calls"][0]["status"])
        self.assertEqual(96, result["tool_calls"][0]["result"]["result"])

    def test_stream_emits_tool_call_events_before_final_answer(self):
        executor = AgentExecutor(llm_client=FakeToolCallingClient())

        events = list(executor.stream("计算 12 * 8", "plan_execute", {}, "u-1", "s-1", "run-1"))

        event_types = [event["type"] for event in events]
        self.assertEqual("meta", event_types[0])
        self.assertIn("tool_call_start", event_types)
        self.assertIn("tool_call_end", event_types)
        self.assertIn("final_answer", event_types)
        self.assertEqual("done", event_types[-1])
        self.assertLess(event_types.index("tool_call_start"), event_types.index("tool_call_end"))
        self.assertLess(event_types.index("tool_call_end"), event_types.index("final_answer"))

    def test_invalid_tool_arguments_emit_tool_error(self):
        executor = AgentExecutor(llm_client=FakeToolCallingClient(arguments={}))

        result = executor.run("计算", "plan_execute", {}, "u-1", "s-1")

        self.assertEqual("FAILED", result["status"])
        self.assertEqual("tool_call_failed", result["final_answer"])
        self.assertEqual("FAILED", result["tool_calls"][0]["status"])
        self.assertEqual("INVALID_ARGUMENTS", result["tool_calls"][0]["error"]["error_code"])

    def test_unknown_tool_emit_standard_error(self):
        executor = AgentExecutor(llm_client=FakeToolCallingClient(tool_call_name="delete_database"))

        result = executor.run("删除数据库", "plan_execute", {}, "u-1", "s-1")

        self.assertEqual("FAILED", result["status"])
        self.assertEqual("UNKNOWN_TOOL", result["tool_calls"][0]["error"]["error_code"])

    def test_rag_failure_uses_standard_tool_error(self):
        with self.assertRaises(ToolExecutionError) as caught:
            TOOL_REGISTRY["knowledge_search"].call({"query": "测试", "rag_base_url": "http://127.0.0.1:1/api/rag"})

        self.assertEqual("RAG_UNAVAILABLE", caught.exception.error_code)
        self.assertTrue(caught.exception.retryable)


if __name__ == "__main__":
    unittest.main()
