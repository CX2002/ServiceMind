import {initOperations} from "./operations.js";
import {initTickets} from "./tickets.js";
import {json, request, startAccount} from "./account.js";
import {selectAdministration, startAdministration} from "./administration.js";

const byId = id => document.getElementById(id);
const askForm = byId("ask-form");
const uploadForm = byId("upload-form");
const uploadDialog = byId("upload-dialog");
const deleteDialog = byId("delete-document-dialog");
const strategyDialog = byId("strategy-dialog");
const strategyForm = byId("strategy-form");
const newStrategy = byId("new-strategy");
const chunksDialog = byId("chunks-dialog");
const productSelect = byId("question-product");
const questionField = byId("question");
const CHUNKS_PER_PAGE = 20;
const conversationDate = new Intl.DateTimeFormat("zh-CN", {
  month: "numeric", day: "numeric", hour: "2-digit", minute: "2-digit",
});
const strategies = {
  structured: {label: "文档结构", hint: "保留标题及页码，优先沿段落和句子边界切分。适合带章节的手册。"},
  fixed: {label: "固定长度", hint: "在页或章节内按 Token 长度切分，每块最多 450 tokens。"},
  recursive: {label: "递归字符", hint: "优先在空行分块，其次尝试换行、句末标点和空白字符。"},
  semantic: {label: "语义切分", hint: "用本地 Embedding 比较相邻句子，在主题变化处拆分。导入耗时可能更长。"},
  "parent-child": {label: "父子分块", hint: "用约 170 tokens 的子块检索，命中后用对应的父块提供完整上下文。"},
};

let documents = [];
let libraries = [];
let selectedLibrary = "";
const scopeSelect = byId("library-select");
const editor = byId("library-dialog");

function members(id) {
  if (!id) return documents;
  const ids = new Set(libraries.find(lib => String(lib.id) === id)?.documents ?? []);
  return documents.filter(doc => ids.has(doc.documentId));
}

function drawCollections() {
  byId("library-create").hidden = !identity?.admin;
  const cards = byId("library-cards");
  cards.replaceChildren();
  for (const lib of [{id:"", name:"全部资料"}, ...libraries]) {
    const id = String(lib.id);
    const docs = members(id);
    const card = element("div", "", "library-card");
    const choose = button("", "library-choice", () => {
      selectedLibrary = id;
      drawCollections();
      renderDocuments();
    });
    choose.setAttribute("aria-pressed", String(selectedLibrary === id));
    choose.append(element("strong", lib.name), element("span",
      docs.length + " 份资料 · " + docs.reduce((n, d) => n + d.chunkCount, 0) + " 个分块"));
    card.append(choose);
    if (id && identity?.admin) {
      const edit = button("编辑", "text-button", () => editCollection(lib));
      edit.setAttribute("aria-label","编辑知识库 " + lib.name);
      card.append(edit);
    }
    cards.append(card);
  }
}

function editCollection(lib) {
  byId("library-editor-title").textContent = lib ? "编辑知识库" : "新建知识库";
  editor.dataset.id = lib?.id ?? "";
  byId("library-name").value = lib?.name ?? "";
  const fields = byId("library-members");
  fields.replaceChildren(element("legend", "关联资料"));
  if (!documents.length) fields.append(element("p", "可先建空库，上传资料后再编辑。"));
  for (const doc of documents) {
    const label = element("label");
    const check = document.createElement("input");
    check.type = "checkbox";
    check.name = "documents";
    check.value = doc.documentId;
    check.checked = lib?.documents.includes(doc.documentId) ?? false;
    label.append(check, element("span", doc.filename + " · " + productLabel(doc.product)));
    fields.append(label);
  }
  showStatus(byId("library-message"));
  editor.showModal();
}
byId("library-create").onclick = () => editCollection(null);
byId("library-close").onclick = () => editor.close();
byId("library-form").onsubmit = async event => {
  event.preventDefault();
  const form = event.currentTarget;
  const revision = workspaceRevision;
  const submit = form.querySelector("button");
  submit.disabled = true;
  try {
    const saved = await api("/admin/libraries", json("POST", {
      id: Number(editor.dataset.id) || null, name: byId("library-name").value.trim(),
      documents: new FormData(form).getAll("documents")
    }));
    if (revision !== workspaceRevision) return;
    selectedLibrary = String(saved.id);
    editor.close();
    await loadDocuments();
    showNotice("已保存知识库「" + saved.name + "」");
  } catch (error) {
    showStatus(byId("library-message"), error.message, true);
  } finally {
    submit.disabled = false;
  }
};
scopeSelect.onchange = () => {
  const draft = questionField.value;
  resetConversation();
  questionField.value = draft;
  renderLibrary();
  showNotice("已切换检索范围，将从新对话开始。");
};
let libraryState = "loading";
let documentRequest = 0;
let chunkRequest = 0;
let uploading = false;
let deleting = false;
let documentToDelete;
let documentToRebuild;
let rebuilding = false;
let asking = false;
let conversation = null;
let conversations = [];
let conversationSelection = 0;
let historyRequest = 0;
let loadingConversation = false;
let shownChunks = [];
let selectedChunk = "";
let chunkPage = 0;
let noticeTimer;
let identity;
let workspaceRevision = 0;

