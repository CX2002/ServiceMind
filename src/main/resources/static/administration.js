import {json, request} from "./account.js";

const byId = id => document.getElementById(id);
const sections = {
  users: {title: "用户管理", table: "账号列表", add: "新建账号", headings: ["账号", "角色", "状态", "操作"]},
  terms: {title: "敏感词管理", table: "敏感词列表", add: "添加敏感词", headings: ["敏感词", "操作"]},
  logs: {title: "日志管理", table: "操作记录", headings: ["时间", "账号", "操作", "目标", "结果"]},
  topics: {title: "热词管理", table: "热词列表", add: "添加热词", headings: ["热词或常见问题", "排序值", "操作"]},
};
const actionNames = {
  BENCH_START: "启动评测", BENCH_FINISH: "评测结束",
  FEEDBACK_UP: "评价有帮助", FEEDBACK_DOWN: "反馈问题", FEEDBACK_CLEAR: "撤回评价", TICKET_PUBLISH: "工单转知识",
  TICKET_CREATE: "提交工单", TICKET_CLAIM: "接单", TICKET_RESOLVE: "提交方案",
  TICKET_REOPEN: "重新打开工单", TICKET_CLOSE: "确认结单",
  LIBRARY_CREATE: "创建知识库", LIBRARY_EDIT: "编辑知识库",
  BOOTSTRAP: "初始化管理员", LOGIN: "登录", LOGOUT: "退出登录", CREATE_USER: "新建账号",
  UPDATE_USER: "更新账号", ADD_TERM: "添加敏感词", UPDATE_TERM: "更新敏感词", DELETE_TERM: "删除敏感词",
  ADD_TOPIC: "添加热词", UPDATE_TOPIC: "更新热词", DELETE_TOPIC: "删除热词", DOCUMENT_IMPORT: "资料入库",
  DOCUMENT_DELETE: "删除资料",
  DOCUMENT_REINDEX: "更改分块策略",
  ASK: "知识问答", ASK_BLOCKED: "拦截提问", ANSWER_BLOCKED: "拦截回答",
};
const dateFormat = new Intl.DateTimeFormat("zh-CN", {dateStyle: "short", timeStyle: "medium"});
const endpoint = "/api/admin/";
let section = "users";
let revision = 0;
let editor;
let saving = false;
let sessionAdmin = false;
let lastLogPage = [];
let firstLogPage = true;
let logCriteria = {};

function element(tag, label) {
  const node = document.createElement(tag);
  node.textContent = label;
  return node;
}

function action(label, handler) {
  const node = element("button", label);
  node.type = "button";
  node.className = "text-button";
  node.addEventListener("click", handler);
  return node;
}

function closeEditor() {
  if (!saving) byId("admin-dialog").close();
}

function fieldsFor(kind, entry) {
  if (kind === "users") {
    return [
      {name: "username", label: "账号", value: entry?.username, max: 40, readOnly: Boolean(entry)},
      {name: "role", label: "角色", value: entry?.role ?? "USER", options: {USER: "普通用户", ADMIN: "管理员"}},
      ...(entry ? [{name: "enabled", label: "状态", value: String(entry.enabled),
        options: {true: "启用", false: "停用"}}] : []),
      {name: "password", label: entry ? "新密码（留空保留原密码）" : "密码",
        type: "password", max: 72, optional: Boolean(entry)},
    ];
  }
  if (kind === "terms") return [{name: "term", label: "敏感词", value: entry?.term, max: 120}];
  return [
    {name: "question", label: "热词或常见问题", value: entry?.question, max: 200},
    {name: "position", label: "排序值（0 至 999，数值较小的优先展示）", value: entry?.position ?? 0, type: "number"},
  ];
}

function formField(field) {
  const label = element("label", field.label);
  const control = document.createElement(field.options ? "select" : "input");
  if (field.options) {
    for (const [value, text] of Object.entries(field.options)) control.add(new Option(text, value));
  } else {
    control.type = field.type ?? "text";
    control.readOnly = field.readOnly ?? false;
    if (field.max) control.maxLength = field.max;
    if (field.type === "password") {
      control.autocomplete = "new-password";
    } else if (field.type === "number") {
      control.min = 0;
      control.max = 999;
    }
  }
  control.name = field.name;
  control.value = field.value ?? "";
  control.required = !field.optional;
  label.append(control);
  return label;
}

function itemPath(kind, entry) {
  return endpoint + kind + (entry ? "/" + encodeURIComponent(entry.username ?? entry.id) : "");
}

function openEditor(entry) {
  editor = {kind: section, entry};
  byId("admin-dialog-title").textContent = entry ? "编辑记录" : sections[section].add;
  byId("admin-form-status").textContent = "";
  byId("admin-fields").replaceChildren(...fieldsFor(section, entry).map(formField));
  byId("admin-dialog").showModal();
}

function notify(text) {
  window.dispatchEvent(new CustomEvent("workspace-notice", {detail: text}));
}

