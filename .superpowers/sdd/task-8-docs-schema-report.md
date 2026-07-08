# Task 8 Report: User/Auth Documentation And Schema Sync

## Summary

- Synced `README.md` with the implemented first-version single-tenant multi-user JWT auth model.
- Rewrote `docs/api-examples.http` so public Java business APIs use Bearer auth and no longer document request-body `userId`.
- Synced `docs/schema.sql` with current mapper/initializer structures for chat, memory, agent, RAG, and prompt ownership fields.
- Updated `docs/project_report.md` to reflect that first-version user/auth isolation is implemented, while multi-tenant/team sharing remains out of scope.

## Implementation Notes

### README

- Added explicit local startup requirements for `AUTH_JWT_SECRET`.
- Documented optional TTL env vars:
  - `AUTH_JWT_ACCESS_TOKEN_TTL`
  - `AUTH_JWT_REFRESH_TOKEN_TTL`
- Documented protected API behavior:
  - protected business endpoints require `Authorization: Bearer <accessToken>`
  - invalid/missing/expired token returns `401`
  - non-admin access to `/api/admin/**` returns `403`
- Clarified that business services derive user identity from JWT `CurrentUser`, not request-body `userId`.
- Kept multi-tenant/team sharing out of scope for this version.

### API examples

- Added reusable variables for `accessToken`, `refreshToken`, `sessionId`, `streamId`, `runId`, and sample resource IDs.
- Updated chat streaming example to the implemented `POST /api/chat/stream` JSON body.
- Added Authorization headers to protected Chat, Memory, Agent, RAG, Prompt, Image, and Model examples.
- Removed public Java business API request-body `userId`.
- Documented admin agent history lookup via `/api/admin/agents/users/{userId}/runs`.
- Omitted Python agent direct-call example from the public examples to avoid mixing internal/dev calls with public permission-enforcing APIs.

### Schema

- Synced `chat_session` and `chat_message` to current mapper shape.
- Kept documented `legacy-user` defaults where current migrations/initializers still use them, and added a comment that runtime identity comes from JWT `CurrentUser`.
- Added prompt tables and ownership fields:
  - `prompt_template`
  - `prompt_template_version`
  - `prompt_call_log`
- Confirmed documented ownership fields align with current code:
  - `user_account`
  - `user_session`
  - `chat_session.user_id`
  - `user_memory.user_id`
  - `agent_tool_call_run.user_id/session_id`
  - `rag_document.owner_user_id`
  - `knowledge_chunk.owner_user_id`
  - `rag_eval_dataset.owner_user_id`
  - `rag_eval_run.owner_user_id`
  - `prompt_template.owner_user_id`
  - `prompt_template.visibility`
  - `prompt_call_log.owner_user_id`

### Project report

- Updated status from “prototype-level auth pending” to “first-version auth implemented”.
- Recorded that Auth, Chat, Memory, Agent, RAG, Prompt, Image, and Model entrypoints now enforce single-tenant multi-user JWT-based identity.
- Clarified that `CurrentUser` is the trusted source of `userId`.
- Kept production hardening items as remaining work:
  - audit UI
  - richer admin console
  - quotas
  - SSO/OIDC
  - cookie/CSRF strategy if auth mode changes
  - browser E2E
- Did not claim Docker full-suite validation or browser manual QA in this task.

## Verification

1. `node --check frontend/src/app.js`
   - Success

2. `git diff --check -- README.md docs/api-examples.http docs/schema.sql docs/project_report.md`
   - Success after removing one trailing-whitespace issue in `docs/project_report.md`

3. `rg "demo-user|dev-user|AUTH_DEV_MODE" README.md docs/api-examples.http docs/schema.sql docs/project_report.md -n`
   - No matches

4. `rg "\"userId\"|userId" docs/api-examples.http -n`
   - Matches found only in admin placeholder usage such as `@adminUserId` and `/api/admin/agents/users/{{adminUserId}}/runs`; no public Java business API request-body `userId`

## Risks / Concerns

- `docs/schema.sql` is intentionally a concise schema snapshot, not a full migration history. It matches the current mapper/initializer shapes in the inspected codebase.
- `legacy-user` defaults remain documented because the current code still uses them for compatibility during schema evolution; they are explicitly documented as non-authoritative for runtime auth.

## Review Fixes

- `rg "\"userId\"|userId" docs/api-examples.http -n`
  - Result: admin placeholder matches only; no public Java business API request-body `userId`
- `docs/schema.sql`
  - Updated `user_account` and `user_session` time columns to `TIMESTAMP` to match `AuthSchemaInitializer`
- `README.md`
  - Added `prompt-service` to the module list and port list
- `docs/project_report.md`
  - Added `prompt-service` to the backend module table
