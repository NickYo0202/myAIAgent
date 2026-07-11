import ast
import operator
import os
import time
import json
import urllib.error
import urllib.request
from dataclasses import dataclass
from typing import Any, Callable, Dict, List


class ToolExecutionError(Exception):
    def __init__(self, error_code: str, message: str, retryable: bool = False, duration_ms: int = 0):
        super().__init__(message)
        self.error_code = error_code
        self.message = message
        self.retryable = retryable
        self.duration_ms = duration_ms

    def as_dict(self) -> dict:
        return {
            "error_code": self.error_code,
            "message": self.message,
            "retryable": self.retryable,
            "duration_ms": self.duration_ms,
        }


@dataclass(frozen=True)
class Tool:
    name: str
    description: str
    handler: Callable[[Dict[str, Any]], Any]
    parameters: Dict[str, Any]
    timeout_seconds: float = 5.0

    def describe(self) -> dict:
        return {
            "type": "function",
            "function": {
                "name": self.name,
                "description": self.description,
                "parameters": self.parameters,
            },
        }

    def call(self, payload: Dict[str, Any]) -> Any:
        started = time.monotonic()
        self._validate(payload)
        try:
            return self.handler(payload)
        except ToolExecutionError:
            raise
        except Exception as exc:
            duration_ms = int((time.monotonic() - started) * 1000)
            raise ToolExecutionError("TOOL_ERROR", str(exc), retryable=False, duration_ms=duration_ms) from exc

    def _validate(self, payload: Dict[str, Any]) -> None:
        if not isinstance(payload, dict):
            raise ToolExecutionError("INVALID_ARGUMENTS", "工具参数必须是 JSON 对象。")
        required: List[str] = self.parameters.get("required", [])
        for field in required:
            if field not in payload or payload[field] in (None, ""):
                raise ToolExecutionError("INVALID_ARGUMENTS", f"缺少必填参数：{field}")
        properties = self.parameters.get("properties", {})
        for field, value in payload.items():
            schema = properties.get(field)
            if not schema or value is None:
                continue
            expected = schema.get("type")
            if expected == "string" and not isinstance(value, str):
                raise ToolExecutionError("INVALID_ARGUMENTS", f"参数 {field} 必须是字符串。")
            if expected == "integer" and not isinstance(value, int):
                raise ToolExecutionError("INVALID_ARGUMENTS", f"参数 {field} 必须是整数。")
            if expected == "number" and not isinstance(value, (int, float)):
                raise ToolExecutionError("INVALID_ARGUMENTS", f"参数 {field} 必须是数字。")


def weather(payload: Dict[str, Any]) -> dict:
    city = payload.get("city") or payload.get("location") or "上海"
    return {
        "city": city,
        "weather": "晴",
        "temperature": "24C",
        "source": "mock-weather-provider",
    }


def knowledge_search(payload: Dict[str, Any]) -> dict:
    query = payload.get("query", "")
    base_url = str(os.getenv("RAG_BASE_URL", "http://rag-service:8083/api/rag")).rstrip("/")
    auth_token = str(payload.get("auth_token") or "").strip()
    started = time.monotonic()
    try:
        body = _post_json(f"{base_url}/query", {"question": query, "topK": int(payload.get("topK", 5))}, timeout=5, auth_token=auth_token)
        if body.get("code") not in (0, None):
            raise ToolExecutionError("RAG_UNAVAILABLE", str(body.get("message") or "RAG 查询失败。"), retryable=True)
        data = body.get("data", body)
        return {
            "query": query,
            "answer": data.get("answer", ""),
            "sources": data.get("sources", []),
        }
    except ToolExecutionError:
        raise
    except Exception as exc:
        duration_ms = int((time.monotonic() - started) * 1000)
        raise ToolExecutionError("RAG_UNAVAILABLE", str(exc), retryable=True, duration_ms=duration_ms) from exc


def _post_json(url: str, payload: Dict[str, Any], timeout: int, auth_token: str = "") -> dict:
    headers = {"Content-Type": "application/json"}
    if auth_token:
        headers["Authorization"] = auth_token if auth_token.lower().startswith("bearer ") else f"Bearer {auth_token}"
    request = urllib.request.Request(
        url,
        data=json.dumps(payload).encode("utf-8"),
        headers=headers,
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        raise ToolExecutionError("RAG_UNAVAILABLE", f"RAG HTTP {exc.code}", retryable=True) from exc


_OPS = {
    ast.Add: operator.add,
    ast.Sub: operator.sub,
    ast.Mult: operator.mul,
    ast.Div: operator.truediv,
    ast.Pow: operator.pow,
    ast.USub: operator.neg,
}


def _eval_expr(node: ast.AST) -> float:
    if isinstance(node, ast.Constant) and isinstance(node.value, (int, float)):
        return node.value
    ast_num = getattr(ast, "Num", None)
    if ast_num is not None and isinstance(node, ast_num):
        return node.n
    if isinstance(node, ast.BinOp) and type(node.op) in _OPS:
        return _OPS[type(node.op)](_eval_expr(node.left), _eval_expr(node.right))
    if isinstance(node, ast.UnaryOp) and type(node.op) in _OPS:
        return _OPS[type(node.op)](_eval_expr(node.operand))
    raise ValueError("Unsupported expression")


def calculator(payload: Dict[str, Any]) -> dict:
    expression = str(payload.get("expression", "0"))
    if len(expression) > 80:
        raise ToolExecutionError("INVALID_ARGUMENTS", "表达式过长。")
    tree = ast.parse(expression, mode="eval")
    return {"expression": expression, "result": _eval_expr(tree.body)}


TOOL_REGISTRY = {
    "weather": Tool(
        "weather",
        "查询指定城市的天气。",
        weather,
        {
            "type": "object",
            "properties": {"city": {"type": "string", "description": "城市名称，例如上海。"}},
            "required": ["city"],
        },
    ),
    "calculator": Tool(
        "calculator",
        "执行安全数学计算，只支持数字和基础四则运算。",
        calculator,
        {
            "type": "object",
            "properties": {"expression": {"type": "string", "description": "数学表达式，例如 12 * 8。"}},
            "required": ["expression"],
        },
    ),
    "knowledge_search": Tool(
        "knowledge_search",
        "查询企业知识库并返回带来源的答案。",
        knowledge_search,
        {
            "type": "object",
            "properties": {
                "query": {"type": "string", "description": "知识库检索问题。"},
                "topK": {"type": "integer", "description": "返回来源数量。"},
            },
            "required": ["query"],
        },
    ),
}