function element(tag, text = "", className = "") {
  const node = document.createElement(tag);
  node.textContent = text;
  node.className = className;
  return node;
}

function button(label, className, action) {
  const node = element("button", label, className);
  node.type = "button";
  node.addEventListener("click", action);
  return node;
}

function showStatus(node, message = "", error = false) {
  node.textContent = message;
  node.classList.toggle("error", error);
}

function showNotice(message) {
  const node = byId("notice");
  node.hidden = false;
  node.textContent = message;
  clearTimeout(noticeTimer);
  noticeTimer = setTimeout(() => { node.hidden = true; }, 5500);
}

const api = (path, options) => request(`/api${path}`, options);

const operations = initOperations({byId, api, button, element, showNotice, loadDocuments, libraries: () => libraries});
const tickets = initTickets({byId, api, button, element, showNotice, operations});

function updateView() {
  const requested = location.hash.slice(1);
  const titles = {operations: "运营看板", tickets: "售后工单", ask: "知识问答", documents: "资料中心", profile: "个人中心",
    users: "用户管理", logs: "日志管理", terms: "敏感词管理", topics: "热词管理"};
  const section = requested === "admin" ? "users" : requested;
  const adminSection = identity?.admin && ["users", "logs", "terms", "topics"].includes(section);
  const current = identity?.admin && section === "operations" ? section : adminSection ? section : (["documents", "profile", "tickets"].includes(requested) ? requested : "ask");
  const view = adminSection ? "admin" : current;
  for (const name of ["ask", "documents", "profile", "admin", "tickets", "operations"]) byId(`${name}-view`).hidden = view !== name;
  byId("breadcrumb").textContent = adminSection ? `系统管理 / ${titles[current]}` : titles[current];
  for (const link of document.querySelectorAll(".nav [data-view]")) {
    if (link.dataset.view === current) {
      link.setAttribute("aria-current", "page");
    } else {
      link.removeAttribute("aria-current");
    }
  }
  if (view === "operations") operations.load();
  if (view === "tickets" && identity?.username) tickets.load();
  if (adminSection) selectAdministration(section);
}

async function loadHotTopics() {
  if (!identity?.username) return;
  const active = workspaceRevision;
  try {
    const topics = await api("/hot-topics");
    if (active !== workspaceRevision) return;
    byId("hot-questions").replaceChildren(...topics.map(topic => button(topic.question, "suggestion", () => {
      questionField.value = topic.question;
      questionField.focus();
    })));
    showStarter();
  } catch {
    if (active === workspaceRevision) showStarter();
  }
}

function swapWorkspace(event) {
  identity = event.detail;
  clearTimeout(noticeTimer);
  byId("notice").hidden = true;
  byId("notice").textContent = "";
  operations.reset();
  tickets.reset(identity);
  byId("profile-name").textContent = identity?.username ?? "";
  byId("profile-role").textContent = identity?.username ? (identity.admin ? "管理员" : "普通用户") : "";
  workspaceRevision++;
  documentRequest++;
  chunkRequest++;
  documents = [];
  libraries = [];
  selectedLibrary = "";
  scopeSelect.value = "";
  editor.close();
  libraryState = "loading";
  byId("hot-questions").replaceChildren();
  historyRequest++;
  conversations = [];
  byId("history-filter").value = "";
  showStatus(byId("history-status"));
  byId("retry-history").hidden = true;
  resetConversation();
  byId("document-search").value = "";
  uploadForm.reset();
  for (const dialog of [uploadDialog, chunksDialog, deleteDialog, strategyDialog]) if (dialog.open) dialog.close();
  byId("chunks-list").replaceChildren();
  uploading = false;
  deleting = false;
  documentToDelete = undefined;
  documentToRebuild = undefined;
  rebuilding = false;
  strategyForm.reset();
  setUploadControls(false);
  setDeleteControls(false);
  setStrategyControls(false);
  renderLibrary();
  updateView();
  if (identity?.username) {
    loadDocuments();
    loadHotTopics();
    loadConversations();
  }
}

