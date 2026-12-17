import {json} from "./account.js";

const states = {ALL: "全部", OPEN: "待接单", ACTIVE: "处理中", RESOLVED: "待确认", CLOSED: "已关闭"};
const actions = {CREATE: "提交工单", CLAIM: "接单", RESOLVE: "提交方案", REOPEN: "重新打开", CLOSE: "确认解决"};
const date = new Intl.DateTimeFormat("zh-CN", {dateStyle: "short", timeStyle: "short"});

export function initTickets({byId, api, element, button, showNotice, operations}) {
  const dialog = byId("ticket-dialog");
  const list = byId("ticket-list");
  const filters = byId("ticket-filters");
  const context = byId("ticket-context");
  const status = byId("ticket-status");
  const error = byId("ticket-error");
  const note = byId("ticket-note");
  const label = byId("ticket-label");
  const bar = byId("ticket-actions");
  let identity, rows = [], selected = "ALL", version = 0, modal = 0, busy = false;

  function reset(user) {
    identity = user;
    version++;
    modal++;
    busy = false;
    dialog.close();
    rows = [];
    selected = "ALL";
    for (const target of [list, filters, context, bar, status, error]) target.replaceChildren();
    note.value = "";
    byId("ticket-intro").textContent = user?.admin
      ? "查看全部工单。接单后提交处理方案，由提单人确认是否解决。"
      : "这里显示你提交的工单。问题未解决时，可在问答页选择“转人工”。";
  }

  function render() {
    filters.replaceChildren();
    for (const [key, name] of Object.entries(states)) {
      const count = key === "ALL" ? rows.length : rows.filter(t => t.state === key).length;
      const filter = button(name + " " + count, "ticket-filter", () => { selected = key; render(); });
      filter.setAttribute("aria-pressed", String(selected === key));
      filters.append(filter);
    }
    list.replaceChildren();
    for (const t of rows) {
      if (selected !== "ALL" && selected !== t.state) continue;
      const row = button("", "ticket-row", () => detail(t.id));
      const info = element("span", "", "ticket-info");
      const product = t.product ? t.product.toUpperCase() + " · " : "";
      info.append(element("strong", "#" + t.id + "  " + t.question),
        element("small", product + "提单人 " + t.owner + " · " + (t.assignee ? "处理人 " + t.assignee : "未分配")
          + " · " + date.format(new Date(t.updatedAt))));
      row.append(info, element("span", states[t.state], "ticket-state state-" + t.state));
      list.append(row);
    }
    status.textContent = list.childElementCount ? "" : rows.length ? "当前状态下没有工单。" : "暂无工单，可从问答页转人工。";
  }

  async function load() {
    const current = ++version;
    status.textContent = "正在读取工单…";
    try {
      const result = await api("/tickets");
      if (current !== version) return;
      rows = result;
      render();
    } catch (e) {
      if (current === version) status.textContent = e.message;
    }
  }

  function open(title) {
    byId("ticket-title").textContent = title;
    context.replaceChildren();
    bar.replaceChildren();
    error.textContent = note.value = "";
    label.hidden = note.hidden = true;
    if (!dialog.open) dialog.showModal();
    dialog.scrollTop = 0;
    return ++modal;
  }

  function source(question, answer) {
    context.append(element("strong", question), element("p", "AI 回答 · " + answer, "ticket-answer"));
  }

  function promptNote(text) {
    label.hidden = note.hidden = false;
    label.textContent = text;
  }

  function control(action, data, ticket) {
    const submit = button(actions[action], action === "REOPEN" ? "button secondary" : "button primary",
      () => save(action, data, ticket));
    bar.append(submit);
  }

  function create(conversationId, position, question, answer) {
    open("转人工");
    source(question, answer);
    context.append(element("p", "客服将看到本轮问题、AI 回答和补充说明。请勿填写密码等敏感信息。"));
    promptNote("补充说明（选填）");
    control("CREATE", {conversationId, position});
    note.focus();
  }

  async function detail(id) {
    const current = open("工单 #" + id);
    context.textContent = "正在读取处理记录…";
    try {
      const {ticket: t, answer, events, documentId} = await api("/tickets/" + id);
      if (current !== modal) return;
      context.replaceChildren();
      byId("ticket-title").textContent += " · " + states[t.state];
      source(t.question, answer);
      context.append(element("h3", "处理记录"));
      for (const event of events) {
        const item = element("div", "", "ticket-event");
        item.append(element("small", event.actor + " · " + actions[event.action] + " · " + date.format(new Date(event.time))));
        if (event.note) item.append(element("p", event.note));
        context.append(item);
      }
      if (t.state === "CLOSED" && identity.admin) {
        if (documentId) context.append(element("p", "已收录至资料中心", "ticket-answer"));
        else bar.append(button("整理为知识", "button primary", () => {
          dialog.close();
          operations.publish(t, events.filter(e => e.action === "RESOLVE").at(-1)?.note ?? "");
        }));
      }
      if (t.state === "OPEN" && identity.admin) control("CLAIM", {}, t);
      if (t.state === "ACTIVE" && identity.admin && t.assignee === identity.username) {
        promptNote("处理方案（必填）");
        control("RESOLVE", {}, t);
      }
      if (t.state === "RESOLVED" && t.owner === identity.username) {
        promptNote("反馈（重新打开时必填）");
        control("REOPEN", {}, t);
        control("CLOSE", {}, t);
      }
    } catch (e) {
      if (current === modal) context.textContent = e.message;
    }
  }

  async function save(action, data, ticket) {
    if (busy) return;
    const text = note.value.trim();
    if (!text && ["RESOLVE", "REOPEN"].includes(action)) {
      error.textContent = "请填写处理方案或重新打开的原因。";
      note.focus();
      return;
    }
    const current = modal;
    busy = true;
    error.textContent = "";
    const controls = dialog.querySelectorAll("button, textarea");
    controls.forEach(c => c.disabled = true);
    try {
      const path = ticket ? "/tickets/" + ticket.id + "/actions" : "/tickets";
      const body = ticket ? {action, revision: ticket.revision, note: text} : {...data, note: text};
      const updated = await api(path, json("POST", body));
      if (current !== modal) return;
      dialog.close();
      selected = "ALL";
      showNotice("工单 #" + updated.id + " · " + states[updated.state]);
      if (location.hash === "#tickets") load();
      else location.hash = "tickets";
    } catch (e) {
      if (current === modal) error.textContent = e.message;
    } finally {
      if (current === modal) busy = false;
      controls.forEach(c => c.disabled = false);
    }
  }

  byId("ticket-form").onsubmit = e => e.preventDefault();
  byId("ticket-dismiss").onclick = () => dialog.close();
  dialog.oncancel = e => { if (busy) e.preventDefault(); };
  byId("ticket-refresh").onclick = load;
  return {reset, load, create};
}
