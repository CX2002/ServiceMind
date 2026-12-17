const byId = id => document.getElementById(id);
let session;
let sessionRequest = 0;

export async function request(path, options = {}) {
  const headers = new Headers(options.headers);
  if (options.method && !["GET", "HEAD"].includes(options.method) && session) {
    headers.set(session.csrfHeader, session.csrfToken);
  }
  const response = await fetch(path, {...options, headers});
  if (response.status === 204) return null;
  const body = (response.headers.get("content-type") ?? "").includes("json") ? await response.json() : null;
  if (!response.ok) {
    if (response.status === 401 && path.startsWith("/api/") && path !== "/api/session") {
      await refreshSession();
    }
    const fallback = response.status === 413 ? "文件超出 20 MB 上传限制。" : `请求失败（HTTP ${response.status}）。`;
    const error = new Error(body?.detail || (response.status < 500 ? body?.message : "") || fallback);
    error.status = response.status;
    throw error;
  }
  if (body === null) throw new Error("服务响应格式异常。");
  return body;
}

export function json(method, data) {
  return {method, headers: {"Content-Type": "application/json"}, body: JSON.stringify(data)};
}

function status(text = "", error = false) {
  byId("account-status").textContent = text;
  byId("account-status").classList.toggle("error", error);
}

function showSession(info) {
  const signedIn = Boolean(info?.username);
  byId("account-view").hidden = signedIn;
  byId("workspace-shell").hidden = !signedIn;
  byId("signed-in-user").textContent = signedIn ? info.username : "";
  byId("admin-nav").hidden = !info?.admin;
  byId("open-upload").hidden = !info?.admin;
  byId("account-form").hidden = !info;
  byId("retry-account").hidden = Boolean(info);
  byId("account-title").textContent = info?.setupRequired ? "创建管理员" : "登录";
  byId("account-description").textContent = info?.setupRequired
    ? "首次使用，请创建一个管理员账号。"
    : "使用管理员为你分配的账号进入工作台。";
  byId("account-password").autocomplete = info?.setupRequired ? "new-password" : "current-password";
  byId("account-submit").textContent = info?.setupRequired ? "创建并登录" : "登录";
  window.dispatchEvent(new CustomEvent("workspace-session", {detail: info}));
}

async function refreshSession() {
  const revision = ++sessionRequest;
  try {
    const info = await request("/api/session");
    if (revision !== sessionRequest) return;
    const previous = session?.username;
    session = info;
    showSession(info);
    status(previous && !info.username ? "请登录后继续使用。" : "");
  } catch (error) {
    if (revision !== sessionRequest) return;
    session = undefined;
    showSession();
    status(`无法连接工作台。 ${error.message}`, true);
  }
}

async function signIn(event) {
  event.preventDefault();
  const submit = byId("account-submit");
  const form = byId("account-form");
  const data = new FormData(form);
  const username = String(data.get("username")).trim();
  const password = String(data.get("password"));
  const setup = session.setupRequired;
  submit.disabled = true;
  status(setup ? "正在创建账号…" : "正在登录…");
  try {
    if (setup) await request("/api/setup", json("POST", {username, password}));
    await request("/login", {
      method: "POST",
      body: new URLSearchParams({username, password}),
    });
    form.reset();
    await refreshSession();
  } catch (error) {
    if (setup) await refreshSession();
    status(error.message, true);
    byId("account-password").value = "";
    byId("account-password").focus();
  } finally {
    submit.disabled = false;
  }
}

export function startAccount() {
  byId("account-form").addEventListener("submit", signIn);
  byId("retry-account").addEventListener("click", refreshSession);
  byId("sign-out").addEventListener("click", async () => {
    try {
      await request("/logout", {method: "POST"});
      await refreshSession();
    } catch (error) {
      window.dispatchEvent(new CustomEvent("workspace-notice", {detail: error.message}));
      await refreshSession();
    }
  });
  refreshSession();
}