function productLabel(product) {
  return product ? product.toUpperCase() : "未标注";
}

function strategyLabel(key) {
  return (strategies[key] ?? strategies.structured).label;
}

function showStrategyHint() {
  byId("strategy-hint").textContent = strategies[byId("chunk-strategy").value].hint;
}

function renderLibrary() {
  drawCollections();
  const current = scopeSelect.value;
  scopeSelect.replaceChildren(new Option("全部资料", ""), ...libraries.map(lib => new Option(lib.name, String(lib.id))));
  if (current && !libraries.some(lib => String(lib.id) === current)) scopeSelect.add(new Option("原知识库不可用", current));
  scopeSelect.value = current;
  const scoped = members(current);
  byId("library-size").textContent = scoped.length + " 份资料";
  const recent = byId("recent-docs");
  recent.replaceChildren();
  const librarySummary = byId("library-summary");
  if (libraryState === "loading") {
    librarySummary.textContent = "正在加载资料…";
  } else if (libraryState === "error") {
    librarySummary.textContent = "资料列表加载失败。";
    const item = element("li");
    item.append(button("重新加载", "text-button", loadDocuments));
    recent.append(item);
  } else if (!scoped.length) {
    librarySummary.textContent = current ? "此知识库尚未关联资料。" : identity?.admin ? "暂无已入库资料。上传售后文档后即可提问。" : "暂无已入库资料。";
  } else {
    const total = scoped.reduce((sum, doc) => sum + doc.chunkCount, 0);
    librarySummary.textContent = `${scoped.length} 份资料 · ${total} 个分块`;
    for (const doc of scoped.slice(0, 4)) {
      const item = element("li");
      const open = button("", "recent-doc", () => openChunks(doc.documentId, doc.filename));
      open.append(element("strong", doc.filename),
        element("span", `${productLabel(doc.product)} · ${strategyLabel(doc.strategy)} · ${doc.chunkCount} 个检索块`));
      item.append(open);
      recent.append(item);
    }
  }

  const previous = productSelect.value;
  const products = [...new Set(scoped.map(doc => doc.product).filter(Boolean))].sort();
  productSelect.replaceChildren(new Option("自动识别", ""), ...products.map(product => new Option(productLabel(product), product)));
  if (products.includes(previous)) {
    productSelect.value = previous;
  }
  renderSuggestions(scoped);
  renderDocuments();
}

function renderDocuments() {
  const term = byId("document-search").value.trim().toLowerCase();
  const matches = members(selectedLibrary).filter(doc => doc.filename.toLowerCase().includes(term) || doc.product.includes(term));
  const rows = byId("document-rows");
  rows.replaceChildren();
  for (const doc of matches) {
    const row = element("tr");
    const action = element("td");
    action.className = "row-actions";
    const open = button("查看分块", "text-button", () => openChunks(doc.documentId, doc.filename));
    open.setAttribute("aria-label", `查看分块：${doc.filename}`);
    action.append(open);
    if (identity?.admin) {
      const change = button("更改分块策略", "text-button", () => openStrategy(doc));
      change.setAttribute("aria-label", `更改分块策略：${doc.filename}`);
      const remove = button("删除", "text-button danger-text", () => openDelete(doc));
      remove.setAttribute("aria-label", `删除资料：${doc.filename}`);
      action.append(change, remove);
    }
    row.append(element("td", doc.filename), element("td", productLabel(doc.product)),
      element("td", strategyLabel(doc.strategy)), element("td", String(doc.chunkCount)), action);
    rows.append(row);
  }
  byId("document-count").textContent = libraryState === "ready" ? `${matches.length} 份` : "";
  byId("table-scroll").hidden = !matches.length;
  byId("retry-documents").hidden = libraryState !== "error";
  const messages = {loading: "正在加载资料…", error: "暂时无法读取资料列表，请重新加载。"};
  byId("documents-status").textContent = messages[libraryState]
    ?? (matches.length ? "" : term ? "没有找到符合条件的资料。"
      : selectedLibrary ? "当前知识库尚未关联资料。" : identity?.admin ? "暂无资料。使用右上角的上传按钮导入文档。" : "暂无已入库资料。");
}

