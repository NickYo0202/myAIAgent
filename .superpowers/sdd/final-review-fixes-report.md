## Final Review Fixes

- Removed the ordinary-path cross-user runs endpoint from `AgentController`. Cross-user agent run lookup now remains only under `/api/admin/agents/users/{userId}/runs`.
- Added route coverage in `agent-service` tests for:
  - `GET /api/agents/users/{userId}/runs` returning `404 Not Found`
  - `GET /api/admin/agents/users/{userId}/runs` returning `403 Forbidden` for `USER`
  - `GET /api/admin/agents/users/{userId}/runs` returning `200 OK` for `ADMIN`
- Added Nginx admin proxy routes:
  - `/api/admin/agents/` -> `agent-service:8085`
  - `/api/admin/memory/` -> `chat-service:8082`

## Validation

- Ran `agent-service` tests in Maven Docker image.
- Ran `chat-service` tests in Maven Docker image.
- Ran Nginx config syntax check in Docker.
- Ran `git diff --check` on the allowed files.
