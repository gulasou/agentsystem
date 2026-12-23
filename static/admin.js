const $ = id => document.getElementById(id);
const pages = {
  products: ["商品管理", "维护售价和商品参数，上架后顾客即可咨询。", "M3 7l9-5 9 5v10l-9 5-9-5z M3 7l9 5 9-5 M12 12v10 M8 4l9 5"],
  articles: ["店铺知识库", "公开条款和常见问题供顾客查询，内部手册仅供坐席查看。", "M12 6Q6 3 2 5v15q4-2 10 1 6-3 10-1V5q-4-2-10 1v15"],
  orders: ["物流管理", "更新模拟订单的物流轨迹，或切换到商家物流接口。", "M2 17V5h12v12H8m6-10h5l3 5v5h-2m-4 0h-2 M8 18a2 2 0 1 1-4 0 2 2 0 1 1 4 0 M20 18a2 2 0 1 1-4 0 2 2 0 1 1 4 0"],
  conversations: ["会话接待", "接管后暂停自动回复，顾客可在原聊天窗口继续沟通。", "M3 4h18v14H10l-6 4v-4H3z M7 9h10 M7 13h6"],
  tickets: ["人工工单", "查看顾客提交的问题与联系方式，回复后可继续跟进或完结。", "M5 3h14v18l-3-2-4 2-4-2-3 2z M9 8h6 M9 12h5"],
};
const statusNames = {open:"待处理", in_progress:"处理中", resolved:"已完结"};
const senders = {bot:"店铺助手", agent:"人工客服", customer:"顾客"};
let token = sessionStorage.getItem("merchant") || "";
let authMode = "login";
let store, rows = [], page = "products", filter = "全部", selected, saveAction, noticeTimer;
const api = "/admin/api/";

function node(tag, text, cls) {
  const el = document.createElement(tag);
  if (text != null) el.textContent = text;
  if (cls) el.className = cls;
  return el;
}

function group(cls, ...children) {
  const el = node("div", null, cls);
  el.append(...children);
  return el;
}

function btn(label, fn, cls) {
  const button = node("button", label, cls);
  button.type = "button";
  button.onclick = () => Promise.resolve().then(fn).catch(err => notice(err.message));
  return button;
}

function notice(text) {
  clearTimeout(noticeTimer);
  $("notice").textContent = text;
  $("notice").hidden = false;
  noticeTimer = setTimeout(() => $("notice").hidden = true, 3200);
}

async function request(path, method = "GET", body) {
  const response = await fetch(path, {
    method, cache:"no-store",
    headers: {"X-Agent-Token":token, "Content-Type":"application/json"},
    body: JSON.stringify(body)
  });
  const data = await response.json();
  if (!response.ok) {
    if (response.status === 401 && !$("workspace").hidden) clearLogin();
    const detail = Array.isArray(data.detail) ? "请检查必填字段、编号和资料格式。" : data.detail;
    throw new Error(detail || "请求失败，请稍后重试");
  }
  return data;
}

function clearLogin() {
  sessionStorage.removeItem("merchant");
  location.replace("/admin");
}

async function logout() {
  try {
    await request("/auth/logout","POST");
  } finally {
    clearLogin();
  }
}

function setMode(mode) {
  authMode = mode;
  const legacy = mode === "legacy";
  const register = mode === "register";
  $("loginTab").setAttribute("aria-pressed", String(!register));
  $("registerTab").setAttribute("aria-pressed", String(register));
  $("nameField").hidden = !register;
  $("shopName").required = register;
  $("userField").hidden = $("passField").hidden = legacy;
  $("password").required = $("username").required = !legacy;
  $("password").autocomplete = register ? "new-password" : "current-password";
  $("password").value = $("token").value = "";
  $("username").disabled = $("password").disabled = legacy;
  $("codeField").hidden = $("codeHint").hidden = $("chooseKey").hidden = !legacy;
  $("token").required = legacy;
  $("enter").textContent = register ? "注册并进入工作台" : "进入工作台";
  $("legacy").textContent = legacy ? "使用商家账号登录" : "原店登录码登录";
  $("loginError").textContent = "";
}