async function loadDocuments() {
  const request = ++documentRequest;
  libraryState = "loading";
  renderDocuments();
  try {
    const [result, groups] = await Promise.all([api("/documents"), api("/libraries")]);
    if (request === documentRequest) {
      documents = result;
      libraries = groups;
      libraryState = "ready";
    }
  } catch {
    if (request === documentRequest) libraryState = "error";
  } finally {
    if (request === documentRequest) renderLibrary();
  }
}

function showNewStrategyHint() {
  const strategy = strategies[newStrategy.value];
  byId("new-strategy-hint").textContent = strategy?.hint ?? "";
  byId("submit-strategy").disabled = rebuilding || !strategy;
}

function openStrategy(doc) {
  documentToRebuild = doc;
  strategyForm.reset();
  const current = doc.strategy ?? "structured";
  byId("strategy-filename").textContent = doc.filename;
  byId("current-strategy").textContent = `${productLabel(doc.product)} · 当前策略 ${strategyLabel(current)}`;
  const placeholder = new Option("请选择新策略", "");
  placeholder.disabled = true;
  newStrategy.replaceChildren(placeholder, ...Object.entries(strategies)
    .filter(([key]) => key !== current)
    .map(([key, strategy]) => new Option(strategy.label, key)));
  newStrategy.value = "";
  byId("strategy-original").hidden = doc.hasOriginal;
  byId("strategy-file").required = !doc.hasOriginal;
  showStatus(byId("strategy-status"));
  showNewStrategyHint();
  strategyDialog.showModal();
}

function closeStrategy() {
  if (!rebuilding) strategyDialog.close();
}

function setStrategyControls(disabled) {
  for (const control of strategyDialog.querySelectorAll("button, select, input")) control.disabled = disabled;
  showNewStrategyHint();
}

async function changeStrategy(event) {
  event.preventDefault();
  if (rebuilding || !documentToRebuild || !newStrategy.value) return;
  const target = documentToRebuild;
  const active = workspaceRevision;
  const status = byId("strategy-status");
  const data = new FormData(strategyForm);
  const file = byId("strategy-file").files[0];
  if (file?.size > 20 * 1024 * 1024) {
    showStatus(status, "文件超出 20 MB 上传限制。", true);
    return;
  }
  if (!file?.size) data.delete("file");
  rebuilding = true;
  setStrategyControls(true);
  showStatus(status, "正在重新分块并建立索引，请稍候…");
  try {
    const result = await api(`/documents/${encodeURIComponent(target.documentId)}/strategy`,
      {method: "POST", body: data});
    if (active !== workspaceRevision) return;
    strategyDialog.close();
    documentToRebuild = undefined;
    strategyForm.reset();
    documents = documents.map(doc => doc.documentId === target.documentId
      ? {...doc, strategy: result.strategy, chunkCount: result.chunkCount, hasOriginal: !result.alreadyIndexed || doc.hasOriginal}
      : doc);
    renderLibrary();
    showNotice(`当前分块策略为「${strategyLabel(result.strategy)}」，共 ${result.chunkCount} 个检索块。`);
    await loadDocuments();
  } catch (error) {
    if (active === workspaceRevision) showStatus(status, `更改失败。 ${error.message}`, true);
  } finally {
    if (active === workspaceRevision) {
      rebuilding = false;
      setStrategyControls(false);
    }
  }
}

function openDelete(doc) {
  documentToDelete = doc;
  byId("delete-document-name").textContent = doc.filename;
  byId("delete-document-details").textContent =
    `${productLabel(doc.product)} · ${strategyLabel(doc.strategy)} · ${doc.chunkCount} 个检索块`;
  showStatus(byId("delete-document-status"));
  deleteDialog.showModal();
}

function closeDelete() {
  if (!deleting) deleteDialog.close();
}

function setDeleteControls(disabled) {
  for (const control of deleteDialog.querySelectorAll("button")) control.disabled = disabled;
}

async function removeDocument(event) {
  event.preventDefault();
  if (deleting || !documentToDelete) return;
  const target = documentToDelete;
  const active = workspaceRevision;
  const status = byId("delete-document-status");
  deleting = true;
  setDeleteControls(true);
  showStatus(status, "正在移除资料及检索索引…");
  try {
    await api(`/documents/${encodeURIComponent(target.documentId)}`, {method: "DELETE"});
    if (active !== workspaceRevision) return;
    deleteDialog.close();
    documentToDelete = undefined;
    documents = documents.filter(doc => doc.documentId !== target.documentId);
    renderLibrary();
    showNotice("资料已删除。");
    await loadDocuments();
  } catch (error) {
    if (active === workspaceRevision) showStatus(status, `删除失败。 ${error.message}`, true);
  } finally {
    if (active === workspaceRevision) {
      deleting = false;
      setDeleteControls(false);
    }
  }
}