async function save(event) {
  event.preventDefault();
  if (saving || !editor) return;
  const current = editor;
  const data = Object.fromEntries(new FormData(event.currentTarget));
  if ("enabled" in data) data.enabled = data.enabled === "true";
  if ("position" in data) data.position = Number(data.position);
  const submit = byId("admin-save");
  saving = submit.disabled = true;
  try {
    await request(itemPath(current.kind, current.entry), json(current.entry ? "PUT" : "POST", data));
    if (editor !== current) return;
    byId("admin-dialog").close();
    notify("已保存");
    await loadAdministration();
    window.dispatchEvent(new Event("workspace-topics-updated"));
  } catch (error) {
    if (editor === current) byId("admin-form-status").textContent = error.message;
  } finally {
    saving = submit.disabled = false;
  }
}

async function remove(entry) {
  const current = section;
  if (!window.confirm(`删除「${entry.term ?? entry.question}」？`)) return;
  try {
    await request(itemPath(current, entry), {method: "DELETE"});
    notify("已删除");
    await loadAdministration();
    window.dispatchEvent(new Event("workspace-topics-updated"));
  } catch (error) {
    notify(error.message);
  }
}

function rowValues(entry) {
  if (section === "users") {
    return [entry.username, entry.role === "ADMIN" ? "管理员" : "普通用户", entry.enabled ? "启用" : "停用"];
  }
  if (section === "terms") return [entry.term];
  if (section === "topics") return [entry.question, entry.position];
  return [dateFormat.format(new Date(entry.occurredAt)), entry.actor, actionNames[entry.action] ?? entry.action,
    entry.target || "—", entry.success ? "成功" : "失败"];
}

export function selectAdministration(next) {
  section = next;
  loadAdministration();
}

async function loadAdministration(before) {
  if (!sessionAdmin || byId("admin-view").hidden) return;
  const serial = ++revision;
  const active = sections[section];
  const status = byId("admin-status");
  byId("admin-title").textContent = active.title;
  byId("admin-section-title").textContent = active.table;
  byId("admin-add").hidden = !active.add;
  byId("admin-add").textContent = active.add ?? "";
  byId("log-search").hidden = section !== "logs";
  byId("admin-table").hidden = true;
  byId("log-pages").hidden = true;
  status.textContent = "正在加载…";
  const params = new URLSearchParams(section === "logs" ? logCriteria : {});
  if (section === "logs") {
    if (before) params.set("before", before);
  }
  try {
    const data = await request(endpoint + section + (params.size ? "?" + params : ""));
    if (serial !== revision) return;
    const headers = element("tr", "");
    for (const title of active.headings) {
      const col = element("th", title);
      col.scope = "col";
      headers.append(col);
    }
    byId("admin-columns").replaceChildren(headers);
    const rows = data.map(entry => {
      const row = element("tr", "");
      row.append(...rowValues(entry).map(value => element("td", value)));
      if (section === "logs") {
        const result = element("span", entry.success ? "成功" : "失败");
        result.className = entry.success ? "result-badge" : "result-badge failed";
        row.lastElementChild.replaceChildren(result);
      }
      if (section !== "logs") {
        const controls = element("td", "");
        controls.className = "row-actions";
        controls.append(action("编辑", () => openEditor(entry)));
        if (section !== "users") controls.append(action("删除", () => remove(entry)));
        row.append(controls);
      }
      return row;
    });
    byId("admin-rows").replaceChildren(...rows);
    byId("admin-table").hidden = !rows.length;
    status.textContent = rows.length ? "" : "暂无记录。";
    if (section === "logs") {
      lastLogPage = data;
      firstLogPage = !before;
      byId("log-pages").hidden = firstLogPage && data.length < 50;
      byId("log-newest").disabled = firstLogPage;
      byId("log-more").disabled = data.length < 50;
    }
  } catch (error) {
    if (serial === revision) status.textContent = error.message;
  }
}

export function startAdministration() {
  byId("log-filter").replaceChildren(new Option("全部操作", ""),
    ...Object.entries(actionNames).map(([key, label]) => new Option(label, key)));
  window.addEventListener("workspace-session", event => {
    sessionAdmin = Boolean(event.detail?.admin);
    if (sessionAdmin) {
      loadAdministration();
    } else {
      revision++;
      editor = undefined;
      logCriteria = {};
      byId("log-search").reset();
      byId("admin-rows").replaceChildren();
      if (byId("admin-dialog").open) byId("admin-dialog").close();
    }
  });
  byId("admin-add").addEventListener("click", () => openEditor());
  byId("cancel-admin").addEventListener("click", closeEditor);
  byId("close-admin-dialog").addEventListener("click", closeEditor);
  byId("admin-dialog").addEventListener("cancel", event => {
    if (saving) event.preventDefault();
  });
  byId("admin-form").addEventListener("submit", save);
  const search = byId("log-search");
  search.addEventListener("submit", event => {
    event.preventDefault();
    logCriteria = {
      action: byId("log-filter").value,
      actor: byId("log-actor").value.trim(),
    };
    const result = byId("log-result").value;
    if (result) logCriteria.success = result;
    loadAdministration();
  });
  search.addEventListener("reset", () => {
    logCriteria = {};
    loadAdministration();
  });
  byId("log-newest").addEventListener("click", () => loadAdministration());
  byId("log-more").addEventListener("click", () => loadAdministration(lastLogPage.at(-1)?.id));
}
