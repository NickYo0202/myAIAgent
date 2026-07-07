const titles = {
  chat: "对话与 Agent 执行台",
  knowledge: "知识库检索",
  prompt: "Prompt 管理中心",
  evaluation: "RAG 评测体系",
  memory: "长期记忆管理",
  image: "文生图任务",
};

const messages = document.querySelector("#messages");
const imageMessages = document.querySelector("#image-messages");
const form = document.querySelector("#composer");
const input = document.querySelector("#input");
const mode = document.querySelector("#mode");
const title = document.querySelector("#view-title");
const status = document.querySelector("#service-status");
const stopStreamButton = document.querySelector("#stop-stream");
let activeStream = null;

function setStatus(text, tone = "idle") {
  status.textContent = text;
  status.dataset.tone = tone;
}

function showResult(target, data) {
  target.textContent = typeof data === "string" ? data : JSON.stringify(data, null, 2);
}

function escapeHtml(value) {
  return String(value ?? "")
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;")
    .replaceAll("'", "&#039;");
}

function formatBytes(bytes) {
  if (!bytes) return "0 B";
  const units = ["B", "KB", "MB", "GB"];
  let size = bytes;
  let index = 0;
  while (size >= 1024 && index < units.length - 1) {
    size /= 1024;
    index += 1;
  }
  return `${size.toFixed(index === 0 ? 0 : 1)} ${units[index]}`;
}

async function requestJson(url, options = {}) {
  const headers = authHeaders({"Content-Type": "application/json", ...(options.headers || {})});
  const response = await fetch(url, {
    ...options,
    headers,
  });
  const text = await response.text();
  const payload = text ? JSON.parse(text) : null;
  if (!response.ok || payload?.code !== 0) {
    throw new Error(payload?.message || `HTTP ${response.status}`);
  }
  return payload.data;
}

function authHeaders(headers = {}) {
  const token = localStorage.getItem("accessToken");
  return token ? {Authorization: `Bearer ${token}`, ...headers} : {...headers};
}

function formatTime(value = new Date()) {
  const date = value instanceof Date ? value : new Date(value);
  return new Intl.DateTimeFormat("zh-CN", {
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
    hour12: false,
  }).format(date);
}

function addMessage(role, content, time = new Date()) {
  const item = document.createElement("div");
  item.className = `message ${role}`;
  const meta = document.createElement("div");
  meta.className = "message-meta";
  meta.textContent = `${role === "user" ? "你" : "助手"} · ${formatTime(time)}`;
  const body = document.createElement("div");
  body.className = "message-body";
  body.textContent = content;
  item.append(meta, body);
  messages.appendChild(item);
  messages.scrollTop = messages.scrollHeight;
  return {item, meta, body};
}

function addImageMessage(role, content, imageUrl, time = new Date()) {
  const item = document.createElement("div");
  item.className = `message ${role}`;
  const meta = document.createElement("div");
  meta.className = "message-meta";
  meta.textContent = `${role === "user" ? "你" : "文生图"} · ${formatTime(time)}`;
  const body = document.createElement("div");
  body.className = "message-body";
  body.textContent = content;
  item.append(meta, body);
  if (imageUrl) {
    const image = document.createElement("img");
    image.className = "generated-image";
    image.src = imageUrl;
    image.alt = content;
    item.appendChild(image);
  }
  imageMessages.appendChild(item);
  imageMessages.scrollTop = imageMessages.scrollHeight;
}

async function sendChat(content) {
  return requestJson("/api/chat/send", {
    method: "POST",
    body: JSON.stringify({sessionId: "frontend-demo", content, model: "deepseek"}),
  }).then((data) => ({content: data.content, time: data.createTime}));
}

function createStreamId() {
  return crypto.randomUUID ? crypto.randomUUID() : `stream-${Date.now()}-${Math.random().toString(16).slice(2)}`;
}

function parseSseBlock(block) {
  const event = {id: null, type: "message", data: ""};
  for (const line of block.split("\n")) {
    if (line.startsWith("id:")) {
      event.id = Number(line.slice(3).trim());
    } else if (line.startsWith("event:")) {
      event.type = line.slice(6).trim();
    } else if (line.startsWith("data:")) {
      event.data += line.slice(5).trim();
    }
  }
  try {
    event.data = event.data ? JSON.parse(event.data) : {};
  } catch (error) {
    event.data = {content: event.data};
  }
  return event;
}

async function consumeSse(response, onEvent) {
  if (!response.ok || !response.body) {
    throw new Error(`HTTP ${response.status}`);
  }
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  while (true) {
    const {value, done} = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, {stream: true});
    const blocks = buffer.split(/\n\n/);
    buffer = blocks.pop() || "";
    for (const block of blocks) {
      if (block.trim()) {
        onEvent(parseSseBlock(block));
      }
    }
  }
  if (buffer.trim()) {
    onEvent(parseSseBlock(buffer));
  }
}

async function streamChat(content) {
  const streamId = createStreamId();
  const controller = new AbortController();
  const assistant = addMessage("assistant", "");
  let tokenCount = 0;
  let elapsedMs = 0;
  let lastEventId = null;
  let answer = "";
  let finalAnswerReceived = false;
  activeStream = {kind: "chat", streamId, controller};
  stopStreamButton.hidden = false;

  const applyEvent = (event) => {
    if (event.id) {
      lastEventId = event.id;
    }
    if (event.type === "meta") {
      assistant.meta.textContent = `助手 · ${formatTime()} · ${event.data.provider || "stream"}`;
    }
    if (event.type === "token") {
      const token = event.data.content || "";
      answer += token;
      tokenCount += 1;
      assistant.body.textContent = answer;
      messages.scrollTop = messages.scrollHeight;
      setStatus(`${tokenCount} tokens`, "busy");
    }
    if (event.type === "metrics") {
      tokenCount = Number(event.data.tokenCount ?? tokenCount);
      elapsedMs = Number(event.data.elapsedMs ?? elapsedMs);
      assistant.meta.textContent = `助手 · ${formatTime()} · ${tokenCount} tokens · ${elapsedMs} ms`;
    }
    if (event.type === "error") {
      throw new Error(event.data.message || "stream error");
    }
  };

  const postStream = (lastId = null) => fetch("/api/chat/stream", {
    method: "POST",
    headers: authHeaders({"Content-Type": "application/json"}),
    body: JSON.stringify({sessionId: "frontend-demo", content, model: "deepseek", streamId, lastEventId: lastId}),
    signal: controller.signal,
  });

  try {
    await consumeSse(await postStream(), applyEvent);
    setStatus(`完成 · ${tokenCount} tokens · ${elapsedMs} ms`, "ok");
    return {content: answer, time: new Date()};
  } catch (error) {
    if (controller.signal.aborted) {
      setStatus(`已停止 · ${tokenCount} tokens`, "idle");
      return {content: answer, time: new Date()};
    }
    if (lastEventId != null) {
      await consumeSse(await postStream(lastEventId), applyEvent);
      setStatus(`完成 · ${tokenCount} tokens · ${elapsedMs} ms`, "ok");
      return {content: answer, time: new Date()};
    }
    throw error;
  } finally {
    stopStreamButton.hidden = true;
    activeStream = null;
  }
}