function openUpload() {
  showStatus(byId("upload-status"));
  showStrategyHint();
  uploadDialog.showModal();
}

function closeUpload() {
  if (!uploading) uploadDialog.close();
}

function setUploadControls(disabled) {
  for (const control of uploadDialog.querySelectorAll("button, input, select")) control.disabled = disabled;
}

async function upload(event) {
  event.preventDefault();
  if (uploading) return;
  const file = byId("file").files[0];
  const status = byId("upload-status");
  if (!file?.size) {
    showStatus(status, "请选择含有内容的文件。", true);
    return;
  }
  if (file.size > 20 * 1024 * 1024) {
    showStatus(status, "文件超出 20 MB 上传限制。", true);
    return;
  }
  const data = new FormData(uploadForm);
  const product = String(data.get("product")).trim();
  if (product && !/^[a-z0-9]+(?:[-_.][a-z0-9]+)*$/i.test(product)) {
    showStatus(status, "型号请使用字母、数字，以及段间的 -、_ 或 .。", true);
    return;
  }
  data.set("product", product);
  const active = workspaceRevision;
  uploading = true;
  setUploadControls(true);
  showStatus(status, data.get("strategy") === "semantic"
    ? "正在用本地模型计算语义并建立索引，请稍候…" : "正在解析、分块并建立索引…");
  try {
    const result = await api("/documents", {method: "POST", body: data});
    if (active !== workspaceRevision) return;
    uploadForm.reset();
    uploadDialog.close();
    location.hash = "documents";
    byId("document-search").value = "";
    const count = result.parentCount
      ? `${result.chunkCount} 个子块，${result.parentCount} 个父块` : `${result.chunkCount} 个检索块`;
    showNotice(`${result.alreadyIndexed ? "该资料已入库" : "资料已入库"}，共 ${count}。`);
    await loadDocuments();
  } catch (error) {
    if (active === workspaceRevision) showStatus(status, `上传失败。 ${error.message}`, true);
  } finally {
    if (active === workspaceRevision) {
      uploading = false;
      setUploadControls(false);
    }
  }
}

function chunkMeta(chunk) {
  const kind = chunk.parent ? "父块" : chunk.parentId ? "子块" : "分块";
  const parts = [`${kind} ${chunk.position}`];
  if (chunk.page != null) parts.push(`第 ${chunk.page} 页`);
  if (chunk.product) parts.push(productLabel(chunk.product));
  return parts.join(" · ");
}

function renderChunks(showSelected = false) {
  const list = byId("chunks-list");
  const start = chunkPage * CHUNKS_PER_PAGE;
  list.replaceChildren();
  let focused;
  for (const chunk of shownChunks.slice(start, start + CHUNKS_PER_PAGE)) {
    const isSelected = chunk.id === selectedChunk;
    const card = element("article", "", isSelected ? "chunk selected" : "chunk");
    card.append(element("h3", chunk.title || chunk.filename), element("p", chunkMeta(chunk), "meta"),
      element("p", chunk.text, "excerpt"));
    if (chunk.parentId) {
      card.append(button("查看对应父块", "text-button", () => selectChunk(chunk.parentId)));
    }
    if (isSelected) focused = card;
    list.append(card);
  }
  const total = Math.ceil(shownChunks.length / CHUNKS_PER_PAGE);
  byId("chunk-pages").hidden = total < 2;
  byId("chunk-page-label").textContent = `第 ${chunkPage + 1} / ${total} 页`;
  byId("previous-page").disabled = chunkPage === 0;
  byId("next-page").disabled = chunkPage + 1 >= total;
  byId("chunks-scroll").scrollTop = 0;
  if (showSelected && focused) focused.scrollIntoView({block: "nearest"});
}

function selectChunk(id) {
  const index = shownChunks.findIndex(chunk => chunk.id === id);
  selectedChunk = id;
  chunkPage = Math.floor(Math.max(index, 0) / CHUNKS_PER_PAGE);
  renderChunks(true);
}