async function login(resume = false) {
  $("loginError").textContent = "";
  $("enter").disabled = true;
  try {
    if (!resume) {
      token = "";
      if (authMode === "legacy") {
        token = $("token").value.trim();
      } else {
        const data = {username:$("username").value.trim(), password:$("password").value};
        if (authMode === "register") data.name = $("shopName").value.trim();
        token = (await request("/auth/"+authMode,"POST",data)).token;
      }
    }
    store = await request(api + "store");
    sessionStorage.setItem("merchant",token);
    $("auth").reset();
    $("brand").textContent = $("brand").title = store.name;
    $("shopLink").href = store.link;
    document.title = store.name + " · 商家后台";
    $("login").hidden = true;
    $("workspace").hidden = false;
    $("model").textContent = store.model || "本地规则";
    await navigate(page);
  } catch (error) {
    token = "";
    sessionStorage.removeItem("merchant");
    $("loginError").textContent = error.message || "无法登录，请检查服务连接。";
  } finally {
    $("enter").disabled = false;
  }
}

$("auth").onsubmit = e => {
  e.preventDefault();
  login();
};
$("loginTab").onclick = () => setMode("login");
$("registerTab").onclick = () => setMode("register");
$("legacy").onclick = () => setMode(authMode === "legacy" ? "login" : "legacy");
$("copyLink").onclick = async () => {
  try {
    await navigator.clipboard.writeText($("shopLink").href);
    notice("已复制本店顾客链接");
  } catch {
    window.prompt("复制本店顾客链接", $("shopLink").href);
  }
};
$("chooseKey").onclick = () => $("keyFile").click();
$("keyFile").onchange = async e => {
  const file = e.target.files[0];
  if (!file) return;
  e.target.value = "";
  if (file.size > 512) return $("loginError").textContent = "请选择商家登录码文件。";
  $("token").value = (await file.text()).trim();
  await login();
};
$("logout").onclick = logout;
for (const [id,[title,,path]] of Object.entries(pages)) {
  const button = btn(title, () => navigate(id));
  const icon = document.createElementNS("http://www.w3.org/2000/svg","svg");
  icon.setAttribute("viewBox","0 0 24 24");
  icon.setAttribute("aria-hidden","true");
  icon.innerHTML = '<path fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" stroke-linecap="round" d="' + path + '"/>';
  button.prepend(icon);
  button.dataset.page = id;
  document.querySelector("nav").append(button);
}

async function navigate(id) {
  page = id;
  selected = null;
  filter = "全部";
  $("search").value = "";
  $("search").placeholder = "搜索" + ({products:"商品名称或编号",articles:"条款标题或正文",orders:"订单号或运单号",conversations:"会话号或最近消息",tickets:"工单号或客户问题"})[page];
  for (const el of document.querySelectorAll("nav button")) el.classList.toggle("active", el.dataset.page === page);
  $("title").textContent = pages[page][0];
  $("description").textContent = pages[page][1];
  $("content").replaceChildren();
  $("filters").replaceChildren();
  $("actions").replaceChildren();
  await refresh();
}

async function refresh(background = false) {
  const here = page;
  const list = here === "tickets" || here === "conversations";
  const data = await request(here === "tickets" ? "/tickets" : api + (list ? here : "store"));
  if (here !== page) return;
  if (background) {
    const draft = document.querySelector(".detail textarea");
    if (draft?.value || document.activeElement === draft || JSON.stringify(rows) === JSON.stringify(data)) return;
  }
  const actions = $("actions");
  actions.replaceChildren();
  if (list) {
    rows = here === "tickets" ? data.tickets.map(t => ({...t, id:t.ticket_id})) : data;
    actions.append(btn("刷新", refresh));
  } else {
    store = data;
    rows = Object.entries(data[here]).map(([id,r]) => ({...r,id}));
    if (page === "products") actions.append(btn("批量导入", importProducts),btn("＋ 新增商品", () => product(), "primary"));
    if (page === "articles") actions.append(btn("＋ 新增条款", () => article(), "primary"));
    if (page === "orders" && !data.id) actions.append(btn("查询来源 · " + (data.remote ? "商家接口" : "本地订单"), logistics));
    if (page === "orders" && data.id) $("description").textContent = "仅显示当前店铺的订单，本店暂未绑定物流接口。";
  }
  render();
}