async function runAgent(content) {
  const runId = createStreamId();
  const controller = new AbortController();
  const assistant = addMessage("assistant", "");
  let answer = "";
  let lastEventId = null;
  let elapsedMs = 0;
  const toolLines = [];
  activeStream = {kind: "agent", streamId: runId, controller};
  stopStreamButton.hidden = false;

  const render = () => {
    const sections = [];
    if (toolLines.length) {
      sections.push(`工具调用\n${toolLines.join("\n")}`);
    }
    if (answer) {
      sections.push(`最终回答\n${answer}`);
    }
    assistant.body.textContent = sections.join("\n\n");
    messages.scrollTop = messages.scrollHeight;
  };

  const applyEvent = (event) => {
    if (event.id) {
      lastEventId = event.id;
    }
    if (event.type === "meta") {
      assistant.meta.textContent = `助手 · ${formatTime()} · Agent · ${event.data.provider || "local"}`;
    }
    if (event.type === "tool_call_start") {
      const call = event.data.tool_call || {};
      toolLines.push(`- ${call.tool_name || "tool"} 调用中：${formatToolPayload(call.arguments)}`);
      render();
      setStatus("工具调用中", "busy");
    }
    if (event.type === "tool_call_end") {
      const call = event.data.tool_call || {};
      toolLines.push(`- ${call.tool_name || "tool"} 成功 · ${call.duration_ms || 0} ms：${formatToolPayload(call.result)}`);
      render();
    }
    if (event.type === "tool_error") {
      const call = event.data.tool_call || {};
      const error = event.data.error || call.error || {};
      toolLines.push(`- ${call.tool_name || "tool"} 失败 · ${error.error_code || "ERROR"}：${error.message || "工具调用失败"}`);
      render();
      setStatus("工具失败", "error");
    }
    if (event.type === "model_delta") {
      if (!finalAnswerReceived) {
        answer += event.data.content || "";
        render();
      }
    }
    if (event.type === "final_answer" && !answer) {
      finalAnswerReceived = true;
      answer = event.data.content || "";
      render();
    } else if (event.type === "final_answer") {
      finalAnswerReceived = true;
    }
    if (event.type === "metrics") {
      elapsedMs = Number(event.data.duration_ms ?? event.data.elapsedMs ?? elapsedMs);
      assistant.meta.textContent = `助手 · ${formatTime()} · Agent · ${elapsedMs} ms`;
    }
    if (event.type === "done") {
      setStatus(event.data.status === "FAILED" ? "失败" : "完成", event.data.status === "FAILED" ? "error" : "ok");
    }
  };

  const postStream = (lastId = null) => fetch("/api/agents/stream", {
    method: "POST",
    headers: authHeaders({"Content-Type": "application/json"}),
    body: JSON.stringify({input: content, mode: "plan_execute", context: {city: "上海"}, sessionId: "frontend-demo", runId, lastEventId: lastId}),
    signal: controller.signal,
  });

  try {
    await consumeSse(await postStream(), applyEvent);
    return {content: answer, time: new Date()};
  } catch (error) {
    if (controller.signal.aborted) {
      setStatus("已停止", "idle");
      return {content: answer, time: new Date()};
    }
    if (lastEventId != null) {
      await consumeSse(await postStream(lastEventId), applyEvent);
      return {content: answer, time: new Date()};
    }
    throw error;
  } finally {
    stopStreamButton.hidden = true;
    activeStream = null;
  }
}

function formatToolPayload(value) {
  if (value == null) return "{}";
  const text = typeof value === "string" ? value : JSON.stringify(value);
  return text.length > 180 ? `${text.slice(0, 180)}...` : text;
}

document.querySelectorAll(".nav").forEach((button) => {
  button.addEventListener("click", () => {
    const view = button.dataset.view;
    document.querySelectorAll(".nav").forEach((item) => item.classList.toggle("active", item === button));
    document.querySelectorAll(".panel").forEach((panel) => panel.classList.toggle("active", panel.dataset.panel === view));
    document.querySelector(".workspace").dataset.view = view;
    title.textContent = titles[view];
    setStatus("Ready", "idle");
    if (view === "knowledge") {
      loadDocuments().catch((error) => {
        documentList.innerHTML = `<div class="empty-state">加载失败：${escapeHtml(error.message)}</div>`;
      });
    }
    if (view === "prompt") {
      loadPrompts().catch((error) => {
        promptOutput.textContent = `加载失败：${error.message}`;
      });
    }
    if (view === "evaluation") {
      loadEvaluation().catch((error) => {
        evalOutput.textContent = `加载失败：${error.message}`;
      });
    }
    if (view === "memory") {
      loadMemory().catch((error) => {
        memoryList.innerHTML = `<div class="empty-state">加载失败：${escapeHtml(error.message)}</div>`;
      });
    }
  });
});

const promptList = document.querySelector("#prompt-list");
const promptOutput = document.querySelector("#prompt-output");
const promptVersionContent = document.querySelector("#prompt-version-content");
let selectedPromptId = null;

function renderPrompts(templates = []) {
  if (!templates.length) {
    promptList.innerHTML = '<div class="empty-state">暂无 Prompt 模板</div>';
    selectedPromptId = null;
    return;
  }
  if (!selectedPromptId) selectedPromptId = templates[0].templateId;
  promptList.innerHTML = templates.map((template) => `
    <article class="document-item ${template.templateId === selectedPromptId ? "selected" : ""}" data-prompt-id="${escapeHtml(template.templateId)}">
      <div class="document-main">
        <strong>${escapeHtml(template.name)}</strong>
        <span>${escapeHtml(template.scene)} · ${escapeHtml(template.status)} · ${formatTime(template.updateTime)}</span>
      </div>
    </article>
  `).join("");
}