async function openChunks(documentId, filename, chunkId = "") {
  const request = ++chunkRequest;
  const status = byId("chunks-status");
  byId("chunks-filename").textContent = filename;
  shownChunks = [];
  selectedChunk = chunkId;
  chunkPage = 0;
  renderChunks();
  showStatus(status, "正在读取已入库分块…");
  if (!chunksDialog.open) chunksDialog.showModal();
  try {
    const result = await api(`/documents/${encodeURIComponent(documentId)}/chunks`);
    if (request !== chunkRequest || !chunksDialog.open) return;
    shownChunks = result;
    const parents = result.filter(chunk => chunk.parent).length;
    const count = parents ? `${result.length - parents} 个子块 · ${parents} 个父块` : `${result.length} 个分块`;
    const changed = chunkId && !result.some(chunk => chunk.id === chunkId);
    showStatus(status, `${strategyLabel(result[0]?.strategy)} · ${count}${changed ? " · 原引用的分块已更新" : ""}`);
    selectChunk(chunkId);
  } catch (error) {
    if (request === chunkRequest && chunksDialog.open) showStatus(status, error.message, true);
  }
}

function citationsList(citations) {
  const container = element("section", "", "citations");
  container.append(element("h3", "参考来源"));
  for (const citation of citations) {
    const detail = element("details", "", "citation");
    detail.append(element("summary", `[${citation.ref}] ${citation.filename} · ${chunkMeta(citation)}`),
      element("p", citation.excerpt),
      button("定位到文档分块", "text-button", () => openChunks(citation.documentId, citation.filename, citation.chunkId)));
    container.append(detail);
  }
  return container;
}

function renderConversations() {
  const term = byId("history-filter").value.trim().toLowerCase();
  const items = conversations.filter(item => item.title.toLowerCase().includes(term)).map(summary => {
    const item = element("li");
    const open = button("", "recent-doc conversation-item", () => openConversation(summary));
    if (summary.id === conversation?.id) open.setAttribute("aria-current", "true");
    const title = element("strong", summary.title);
    title.title = summary.title;
    open.append(title, element("span", conversationDate.format(new Date(summary.updatedAt))));
    item.append(open);
    return item;
  });
  byId("conversation-list").replaceChildren(...items);
  byId("history-empty").hidden = !term || !conversations.length || items.length > 0;
}

async function loadConversations() {
  const request = ++historyRequest;
  const status = byId("history-status");
  byId("retry-history").hidden = true;
  if (!conversations.length) showStatus(status, "正在加载历史对话…");
  try {
    const result = await api("/conversations");
    if (request !== historyRequest) return;
    conversations = result;
    showStatus(status, conversations.length ? "" : "暂无历史对话。");
    renderConversations();
  } catch (error) {
    if (request !== historyRequest) return;
    showStatus(status, `历史对话加载失败。 ${error.message}`, true);
    byId("retry-history").hidden = false;
  }
}

function renderSuggestions(scoped) {
  const examples = [
    ["A100-故障与维护.md", "A100", "故障排查", "A100 报 E03 怎么处理？"],
    ["A100-安装与连接.md", "A100", "网络连接", "A100 可以连接 5GHz Wi-Fi 吗？"],
    ["A200-安装与故障.md", "A200", "设备信息", "A200 的序列号在哪里？"]
  ];
  const list = byId("guided-list");
  list.replaceChildren();
  for (const [file, model, label, question] of examples) {
    if (!scoped.some(doc => doc.filename === file && doc.product.toUpperCase() === model)) continue;
    if (productSelect.value && productSelect.value.toUpperCase() !== model) continue;
    const item = button("", "guide-option", () => {
      questionField.value = question;
      questionField.focus();
    });
    item.append(element("span", label), element("strong", question));
    list.append(item);
  }
  showStarter();
}

function showStarter() {
  const hot = byId("hot-questions").childElementCount > 0;
  const guided = byId("guided-list").childElementCount > 0;
  byId("hot-heading").hidden = !hot;
  byId("guided-questions").hidden = !guided;
  byId("starter").hidden = Boolean(conversation) || (!hot && !guided) || Boolean(byId("answers").childElementCount);
}

function setConversation(summary) {
  conversation = summary;
  byId("chat-title").textContent = summary?.title ?? "新对话";
  renderConversations();
}

function setAskControls() {
  const send = byId("send");
  send.disabled = asking || loadingConversation;
  send.textContent = asking ? "查询中…" : "提问";
  questionField.disabled = loadingConversation;
  scopeSelect.disabled = asking || loadingConversation;
  productSelect.disabled = loadingConversation;
}

