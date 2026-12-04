const byId = (id) => document.getElementById(id);
let statusTimer;
function status(message) {
  const target = byId("status");
  target.textContent = message;
  clearTimeout(statusTimer);
  if (!byId("login")) {
    statusTimer = setTimeout(() => { target.textContent = ""; }, 5500);
  }
}
const login = byId("login");

async function api(path, method = "GET", value) {
  const response = await fetch("/api/" + path, {
    method,
    credentials: "same-origin",
    headers: value === undefined ? {} : { "Content-Type": "application/json" },
    body: value === undefined ? undefined : JSON.stringify(value),
  });
  if (!response.ok) {
    if (response.status === 401 && !login) location.reload();
    throw new Error(({401: "密钥不正确", 403: "请从配置的工作区地址访问",
      409: "已达到数量上限或记录冲突", 413: "文本不能超过 64 KiB"})[response.status] || "操作失败，请重试");
  }
  if (response.status !== 204) return response.json();
}

function report(error) {
  status(error.message || "连接失败");
}

function submit(form, handler) {
  form.addEventListener("submit", async (event) => {
    event.preventDefault();
    const button = form.querySelector('button:not([type="button"])');
    button.disabled = true;
    try { await handler(); } catch (error) { report(error); }
    finally { button.disabled = false; }
  });
}

if (login) {
  submit(login, async () => {
    await api("login", "POST", { password: byId("password").value });
    location.reload();
  });
} else {
  let clips = [];
  let loading;
  let sendDraft;
  const text = byId("text");
  const history = byId("history");

  function button(label, action) {
    const control = document.createElement("button");
    control.type = "button";
    control.className = "quiet";
    control.textContent = label;
    control.addEventListener("click", async () => {
      try { await action(); } catch (error) { report(error); }
    });
    return control;
  }

  async function copy(content, selectFallback) {
    try {
      await navigator.clipboard.writeText(content);
      status("已复制");
    } catch {
      selectFallback();
      status("请使用系统复制菜单复制选中的文字");
    }
  }

  function render() {
    const query = byId("search").value.toLocaleLowerCase().trim();
    const sorting = byId("history-sort").value;
    const displayed = clips.filter((clip) =>
      (!byId("pinned").checked || clip.pinned) &&
      (clip.text.toLocaleLowerCase().includes(query) || clip.device.toLocaleLowerCase().includes(query)));
    if (sorting === "oldest") displayed.reverse();
    if (sorting === "pinned") displayed.sort((first, second) => Number(second.pinned) - Number(first.pinned));
    history.replaceChildren();
    byId("history-count").textContent = displayed.length + " 条";
    if (!displayed.length) {
      const empty = document.createElement("p");
      empty.className = "history-empty";
      empty.textContent = query ? "没有匹配的记录" : byId("pinned").checked ? "暂无收藏" : "还没有同步记录";
      history.append(empty);
    }
    for (const clip of displayed) {
      const card = document.createElement("article");
      card.className = clip.pinned ? "clip-card is-pinned" : "clip-card";
      const meta = document.createElement("div");
      meta.className = "clip-meta";
      const device = document.createElement("span");
      device.className = "clip-device";
      device.textContent = clip.device;
      const date = document.createElement("time");
      const created = new Date((clip.lastCopied ?? clip.created) * 1000);
      date.title = "首次记录：" + new Date(clip.created * 1000).toLocaleString();
      date.className = "clip-date";
      date.dateTime = created.toISOString();
      date.textContent = created.toLocaleString();
      meta.append(device, date);
      const body = document.createElement("div");
      body.className = "clip-body";
      body.textContent = clip.text;
      const actions = document.createElement("div");
      actions.className = "actions";
      const remove = button("删除", async () => {
        if (!confirm("删除这条同步记录？")) return;
        await api("clips/" + clip.id, "DELETE");
        await refresh();
      });
      remove.classList.add("delete-action");
      actions.append(
        button("复制", () => copy(clip.text, () => {
          const range = document.createRange();
          range.selectNodeContents(body);
          const selection = window.getSelection();
          selection.removeAllRanges();
          selection.addRange(range);
        })),
        button(clip.pinned ? "取消收藏" : "收藏", async () => {
          await api("clips/" + clip.id, "PATCH", { pinned: !clip.pinned });
          await refresh();
        }),
        remove,
      );
      card.append(meta, body, actions);
      history.append(card);
    }
  }

  function refresh() {
    if (loading) return loading;
    loading = api("clips").then((next) => {
      if (JSON.stringify(next) !== JSON.stringify(clips) || !history.hasChildNodes()) {
        clips = next;
        render();
      }
    }).finally(() => { loading = undefined; });
    return loading;
  }

  async function devices() {
    const list = byId("devices");
    const names = await api("devices");
    list.replaceChildren();
    for (const device of names) {
      const item = document.createElement("li");
      const label = document.createElement("span");
      label.textContent = device.label;
      item.append(label, button("撤销", async () => {
        if (!confirm("撤销此设备的访问权限？")) return;
        await api("devices/" + device.id, "DELETE");
        byId("token-area").hidden = true;
        byId("device-token").value = "";
        await devices();
      }));
      list.append(item);
    }
  }

  submit(byId("send"), async () => {
    if (!text.value.trim()) return status("请输入文字");
    if (sendDraft?.text !== text.value) sendDraft = { id: crypto.randomUUID(), text: text.value };
    const result = await api("clips", "POST", sendDraft);
    if (text.value === sendDraft.text) text.value = "";
    sendDraft = undefined;
    status(result.merged ? "已存在，已移到顶部" : "已发送");
    if (loading) await loading.catch(() => {});
    await refresh();
  });
  byId("paste").addEventListener("click", async () => {
    try {
      const incoming = await navigator.clipboard.readText();
      if (incoming) {
        text.value = incoming;
      } else {
        status("剪贴板没有可发送的文字");
      }
    } catch {
      status("请在输入框使用系统粘贴菜单");
    }
    text.focus();
  });
  text.addEventListener("paste", (event) => {
    const clipboard = event.clipboardData;
    if (!clipboard || clipboard.getData("text/plain")) return;
    if (Array.from(clipboard.items).some((item) => item.type.startsWith("image/"))) {
      event.preventDefault();
      status("图片暂不支持同步");
    }
  });
  submit(byId("pair"), async () => {
    const result = await api("devices", "POST", { label: byId("device-name").value });
    byId("device-token").value = result.token;
    byId("token-area").hidden = false;
    byId("device-name").value = "";
    await devices();
  });
  byId("device-settings").addEventListener("toggle", () => {
    if (byId("device-settings").open) devices().catch(report);
  });
  byId("copy-token").addEventListener("click", () => copy(byId("device-token").value, () => byId("device-token").select()));
  byId("logout").addEventListener("click", () => api("logout", "POST").then(() => location.reload()).catch(report));
  byId("search").addEventListener("input", render);
  byId("pinned").addEventListener("change", render);
  byId("history-sort").addEventListener("change", render);
  refresh().catch(report);
  setInterval(() => { if (!document.hidden) refresh().catch(report); }, 4000);
}
