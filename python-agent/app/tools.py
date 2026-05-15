import ast
import operator
from dataclasses import dataclass
from typing import Any, Callable, Dict


@dataclass(frozen=True)
class Tool:
    name: str
    description: str
    handler: Callable[[Dict[str, Any]], Any]

    def describe(self) -> dict:
        return {"name": self.name, "description": self.description}

    def call(self, payload: Dict[str, Any]) -> Any:
        return self.handler(payload)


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
    return {
        "query": query,
        "hits": [
            {
                "source": "demo-policy.md",
                "content": "企业知识库检索当前为演示实现，可替换为 Milvus + BGE-M3。",
                "score": 0.82,
            }
        ],
    }


_OPS = {
    ast.Add: operator.add,
    ast.Sub: operator.sub,
    ast.Mult: operator.mul,
    ast.Div: operator.truediv,
    ast.Pow: operator.pow,
    ast.USub: operator.neg,
}


def _eval_expr(node: ast.AST) -> float:
    if isinstance(node, ast.Num):
        return node.n
    if isinstance(node, ast.BinOp) and type(node.op) in _OPS:
        return _OPS[type(node.op)](_eval_expr(node.left), _eval_expr(node.right))
    if isinstance(node, ast.UnaryOp) and type(node.op) in _OPS:
        return _OPS[type(node.op)](_eval_expr(node.operand))
    raise ValueError("Unsupported expression")


def calculator(payload: Dict[str, Any]) -> dict:
    expression = str(payload.get("expression", "0"))
    tree = ast.parse(expression, mode="eval")
    return {"expression": expression, "result": _eval_expr(tree.body)}


TOOL_REGISTRY = {
    "weather": Tool("weather", "查询天气", weather),
    "calculator": Tool("calculator", "执行安全数学计算", calculator),
    "knowledge_search": Tool("knowledge_search", "查询企业知识库", knowledge_search),
}