function resetConversation(summary = null) {
  conversationSelection++;
  asking = false;
  loadingConversation = Boolean(summary);
  askForm.reset();
  renderSuggestions(members(scopeSelect.value));
  byId("answers").replaceChildren();
  showStatus(byId("ask-status"));
  setConversation(summary);
  setAskControls();
  showStarter();
}

function retrievalDetails(trace) {
  const box = element("details", "", "retrieval");
  box.append(element("summary", "检索详情 · " + trace.retrievalMs + " ms"));
  const metrics = element("div", "", "trace-metrics");
  for (const [label, count] of [["向量召回", trace.vectorCount], ["关键词召回", trace.keywordCount],
    ["融合保留", trace.rows.length], ["上下文", trace.contextCount]]) {
    const item = element("div");
    item.append(element("span", label), element("strong", String(count)));
    metrics.append(item);
  }
  box.append(metrics);
  const shifts = trace.rows.filter(row => row.rerank && row.rerank < row.fusion);
  const top = shifts.sort((a,b) => (b.fusion-b.rerank) - (a.fusion-a.rerank))[0];
  if (top) box.append(element("p", top.filename + " · #" + top.position + " 从融合第 " + top.fusion
    + " 名升至重排第 " + top.rerank + " 名", "trace-shift"));
  const scroller = element("div", "", "trace-scroll");
  const table = element("table");
  const head = table.createTHead().insertRow();
  for (const name of ["资料与分块", "向量", "关键词", "融合", "RRF", "重排", "用途"]) {
    const th = element("th", name);
    th.scope = "col";
    head.append(th);
  }
  const body = table.createTBody();
  for (const hit of trace.rows) {
    const row = body.insertRow();
    const label = hit.cited ? "已引用" : hit.contextId ? "上下文" : "候选";
    if (hit.cited) row.className = "trace-cited";
    for (const value of [hit.filename + " · #" + hit.position, hit.vector, hit.keyword,
      hit.fusion, hit.rrf.toFixed(5), hit.rerank, label]) {
      row.insertCell().textContent = value || "—";
    }
    if (hit.contextId && hit.contextId !== hit.chunkId) row.cells[6].append(" · 父块");
  }
  scroller.append(table);
  box.append(scroller, element("small", "数字为各阶段名次，— 表示未入选。RRF 为融合分值。耗时不含回答生成。"));
  return box;
}

function finishTurn(node, response, conversationId, position, saved = {}) {
  node.querySelector(".answer-text").textContent = response.answer;
  if (response.scope) node.append(element("span", "适用型号 · " + response.scope.toUpperCase(), "scope-tag"));
  if (response.options?.length) {
    const options = element("div", "", "model-options");
    for (const model of response.options) {
      options.append(button(model.toUpperCase(), "model-choice", () => {
        if (asking || loadingConversation || node !== byId("answers").lastElementChild) return;
        productSelect.value = "";
        questionField.value = model.toUpperCase();
        askForm.requestSubmit();
      }));
    }
    node.append(options);
  }
  if (response.citations.length) node.append(citationsList(response.citations));
  if (response.trace) node.append(retrievalDetails(response.trace));
  const tools = operations.feedback(conversationId, position, saved);
  node.append(tools);
  tools.append(button("转人工", "button secondary", () =>
    tickets.create(conversationId, position, node.querySelector(".question-text").textContent, response.answer)));
}

function makeTurn(question) {
  const node = element("article", "", "turn");
  node.append(element("p", question, "question-text"),
    element("p", "正在检索资料并生成回答…", "answer-text"));
  return node;
}

async function openConversation(summary, draft = "") {
  resetConversation(summary);
  const selection = conversationSelection;
  const status = byId("ask-status");
  showStatus(status, "正在读取对话…");
  try {
    const history = await api(`/conversations/${encodeURIComponent(summary.id)}`);
    if (selection !== conversationSelection) return;
    setConversation(history.summary);
    const nodes = history.turns.map((turn, index) => {
      const node = makeTurn(turn.question);
      finishTurn(node, turn.answer, history.summary.id, index + 1, turn);
      return node;
    });
    byId("answers").replaceChildren(...nodes);
    const last = history.turns.at(-1);
    const savedId = String(last?.answer.libraryId ?? "");
    if (savedId && ![...scopeSelect.options].some(o => o.value === savedId)) scopeSelect.add(new Option("正在读取知识库", savedId));
    scopeSelect.value = savedId;
    renderLibrary();
    const product = last?.product ?? "";
    productSelect.value = [...productSelect.options].some(option => option.value === product) ? product : "";
    questionField.value = draft;
    showStatus(status);
    nodes.at(-1)?.scrollIntoView({block: "nearest"});
  } catch (error) {
    if (selection !== conversationSelection) return;
    showStatus(status, `对话加载失败。 ${error.message}`, true);
  } finally {
    if (selection === conversationSelection && !status.classList.contains("error")) {
      loadingConversation = false;
      setAskControls();
    }
  }
}