async function loadPrompts() {
  const templates = await requestJson("/api/prompts/templates", {headers: {}});
  renderPrompts(templates);
}

async function showPromptDetail(templateId) {
  const [detail, logs] = await Promise.all([
    requestJson(`/api/prompts/templates/${encodeURIComponent(templateId)}`, {headers: {}}),
    requestJson(`/api/prompts/call-logs?templateId=${encodeURIComponent(templateId)}`, {headers: {}}),
  ]);
  const rendered = await requestJson("/api/prompts/render-preview", {
    method: "POST",
    body: JSON.stringify({
      templateId,
      caller: "frontend-preview",
      variables: {question: "电话是多少？", sources: "电话：13800000000"},
    }),
  });
  promptOutput.innerHTML = `
    <div class="answer-content">${escapeHtml(rendered.renderedPrompt)}</div>
    <div class="source-list">
      ${detail.versions.map((version) => `
        <article class="source-item version-item">
          <div class="section-head">
            <strong>${version.versionId === detail.template.activeVersionId ? "当前版本" : "历史版本"} #${version.versionNo}</strong>
            ${version.versionId === detail.template.activeVersionId ? "<span>ACTIVE</span>" : `<button class="secondary-button" type="button" data-activate-version="${escapeHtml(version.versionId)}">启用/回滚</button>`}
          </div>
          <p>${escapeHtml(version.content || "")}</p>
        </article>
      `).join("")}
      ${logs.map((log) => `
        <article class="source-item">
          <strong>${escapeHtml(log.caller || "unknown")}</strong>
          <span>${log.success ? "success" : "failed"} · ${log.latencyMs} ms · ${formatTime(log.createTime)}</span>
        </article>
      `).join("")}
    </div>
  `;
}

promptList.addEventListener("click", async (event) => {
  const item = event.target.closest("[data-prompt-id]");
  if (!item) return;
  selectedPromptId = item.dataset.promptId;
  await loadPrompts();
  await showPromptDetail(selectedPromptId);
});

document.querySelector("#refresh-prompts").addEventListener("click", async () => {
  setStatus("刷新中", "busy");
  try {
    await loadPrompts();
    setStatus("完成", "ok");
  } catch (error) {
    promptOutput.textContent = `刷新失败：${error.message}`;
    setStatus("失败", "error");
  }
});

document.querySelector("#prompt-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  setStatus("保存中", "busy");
  try {
    const template = await requestJson("/api/prompts/templates", {
      method: "POST",
      body: JSON.stringify({
        scene: document.querySelector("#prompt-scene").value,
        name: document.querySelector("#prompt-name").value.trim(),
        content: document.querySelector("#prompt-content").value,
        variables: ["question", "sources"],
      }),
    });
    selectedPromptId = template.templateId;
    await loadPrompts();
    await showPromptDetail(selectedPromptId);
    setStatus("已保存", "ok");
  } catch (error) {
    promptOutput.textContent = `保存失败：${error.message}`;
    setStatus("失败", "error");
  }
});

document.querySelector("#prompt-version-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  if (!selectedPromptId) {
    promptOutput.textContent = "请先选择一个 Prompt 模板。";
    return;
  }
  setStatus("新增版本中", "busy");
  try {
    await requestJson(`/api/prompts/templates/${encodeURIComponent(selectedPromptId)}/versions`, {
      method: "POST",
      body: JSON.stringify({
        content: promptVersionContent.value,
        variables: ["question", "sources"],
      }),
    });
    await showPromptDetail(selectedPromptId);
    setStatus("已新增版本", "ok");
  } catch (error) {
    promptOutput.textContent = `新增版本失败：${error.message}`;
    setStatus("失败", "error");
  }
});

async function updatePromptEnabled(enabled) {
  if (!selectedPromptId) {
    promptOutput.textContent = "请先选择一个 Prompt 模板。";
    return;
  }
  setStatus(enabled ? "启用中" : "禁用中", "busy");
  try {
    await requestJson(`/api/prompts/templates/${encodeURIComponent(selectedPromptId)}/${enabled ? "enable" : "disable"}`, {method: "POST"});
    await loadPrompts();
    await showPromptDetail(selectedPromptId);
    setStatus(enabled ? "已启用" : "已禁用", "ok");
  } catch (error) {
    promptOutput.textContent = `${enabled ? "启用" : "禁用"}失败：${error.message}`;
    setStatus("失败", "error");
  }
}

document.querySelector("#enable-prompt").addEventListener("click", () => updatePromptEnabled(true));
document.querySelector("#disable-prompt").addEventListener("click", () => updatePromptEnabled(false));

promptOutput.addEventListener("click", async (event) => {
  const button = event.target.closest("[data-activate-version]");
  if (!button || !selectedPromptId) return;
  setStatus("切换版本中", "busy");
  try {
    await requestJson(`/api/prompts/templates/${encodeURIComponent(selectedPromptId)}/versions/${encodeURIComponent(button.dataset.activateVersion)}/rollback`, {method: "POST"});
    await loadPrompts();
    await showPromptDetail(selectedPromptId);
    setStatus("已切换版本", "ok");
  } catch (error) {
    promptOutput.textContent = `切换版本失败：${error.message}`;
    setStatus("失败", "error");
  }
});

form.addEventListener("submit", async (event) => {
  event.preventDefault();
  const content = input.value.trim();
  if (!content) return;
  input.value = "";
  addMessage("user", content);
  setStatus("请求中", "busy");
  try {
    if (mode.value === "agent") {
      await runAgent(content);
      setStatus("完成", "ok");
    } else {
      await streamChat(content);
    }
  } catch (error) {
    addMessage("assistant", `请求失败：${error.message}`);
    setStatus("失败", "error");
  }
});

stopStreamButton.addEventListener("click", async () => {
  if (!activeStream) return;
  const {kind, streamId, controller} = activeStream;
  controller.abort();
  stopStreamButton.hidden = true;
  setStatus("停止中", "busy");
  try {
    const url = kind === "agent"
      ? `/api/agents/stream/${encodeURIComponent(streamId)}/cancel`
      : `/api/chat/stream/${encodeURIComponent(streamId)}/cancel`;
    await requestJson(url, {method: "POST"});
  } catch (error) {
    setStatus(`停止失败：${error.message}`, "error");
  }
});

