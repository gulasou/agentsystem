const state = {
  conversation: null,
  lastReply: 0,
  followUpTo: null,
  productId: null,
  productQuestion: null,
  turns: [],
  checkedArticles: new Set(),
  lastTicket: null,
};

const el = (id) => document.getElementById(id);
const storeId = location.pathname.startsWith("/s/") ? location.pathname.slice(3) : "";
function shopFetch(path, options) {
  const url = new URL(path, location.origin);
  if (storeId) url.searchParams.set("store", storeId);
  return fetch(url, options);
}
const toolLabels = {
  search_products: "商品资料",
  search_knowledge: "售后政策",
  query_logistics: "物流查询",
  transfer_to_human: "转人工",
};

async function loadShop() {
  const response = await shopFetch("/demo/shop");
  if (!response.ok) throw Error("加载店铺失败");
  const shop = await response.json();
  el("storeName").textContent = shop.name;
  document.title = shop.name + " · 智能客服";
  el("roleHint").textContent = shop.id ? "本店客服 · 商品与售后咨询" : "本地演示 · 商品、订单和物流均为模拟数据";
  const samples = document.querySelector(".samples");
  if (shop.id) {
    samples.replaceChildren(...shop.topics.map(title => {
      const button = document.createElement("button");
      button.type = "button";
      button.className = "sample-btn";
      button.textContent = title;
      button.onclick = () => sendQuestion(title);
      return button;
    }));
  }
  samples.classList.toggle("hidden", !samples.children.length);
  el("orderTitle").hidden = !shop.orders.length;
  el("productList").replaceChildren();
  el("orderList").replaceChildren();
  if (!shop.products.length) el("productList").textContent = "本店暂无上架商品";
  for (const item of [...shop.products, ...shop.orders]) {
    const btn = document.createElement("button");
    btn.className = "shop-item";
    if (!shop.id && ["P-01","P-02"].includes(item.id)) {
      const image = document.createElement("img");
      image.src = '/static/' + encodeURIComponent(item.id) + '.svg';
      image.alt = "";
      btn.append(image);
    }
    const info = document.createElement("span");
    info.textContent = item.name;
    const detail = document.createElement("small");
    detail.textContent = item.number || item.price;
    info.append(detail);
    const action = document.createElement("span");
    action.textContent = item.number ? "查物流" : "看详情";
    btn.append(info, action);
    btn.addEventListener("click", () => {
      sendQuestion(item.number ? '查物流 ' + item.number : '介绍一下' + item.name);
      el("chatView").scrollIntoView({ block: "nearest" });
    });
    el(item.number ? "orderList" : "productList").append(btn);
  }
}

function addBadge(parent, text, cls = "") {
  const span = document.createElement("span");
  span.className = `badge ${cls}`.trim();
  span.textContent = text;
  parent.appendChild(span);
}

async function openArticle(articleId) {
  const res = await shopFetch(`/articles/${encodeURIComponent(articleId)}`);
  el("articleTitle").textContent = "资料原文 · " + articleId;
  el("articleBody").textContent = res.ok ? await res.text() : "当前身份无权查看该条款或条款不存在。";
  el("articleDrawer").classList.remove("hidden");
  document.querySelector(".layout").classList.add("with-drawer");
  el("articleDrawer").scrollIntoView({ block: "nearest" });
}

function appendMessage(who, text, meta = null) {
  const box = document.createElement("div");
  box.className = `msg ${who}`;
  const body = document.createElement("div");
  body.textContent = text;
  box.appendChild(body);
  if (meta) {
    const row = document.createElement("div");
    row.className = "badges";
    if (meta.action === "handoff") addBadge(row, "建议转人工", "handoff");
    if (meta.model_error) addBadge(row, "模型未完成回答，已使用本地规则", "clarify");
    else if (meta.tool) addBadge(row, meta.model + " · " + toolLabels[meta.tool]);
    if (meta.shipment) addBadge(row, meta.remote ? "物流接口" : "模拟物流");
    for (const item of meta.citations || []) {
      if (item.visibility === "internal") addBadge(row, "仅内部可见", "internal");
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "cite-btn";
      btn.textContent = `${item.id} ${item.title}（查看原文）`;
      btn.addEventListener("click", () => openArticle(item.id));
      row.appendChild(btn);
    }
    box.appendChild(row);
  }
  el("messages").appendChild(box);
  el("messages").scrollTop = el("messages").scrollHeight;
}

function syncFollowUpBar() {
  el("followUpBar").classList.toggle("product", Boolean(state.productId));
  if (state.followUpTo || state.productId) {
    el("followUpText").textContent = state.followUpTo === "shipping"
      ? "等待订单号或运单号"
      : state.productId ? "可以继续问这款商品的其他细节" : "请补充上面提到的条件";
    el("followUpBar").classList.remove("hidden");
  } else {
    el("followUpBar").classList.add("hidden");
  }
}

function openHandoffPanel() {
  el("ticketQuestion").value = state.turns.findLast((t) => t.role === "user")?.text || "";
  el("ticketSummary").value = state.turns.map((t) => `${t.role === "user" ? "客户" : "助手"}：${t.text}`).join("\n").slice(-2000);
  const ids = Array.from(state.checkedArticles);
  el("ticketChecked").textContent = `已查资料：${ids.length ? ids.join("、") : "无"}`;
  el("handoffPanel").classList.remove("hidden");
}