async function ask(event) {
  event.preventDefault();
  const question = questionField.value.trim();
  if (asking || loadingConversation) return;
  if (!question) {
    showStatus(byId("ask-status"), "请输入你的售后问题。", true);
    return;
  }
  const active = workspaceRevision;
  const selection = conversationSelection;
  const turn = makeTurn(question);
  byId("answers").append(turn);
  showStarter();
  asking = true;
  setAskControls();
  questionField.value = "";
  showStatus(byId("ask-status"));
  turn.scrollIntoView({block: "nearest"});
  try {
    const result = await api("/conversations/messages", json("POST", {
      conversationId: conversation?.id, revision: conversation?.revision ?? 0, question, product: productSelect.value,
      libraryId: Number(scopeSelect.value) || null,
    }));
    if (active !== workspaceRevision) return;
    loadConversations();
    if (selection !== conversationSelection) {
      if (conversation?.id === result.conversation.id && !asking) {
        openConversation(result.conversation, questionField.value);
      }
      return;
    }
    setConversation(result.conversation);
    finishTurn(turn, result.turn.answer, result.conversation.id, result.conversation.revision);
    turn.scrollIntoView({block: "nearest"});
  } catch (error) {
    if (selection !== conversationSelection) return;
    if (error.status === 409 && conversation) {
      showNotice("这段对话已更新，请重新提交你的问题。");
      openConversation(conversation, questionField.value || question);
      return;
    }
    turn.remove();
    showStarter();
    showStatus(byId("ask-status"), `问答请求失败。 ${error.message}`, true);
    if (!questionField.value) questionField.value = question;
  } finally {
    if (selection === conversationSelection) {
      asking = false;
      setAskControls();
    }
  }
}

window.addEventListener("hashchange", updateView);
byId("document-search").addEventListener("input", renderDocuments);
byId("retry-documents").addEventListener("click", loadDocuments);
byId("open-upload").addEventListener("click", openUpload);
uploadDialog.querySelector(".close-button").addEventListener("click", closeUpload);
uploadDialog.querySelector(".cancel-upload").addEventListener("click", closeUpload);
uploadDialog.addEventListener("cancel", event => {
  if (uploading) event.preventDefault();
});
chunksDialog.querySelector(".close-button").addEventListener("click", () => chunksDialog.close());
byId("previous-page").addEventListener("click", () => {
  chunkPage--;
  renderChunks();
});
byId("next-page").addEventListener("click", () => {
  chunkPage++;
  renderChunks();
});
uploadForm.addEventListener("submit", upload);
byId("delete-document-form").addEventListener("submit", removeDocument);
strategyForm.addEventListener("submit", changeStrategy);
newStrategy.addEventListener("change", showNewStrategyHint);
byId("close-strategy").addEventListener("click", closeStrategy);
byId("cancel-strategy").addEventListener("click", closeStrategy);
strategyDialog.addEventListener("cancel", event => {
  if (rebuilding) event.preventDefault();
});
byId("close-delete-document").addEventListener("click", closeDelete);
byId("cancel-delete-document").addEventListener("click", closeDelete);
deleteDialog.addEventListener("cancel", event => {
  if (deleting) event.preventDefault();
});
byId("chunk-strategy").addEventListener("change", showStrategyHint);
byId("new-conversation").addEventListener("click", () => {
  resetConversation();
  questionField.focus();
});
byId("retry-history").addEventListener("click", loadConversations);
byId("history-filter").addEventListener("input", renderConversations);
productSelect.addEventListener("change", () => renderSuggestions(members(scopeSelect.value)));
questionField.addEventListener("keydown", event => {
  if (event.key === "Enter" && (event.ctrlKey || event.metaKey) && !event.isComposing && !event.repeat) {
    event.preventDefault();
    askForm.requestSubmit();
  }
});
askForm.addEventListener("submit", ask);
window.addEventListener("workspace-session", swapWorkspace);
window.addEventListener("workspace-notice", event => showNotice(event.detail));
window.addEventListener("workspace-topics-updated", loadHotTopics);
startAdministration();
startAccount();