const knowledgeFile = document.querySelector("#knowledge-file");
const selectedFile = document.querySelector("#selected-file");
const documentList = document.querySelector("#document-list");
const knowledgeOutput = document.querySelector("#knowledge-output");

function renderDocuments(documents = []) {
  if (!documents.length) {
    documentList.innerHTML = '<div class="empty-state">暂无导入文档</div>';
    return;
  }
  documentList.innerHTML = documents
    .map((doc) => `
      <article class="document-item">
        <div class="document-main">
          <strong>${escapeHtml(doc.name)}</strong>
          <span>${escapeHtml(doc.contentType)} · ${doc.chunkCount} 个切片 · ${formatTime(doc.createTime)}</span>
        </div>
        <button class="icon-button danger-button" type="button" data-delete-document="${escapeHtml(doc.documentId)}" title="删除文档和向量" aria-label="删除 ${escapeHtml(doc.name)}">删除</button>
      </article>
    `)
    .join("");
}

function renderAnswer(data) {
  const sources = data.sources || [];
  knowledgeOutput.innerHTML = `
    <div class="answer-content">${escapeHtml(data.answer || "未返回回答")}</div>
    <div class="source-list">
      ${sources
        .map((source) => `
          <article class="source-item">
            <strong>${escapeHtml(source.source)} #${source.chunkIndex}</strong>
            <span>score ${Number(source.score || 0).toFixed(3)}</span>
            <p>${escapeHtml(source.content)}</p>
          </article>
        `)
        .join("")}
    </div>
  `;
}

async function loadDocuments() {
  const documents = await requestJson("/api/rag/documents", {headers: {}});
  renderDocuments(documents);
}

documentList.addEventListener("click", async (event) => {
  const button = event.target.closest("[data-delete-document]");
  if (!button) return;
  const documentId = button.dataset.deleteDocument;
  const name = button.closest(".document-item")?.querySelector("strong")?.textContent || "该文档";
  if (!window.confirm(`确认删除 ${name}？对应知识库向量也会同步删除。`)) {
    return;
  }
  button.disabled = true;
  setStatus("删除中", "busy");
  try {
    const data = await requestJson(`/api/rag/documents/${encodeURIComponent(documentId)}`, {method: "DELETE"});
    knowledgeOutput.textContent = `已删除：${data.name}，清理 ${data.deletedChunks} 个切片。`;
    await loadDocuments();
    setStatus("已删除", "ok");
  } catch (error) {
    button.disabled = false;
    knowledgeOutput.textContent = `删除失败：${error.message}`;
    setStatus("失败", "error");
  }
});

knowledgeFile.addEventListener("change", () => {
  const file = knowledgeFile.files?.[0];
  selectedFile.textContent = file ? `${file.name} · ${formatBytes(file.size)}` : "未选择文件";
});

document.querySelector("#refresh-docs").addEventListener("click", async () => {
  setStatus("刷新中", "busy");
  try {
    await loadDocuments();
    setStatus("完成", "ok");
  } catch (error) {
    documentList.innerHTML = `<div class="empty-state">加载失败：${escapeHtml(error.message)}</div>`;
    setStatus("失败", "error");
  }
});

document.querySelector("#knowledge-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const file = knowledgeFile.files?.[0];
  if (!file) {
    knowledgeOutput.textContent = "请先选择 PDF、DOCX、TXT 或 Markdown 文件。";
    return;
  }
  setStatus("导入中", "busy");
  try {
    const body = new FormData();
    body.append("file", file);
    const response = await fetch("/api/rag/documents/upload", {method: "POST", headers: authHeaders(), body});
    const payload = await response.json();
    if (!response.ok || payload?.code !== 0) {
      throw new Error(payload?.message || `HTTP ${response.status}`);
    }
    knowledgeOutput.textContent = `已导入：${payload.data.name}，生成 ${payload.data.chunkCount} 个切片。`;
    knowledgeFile.value = "";
    selectedFile.textContent = "未选择文件";
    await loadDocuments();
    setStatus("已导入", "ok");
  } catch (error) {
    knowledgeOutput.textContent = `导入失败：${error.message}`;
    setStatus("失败", "error");
  }
});

document.querySelector("#rag-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const question = document.querySelector("#rag-question").value.trim();
  if (!question) return;
  setStatus("检索中", "busy");
  try {
    const data = await requestJson("/api/rag/query", {
      method: "POST",
      body: JSON.stringify({question, topK: 5}),
    });
    renderAnswer(data);
    setStatus("完成", "ok");
  } catch (error) {
    knowledgeOutput.textContent = `检索失败：${error.message}`;
    setStatus("失败", "error");
  }
});


const evalFile = document.querySelector("#eval-file");
const selectedEvalFile = document.querySelector("#selected-eval-file");
const evalDatasetList = document.querySelector("#eval-dataset-list");
const evalRunList = document.querySelector("#eval-run-list");
const evalOutput = document.querySelector("#eval-output");
const evalMetrics = document.querySelector("#eval-metrics");
const evalRunStatus = document.querySelector("#eval-run-status");
const evalQuestionForm = document.querySelector("#eval-question-form");
const evalQuestionId = document.querySelector("#eval-question-id");
const evalQuestionText = document.querySelector("#eval-question-text");
const evalQuestionAnswer = document.querySelector("#eval-question-answer");
const evalQuestionChunks = document.querySelector("#eval-question-chunks");
const evalQuestionKeywords = document.querySelector("#eval-question-keywords");
const deleteEvalQuestionButton = document.querySelector("#delete-eval-question");
let selectedEvalDatasetId = null;
let selectedEvalRunId = null;
let currentEvalQuestions = [];

function renderEvalDatasets(datasets = []) {
  if (!datasets.length) {
    evalDatasetList.innerHTML = '<div class="empty-state">暂无评测集</div>';
    selectedEvalDatasetId = null;
    return;
  }
  if (!selectedEvalDatasetId) selectedEvalDatasetId = datasets[0].datasetId;
  evalDatasetList.innerHTML = datasets.map((dataset) => `
    <article class="document-item ${dataset.datasetId === selectedEvalDatasetId ? "selected" : ""}" data-eval-dataset="${escapeHtml(dataset.datasetId)}">
      <div class="document-main">
        <strong>${escapeHtml(dataset.name)}</strong>
        <span>${dataset.questionCount} 个问题 · ${escapeHtml(dataset.kbId)} · ${formatTime(dataset.createTime)}</span>
      </div>
    </article>
  `).join("");
}

