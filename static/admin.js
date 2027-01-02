const $ = id => document.getElementById(id);
const pages = {
  products: ["商品管理", "维护售价和商品参数，上架后顾客即可咨询。", "M3 7l9-5 9 5v10l-9 5-9-5z M3 7l9 5 9-5 M12 12v10 M8 4l9 5"],
  coupons: ["优惠券管理", "创建满减券，查看领取和核销情况。停用后，已领取的券仍可使用。", "M3 5h18v5a2 2 0 0 0 0 4v5H3v-5a2 2 0 0 0 0-4z M9 5v3m0 2v4m0 2v3"],
  reviews: ["买家评价", "回复买家或处理违规评价。隐藏后，评价不再公开，也不计入商品评分。", "M12 3l3 6 7 1-5 5 1 7-6-3-6 3 1-7-5-5 7-1z"],
  articles: ["店铺知识库", "公开条款和常见问题供顾客查询，内部手册仅供坐席查看。", "M12 6Q6 3 2 5v15q4-2 10 1 6-3 10-1V5q-4-2-10 1v15"],
  orders: ["发货与物流", "待发货订单填写承运商和运单号，发货后可追加物流节点。", "M2 17V5h12v12H8m6-10h5l3 5v5h-2m-4 0h-2 M8 18a2 2 0 1 1-4 0 2 2 0 1 1 4 0 M20 18a2 2 0 1 1-4 0 2 2 0 1 1 4 0"],
  sales: ["售后管理", "审核顾客申请，跟进退货签收和退款结果。", "M4 6h13a4 4 0 0 1 4 4v5a4 4 0 0 1-4 4H7 M9 1 4 6l5 5"],
  ledger: ["资金对账", "核对支付、订单与退款，处理订单取消后收到的款项。", "M3 4h18v16H3z M3 10h18 M8 15h8"],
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
  const multipart = body instanceof FormData;
  const response = await fetch(path, {
    method, cache:"no-store",
    headers: multipart ? {"Authorization":"Bearer " + token} : {"X-Agent-Token":token, "Content-Type":"application/json"},
    body: multipart ? body : JSON.stringify(body)
  });
  const data = await response.json();
  if (!response.ok) {
    if (response.status === 401 && !$("workspace").hidden) clearLogin();
    const detail = Array.isArray(data.detail) ? "请检查必填字段、编号和资料格式。" : data.detail;
    throw new Error(data.error?.message || detail || "请求失败，请稍后重试");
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
  const register = mode === "register";
  $("loginTab").setAttribute("aria-pressed", String(!register));
  $("registerTab").setAttribute("aria-pressed", String(register));
  $("nameField").hidden = !register;
  $("shopName").required = register;
  $("password").autocomplete = register ? "new-password" : "current-password";
  $("password").value = "";
  $("enter").textContent = register ? "注册并进入工作台" : "登录后台";
  $("loginError").textContent = "";
}

async function login(resume = false) {
  $("loginError").textContent = "";
  $("enter").disabled = true;
  try {
    if (!resume) {
      token = "";
      const data = {username:$("username").value.trim(), password:$("password").value};
      if (authMode === "register") data.name = $("shopName").value.trim();
      token = (await request(authMode === "register" ? "/auth/register" : "/auth/login","POST",data)).token;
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
$("copyLink").onclick = async () => {
  try {
    await navigator.clipboard.writeText($("shopLink").href);
    notice("已复制本店顾客链接");
  } catch {
    window.prompt("复制本店顾客链接", $("shopLink").href);
  }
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
  $("search").placeholder = "搜索" + ({products:"商品名称或编号",coupons:"券名",reviews:"商品编号或评语",articles:"条款标题或正文",orders:"订单号或运单号",sales:"订单号或售后单号",ledger:"订单号或交易号",conversations:"会话号或最近消息",tickets:"工单号或客户问题"})[page];
  for (const el of document.querySelectorAll("nav button")) el.classList.toggle("active", el.dataset.page === page);
  $("title").textContent = pages[page][0];
  $("description").textContent = pages[page][1];
  $("duplicateNotice").hidden = page !== "ledger";
  $("content").replaceChildren();
  $("totals").hidden = true;
  $("filters").replaceChildren();
  $("actions").replaceChildren();
  await refresh();
}

async function refresh(background = false) {
  const here = page;
  if (["sales","ledger","coupons","reviews"].includes(here)) return refreshTrade(here);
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
    if (page === "orders") actions.append(btn("刷新", refresh));
  }
  render();
}

function tag(row) {
  if (page === "coupons") return row.status === "ACTIVE" ? "已启用" : "已停用";
  if (page === "reviews") return row.status === "HIDDEN" ? "已隐藏" : row.merchant_reply ? "已回复" : "待回复";
  if (page === "products") return row.active === false ? "已下架" : "已上架";
  if (page === "articles") return row.active === false ? "已停用" : row.visibility === "public" ? "公开" : "内部";
  if (page === "tickets") return statusNames[row.status];
  if (page === "conversations") return row.human ? "人工接待" : "自动接待";
  if (page === "sales" && row.status === "CANCELED") return "已撤回";
  if (page === "ledger" && row.payment_status === "DUPLICATE_PAID_REFUNDED") return "重复实扣已退回";
  if (page === "ledger" && row.payment_status === "DUPLICATE_PAID_PENDING_REFUND" && row.refund_status === "FAILED") return "重复实扣退回失败";
  if (page === "ledger") return row.payment_status === "FAILED" ? "支付失败" : issues[row.exception_code] || states[row.reconcile_status];
  return states[row.order_status || row.status] || row.status;
}

function matches(r) {
  return JSON.stringify(r).toLowerCase().includes($("search").value.trim().toLowerCase());
}

function render() {
  const all = rows.filter(matches).filter(r => page !== "reviews" || !reviewRating || r.rating === reviewRating);
  const filters = ["全部",...new Set(rows.map(tag))];
  if (!filters.includes(filter)) filter = "全部";
  $("filters").replaceChildren(...filters.map(name => {
    const count = name === "全部" ? all.length : all.filter(r => tag(r) === name).length;
    return btn(name + " " + count, () => {filter = name; render();}, name === filter ? "active" : "");
  }));
  if (page === "reviews") {
    const stars = node("select");
    stars.setAttribute("aria-label","评价星级");
    for (let n=0; n<=5; n++) stars.add(new Option(n ? n+" 星" : "全部星级",n,false,n === reviewRating));
    stars.onchange = () => { reviewRating = Number(stars.value); render(); };
    $("filters").append(stars);
  }
  const visible = all.filter(r => filter === "全部" || tag(r) === filter);
  const content = $("content");
  if (!visible.length) {
    selected = null;
    const hints = {products:"本店还没有商品。新增或导入后，顾客就可以查询商品资料。", articles:"本店知识库为空。添加公开条款后，客服就能根据条款回答问题。"};
    content.replaceChildren(node("div",rows.length ? "没有匹配的记录，请调整搜索或筛选条件。" : hints[page] || "暂无记录","empty"));
    return;
  }
  if (page === "coupons" || page === "reviews") return customerRows(visible);
  if (page === "tickets" || page === "conversations") return inbox(visible);
  if (page === "sales" || page === "ledger") return tradeRows(visible);
  const headers = {
    products:["商品","售价","商品别名","状态","操作"],
    articles:["条款名称","内容摘要","资料来源","可见范围","操作"],
    orders:["订单号","商品","运单号","订单状态","操作"]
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
      controls.classList.add("product-actions");
      controls.append(btn("编辑",() => product(r),"plain"),btn("图片与规格",() => variants(r),"plain"));
    } else if (page === "articles") {
      name = group("", node("strong",r.title),node("span",r.id,"small"));
      a = r.text;
      b = r.visibility === "public" ? "售后政策" : "坐席手册";
      controls.append(btn("编辑",() => article(r),"plain"));
    } else {
      name = group("",node("strong",r.id),node("span",r.carrier || "未揽收","small"));
      a = r.name || store.products[r.product].name;
      b = r.tracking || "—";
      if (!r.order_status) controls.append(btn("更新物流",() => order(r),"plain"));
      if (["PAID","SHIPPED"].includes(r.order_status)) {
        controls.append(btn(r.order_status === "PAID" ? "填写发货" : "追加节点", () => shipment(r),"plain"));
      }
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
async function variants(row) {
  const path = shopApi() + "products/" + encodeURIComponent(row.id);
  const [{images}, product] = await Promise.all([request(path+"/images"),request(path+"/skus")]);
  const area = group("variants",node("h3","商品图片 · " + images.length + "/10"));
  const action = (label, run) => btn(label, async () => {
    if (area.inert) return;
    area.inert = true;
    try {
      await run();
      await variants(row);
      await refresh();
    } catch (err) {
      $("editError").textContent = err.message;
    } finally { area.inert = false; }
  }, "plain");
  const ids = images.map(image => image.id);
  const reorder = (order, primary) => request(path+"/images/reorder","PUT",{image_ids:order,primary_image_id:primary});
  images.forEach((image,index) => {
    const photo = node("img");
    photo.src = image.url;
    photo.alt = image.is_primary ? "主图" : "详情图 " + index;
    const line = group("row",photo,node("span",photo.alt,"info"));
    if (index > 1) line.append(action("上移",() => {
      const order = ids.slice();
      [order[index-1],order[index]] = [order[index],order[index-1]];
      return reorder(order,ids[0]);
    }));
    if (index) line.append(action("设为主图",() => reorder(ids,image.id)));
    line.append(action("删除",() => confirm("确定删除这张图片？") && request(path+"/images/"+image.id,"DELETE")));
    area.append(line);
  });
  if (images.length < 10) {
    const input = node("input");
    input.type = "file";
    input.accept = "image/png,image/jpeg,image/webp";
    input.setAttribute("aria-label","选择商品图片");
    area.append(group("row",input,action("上传图片",() => {
      if (!input.files.length) throw Error("请先选择 PNG、JPEG 或 WebP 图片");
      const data = new FormData();
      data.append("file",input.files[0]);
      return request(path+"/images","POST",data);
    })));
  }
  area.append(node("h3","商品规格 · " + product.skus.length + "/20"));
  for (const sku of product.skus) {
    const text = (sku.is_default ? "默认 · " : "") + sku.spec_name;
    const info = group("info",node("strong",text),node("div","¥" + (sku.price_cents/100).toFixed(2) + " · 库存 " + sku.stock_qty + (sku.status === "ACTIVE" ? "" : " · 已下架"),"small"));
    const line = group("row",info,btn("编辑",() => editSku(path,images,sku),"plain"));
    if (product.skus.length > 1) line.append(action("删除",() => confirm("确定删除规格「" + sku.spec_name + "」？") && request(path+"/skus/"+sku.sku_id,"DELETE")));
    area.append(line);
  }
  if (product.skus.length < 20) area.append(btn("＋ 新增规格",() => editSku(path,images),"plain"));
  area.append(node("p","图片和规格操作即时生效。分类修改后请单独保存。","hint"));
  modal(row.name,[area,field("商品分类","category",product.category,"text",false)],async values => {
    return request(path+"/category","PUT",{category:values.category});
  },"保存分类");
}

function option(label,key,entries,value) {
  const wrapper = node("label",label), select = node("select");
  select.name = key;
  for (const [text,id] of entries) select.add(new Option(text,id,false,id === value));
  wrapper.append(select);
  return wrapper;
}

function editSku(path,images,sku) {
  const pictures = [["跟随商品主图",""],...images.map((image,index) => [index ? "详情图 "+index : "当前主图",image.url])];
  if (sku?.image_url && !pictures.some(entry => entry[1] === sku.image_url)) pictures.push(["原规格图",sku.image_url]);
  const attrs = Object.entries(sku?.spec_attrs || {}).map(pair => pair.join("：")).join("\n");
  modal(sku ? "编辑规格" : "新增规格",[
    field("规格名称","spec_name",sku?.spec_name), field("属性（每行如 颜色：白，最多两行）","attrs",attrs,"textarea",false),
    field("售价（分）","price",String(sku?.price_cents ?? 0),"number"), field("可售库存","stock",String(sku?.stock_qty ?? 0),"number"),
    field("排序序号","sort",String(sku?.sort_order ?? 0),"number"),option("规格图片","image",pictures,sku?.image_url),
    option("销售状态","status",[["在售","ACTIVE"],["下架","OFF_SHELF"]],sku?.status),
    option("默认规格","primary",sku?.is_default ? [["是","1"]] : [["否","0"],["是","1"]],sku?.is_default ? "1" : "0")
  ],values => {
    const pairs = lines(values.attrs).map(line => line.split(/[：:]/).map(value => value.trim()));
    if (pairs.length > 2 || pairs.some(pair => pair.length !== 2 || !pair[0] || !pair[1])) throw Error("请检查属性格式");
    return request(path+"/skus"+(sku ? "/"+sku.sku_id : ""),sku ? "PUT" : "POST",{
      spec_name:values.spec_name,spec_attrs:Object.fromEntries(pairs),price_cents:Number(values.price),stock_qty:Number(values.stock),
      status:values.status,image_url:values.image,is_default:values.primary === "1",sort_order:Number(values.sort)
    });
  });
}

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

const states = {
  PENDING_PAYMENT:"待支付", CANCELED:"已取消", PAID:"待发货", SHIPPED:"已发货", COMPLETED:"已完成",
  AFTER_SALE_OPEN:"售后中", REQUESTED:"待审核", AWAITING_RETURN_SHIPMENT:"待寄回",
  RETURN_IN_TRANSIT:"退货在途", REFUND_FAILED:"退款失败", REFUNDED:"已退款", REJECTED:"已驳回",
  MATCHED:"已核对", RESOLVED_REFUNDED:"已退回", EXCEPTION:"待核查", FAILED:"支付失败", SUCCEEDED:"支付成功"
};
const issues = {LATE_PAYMENT_ON_CANCELED_ORDER:"迟到支付待退回", PAYMENT_AMOUNT_MISMATCH:"金额不符挂账",
  DUPLICATE_PAYMENT_ON_PAID_ORDER:"重复实扣待退回",
  REFUND_FAILED:"退款失败", ORDER_PAYMENT_MISMATCH:"订单金额不符", ORDER_PAYMENT_MISSING:"缺少支付流水"};
const reasons = {BUYER_MIND_CHANGED:"不想要了 / 拍错了", DAMAGED:"商品破损或质量问题",
  WRONG_ITEM:"发错货 / 漏发", NOT_SHIPPED_TIMEOUT:"长时间未发货", OTHER:"其他原因"};
const shopApi = () => api + "stores/" + (store.id || "default") + "/";
const money = cents => "¥" + (cents / 100).toFixed(2);

function shipment(r) {
  const ship = r.order_status === "PAID";
  const fields = [field("承运商","logistics_company",r.carrier), field("运单号","logistics_no",r.tracking)];
  if (ship) {
    const a = r.address;
    if (a) fields.unshift(node("p",[a.recipient_name,a.recipient_phone,a.province,a.city,a.district,a.detail_address].join(" ")));
    fields.push(field("发货备注（选填）","note","","text",false));
  } else {
    const select = node("select");
    select.name = "logistics_status";
    select.add(new Option("运输中","IN_TRANSIT"));
    select.add(new Option("已送达","DELIVERED"));
    select.value = r.status;
    fields.push(select,field("物流节点","event_description"));
  }
  modal((ship ? "填写发货" : "追加节点") + " · " + r.id,fields,
    v => request(shopApi()+"orders/"+r.id+(ship ? "/ship" : "/logistics"),ship ? "POST" : "PUT",v),
    ship ? "确认发货" : "添加节点");
}

async function refreshTrade(here) {
  const ledger = here === "ledger";
  const path = shopApi() + (ledger ? "reconciliation/items" : here === "sales" ? "after-sales" : here);
  const records = [];
  for (let index = 1; ; index++) {
    const result = await request(path + "?page_size=50&page=" + index);
    if (page !== here) return;
    records.push(...result.items);
    if (!result.has_more) break;
  }
  const totals = ledger && await request(shopApi()+"reconciliation/summary");
  if (page !== here) return;
  rows = records;
  $("actions").replaceChildren(btn("刷新",refresh));
  if (here === "coupons") $("actions").append(btn("＋ 新建满减券",() => couponDialog(),"primary"));
  if (ledger) {
    $("totals").hidden = false;
    $("totals").replaceChildren(...[
      ["实收支付流水",money(totals.total_paid_cents)],["有效订单实付",money(totals.valid_orders_paid_cents)],
      ["累计成功退款",money(totals.total_refunded_cents)],["净收款",money(totals.net_received_cents)],
      ["异常挂账笔数",totals.exception_count + " 笔"]
    ].map(([label,value]) => group("panel",node("span",label,"small"),node("strong",value))));
    $("description").textContent = totals.is_balanced ? "本店账目已核对，暂无未处理异常。" :
      "本店待核查金额 " + money(totals.exception_amount_cents) + "，请查看下方异常流水。";
    if (!store.id) $("actions").append(btn("跨店汇总",systemSummary));
  }
  render();
}

async function systemSummary() {
  const result = await request(api+"reconciliation/system-summary");
  const entries = [ {...result,name:"全部店铺"}, ...result.stores ];
  modal("跨店汇总",entries.map(r => group("",node("strong",r.name),
    node("p","实收 "+money(r.total_paid_cents)+" · 订单 "+money(r.valid_orders_paid_cents)+
      " · 退款 "+money(r.total_refunded_cents)+" · 异常 "+r.exception_count+" 笔"))), () => ({}), "关闭");
}

function tradeRows(items) {
  const ledger = page === "ledger";
  const headers = ledger ? ["订单 / 支付交易号","订单状态","实收 / 退款","核对结果","处理"] :
    ["订单 / 售后单号","售后原因","申请退款","售后状态","处理"];
  const content = $("content");
  content.replaceChildren(group("data head",...headers.map(h => node("div",h))));
  for (const r of items) {
    const controls = group("choices");
    const name = group("",node("strong",r.order_no),node("span",r.provider_trade_no || r.after_sale_no || "—","small"));
    const duplicate = r.payment_status === "DUPLICATE_PAID_PENDING_REFUND";
    if (ledger && (duplicate || r.payment_status === "LATE_PAID_PENDING_REFUND") && r.refund_id) {
      controls.append(btn("执行原路退回",() => modal("执行原路退回",[
        node("p","确认将订单 "+r.order_no+(duplicate ? " 的重复实扣 " : " 的迟到款 ")+money(r.refund_cents)+" 原路退回？订单状态不变。")
      ],() => request(shopApi()+"reconciliation/refunds/"+r.refund_id+"/execute","POST",{}),"确认退回"),"plain"));
    } else if (!ledger) {
      const action = {REQUESTED:"审核申请",RETURN_IN_TRANSIT:"签收退款",REFUND_FAILED:"重试退款"}[r.status];
      controls.append(btn(action || "查看详情", () => saleDialog(r), "plain"));
      if (["REQUESTED","RETURN_IN_TRANSIT"].includes(r.status)) controls.append(btn("驳回",() => saleDialog(r,true),"plain"));
    }
    const info = ledger ? states[r.order_status] : (r.type === "REFUND_ONLY" ? "仅退款" : "退货退款");
    const amount = ledger ? (r.currency === "CNY" ? money(r.paid_cents) : r.currency+" "+(r.paid_cents/100).toFixed(2)) : money(r.refund_cents);
    const sub = ledger ? (r.refund_status === "SUCCEEDED" ? "已退 "+money(r.refund_cents) : "") : reasons[r.reason_code];
    content.append(group("data",name,group("",node("span",info),node("span",sub,"small")),node("div",amount),
      group("",node("span",tag(r),"status"+(r.reconcile_status === "EXCEPTION" ? " exception" : ""))), controls));
  }
}

function saleDialog(r, reject=false) {
  const receive = r.status === "RETURN_IN_TRANSIT";
  const retry = r.status === "REFUND_FAILED";
  const address = r.status === "REQUESTED" && r.type === "RETURN_REFUND";
  const action = retry ? "retry-refund" : receive ? "confirm-return" : "review";
  const fields = [node("p","订单 "+r.order_no+" · "+money(r.refund_cents)),
    node("p",reasons[r.reason_code]+" "+r.reason_text)];
  for (const url of r.evidence_urls) {
    const link = node("a","查看凭证");
    link.href = url;
    link.target = "_blank";
    link.rel = "noopener noreferrer";
    fields.push(link);
  }
  if (r.return_address) {
    const a = r.return_address;
    fields.push(node("p","退货地址 · "+[a.recipient_name,a.recipient_phone,a.detail_address].join(" ")));
  }
  if (r.return_logistics_no) fields.push(node("p",r.return_logistics_company+" · "+r.return_logistics_no));
  if (r.merchant_reject_reason) fields.push(node("p","驳回理由 · "+r.merchant_reject_reason));
  if (!receive && !retry && r.status !== "REQUESTED") return modal("售后详情",fields,() => ({}),"关闭");
  const title = reject ? "驳回申请" : retry ? "重试退款" : receive ? "确认签收并退款" : address ? "同意退货" : "同意退款";
  if (reject) fields.push(field("驳回理由（2–200 字）","reject_reason","","textarea"));
  else if (address) fields.push(field("退货收件人","recipient_name"),field("联系电话","recipient_phone","", "tel"),
    field("退货详细地址","detail_address"));
  else fields.push(node("p",r.type === "REFUND_ONLY" ? "退款成功后将回补库存。" : "退货退款不会自动回补库存，请验货后手动处理。"));
  modal(title,fields,v => request(shopApi()+"after-sales/"+r.after_sale_no+"/"+action,"POST",
    retry ? {} : reject ? {decision:"REJECT",...v} : {decision:"APPROVE",return_address:address ? v : undefined}),title);
}

let reviewRating = 0;

function customerRows(items) {
  const coupons = page === "coupons", content = $("content");
  const headers = coupons ? ["券名与有效期","使用条件","已领 / 总量","状态","操作"] :
    ["商品与买家","评价与回复","评分","状态","操作"];
  content.replaceChildren(group("data head",...headers.map(h => node("div",h))));
  for (const r of items) {
    const controls = group("choices"), state = group("",node("span",tag(r),"status"));
    const path = shopApi()+page+"/"+r.id;
    if (coupons) {
      const dates = r.valid_days ? "领取后 "+r.valid_days+" 天有效" :
        [r.valid_from,r.valid_until].map(s => new Date(s).toLocaleString()).join(" 至 ");
      const toggle = r.status === "ACTIVE" ? "停用" : "启用";
      controls.append(btn("编辑",() => couponDialog(r),"plain"),btn(toggle,async () => {
        await request(path,"PUT",{status:r.status === "ACTIVE" ? "DISABLED" : "ACTIVE"});
        await refresh();
      },"plain"));
      content.append(group("data",group("",node("strong",r.name),node("span",dates,"small")),
        group("",node("div","满 "+money(r.min_spend_cents)+" 减 "+money(r.discount_cents)),
          node("span","每人限 "+r.per_user_limit+" 张","small")),
        group("",node("div",r.claimed_count+" / "+r.total_quota),node("span","剩余 "+r.remaining_quota+" · 已用 "+r.used_count,"small")),
        state,controls));
    } else {
      const hidden = r.status === "HIDDEN", action = hidden ? "恢复展示" : "隐藏评价";
      const text = group("",node("div",r.content || "该买家未填写文字评价"));
      for (const image of r.images) {
        const link = node("a"), thumb = node("img");
        link.href = thumb.src = image.url;
        link.target = "_blank";
        link.rel = "noopener";
        thumb.alt = "查看晒单图";
        thumb.loading = "lazy";
        link.append(thumb);
        text.append(link);
      }
      if (r.merchant_reply) text.append(node("span","商家回复："+r.merchant_reply,"small"));
      if (r.hidden_reason) state.append(node("span",r.hidden_reason,"small"));
      controls.append(btn(r.merchant_reply ? "编辑回复" : "回复",() => modal("回复买家",[
        node("p",r.content),field("公开回复（1–500 字）","reply",r.merchant_reply,"textarea")
      ],v => request(path+"/reply","PUT",v)),"plain"),btn(action,() => modal(action,[
        hidden ? node("p","恢复后将重新计入商品评分。") : field("内部原因（选填，最多 120 字）","reason","","text",false)
      ],v => request(path+"/visibility","PUT",{visible:hidden,...v}),action),"plain"));
      content.append(group("data",group("",node("strong",r.product_code+" · "+r.sku_name_snapshot),
        node("span",r.author_name+" · "+new Date(r.created_at).toLocaleString(),"small")),text,
        node("div",r.rating+" 星"),state,controls));
    }
  }
}

function couponDialog(r) {
  const fields = [field("券名（2–40 字）","name",r?.name),field("发行总量（1–100000 张）","total_quota",r?.total_quota,"number")];
  if (r?.claimed_count) {
    fields.push(node("p","已有 "+r.claimed_count+" 张被领取，不能再修改满减条件、限领张数和有效期。"));
  } else {
    const validity = option("有效期","validity_type",[["领取后生效","DAYS_AFTER_CLAIM"],["固定起止时间","FIXED_RANGE"]],r?.validity_type);
    const days = field("领取后有效天数（1–365）","valid_days",r?.valid_days || 7,"number");
    const range = ["valid_from","valid_until"].map((key,i) => {
      const date = r?.[key] && new Date(r[key]);
      const local = date && new Date(date.getTime()-date.getTimezoneOffset()*60000).toISOString().slice(0,16);
      return field((i ? "截止" : "开始")+"时间（本地时间）",key,local,"datetime-local");
    });
    const select = validity.querySelector("select");
    select.onchange = () => {
      const fixed = select.value === "FIXED_RANGE";
      days.hidden = days.querySelector("input").disabled = fixed;
      for (const el of range) el.hidden = el.querySelector("input").disabled = !fixed;
    };
    select.onchange();
    fields.push(field("满多少分可用（至少 2 分）","min_spend_cents",r?.min_spend_cents,"number"),
      field("减免金额（分，须低于门槛）","discount_cents",r?.discount_cents,"number"),
      field("每人限领（1–20 张）","per_user_limit",r?.per_user_limit || 1,"number"),validity,days,...range);
  }
  modal(r ? "编辑满减券" : "新建满减券",fields,v => {
    for (const key of ["total_quota","min_spend_cents","discount_cents","per_user_limit","valid_days"])
      if (key in v) v[key] = Number(v[key]);
    for (const key of ["valid_from","valid_until"]) if (key in v) v[key] = new Date(v[key]).toISOString();
    return request(shopApi()+"coupons"+(r ? "/"+r.id : ""),r ? "PUT" : "POST",v);
  });
}

if (token) login(true);
