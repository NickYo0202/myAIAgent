import json

from fastapi import FastAPI, HTTPException
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field

from app.executor import AgentExecutor
from app.tools import TOOL_REGISTRY

app = FastAPI(title="Enterprise AI Agent Service", version="0.1.0")
executor = AgentExecutor()


class AgentRequest(BaseModel):
    input: str = Field(..., min_length=1)
    mode: str = Field(default="plan_execute", pattern="^(plan_execute|react)$")
    context: dict = Field(default_factory=dict)
    userId: str = Field(default="demo-user")
    sessionId: str = Field(default="frontend-demo")
    runId: str | None = None
    lastEventId: int | None = None


@app.get("/health")
def health() -> dict:
    return {"service": "python-agent", "status": "UP"}


@app.get("/tools")
def tools() -> dict:
    return {"tools": [tool.describe() for tool in TOOL_REGISTRY.values()]}


@app.post("/agent/execute")
def execute_agent(request: AgentRequest) -> dict:
    try:
        return executor.run(request.input, request.mode, request.context, request.userId, request.sessionId, request.runId)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@app.post("/agent/stream")
def stream_agent(request: AgentRequest) -> StreamingResponse:
    def events():
        event_id = request.lastEventId or 0
        try:
            for event in executor.stream(request.input, request.mode, request.context, request.userId, request.sessionId, request.runId):
                event_id += 1
                yield f"id: {event_id}\nevent: {event['type']}\ndata: {json.dumps(event, ensure_ascii=False)}\n\n"
        except ValueError as exc:
            payload = {"type": "tool_error", "error": {"error_code": "BAD_REQUEST", "message": str(exc), "retryable": False, "duration_ms": 0}}
            yield f"id: {event_id + 1}\nevent: tool_error\ndata: {json.dumps(payload, ensure_ascii=False)}\n\n"

    return StreamingResponse(events(), media_type="text/event-stream")