function renderEvalRuns(runs = []) {
  if (!runs.length) {
    evalRunList.innerHTML = '<div class="empty-state">暂无评测运行</div>';
    selectedEvalRunId = null;
    return;
  }
  evalRunList.innerHTML = runs.map((run) => `
    <article class="document-item ${run.runId === selectedEvalRunId ? "selected" : ""}" data-eval-run="${escapeHtml(run.runId)}">
      <div class="document-main">
        <strong>${escapeHtml(run.name)}</strong>
        <span>${escapeHtml(run.status)} · ${run.metrics?.passed ? "达标" : "未达标"} · hit ${formatMetric(run.metrics?.hitRateAtK)} · faithful ${formatMetric(run.metrics?.faithfulness)}</span>
      </div>
    </article>
  `).join("");
}

function formatMetric(value) {
  return Number(value || 0).toFixed(3);
}

function renderEvalMetrics(run = null) {
  if (!run) {
    evalRunStatus.textContent = "未选择运行";
    evalMetrics.innerHTML = "";
    return;
  }
  const metrics = run.metrics || {};
  evalRunStatus.textContent = `${run.status} · ${formatTime(run.endTime || run.startTime || run.createTime)}`;
  const entries = [
    ["Total", metrics.total],
    ["Hit Rate", metrics.hitRateAtK],
    ["Recall@K", metrics.recallAtK],
    ["MRR", metrics.mrr],
    ["Ctx Precision", metrics.contextPrecision],
    ["Ctx Recall", metrics.contextRecall],
    ["Answer Rel", metrics.answerRelevancy],
    ["Faithfulness", metrics.faithfulness],
    ["Hallucination", metrics.hallucinationRate],
    ["Refusal", metrics.refusalRate],
    ["Passed", metrics.passed ? 1 : 0],
    ["Sample Warn", metrics.sampleSizeWarning ? 1 : 0],
  ];
  evalMetrics.innerHTML = entries.map(([label, value]) => `
    <div class="metric-item">
      <span>${escapeHtml(label)}</span>
      <strong>${label === "Total" ? Number(value || 0) : (label === "Passed" || label === "Sample Warn") ? (value ? "YES" : "NO") : formatMetric(value)}</strong>
    </div>
  `).join("");
}

function renderEvalRunSummary(run, items = [], extra = "") {
  const metrics = run.metrics || {};
  const diagnosis = metrics.diagnosis || [];
  const failures = metrics.failureReasons || [];
  const thresholds = metrics.thresholds || {};
  const thresholdText = Object.entries(thresholds).map(([key, value]) => `${key} >= ${formatMetric(value)}`).join(" / ");
  evalOutput.innerHTML = `
    <article class="source-item">
      <strong>${metrics.passed ? "评测达标" : "评测未达标"} · ${escapeHtml(run.name || run.runId)}</strong>
      <span>strategy ${escapeHtml(metrics.strategyVersion || "rag-eval-v1")} · total ${Number(metrics.total || 0)}</span>
      ${metrics.sampleSizeWarning ? "<p>样本数少于 50 条，当前结果仅作为调试参考。</p>" : ""}
      ${thresholdText ? `<p>阈值：${escapeHtml(thresholdText)}</p>` : ""}
      <p>${escapeHtml(diagnosis.length ? diagnosis.join(" / ") : "暂无诊断问题。")}</p>
      ${failures.length ? `<p>${escapeHtml(failures.join("；"))}</p>` : ""}
    </article>
    ${extra}
    ${items.map((item) => `
      <article class="source-item">
        <strong>${escapeHtml(item.question)}</strong>
        <span>hit ${item.hit ? "Y" : "N"} · rank ${item.firstRank || "-"} · precision ${formatMetric(item.contextPrecision)} · recall ${formatMetric(item.contextRecall)} · relevancy ${formatMetric(item.answerRelevancy)} · faith ${formatMetric(item.faithfulness)}</span>
        <p>${escapeHtml(item.answer || "")}</p>
      </article>
    `).join("")}
  `;
}

function renderEvalQuestions(questions = []) {
  renderEvalMetrics(null);
  currentEvalQuestions = questions;
  if (!questions.length) {
    evalOutput.textContent = "该评测集暂无问题。";
    return;
  }
  evalOutput.innerHTML = questions.map((question) => `
    <article class="source-item" data-eval-question="${escapeHtml(question.questionId || "")}">
      <strong>${escapeHtml(question.question)}</strong>
      <span>${escapeHtml(question.category || "未分类")} · expected chunks ${(question.expectedChunkIds || []).map(escapeHtml).join(", ") || "-"}</span>
      <p>${escapeHtml(question.expectedAnswer || (question.answerKeywords || []).join(", ") || "未设置 expected answer / keywords")}</p>
    </article>
  `).join("");
}

function renderEvalItems(items = []) {
  if (!items.length) {
    evalOutput.textContent = "暂无评测明细。";
    return;
  }
  evalOutput.innerHTML = items.map((item) => `
    <article class="source-item">
      <strong>${escapeHtml(item.question)}</strong>
      <span>hit ${item.hit ? "Y" : "N"} · rank ${item.firstRank || "-"} · precision ${formatMetric(item.contextPrecision)} · recall ${formatMetric(item.contextRecall)} · relevancy ${formatMetric(item.answerRelevancy)} · faith ${formatMetric(item.faithfulness)}</span>
      <p>${escapeHtml(item.answer || "")}</p>
    </article>
  `).join("");
}

function renderEvalTrend(trend) {
  const points = trend?.points || [];
  if (!points.length) {
    return '<article class="source-item"><strong>趋势</strong><p>暂无历史趋势。</p></article>';
  }
  return `
    <article class="source-item">
      <strong>最近趋势</strong>
      ${points.slice(0, 5).map((point) => {
        const metrics = point.metrics || {};
        return `<p>${escapeHtml(point.name || point.runId)} · ${point.passed ? "达标" : "未达标"} · faith ${formatMetric(metrics.faithfulness)} · rel ${formatMetric(metrics.answerRelevancy)} · ${formatTime(point.endTime || point.createTime)}</p>`;
      }).join("")}
    </article>
  `;
}

function splitList(value) {
  return String(value || "")
    .split(/[;,，；]/)
    .map((item) => item.trim())
    .filter(Boolean);
}