function tag(row) {
  if (page === "products") return row.active === false ? "已下架" : "已上架";
  if (page === "articles") return row.active === false ? "已停用" : row.visibility === "public" ? "公开" : "内部";
  if (page === "tickets") return statusNames[row.status];
  if (page === "conversations") return row.human ? "人工接待" : "自动接待";
  return row.status;
}

function matches(r) {
  return JSON.stringify(r).toLowerCase().includes($("search").value.trim().toLowerCase());
}

function render() {
  const all = rows.filter(matches);
  const filters = ["全部",...new Set(rows.map(tag))];
  if (!filters.includes(filter)) filter = "全部";
  $("filters").replaceChildren(...filters.map(name => {
    const count = name === "全部" ? all.length : all.filter(r => tag(r) === name).length;
    return btn(name + " " + count, () => {filter = name; render();}, name === filter ? "active" : "");
  }));
  const visible = all.filter(r => filter === "全部" || tag(r) === filter);
  const content = $("content");
  if (!visible.length) {
    selected = null;
    const hints = {products:"本店还没有商品。新增或导入后，顾客就可以查询商品资料。", articles:"本店知识库为空。添加公开条款后，客服就能根据条款回答问题。"};
    content.replaceChildren(node("div",rows.length ? "没有匹配的记录，请调整搜索或筛选条件。" : hints[page] || "暂无记录","empty"));
    return;
  }
  if (page === "tickets" || page === "conversations") return inbox(visible);
  const headers = {
    products:["商品","售价","商品别名","状态","操作"],
    articles:["条款名称","内容摘要","资料来源","可见范围","操作"],
    orders:["订单号","商品","运单号","物流状态","操作"]
  }[page];
  content.replaceChildren(group("data head",...headers.map(h => node("div",h))));
  for (const r of visible) {
    let name, a, b;
    const controls = group("row end");
    if (page === "products") {
      const icon = !store.id && ["P-01","P-02"].includes(r.id) ? node("img") : node("span",r.name[0],"placeholder");
      if (icon.tagName === "IMG") { icon.src = "/static/" + r.id + ".svg"; icon.alt = ""; }
      name = group("row",icon,group("",node("strong",r.name),node("span",r.id,"small")));
      a = r.specs["售价"];
      b = r.aliases.join("、") || "—";
      controls.append(btn("编辑",() => product(r),"plain"));
    } else if (page === "articles") {
      name = group("", node("strong",r.title),node("span",r.id,"small"));
      a = r.text;
      b = r.visibility === "public" ? "售后政策" : "坐席手册";
      controls.append(btn("编辑",() => article(r),"plain"));
    } else {
      name = group("",node("strong",r.id),node("span",r.carrier || "未揽收","small"));
      a = r.name || store.products[r.product].name;
      b = r.tracking || "—";
      controls.append(btn("更新物流",() => order(r),"plain"));
    }
    if (page !== "orders") {
      const verb = page === "products" ? (r.active === false ? "上架" : "下架") : (r.active === false ? "启用" : "停用");
      controls.append(btn(verb, () => toggle(r,verb),"plain"));
    }
    const summary = node("div",a,"truncate");
    summary.title = a;
    content.append(group("data",name,summary,node("div",b,"small"),group("",node("span",tag(r),"status" + (r.active === false ? " off" : ""))),controls));
  }
}
$("search").oninput = render;

function field(label, key, value="", type="text", required=true) {
  const wrapper = node("label",label);
  const el = node(type === "textarea" ? "textarea" : "input");
  if (type === "textarea") el.rows = 5;
  else el.type = type;
  el.name = key;
  el.required = required;
  if (type !== "file") el.value = value || "";
  wrapper.append(el);
  return wrapper;
}

