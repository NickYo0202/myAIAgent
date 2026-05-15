from fastapi import FastAPI, HTTPException
from pydantic import BaseModel, Field

from app.executor import AgentExecutor
from app.tools import TOOL_REGISTRY

app = FastAPI(title="Enterprise AI Agent Service", version="0.1.0")
executor = AgentExecutor()


class AgentRequest(BaseModel):
    input: str = Field(..., min_length=1)
    mode: str = Field(default="plan_execute", pattern="^(plan_execute|react)$")
    context: dict = Field(default_factory=dict)


@app.get("/health")
def health() -> dict:
    return {"service": "python-agent", "status": "UP"}


@app.get("/tools")
def tools() -> dict:
    return {"tools": [tool.describe() for tool in TOOL_REGISTRY.values()]}


@app.post("/agent/execute")
def execute_agent(request: AgentRequest) -> dict:
    try:
        return executor.run(request.input, request.mode, request.context)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