function resetEvalQuestionForm() {
  evalQuestionId.value = "";
  evalQuestionText.value = "";
  evalQuestionAnswer.value = "";
  evalQuestionChunks.value = "";
  evalQuestionKeywords.value = "";
  deleteEvalQuestionButton.disabled = true;
}

function fillEvalQuestionForm(question) {
  evalQuestionId.value = question.questionId || "";
  evalQuestionText.value = question.question || "";
  evalQuestionAnswer.value = question.expectedAnswer || "";
  evalQuestionChunks.value = (question.expectedChunkIds || []).join(", ");
  const keywords = [...(question.answerKeywords || [])];
  if (question.category) keywords.push(question.category);
  evalQuestionKeywords.value = keywords.join(", ");
  deleteEvalQuestionButton.disabled = !question.questionId;
}

async function loadEvalQuestions(datasetId) {
  const questions = await requestJson(`/api/rag/eval/datasets/${encodeURIComponent(datasetId)}/questions`, {headers: {}});
  renderEvalQuestions(questions);
  return questions;
}

async function loadEvaluation() {
  const [datasets, runs] = await Promise.all([
    requestJson("/api/rag/eval/datasets", {headers: {}}),
    requestJson("/api/rag/eval/runs", {headers: {}}),
  ]);
  renderEvalDatasets(datasets);
  renderEvalRuns(runs);
}

evalFile.addEventListener("change", () => {
  const file = evalFile.files?.[0];
  selectedEvalFile.textContent = file ? `${file.name} · ${formatBytes(file.size)}` : "未选择文件";
});

evalDatasetList.addEventListener("click", async (event) => {
  const item = event.target.closest("[data-eval-dataset]");
  if (!item) return;
  selectedEvalDatasetId = item.dataset.evalDataset;
  await loadEvaluation();
  resetEvalQuestionForm();
  await loadEvalQuestions(selectedEvalDatasetId);
});

evalOutput.addEventListener("click", (event) => {
  const item = event.target.closest("[data-eval-question]");
  if (!item) return;
  const question = currentEvalQuestions.find((candidate) => candidate.questionId === item.dataset.evalQuestion);
  if (question) {
    fillEvalQuestionForm(question);
  }
});

evalQuestionForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (!selectedEvalDatasetId) {
    evalOutput.textContent = "请先选择评测集。";
    return;
  }
  const text = evalQuestionText.value.trim();
  if (!text) {
    evalOutput.textContent = "问题样本不能为空。";
    return;
  }
  const keywordValues = splitList(evalQuestionKeywords.value);
  const category = keywordValues.length > 1 ? keywordValues.at(-1) : "";
  const answerKeywords = category ? keywordValues.slice(0, -1) : keywordValues;
  const payload = {
    question: text,
    expectedAnswer: evalQuestionAnswer.value.trim(),
    expectedChunkIds: splitList(evalQuestionChunks.value),
    answerKeywords,
    category,
  };
  const questionId = evalQuestionId.value.trim();
  setStatus("保存样本中", "busy");
  try {
    await requestJson(questionId
      ? `/api/rag/eval/datasets/${encodeURIComponent(selectedEvalDatasetId)}/questions/${encodeURIComponent(questionId)}`
      : `/api/rag/eval/datasets/${encodeURIComponent(selectedEvalDatasetId)}/questions`, {
      method: questionId ? "PUT" : "POST",
      body: JSON.stringify(payload),
    });
    resetEvalQuestionForm();
    await loadEvaluation();
    await loadEvalQuestions(selectedEvalDatasetId);
    setStatus("已保存", "ok");
  } catch (error) {
    evalOutput.textContent = `保存样本失败：${error.message}`;
    setStatus("失败", "error");
  }
});

document.querySelector("#reset-eval-question").addEventListener("click", resetEvalQuestionForm);

deleteEvalQuestionButton.addEventListener("click", async () => {
  const questionId = evalQuestionId.value.trim();
  if (!selectedEvalDatasetId || !questionId) return;
  setStatus("删除样本中", "busy");
  try {
    await requestJson(`/api/rag/eval/datasets/${encodeURIComponent(selectedEvalDatasetId)}/questions/${encodeURIComponent(questionId)}`, {method: "DELETE"});
    resetEvalQuestionForm();
    await loadEvaluation();
    await loadEvalQuestions(selectedEvalDatasetId);
    setStatus("已删除", "ok");
  } catch (error) {
    evalOutput.textContent = `删除样本失败：${error.message}`;
    setStatus("失败", "error");
  }
});

evalRunList.addEventListener("click", async (event) => {
  const item = event.target.closest("[data-eval-run]");
  if (!item) return;
  selectedEvalRunId = item.dataset.evalRun;
  await loadEvaluation();
  const [run, items] = await Promise.all([
    requestJson(`/api/rag/eval/runs/${encodeURIComponent(selectedEvalRunId)}`, {headers: {}}),
    requestJson(`/api/rag/eval/runs/${encodeURIComponent(selectedEvalRunId)}/items`, {headers: {}}),
  ]);
  renderEvalMetrics(run);
  renderEvalRunSummary(run, items);
});

document.querySelector("#refresh-eval").addEventListener("click", async () => {
  setStatus("刷新中", "busy");
  try {
    await loadEvaluation();
    setStatus("完成", "ok");
  } catch (error) {
    evalOutput.textContent = `刷新失败：${error.message}`;
    setStatus("失败", "error");
  }
});

document.querySelector("#eval-upload-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const file = evalFile.files?.[0];
  if (!file) {
    evalOutput.textContent = "请先选择 CSV 或 JSON 评测集文件。";
    return;
  }
  setStatus("上传中", "busy");
  try {
    const body = new FormData();
    body.append("file", file);
    body.append("name", document.querySelector("#eval-name").value.trim() || file.name);
    const response = await fetch("/api/rag/eval/datasets/upload", {method: "POST", headers: authHeaders(), body});
    const payload = await response.json();
    if (!response.ok || payload?.code !== 0) throw new Error(payload?.message || `HTTP ${response.status}`);
    selectedEvalDatasetId = payload.data.datasetId;
    evalOutput.textContent = `已上传评测集：${payload.data.name}，共 ${payload.data.questionCount} 个问题。`;
    evalFile.value = "";
    selectedEvalFile.textContent = "未选择文件";
    await loadEvaluation();
    setStatus("已上传", "ok");
  } catch (error) {
    evalOutput.textContent = `上传失败：${error.message}`;
    setStatus("失败", "error");
  }
});

