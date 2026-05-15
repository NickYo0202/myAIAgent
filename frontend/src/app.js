const titles = {
  chat: "对话与 Agent 执行台",
  knowledge: "知识库检索",
  image: "文生图任务",
};

const messages = document.querySelector("#messages");
const imageMessages = document.querySelector("#image-messages");
const form = document.querySelector("#composer");
const input = document.querySelector("#input");
const mode = document.querySelector("#mode");
const title = document.querySelector("#view-title");
const status = document.querySelector("#service-status");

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
  const response = await fetch(url, {
    headers: {"Content-Type": "application/json", ...(options.headers || {})},
    ...options,
  });
  const text = await response.text();
  const payload = text ? JSON.parse(text) : null;
  if (!response.ok || payload?.code !== 0) {
    throw new Error(payload?.message || `HTTP ${response.status}`);
  }
  return payload.data;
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

async function runAgent(content) {
  return requestJson("/api/agents/execute", {
    method: "POST",
    body: JSON.stringify({input: content, mode: "plan_execute", context: {city: "上海"}}),
  }).then((data) => ({content: data.final_answer, time: new Date()}));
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
  });
});

form.addEventListener("submit", async (event) => {
  event.preventDefault();
  const content = input.value.trim();
  if (!content) return;
  input.value = "";
  addMessage("user", content);
  setStatus("请求中", "busy");
  try {
    const answer = mode.value === "agent" ? await runAgent(content) : await sendChat(content);
    addMessage("assistant", answer.content, answer.time);
    setStatus("完成", "ok");
  } catch (error) {
    addMessage("assistant", `请求失败：${error.message}`);
    setStatus("失败", "error");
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
    const response = await fetch("/api/rag/documents/upload", {method: "POST", body});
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
