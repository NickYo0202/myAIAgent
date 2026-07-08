## Task 7 前端登录态实现

- Files changed:
  - `frontend/index.html`
  - `frontend/src/app.js`
  - `frontend/src/styles.css`
  - `.superpowers/sdd/task-7-frontend-auth-report.md`
- Summary:
  - 新增登录/注册面板、当前用户展示和退出登录入口；未登录时隐藏业务面板并禁用左侧导航。
  - 登录成功后持久化 `accessToken`、`refreshToken`、`currentUser`；页面初始化会用 `/api/auth/me` 校验并恢复登录态。
  - `requestJson()`、Chat SSE、Agent SSE、FormData 上传统一走鉴权封装，自动附带 `Authorization`，遇到 401 会调用 `/api/auth/refresh` 并重试一次。
  - refresh 失败会清空本地登录态并回到登录面板；退出登录会调用 `/api/auth/logout` 后清空本地状态。
  - Chat、Agent、Memory 写入改为使用 `frontendSessionId`，不再使用硬编码用户身份，也不再向相关请求传 `userId`。
- Remaining concerns:
  - 注册接口按 brief 假定只返回 `UserResponse`，前端当前实现为“注册成功后切回登录面板，不自动登录”；是否需要注册即登录需以后端契约联调确认。
- Verification:
  - Command: `node --check frontend/src/app.js`
  - Result: success

## Review Fixes

- 启动阶段新增 `authChecking`，本地有旧 token/currentUser 时也保持业务面板 locked，直到 `/api/auth/me` 成功后才解锁。
- 新增 `AuthExpiredError`，认证过期导致的 stream abort 会继续抛错，不再被 Chat/Agent SSE catch 误判为用户主动停止。
- `activateView()` 显式尊重 `authChecking`，登录成功和认证过期都会更新 checking 状态。
- 为侧栏和 header 的用户信息增加 ellipsis，降低长用户名导致的移动端/窄屏溢出风险。

## Review Fix Verification

- Command: `node --check frontend/src/app.js`
  - Result: success.
- Command: `git diff --check -- frontend/index.html frontend/src/app.js frontend/src/styles.css`
  - Result: success.
- Command: `rg "demo-user|dev-user|frontend-demo|userId" frontend/src/app.js frontend/index.html -n`
  - Result: no matches.

## Review Fix 2

- Logout now uses the default authenticated request path, so a 401 can still refresh and retry before the local logout cleanup runs.
- Verification:
  - Command: `node --check frontend/src/app.js`
    - Result: success.
  - Command: `git diff --check -- frontend/src/app.js .superpowers/sdd/task-7-frontend-auth-report.md`
    - Result: success.
  - Command: `rg "demo-user|dev-user|frontend-demo|userId" frontend/src/app.js frontend/index.html -n`
    - Result: no matches.

## Review Fix 3

- Added the missing `finalAnswerReceived` local in `runAgent()` so Agent SSE handling no longer touches an undeclared variable when `model_delta` and `final_answer` events arrive.
- Verification:
  - Command: `node --check frontend/src/app.js`
    - Result: success.
  - Command: `git diff --check -- frontend/src/app.js .superpowers/sdd/task-7-frontend-auth-report.md`
    - Result: success.
  - Command: `rg "demo-user|dev-user|frontend-demo|userId" frontend/src/app.js frontend/index.html -n`
    - Result: no matches.