async function sendQuestion(question) {
  if (el("questionInput").readOnly) return;
  const buttons = document.querySelectorAll("#chatView button, #shopView button");
  el("questionInput").readOnly = true;
  const submit = el("chatForm").querySelector('[type="submit"]');
  submit.textContent = "查询中…";
  buttons.forEach(btn => btn.disabled = true);
  try {
    await requestAnswer(question);
  } catch {
    appendMessage("bot", "暂时无法连接客服，请稍后再试。");
  } finally {
    el("questionInput").readOnly = false;
    submit.textContent = "发送";
    buttons.forEach(btn => btn.disabled = false);
  }
}

async function requestAnswer(question) {
  const q = question.trim();
  if (!q) return;
  appendMessage("user", q);
  state.turns.push({ role: "user", text: q });
  const payload = { question: q };
  if (state.followUpTo) payload.follow_up_to = state.followUpTo;
  if (state.productId) payload.product_id = state.productId;
  if (state.productQuestion) payload.product_question = state.productQuestion;

  const res = await shopFetch("/chat", {
    method: "POST",
    headers: { "Content-Type": "application/json", ...(state.conversation && {"X-Conversation-Token": state.conversation}) },
    body: JSON.stringify(payload),
  });
  const data = await res.json();
  if (!res.ok) {
    appendMessage("bot", data.detail || "请求失败");
    return;
  }
  state.conversation = data.conversation_token;
  for (const item of data.citations || []) state.checkedArticles.add(item.id);
  appendMessage("bot", data.answer, data);
  state.turns.push({ role: "bot", text: data.answer });
  state.followUpTo = data.action === "clarify" ? data.follow_up_to : null;
  state.productId = data.product_id || null;
  state.productQuestion = data.product_question || null;
  syncFollowUpBar();
  if (data.action === "handoff") openHandoffPanel();
}

let refreshing = false;
async function refreshReplies() {
  const token = state.conversation;
  if (!token || refreshing || document.hidden) return;
  refreshing = true;
  try {
    const response = await shopFetch("/chat/updates?after=" + state.lastReply, {
      headers: { "X-Conversation-Token": token }, cache: "no-store"
    });
    if (!response.ok) return;
    const data = await response.json();
    if (token !== state.conversation) return;
    el("assistantName").textContent = data.human ? "人工坐席接待中" : "店铺助手";
    for (const reply of data.replies) {
      state.lastReply = reply.id;
      appendMessage("bot", "人工客服 · " + reply.body);
      state.turns.push({role: "bot", text: "人工客服 · " + reply.body});
    }
  } catch {
    el("assistantName").textContent = "正在重新连接…";
  } finally {
    refreshing = false;
  }
}
setInterval(refreshReplies, 2500);
document.addEventListener("visibilitychange", refreshReplies);

function renderCustomerTicket(ticket) {
  el("customerTicketBox").classList.remove("hidden");
  el("customerTicketTitle").textContent = `工单 ${ticket.ticket_id} · 状态：${ticket.status}`;
  el("customerTicketStatus").textContent = `创建时间：${ticket.created_at} ｜ 已查条款：${ticket.checked_articles.join("、") || "无"}`;
  el("customerTicketReply").textContent = ticket.agent_reply ? `坐席回复：${ticket.agent_reply}` : "暂未收到坐席回复，请稍后刷新查看。";
}

async function refreshCustomerTicket() {
  if (!state.lastTicket) return;
  const { ticket_id, ticket_token } = state.lastTicket;
  const res = await shopFetch(`/tickets/${encodeURIComponent(ticket_id)}`, {
    headers: { "X-Ticket-Token": ticket_token }, cache: "no-store"
  });
  if (res.ok) renderCustomerTicket(await res.json());
}

document.querySelectorAll(".sample-btn").forEach((btn) => {
  btn.addEventListener("click", () => sendQuestion(btn.dataset.q));
});

el("chatForm").addEventListener("submit", (e) => {
  e.preventDefault();
  const q = el("questionInput").value;
  el("questionInput").value = "";
  sendQuestion(q);
});

function resetChat() {
  state.conversation = null;
  state.lastReply = 0;
  el("assistantName").textContent = "店铺助手";
  state.followUpTo = null;
  state.productId = null;
  state.productQuestion = null;
  state.turns = [];
  state.checkedArticles.clear();
  el("messages").replaceChildren();
  const intro = storeId ? "想了解商品或咨询售后问题吗？" : "想了解商品、查询物流，还是咨询退换货？";
  appendMessage("bot", "您好，欢迎来到" + el("storeName").textContent + "！\n" + intro);
  el("questionInput").value = "";
  el("closeArticleBtn").click();
  el("handoffPanel").classList.add("hidden");
  syncFollowUpBar();
}

el("resetChatBtn").addEventListener("click", resetChat);

el("openHandoffBtn").addEventListener("click", openHandoffPanel);
el("cancelHandoffBtn").addEventListener("click", () => el("handoffPanel").classList.add("hidden"));

el("ticketForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const res = await shopFetch("/tickets", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      question: el("ticketQuestion").value.trim(),
      summary: el("ticketSummary").value.trim(),
      checked_articles: Array.from(state.checkedArticles),
      contact: el("ticketContact").value.trim(),
    }),
  });
  if (!res.ok) return;
  const ticket = await res.json();
  state.lastTicket = { ticket_id: ticket.ticket_id, ticket_token: ticket.ticket_token };
  el("handoffPanel").classList.add("hidden");
  renderCustomerTicket(ticket);
});

el("refreshCustomerTicketBtn").addEventListener("click", refreshCustomerTicket);
el("closeArticleBtn").addEventListener("click", () => {
  el("articleDrawer").classList.add("hidden");
  document.querySelector(".layout").classList.remove("with-drawer");
});

loadShop().then(resetChat).catch(() => appendMessage("bot","加载店铺失败，请刷新页面。"));
document.addEventListener("visibilitychange", () => {
  if (!document.hidden) loadShop();
});