async function runEvaluation(formal = false) {
  if (!selectedEvalDatasetId) {
    evalOutput.textContent = "请先选择评测集。";
    return;
  }
  setStatus(formal ? "正式评测中" : "评测中", "busy");
  try {
    const run = await requestJson("/api/rag/eval/runs", {
      method: "POST",
      body: JSON.stringify({
        datasetId: selectedEvalDatasetId,
        kbId: "default",
        name: `${formal ? "正式评测" : "评测"} ${formatTime()}`,
        vectorTopN: 20,
        keywordTopN: 20,
        finalTopK: 5,
        formal,
      }),
    });
    selectedEvalRunId = run.runId;
    await loadEvaluation();
    renderEvalMetrics(run);
    const [freshRun, items, trend] = await Promise.all([
      requestJson(`/api/rag/eval/runs/${encodeURIComponent(run.runId)}`, {headers: {}}),
      requestJson(`/api/rag/eval/runs/${encodeURIComponent(run.runId)}/items`, {headers: {}}),
      requestJson(`/api/rag/eval/trends?datasetId=${encodeURIComponent(selectedEvalDatasetId)}&limit=5`, {headers: {}}),
    ]);
    renderEvalMetrics(freshRun);
    renderEvalRunSummary(freshRun, items, renderEvalTrend(trend));
    setStatus("完成", "ok");
  } catch (error) {
    evalOutput.textContent = `评测失败：${error.message}`;
    setStatus("失败", "error");
  }
}

document.querySelector("#run-eval").addEventListener("click", () => runEvaluation(false));
document.querySelector("#run-formal-eval").addEventListener("click", () => runEvaluation(true));

document.querySelector("#compare-eval").addEventListener("click", async () => {
  setStatus("对比中", "busy");
  try {
    const runs = await requestJson("/api/rag/eval/runs", {headers: {}});
    const scoped = (selectedEvalDatasetId ? runs.filter((run) => run.datasetId === selectedEvalDatasetId) : runs)
      .filter((run) => run.status === "COMPLETED");
    if (scoped.length < 2) {
      evalOutput.textContent = "至少需要两次评测运行才能对比。";
      setStatus("缺少数据", "error");
      return;
    }
    const [right, left] = scoped;
    const comparison = await requestJson(`/api/rag/eval/runs/compare?leftRunId=${encodeURIComponent(left.runId)}&rightRunId=${encodeURIComponent(right.runId)}`, {headers: {}});
    const diffs = comparison.metricDiffs || {};
    evalOutput.innerHTML = `
      <article class="source-item">
        <strong>${comparison.degraded ? "发现退化" : "未发现退化"}</strong>
        <span>${escapeHtml(comparison.leftRunId)} → ${escapeHtml(comparison.rightRunId)}</span>
        <p>${escapeHtml((comparison.majorDegradationReasons || []).join("；") || "主要指标未退化。")}</p>
      </article>
      ${Object.entries(diffs).map(([key, value]) => `
        <article class="source-item">
          <strong>${escapeHtml(key)}</strong>
          <span>diff ${formatMetric(value)}</span>
        </article>
      `).join("")}
    `;
    setStatus("完成", "ok");
  } catch (error) {
    evalOutput.textContent = `对比失败：${error.message}`;
    setStatus("失败", "error");
  }
});

const memoryList = document.querySelector("#memory-list");
const memoryOutput = document.querySelector("#memory-output");
const memoryMetrics = document.querySelector("#memory-metrics");
const memoryWriteToggle = document.querySelector("#memory-write-toggle");
const memoryRecallToggle = document.querySelector("#memory-recall-toggle");

function renderMemoryMetrics(metrics = {}) {
  const statusCounts = metrics.statusCounts || {};
  const actionCounts = metrics.actionCounts || {};
  const entries = [
    ["Total", metrics.totalCount],
    ["ACTIVE", statusCounts.ACTIVE],
    ["DECAY", statusCounts.DECAY],
    ["EXPIRED", statusCounts.EXPIRED],
    ["DELETED", statusCounts.DELETED],
    ["Recall Hits", metrics.recallHitCount],
    ["Utilization", metrics.utilizationRate],
    ["MERGE", actionCounts.MERGE_REPLACED || actionCounts.MERGE_NEW_VERSION || actionCounts.MERGE || actionCounts.MERGE_REPLACE],
    ["CONFLICT", metrics.conflictResolvedCount || actionCounts.CONFLICT_RESOLVED],
    ["Conflict Rate", metrics.conflictRate],
    ["Expired", metrics.expiredCount],
    ["Deleted", metrics.deletedCount],
  ];
  memoryMetrics.innerHTML = entries.map(([label, value]) => `
    <div class="metric-item">
      <span>${escapeHtml(label)}</span>
      <strong>${Number(value || 0)}</strong>
    </div>
  `).join("");
}

function renderMemoryList(items = []) {
  if (!items.length) {
    memoryList.innerHTML = '<div class="empty-state">暂无长期记忆</div>';
    return;
  }
  memoryList.innerHTML = items
    .map((item) => `
      <article class="memory-item">
        <div class="memory-main">
          <strong>${escapeHtml(item.memoryType)} · #${item.memoryId}</strong>
          <p>${escapeHtml(item.content)}</p>
          <span>${escapeHtml(item.status)} · importance ${Number(item.importanceScore || 0).toFixed(2)} · confidence ${Number(item.confidenceScore || 0).toFixed(2)} · access ${Number(item.accessCount || 0)}</span>
          <span>last ${formatTime(item.lastAccessTime || item.updateTime)} · expire ${item.expireTime ? formatTime(item.expireTime) : "-"}</span>
        </div>
        <button class="icon-button" type="button" data-memory-logs="${item.memoryId}">日志</button>
        <button class="icon-button danger-button" type="button" data-delete-memory="${item.memoryId}">删除</button>
      </article>
    `)
    .join("");
}

function renderMemoryHits(items = []) {
  if (!items.length) {
    memoryOutput.textContent = "没有检索到相关长期记忆。";
    return;
  }
  memoryOutput.innerHTML = items
    .map((item) => `
      <article class="source-item">
        <strong>${escapeHtml(item.memoryType)} · #${item.memoryId}</strong>
        <span>score ${Number(item.finalScore || 0).toFixed(3)}</span>
        <p>${escapeHtml(item.content)}</p>
      </article>
    `)
    .join("");
}