function modal(title, fields, action, save="保存") {
  $("editTitle").textContent = title;
  $("editError").textContent = "";
  $("save").textContent = save;
  $("fields").replaceChildren(...fields);
  saveAction = action;
  $("dialog").showModal();
}
$("close").onclick = $("cancel").onclick = () => $("dialog").close();
$("editor").onsubmit = async event => {
  event.preventDefault();
  const values = Object.fromEntries(new FormData(event.target));
  $("save").disabled = true;
  try {
    const result = await saveAction(values);
    $("dialog").close();
    $("search").value = "";
    filter = "全部";
    await refresh();
    notice(result.saved?.length > 1 ? "已导入 " + result.saved.length + " 件商品" : "已保存");
  } catch (err) {
    $("editError").textContent = err.message;
  } finally {
    $("save").disabled = false;
  }
};
const lines = s => s.split(/\r?\n/).map(v => v.trim()).filter(Boolean);
function product(r) {
  const specs = Object.entries(r?.specs || {}).filter(([k]) => k !== "售价").map(([k,v])=> k + "：" + v).join("\n");
  modal(r ? "编辑商品 · " + r.id : "新增商品",[
    field("商品名称","name",r?.name),
    field("售价（含单位）","price",r?.specs["售价"]),
    field("别名（用逗号分隔）","aliases",r?.aliases.join("，"),"text",false),
    field("商品参数（每行一项）","specs",specs,"textarea",false),
    node("p","例如「颜色：云白、松绿」。保存后将更新客服使用的商品资料。","hint")
  ], v => {
    const item = {name:v.name, active:r?.active !== false, aliases:v.aliases.split(/[，,、]/).map(x=>x.trim()).filter(Boolean), specs:{"售价":v.price}};
    for (const line of lines(v.specs)) {
      const p = line.search(/[:：]/);
      const key = line.slice(0,p).trim();
      if (p < 1 || !key || !line.slice(p+1).trim() || key in item.specs) throw Error("请检查参数或重复字段「" + line + "」");
      item.specs[key] = line.slice(p+1).trim();
    }
    return r ? request(api+"products/"+r.id,"PUT",item) : request(api+"products","POST",{new:item});
  });
}

function importProducts() {
  const sample = node("a","下载 JSON 示例");
  sample.href = "data:application/json;charset=utf-8," + encodeURIComponent(JSON.stringify({"P-101":{name:"示例商品",aliases:[],specs:{"售价":"59 元","颜色":"白色"}}},null,2));
  sample.download = "商品导入示例.json";
  const upload = field("商品资料文件","file","","file");
  upload.querySelector("input").accept = ".json";
  modal("批量导入商品",[node("p","请选择 UTF-8 编码的 JSON 文件。一次最多新增 100 件商品，已有编号不会被覆盖。"),sample,upload],async v => {
    if (v.file.size > 2e6) throw Error("文件不能超过 2 MB");
    let data;
    try {data = JSON.parse(await v.file.text());} catch {throw Error("无法读取 JSON，请对照示例检查文件。");}
    return request(api+"products","POST",data);
  },"导入商品");
}

function article(r) {
  const fields = [field("条款标题","title",r?.title),field("条款原文","text",r?.text,"textarea")];
  if (!r) {
    const label = node("label","可见范围");
    const select = node("select");
    select.name = "visibility";
    select.add(new Option("公开 · 顾客可以查询","public"));
    select.add(new Option("内部 · 仅坐席可见","internal"));
    label.append(select);
    fields.push(label);
  } else fields.push(node("p", r.visibility === "public" ? "公开条款 · 顾客可以查询" : "内部手册 · 仅坐席可见"));
  modal(r ? "编辑条款 · " + r.id : "新增条款",fields,v => request(api+"articles/"+(r?.id || "new"),"PUT",{
    ...v,visibility:r?.visibility || v.visibility,active:r?.active !== false
  }));
}

function toggle(r,verb) {
  const {id,...item} = r;
  modal(verb + "确认",[node("p","确认" + verb + "「" + (r.name || r.title) + "」？保存后立即影响客服查询。")],
    () => request(api+page+"/"+id,"PUT",{...item,active:r.active === false}),verb);
}

function order(r) {
  modal("更新本地订单 · "+r.id,[
    field("物流状态","status",r.status),field("承运商","carrier",r.carrier,"text",false),
    field("运单号（最多 4 个字母，随后 6 至 24 位数字）","tracking",r.tracking,"text",false),
    field("物流轨迹（每行一条，最新在前）","events",r.events.join("\n"),"textarea")
  ],v => request(api+"orders/"+r.id,"PUT",{...v,tracking:v.tracking.trim().toUpperCase(),events:lines(v.events)}));
}

