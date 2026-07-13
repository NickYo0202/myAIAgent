import {createHmac} from "node:crypto";
import {readFile} from "node:fs/promises";
import http from "node:http";
import {fileURLToPath} from "node:url";

const port = Number(process.env.PORT || 38080);
const chatBaseUrl = new URL(process.env.CHAT_BASE_URL || "http://127.0.0.1:38082");
const jwtSecret = process.env.AUTH_JWT_SECRET || "browser-test-secret-1234567890-browser-test";
const frontendRoot = fileURLToPath(new URL("../", import.meta.url));
const user = {userId: "browser-user", username: "browser-user", displayName: "浏览器验收用户", role: "USER", status: "ACTIVE"};
const counters = {ordinarySend: 0, streams: 0, cancels: 0};

function base64Url(value) {
  return Buffer.from(value).toString("base64url");
}

function accessToken() {
  const now = Math.floor(Date.now() / 1000);
  const header = base64Url(JSON.stringify({alg: "HS256", typ: "JWT"}));
  const payload = base64Url(JSON.stringify({
    sub: user.userId,
    username: user.username,
    role: user.role,
    iat: now,
    exp: now + 3600,
  }));
  const signed = `${header}.${payload}`;
  const signature = createHmac("sha256", jwtSecret).update(signed).digest("base64url");
  return `${signed}.${signature}`;
}

function sendJson(response, body, status = 200) {
  const payload = JSON.stringify(body);
  response.writeHead(status, {"Content-Type": "application/json; charset=utf-8"});
  response.end(payload);
}

function apiSuccess(data) {
  return {code: 0, message: "success", data};
}

async function body(request) {
  const chunks = [];
  for await (const chunk of request) chunks.push(chunk);
  return chunks.length ? JSON.parse(Buffer.concat(chunks).toString("utf8")) : {};
}

function proxyChat(request, response) {
  if (request.url === "/api/chat/send") counters.ordinarySend += 1;
  if (request.url === "/api/chat/stream") counters.streams += 1;
  if (/^\/api\/chat\/stream\/[^/]+\/cancel$/.test(request.url)) counters.cancels += 1;
  const target = new URL(request.url, chatBaseUrl);
  const proxy = http.request({
    protocol: target.protocol,
    hostname: target.hostname,
    port: target.port,
    path: `${target.pathname}${target.search}`,
    method: request.method,
    headers: {...request.headers, host: target.host},
  }, (upstream) => {
    response.writeHead(upstream.statusCode || 502, upstream.headers);
    upstream.pipe(response);
  });
  proxy.on("error", (error) => sendJson(response, {code: -1, message: error.message, data: null}, 502));
  request.pipe(proxy);
}

async function serveStatic(pathname, response) {
  const files = {
    "/": ["index.html", "text/html; charset=utf-8"],
    "/index.html": ["index.html", "text/html; charset=utf-8"],
    "/src/app.js": ["src/app.js", "text/javascript; charset=utf-8"],
    "/src/styles.css": ["src/styles.css", "text/css; charset=utf-8"],
  };
  const file = files[pathname];
  if (!file) return false;
  response.writeHead(200, {"Content-Type": file[1], "Cache-Control": "no-store"});
  response.end(await readFile(`${frontendRoot}/${file[0]}`));
  return true;
}

function streamModel(response) {
  response.writeHead(200, {"Content-Type": "text/event-stream", "Cache-Control": "no-cache"});
  let index = 0;
  const timer = setInterval(() => {
    index += 1;
    response.write(`data: ${JSON.stringify({choices: [{delta: {content: `流式片段${index} `}}]})}\n\n`);
    if (index >= 100) {
      clearInterval(timer);
      response.end("data: [DONE]\n\n");
    }
  }, 80);
  response.on("close", () => clearInterval(timer));
}

const server = http.createServer(async (request, response) => {
  try {
    const {pathname} = new URL(request.url, `http://${request.headers.host || "127.0.0.1"}`);
    if (pathname === "/api/auth/login" && request.method === "POST") {
      await body(request);
      return sendJson(response, apiSuccess({accessToken: accessToken(), refreshToken: "browser-refresh-token", user}));
    }
    if (pathname === "/api/auth/me" && request.method === "GET") {
      return sendJson(response, apiSuccess(user));
    }
    if (pathname === "/api/auth/refresh" && request.method === "POST") {
      await body(request);
      return sendJson(response, apiSuccess({accessToken: accessToken(), refreshToken: "browser-refresh-token", user}));
    }
    if (pathname === "/api/auth/logout" && request.method === "POST") {
      await body(request);
      return sendJson(response, apiSuccess(true));
    }
    if (pathname === "/api/rag/query" && request.method === "POST") {
      await body(request);
      return sendJson(response, apiSuccess({
        answer: "普通发送验收回答：消息已增量持久化。",
        sources: [{content: "企业对话消息使用 MySQL 作为真相存储。", source: "acceptance", chunkIndex: 0}],
      }));
    }
    if (pathname === "/api/rag/retrieve" && request.method === "POST") {
      await body(request);
      return sendJson(response, apiSuccess([
        {content: "企业对话消息使用 MySQL 作为真相存储。", source: "acceptance", chunkIndex: 0},
      ]));
    }
    if (pathname === "/v1/chat/completions" && request.method === "POST") {
      const requestBody = await body(request);
      if (requestBody.stream) return streamModel(response);
      return sendJson(response, {choices: [{message: {content: "普通发送验收回答：消息已增量持久化。"}}]});
    }
    if (pathname === "/__acceptance/state" && request.method === "GET") {
      return sendJson(response, counters);
    }
    if (pathname.startsWith("/api/chat/")) return proxyChat(request, response);
    if (await serveStatic(pathname, response)) return;
    sendJson(response, {code: -1, message: "not found", data: null}, 404);
  } catch (error) {
    sendJson(response, {code: -1, message: error.message, data: null}, 500);
  }
});

server.listen(port, "0.0.0.0", () => {
  process.stdout.write(`chat persistence acceptance server listening on ${port}\n`);
});
