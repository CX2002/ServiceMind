import {json} from "./account.js";

const percent = (n, total) => total ? (100 * n / total).toFixed(1) + "%" : "—";
const states = {OPEN: "待接单", ACTIVE: "处理中", RESOLVED: "待确认", CLOSED: "已关闭"};

export function initOperations({byId, api, element, button, showNotice, libraries, loadDocuments}) {
  const dialog = byId("ops-dialog");
  const form = byId("ops-form");
  const note = byId("ops-note");
  const error = byId("ops-error");
  const submit = byId("ops-submit");
  const dismiss = byId("ops-close");
  const content = byId("ops-content");
  const status = byId("ops-status");
  let session = 0, request = 0, save;

  function reset() {
    resetBenchmark();
    session++;
    request++;
    dialog.close();
    form.reset();
    save = null;
    byId("article-library").replaceChildren();
    content.replaceChildren();
    status.textContent = "";
    submit.disabled = dismiss.disabled = false;
  }

  function edit(article, initial, handler) {
    form.reset();
    save = handler;
    byId("ops-title").textContent = article ? "整理为知识" : "回答纠错";
    byId("ops-hint").textContent = article
      ? "仅发布下方审核后的内容。资料将可被所有用户检索，不会自动复制原始对话。"
      : "管理员可以查看本轮问答及说明。请勿填写个人信息。";
    byId("article-fields").hidden = byId("review-label").hidden = !article;
    for (const input of form.querySelectorAll("input")) input.required = article;
    byId("ops-note-label").textContent = article ? "处理方案" : "哪里需要改进？（选填）";
    note.required = article;
    note.maxLength = article ? 2000 : 500;
    note.value = initial;
    submit.textContent = article ? "确认入库" : "提交反馈";
    error.textContent = "";
    dialog.showModal();
  }

  form.onsubmit = async event => {
    event.preventDefault();
    if (submit.disabled) return;
    const active = session;
    submit.disabled = dismiss.disabled = true;
    error.textContent = "";
    try {
      await save(note.value.trim());
      if (active === session) dialog.close();
    } catch (e) {
      if (active === session) error.textContent = e.message;
    } finally {
      if (active === session) submit.disabled = dismiss.disabled = false;
    }
  };
  dismiss.onclick = () => dialog.close();
  dialog.oncancel = e => { if (submit.disabled) e.preventDefault(); };

  function feedback(conversationId, position, saved) {
    const tools = element("div", "", "turn-tools");
    let rating = saved.rating, correction = saved.correction ?? "";
    const up = button("有帮助", "button secondary", () => quick("UP"));
    const down = button("没帮助 / 纠错", "button secondary", () => edit(false, correction, text => send("DOWN", text)));
    const clear = button("撤回评价", "text-button", () => quick("CLEAR"));
    function draw() {
      up.setAttribute("aria-pressed", String(rating === "UP"));
      down.setAttribute("aria-pressed", String(rating === "DOWN"));
      clear.hidden = !rating;
    }
    async function quick(value) {
      try { await send(value, ""); }
      catch (e) { if (tools.isConnected) showNotice(e.message); }
    }
    async function send(value, text) {
      const active = session;
      up.disabled = down.disabled = clear.disabled = true;
      try {
        await api("/feedback", json("POST", {conversationId, position, rating: value, correction: text}));
        if (active !== session) return;
        rating = value === "CLEAR" ? null : value;
        correction = text;
        draw();
        showNotice(rating ? "评价已保存" : "已撤回评价");
      } finally {
        up.disabled = down.disabled = clear.disabled = false;
      }
    }
    draw();
    tools.append(up, down, clear);
    return tools;
  }

  function publish(ticket, solution) {
    const active = session;
    const library = byId("article-library");
    edit(true, solution, async text => {
      const data = {title: byId("article-title").value.trim(), product: byId("article-product").value.trim(),
        solution: text, libraryId: Number(library.value) || null, reviewed: byId("article-reviewed").checked};
      const result = await api("/admin/tickets/" + ticket.id + "/article", json("POST", data));
      if (active !== session) return;
      showNotice("案例已入库 · " + result.chunkCount + " 个分块");
      await loadDocuments();
    });
    byId("article-product").value = ticket.product.toUpperCase();
    library.replaceChildren(new Option("仅加入全部资料", ""), ...libraries().map(l => new Option(l.name, l.id)));
    byId("article-title").focus();
  }

  function group(title, hint) {
    const panel = element("section", "", "panel ops-group");
    panel.append(element("h2", title), element("p", hint, "ops-hint"));
    return panel;
  }

  function bar(panel, title, description, value, max) {
    const line = element("div", "", "ops-line");
    const meter = element("progress");
    meter.max = max || 1;
    meter.value = value;
    meter.setAttribute("aria-label", title);
    line.append(element("span", title), element("strong", description), meter);
    panel.append(line);
  }

  function render(s) {
    const cards = element("div", "", "ops-cards");
    const seconds = s.averageSeconds;
    const duration = seconds == null ? "—" : seconds < 60 ? seconds + " 秒" :
      seconds < 3600 ? (seconds / 60).toFixed(1) + " 分钟" : (seconds / 3600).toFixed(1) + " 小时";
    const metrics = [
      ["问答轮次", s.turns, "含追问、澄清和拒答"],
      ["引用命中率", percent(s.cited, s.turns), s.cited + " 轮带引用"],
      ["好评率", percent(s.up, s.up + s.down), "有帮助 " + s.up + " · 没帮助 " + s.down],
      ["待跟进问题", s.pending, "差评或未结单，按问答去重"],
      ["工单解决率", percent(s.closed, s.tickets), "已关闭 " + s.closed + " / 共 " + s.tickets],
      ["平均结单耗时", duration, "从提单到确认解决，含重开"],
      ["未结工单", s.tickets - s.closed, "含待接单、处理中和待确认"],
      ["工单转知识", s.articles, "当前已收录的案例"]
    ];
    for (const [name, value, hint] of metrics) {
      const card = element("div", "", "panel ops-card");
      card.append(element("span", name), element("strong", String(value)), element("small", hint));
      cards.append(card);
    }
    const charts = element("div", "", "ops-charts");
    const ranges = group("知识库引用命中", "按提问时的检索范围统计。有引用不代表答案正确。");
    for (const r of s.ranges) bar(ranges, r.name, r.cited + " / " + r.turns + " · " + percent(r.cited, r.turns), r.cited, r.turns);
    if (!s.ranges.length) ranges.append(element("p", "暂无问答"));
    const faults = group("高频故障", "按型号展示前 10 项。优先统计 E 类故障码，无代码时匹配常见症状，同一轮内去重。");
    for (const f of s.faults) bar(faults, f.name, f.count + " 次", f.count, s.faults[0].count);
    if (!s.faults.length) faults.append(element("p", "暂无匹配的故障"));
    charts.append(ranges, faults);
    const reviews = group("回答纠错", "按对话最近更新时间展示最多 30 条负面评价。已结单问题不计入待跟进。");
    for (const r of s.reviews) {
      const item = element("details");
      const title = element("summary", r.question);
      title.append(element("small", r.ticket ? "工单 #" + r.ticket + " · " + states[r.state] : "未转工单"));
      item.append(title, element("p", "用户反馈 · " + (r.correction || "未填写原因")), element("p", "AI 回答 · " + r.answer));
      reviews.append(item);
    }
    if (!s.reviews.length) reviews.append(element("p", "暂无负面评价"));
    content.replaceChildren(cards, charts, reviews);
  }

  async function load() {
    refreshBenchmark();
    const current = ++request;
    status.textContent = "正在读取统计数据…";
    try {
      const summary = await api("/admin/operations");
      if (current !== request) return;
      render(summary);
      status.textContent = "全部历史数据 · 更新于 " + new Date().toLocaleTimeString("zh-CN") + " · 无样本时显示 —";
    } catch (e) {
      if (current === request) status.textContent = e.message;
    }
  }
  const start = byId("bench-start");
  const download = byId("bench-export");
  const output = byId("bench-results");
  const message = byId("bench-status");
  const progress = byId("bench-progress");
  let timer, run = 0, rows = [];
  function resetBenchmark() {
    clearTimeout(timer);
    run++;
    rows = [];
    start.disabled = download.disabled = true;
    message.textContent = "";
    progress.value = 0;
    output.replaceChildren();
  }
  function summarize() {
    const table = element("table");
    const head = table.createTHead().insertRow();
    for (const title of ["路径", "Hit@1", "Hit@3", "MRR@3"]) head.append(element("th", title));
    const body = table.createTBody();
    for (const [key,label] of [["keyword","关键词"],["vector","向量"],["fusion","RRF 融合"],["rerank","重排"]]) {
      const ranks = rows.map(r => r[key]).filter(n => n > 0 && n <= 3);
      const tr = body.insertRow();
      for (const value of [label, ranks.filter(n => n === 1).length, ranks.length,
        (ranks.reduce((a,n) => a + 1/n, 0) / rows.length).toFixed(4)]) tr.insertCell().textContent = value;
    }
    const time = rows.map(r => r.ms).sort((a,b) => a-b);
    const pct = p => time[Math.ceil(rows.length*p)-1];
    const bad = rows.filter(r => r.error || r.wrongModel).length;
    const mixed = rows.filter(r => r.vectors > 0).length;
    const misses = rows.filter(r => !r.rerank || r.rerank > 3).map(r => r.number);
    output.replaceChildren(table, element("p", "前两列为命中题数，共 " + rows.length + " 题。向量非空 " +
      mixed + " 题，异常或越界 " + bad + " 题。含路由、双路检索和重排，P50 " + pct(.5) +
      " ms，P95 " + pct(.95) + " ms。", "ops-hint"),
      element("p", "重排前三未命中题号　" + (misses.join("、") || "无"), "ops-hint"));
  }
  async function refreshBenchmark(begin = false) {
    clearTimeout(timer);
    const active = ++run;
    start.disabled = true;
    try {
      const data = await api("/admin/benchmark", begin ? json("POST", {}) : {});
      if (active !== run) return;
      rows = data.rows;
      const running = data.state === "RUNNING";
      message.textContent = data.state === "IDLE" ? "尚未启动" :
        data.message + " · " + data.documents + " 份资料 · " + rows.length + " / 100 题 · " + data.engine;
      progress.value = data.documents + rows.length;
      start.disabled = running;
      download.disabled = running || !rows.length;
      output.replaceChildren();
      if (running) timer = setTimeout(() => refreshBenchmark(), 2500);
      else {
        if (rows.length) summarize();
        if (data.documents) loadDocuments();
      }
    } catch(e) {
      if (active === run) message.textContent = e.message + " 请点击刷新数据重试。";
    }
  }
  start.onclick = () => refreshBenchmark(true);
  download.onclick = () => {
    if (!rows.length) return;
    const keys = Object.keys(rows[0]);
    const csv = [keys.join(","), ...rows.map(r => keys.map(k =>
      '"' + String(r[k]).replaceAll('"','""') + '"').join(","))].join("\r\n");
    const link = element("a");
    link.href = URL.createObjectURL(new Blob(["\ufeff", csv], {type:"text/csv;charset=utf-8"}));
    link.download = "retrieval-100.csv";
    link.click();
    setTimeout(() => URL.revokeObjectURL(link.href), 10000);
  };
  byId("ops-refresh").onclick = load;
  return {load, reset, feedback, publish};
}