async function loadMemory() {
  const [items, settings, metrics] = await Promise.all([
    requestJson("/api/memory/list", {headers: {}}),
    requestJson("/api/memory/settings", {headers: {}}),
    requestJson("/api/memory/metrics", {headers: {}}),
  ]);
  renderMemoryList(items);
  renderMemoryMetrics(metrics);
  memoryWriteToggle.checked = Boolean(settings.enableWrite);
  memoryRecallToggle.checked = Boolean(settings.enableRecall);
}

async function updateMemorySettings() {
  const settings = await requestJson("/api/memory/settings", {
    method: "POST",
    body: JSON.stringify({
      enableMemoryWrite: memoryWriteToggle.checked,
      enableMemoryRecall: memoryRecallToggle.checked,
    }),
  });
  memoryWriteToggle.checked = Boolean(settings.enableWrite);
  memoryRecallToggle.checked = Boolean(settings.enableRecall);
}

document.querySelector("#memory-save-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const content = document.querySelector("#memory-content").value.trim();
  const memoryType = document.querySelector("#memory-type").value;
  if (!content) return;
  setStatus("保存中", "busy");
  try {
    const item = await requestJson("/api/memory/save", {
      method: "POST",
      body: JSON.stringify({content, memoryType, importanceScore: 0.85, sessionId: "frontend-demo"}),
    });
    document.querySelector("#memory-content").value = "";
    memoryOutput.textContent = `已保存长期记忆 #${item.memoryId}`;
    await loadMemory();
    setStatus("已保存", "ok");
  } catch (error) {
    memoryOutput.textContent = `保存失败：${error.message}`;
    setStatus("失败", "error");
  }
});

document.querySelector("#memory-search-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const query = document.querySelector("#memory-query").value.trim();
  if (!query) return;
  setStatus("搜索中", "busy");
  try {
    const items = await requestJson("/api/memory/search", {
      method: "POST",
      body: JSON.stringify({query, topK: 5}),
    });
    renderMemoryHits(items);
    setStatus("完成", "ok");
  } catch (error) {
    memoryOutput.textContent = `搜索失败：${error.message}`;
    setStatus("失败", "error");
  }
});

memoryList.addEventListener("click", async (event) => {
  const logButton = event.target.closest("[data-memory-logs]");
  if (logButton) {
    const memoryId = logButton.dataset.memoryLogs;
    setStatus("加载日志", "busy");
    try {
      const logs = await requestJson(`/api/memory/logs?memoryId=${encodeURIComponent(memoryId)}`, {headers: {}});
      memoryOutput.innerHTML = logs.length ? logs.map((log) => `
        <article class="source-item">
          <strong>${escapeHtml(log.action)} · #${log.memoryId}</strong>
          <span>${escapeHtml(log.operator || "system")} · ${formatTime(log.createTime)}</span>
          <p>${escapeHtml(log.afterContent || log.beforeContent || "")}</p>
        </article>
      `).join("") : `<div class="empty-state">暂无记忆日志。</div>`;
      setStatus("完成", "ok");
    } catch (error) {
      memoryOutput.textContent = `日志加载失败：${error.message}`;
      setStatus("失败", "error");
    }
    return;
  }
  const button = event.target.closest("[data-delete-memory]");
  if (!button) return;
  const memoryId = button.dataset.deleteMemory;
  if (!window.confirm(`确认删除长期记忆 #${memoryId}？`)) return;
  button.disabled = true;
  setStatus("删除中", "busy");
  try {
    await requestJson(`/api/memory/${encodeURIComponent(memoryId)}`, {method: "DELETE"});
    await loadMemory();
    memoryOutput.textContent = `已删除长期记忆 #${memoryId}`;
    setStatus("已删除", "ok");
  } catch (error) {
    button.disabled = false;
    memoryOutput.textContent = `删除失败：${error.message}`;
    setStatus("失败", "error");
  }
});

document.querySelector("#refresh-memory").addEventListener("click", async () => {
  setStatus("刷新中", "busy");
  try {
    await loadMemory();
    setStatus("完成", "ok");
  } catch (error) {
    memoryList.innerHTML = `<div class="empty-state">加载失败：${escapeHtml(error.message)}</div>`;
    setStatus("失败", "error");
  }
});

document.querySelector("#clear-memory").addEventListener("click", async () => {
  if (!window.confirm("确认清空全部长期记忆？")) return;
  setStatus("清空中", "busy");
  try {
    const result = await requestJson("/api/memory/clear", {method: "POST"});
    await loadMemory();
    memoryOutput.textContent = `已清空 ${result.deletedCount} 条长期记忆。`;
    setStatus("已清空", "ok");
  } catch (error) {
    memoryOutput.textContent = `清空失败：${error.message}`;
    setStatus("失败", "error");
  }
});

document.querySelector("#run-memory-lifecycle").addEventListener("click", async () => {
  setStatus("清理中", "busy");
  try {
    const result = await requestJson("/api/memory/lifecycle/run", {method: "POST"});
    await loadMemory();
    memoryOutput.textContent = `生命周期清理完成：衰减 ${result.decayed || 0} 条，过期 ${result.expired || 0} 条。`;
    setStatus("完成", "ok");
  } catch (error) {
    memoryOutput.textContent = `生命周期清理失败：${error.message}`;
    setStatus("失败", "error");
  }
});

memoryWriteToggle.addEventListener("change", updateMemorySettings);
memoryRecallToggle.addEventListener("change", updateMemorySettings);
document.querySelector("#image-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const prompt = document.querySelector("#image-prompt").value.trim();
  if (!prompt) return;
  document.querySelector("#image-prompt").value = "";
  addImageMessage("user", prompt);
  setStatus("生成中", "busy");
  try {
    const data = await requestJson("/api/images/generate", {
      method: "POST",
      body: JSON.stringify({
        prompt,
        style: "qwen-image",
        width: 1328,
        height: 1328,
      }),
    });
    addImageMessage("assistant", "图片已生成。", data.imageUrl, data.createTime);
    setStatus("完成", "ok");
  } catch (error) {
    addImageMessage("assistant", `生成失败：${error.message}`);
    setStatus("失败", "error");
  }
});

addMessage("assistant", "本地演示台已就绪。对话、知识库和文生图都可以通过左侧切换使用。");
addImageMessage("assistant", "输入一句图片描述，我会调用后端文生图大模型返回图片。");