function logistics() {
  const select = node("select");
  select.name = "source";
  select.add(new Option("本地模拟订单","false"));
  select.add(new Option("商家 HTTPS 接口","true"));
  select.value = String(store.remote);
  select.options[1].disabled = !store.configured;
  modal("物流查询来源",[select,node("p",store.configured ? "外部查询仅针对已核对归属的本地订单，发送订单号和运单号。" : "外部接口尚未配置。请在服务端设置 RAG_LOGISTICS_URL 和可选的 RAG_LOGISTICS_KEY 后重启服务。"),
    node("p","下方列表始终展示本地记录。启用接口后，顾客查询以接口返回的轨迹为准。")],
    v => request(api+"logistics?remote="+v.source,"PUT"));
}

function inbox(items) {
  const ticket = page === "tickets";
  const current = items.find(r => r.id === selected) || items[0];
  selected = current.id;
  const queue = group("queue");
  for (const r of items) {
    const pick = btn("", () => {selected = r.id; render();}, r === current ? "active" : "");
    pick.append(group("row",node("strong",ticket ? r.id : "会话 #"+r.id),node("span",tag(r),"status" + (r.status === "open" ? " wait" : ""))),
      node("span",ticket ? r.question : r.body,"small truncate"),node("span",(r.updated_at || r.created).replace("T"," "),"small"));
    queue.append(pick);
  }
  const detail = group("detail");
  $("content").replaceChildren(group("split",queue,detail));
  const draft = node("textarea");
  draft.rows = 3;
  draft.maxLength = 1000;
  draft.placeholder = "输入给顾客的回复…";
  draft.setAttribute("aria-label","回复顾客");
  if (ticket) {
    const t = current;
    const history = group("history",node("div",t.summary,"message"),node("p","联系方式或订单号　"+(t.contact || "未提供")),
      node("p","已查资料　"+(t.checked_articles.join("、") || "无")));
    if (t.agent_reply) history.append(node("div","上次回复　"+t.agent_reply,"message"));
    const reply = async resolve => {
      if (!draft.value.trim()) throw Error("请输入回复内容");
      await request("/tickets/"+t.id+"/reply","POST",{reply:draft.value,resolve});
      await refresh();
      notice(resolve ? "工单已完结" : "已回复，继续跟进");
    };
    detail.append(node("h3",t.question),history);
    if (t.status !== "resolved") detail.append(draft,group("row end",btn("回复并跟进",()=>reply(false)),btn("回复并完结",()=>reply(true),"primary")));
    return;
  }
  const id = current.id;
  const history = group("history");
  const state = node("span");
  const control = group("row end");
  detail.append(group("row between",node("h3","会话 #"+id),state),history,draft,control);
  let previous;
  function show(data) {
    if (!detail.isConnected) return;
    const last = data.messages.at(-1);
    const version = String(data.human) + last?.id;
    if (version === previous) return;
    previous = version;
    state.textContent = data.human ? "人工接待中" : "自动接待中";
    history.replaceChildren();
    for (const m of data.messages) {
      history.append(node("span", senders[m.sender]+" · "+m.created.replace("T"," "),"small"),node("div",m.body,"message"));
    }
    history.scrollTop = history.scrollHeight;
    draft.hidden = !data.human;
    control.replaceChildren();
    const send = async (human, reply="") => {
      control.querySelectorAll("button").forEach(b=>b.disabled = true);
      try {
        await request(api+"conversations/"+id,"POST",{human,reply});
        if (reply) draft.value = "";
        if (detail.isConnected) await refresh();
        notice(reply ? "回复已发送" : human ? "已接管会话" : "已恢复自动回复");
      } finally {
        control.querySelectorAll("button").forEach(b=>b.disabled = false);
      }
    };
    if (!data.human) control.append(btn("接管会话",()=>send(true),"primary"));
    else control.append(btn("恢复自动回复",()=>send(false)),btn("发送回复",()=>{
      if (!draft.value.trim()) throw Error("请输入回复内容");
      return send(true,draft.value);
    },"primary"));
  }
  async function update() {
    if (!detail.isConnected) return;
    try {
      if (!document.hidden) show(await request(api+"conversations/"+id));
    } catch (err) {state.textContent = err.message;}
    if (detail.isConnected) setTimeout(update,2500);
  }
  update();
}
setInterval(async () => {
  if (page !== "conversations" || document.hidden || $("workspace").hidden) return;
  try {
    await refresh(true);
  } catch (err) {
    notice(err.message);
  }
}, 5000);
if (token) login(true);
