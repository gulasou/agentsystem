package cn.songyu.mall;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import static android.view.ViewGroup.LayoutParams.*;
import static cn.songyu.mall.Api.json;

public class MainActivity extends Activity {
    static final int INK = 0xff182f28, GREEN = 0xff215b46, LIGHT = 0xffe5eee6,
            MUTED = 0xff61716a, WHITE = 0xffffffff, CLAY = 0xffa34625;
    static final String[] TABS = {"商城", "购物车", "订单", "客服"};
    static final int[] ICONS = {R.drawable.home, R.drawable.bag, R.drawable.orders, R.drawable.chat};
    final ExecutorService network = Executors.newFixedThreadPool(2);
    final Handler handler = new Handler(Looper.getMainLooper());
    final Map<String, JSONObject> products = new LinkedHashMap<>();
    final Map<String, Integer> cart = new TreeMap<>();
    final List<JSONObject> messages = new ArrayList<>();
    SharedPreferences prefs;
    Api api;
    String name, detail, filter = "", conversation = "", product, follow, pending, ticketId, ticketToken;
    JSONArray orders = new JSONArray();
    int tab, lastReply;
    boolean offline = true, loading, sending, placing;
    LinearLayout root, page;
    ScrollView scroll;
    EditText input;

    static String id() { return UUID.randomUUID().toString().replace("-", ""); }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("mall", MODE_PRIVATE);
        if (!prefs.contains("customer")) prefs.edit().putString("customer", id()).apply();
        root = box(false, 0);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        setContentView(root);
        openStore(prefs.getString("store", ""));
    }

    void openStore(String store) {
        api = new Api(prefs.getString("customer", ""), store);
        prefs.edit().putString("store", store).apply();
        name = store.isEmpty() ? "松屿生活" : "店铺";
        orders = new JSONArray();
        products.clear();
        cart.clear();
        for (String key : prefs.getAll().keySet()) {
            String prefix = store + ":cart:";
            if (key.startsWith(prefix)) cart.put(key.substring(prefix.length()), prefs.getInt(key, 0));
        }
        tab = lastReply = 0;
        sending = loading = false;
        offline = true;
        detail = product = follow = pending = null;
        conversation = filter = "";
        messages.clear();
        ticketId = prefs.getString(store + ":ticket", null);
        ticketToken = prefs.getString(store + ":access", null);
        if (store.isEmpty()) {
            try (Scanner file = new Scanner(getAssets().open("products.json"), "UTF-8")) {
                JSONObject demo = new JSONObject(file.useDelimiter("\\A").next());
                for (Iterator<String> it = demo.keys(); it.hasNext();) {
                    String sku = it.next();
                    products.put(sku, demo.getJSONObject(sku).put("id", sku));
                }
            } catch (IOException | JSONException e) {
                toast("未能加载本地样品");
            }
        }
        render();
        refresh();
    }

    void request(String path, JSONObject body, Consumer<JSONObject> done, Consumer<String> failed) {
        Api source = api;
        String token = path.startsWith("/chat") ? conversation : "";
        network.execute(() -> {
            try {
                JSONObject response = source.call(path, body, token);
                handler.post(() -> { if (api == source) done.accept(response); });
            } catch (IOException | JSONException e) {
                String reason = e.getClass() == IOException.class ? e.getMessage() : "无法连接商城，请检查 USB 连接和电脑端服务";
                handler.post(() -> { if (api == source) failed.accept(reason); });
            }
        });
    }

    void refresh() {
        if (loading || placing) return;
        loading = true;
        request("/mall", null, data -> {
            loading = offline = false;
            name = data.optString("name");
            orders = data.optJSONArray("orders");
            products.clear();
            JSONArray items = data.optJSONArray("products");
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                products.put(item.optString("id"), item);
            }
            for (String sku : new ArrayList<>(cart.keySet()))
                if (!products.containsKey(sku) || price(sku) <= 0) {
                    change(sku, 0);
                    toast("已移除不可购买的商品");
                }
            if (detail != null && !products.containsKey(detail)) detail = null;
            render();
        }, reason -> {
            loading = false;
            offline = true;
            render();
            toast(reason);
        });
    }

    int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    LinearLayout box(boolean row, int padding) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(row ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        if (row) layout.setGravity(Gravity.CENTER_VERTICAL);
        int p = dp(padding);
        layout.setPadding(p, p, p, p);
        return layout;
    }

    void round(View view, int color, int radius) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(radius));
        view.setBackground(bg);
        view.setClipToOutline(true);
    }

    TextView label(String text, int size, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(size);
        v.setTextColor(color);
        v.setIncludeFontPadding(false);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setPadding(0, dp(4), 0, dp(4));
        return v;
    }

    TextView button(String title, boolean primary, Runnable action) {
        TextView v = label(title, 14, primary ? WHITE : GREEN, true);
        v.setGravity(Gravity.CENTER);
        v.setMinHeight(dp(44));
        v.setMinWidth(dp(44));
        v.setPadding(dp(12), dp(6), dp(12), dp(6));
        round(v, primary ? GREEN : LIGHT, 24);
        v.setOnClickListener(ignored -> action.run());
        v.setFocusable(true);
        return v;
    }

    void flex(LinearLayout row, View v) {
        row.addView(v, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
    }

    void gap(LinearLayout parent, int size) { parent.addView(new Space(this), dp(size), dp(size)); }

    ImageView image(int resource) {
        ImageView v = new ImageView(this);
        v.setImageResource(resource);
        v.setScaleType(ImageView.ScaleType.CENTER_CROP);
        round(v, LIGHT, 14);
        return v;
    }

    String money(long cents) {
        return cents % 100 == 0 ? "¥" + cents / 100 : String.format(Locale.CHINA, "¥%.2f", cents / 100.0);
    }

    long price(String sku) { return products.get(sku).optLong("cents", 0); }

    ImageView photo(String sku) {
        if (api.store.isEmpty() && sku.equals("P-01")) return image(R.drawable.cup);
        if (api.store.isEmpty() && sku.equals("P-02")) return image(R.drawable.tote);
        ImageView v = image(R.drawable.bag);
        v.setScaleType(ImageView.ScaleType.CENTER);
        return v;
    }

    void render() {
        String draft = input == null ? "" : input.getText().toString();
        input = null;
        root.removeAllViews();
        LinearLayout top = box(true, 14);
        root.addView(top, MATCH_PARENT, WRAP_CONTENT);
        if (detail != null) top.addView(button("‹", false, () -> go(0)));
        else top.addView(image(R.drawable.pine), dp(36), dp(36));
        gap(top, 10);
        TextView title = label(detail != null ? "商品详情" : tab == 0 ? name : TABS[tab], 21, INK, true);
        title.setMaxLines(2);
        flex(top, title);
        if (detail == null && tab == 0) top.addView(button("切换店铺", false, this::switchStore));
        else if (tab == 1 || tab == 2) top.addView(button("刷新", false, this::refresh));
        else {
            TextView shop = label(name, 13, MUTED, false);
            shop.setMaxWidth(dp(116));
            shop.setMaxLines(2);
            top.addView(shop);
        }
        scroll = new ScrollView(this);
        root.addView(scroll, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        page = box(false, 16);
        page.setPadding(dp(16), 0, dp(16), dp(16));
        scroll.addView(page, MATCH_PARENT, WRAP_CONTENT);
        if (offline) {
            page.addView(button("离线预览  ·  点击重连电脑端服务", false, this::refresh));
            gap(page, 14);
        }
        if (detail != null) details();
        else if (tab == 0) home();
        else if (tab == 1) basket();
        else if (tab == 2) history();
        else chat(draft);
        LinearLayout nav = box(true, 4);
        nav.setBackgroundColor(WHITE);
        for (int i = 0; i < TABS.length; i++) {
            int index = i;
            int count = cart.values().stream().mapToInt(Integer::intValue).sum();
            LinearLayout item = box(false, 5);
            item.setGravity(Gravity.CENTER);
            ImageView icon = new ImageView(this);
            icon.setImageResource(ICONS[i]);
            icon.setColorFilter(tab == i ? GREEN : MUTED);
            item.addView(icon, dp(23), dp(23));
            TextView caption = label(TABS[i] + (i == 1 && count > 0 ? " " + count : ""), 12, tab == i ? GREEN : MUTED, tab == i);
            caption.setGravity(Gravity.CENTER);
            item.addView(caption);
            if (i == tab) round(item, LIGHT, 18);
            item.setOnClickListener(v -> go(index));
            flex(nav, item);
        }
        root.addView(nav, MATCH_PARENT, WRAP_CONTENT);
    }

    void go(int index) {
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(), 0);
        tab = index;
        detail = null;
        render();
        if (tab == 2) refresh();
        if (tab == 3) poll();
    }

    void switchStore() {
        if (placing || sending) { toast("请等待当前请求完成"); return; }
        EditText code = new EditText(this);
        code.setHint("粘贴顾客链接或店铺编号");
        code.setSingleLine();
        new AlertDialog.Builder(this).setTitle("切换店铺").setView(code)
            .setNeutralButton("松屿生活", (d, w) -> openStore(""))
            .setNegativeButton("取消", null).setPositiveButton("进入", (d, w) -> {
                String store = code.getText().toString().trim().replaceFirst("^.*/s/", "");
                if (store.matches("[a-f0-9]{24}")) openStore(store);
                else toast("请输入有效的店铺编号");
            }).show();
    }

    void home() {
        if (api.store.isEmpty() && products.containsKey("P-01") && filter.isEmpty()) {
            FrameLayout banner = new FrameLayout(this);
            banner.addView(image(R.drawable.hills), MATCH_PARENT, MATCH_PARENT);
            LinearLayout copy = box(false, 18);
            copy.addView(label("松 屿  /  日 常 系 列", 11, GREEN, true));
            copy.addView(label("山野随行", 26, INK, true));
            gap(copy, 10);
            copy.addView(button("查看单品  ›", true, () -> { detail = "P-01"; render(); }), WRAP_CONTENT, WRAP_CONTENT);
            banner.addView(copy);
            page.addView(banner, MATCH_PARENT, dp(166));
            gap(page, 16);
        }
        LinearLayout row = box(true, 0);
        flex(row, label(filter.isEmpty() ? "店铺好物" : "搜索结果", 19, INK, true));
        row.addView(button(filter.isEmpty() ? "搜索商品" : "显示全部", false, () -> {
            if (!filter.isEmpty()) { filter = ""; render(); return; }
            EditText query = new EditText(this);
            query.setHint("输入商品名称");
            new AlertDialog.Builder(this).setTitle("搜索本店").setView(query)
                .setPositiveButton("搜索", (d,w) -> { filter = query.getText().toString().trim(); render(); })
                .setNegativeButton("取消", null).show();
        }));
        page.addView(row);
        int n = 0;
        for (String sku : products.keySet()) {
            JSONObject p = products.get(sku);
            String title = p.optString("name");
            if (!title.contains(filter)) continue;
            if (n++ % 2 == 0) {
                gap(page, 12);
                row = box(true, 0);
                row.setGravity(Gravity.TOP);
                page.addView(row);
            } else gap(row, 12);
            LinearLayout card = box(false, 0);
            round(card, WHITE, 16);
            card.addView(photo(sku), MATCH_PARENT, dp(162));
            LinearLayout info = box(false, 10);
            info.addView(label(title, 16, INK, true));
            JSONObject specs = p.optJSONObject("specs");
            if (specs.has("颜色")) info.addView(label(specs.optString("颜色"), 12, MUTED, false));
            LinearLayout actions = box(true, 0);
            flex(actions, label(price(sku) > 0 ? money(price(sku)) : specs.optString("售价"), 18, CLAY, true));
            if (price(sku) > 0) {
                TextView add = button("＋", true, () -> add(sku));
                add.setContentDescription("加入购物车 " + title);
                actions.addView(add);
            }
            info.addView(actions);
            card.addView(info);
            card.setOnClickListener(v -> { detail = sku; render(); });
            flex(row, card);
        }
        if (n % 2 == 1) { gap(row, 12); flex(row, new Space(this)); }
        if (n == 0) page.addView(label(filter.isEmpty() ? "本店暂无上架商品" : "没有找到相关商品", 15, MUTED, false));
        gap(page, 16);
        LinearLayout help = box(true, 15);
        round(help, LIGHT, 16);
        help.addView(image(R.drawable.chat), dp(28), dp(28));
        gap(help, 12);
        LinearLayout copy = box(false, 0);
        copy.addView(label("问问店铺客服", 16, GREEN, true));
        copy.addView(label("商品参数、物流进度和售后政策", 13, MUTED, false));
        flex(help, copy);
        help.addView(label("›", 24, GREEN, true));
        help.setOnClickListener(v -> go(3));
        page.addView(help);
    }

    void details() {
        JSONObject p = products.get(detail);
        String title = p.optString("name");
        page.addView(photo(detail), MATCH_PARENT, dp(300));
        gap(page, 12);
        page.addView(label(title, 24, INK, true));
        JSONObject specs = p.optJSONObject("specs");
        for (Iterator<String> it = specs.keys(); it.hasNext();) {
            String k = it.next();
            page.addView(label(k + "　" + specs.optString(k), 15, INK, false));
        }
        LinearLayout actions = box(true, 12);
        flex(actions, button("咨询客服", false, () -> ask("介绍一下" + title)));
        gap(actions, 10);
        if (price(detail) > 0) flex(actions, button("加入购物车", true, () -> add(detail)));
        root.addView(actions, MATCH_PARENT, WRAP_CONTENT);
    }

    void change(String sku, int count) {
        if (placing) { toast("订单提交中"); return; }
        if (count > 99) { toast("每款最多购买 99 件"); return; }
        SharedPreferences.Editor edit = prefs.edit();
        String key = api.store + ":cart:" + sku;
        if (count <= 0) { cart.remove(sku); edit.remove(key); }
        else { cart.put(sku, count); edit.putInt(key, count); }
        edit.putString(api.store + ":request", id()).apply();
    }

    void add(String sku) {
        if (offline) { toast("请先连接商城服务"); return; }
        int before = cart.getOrDefault(sku, 0);
        change(sku, before + 1);
        if (cart.getOrDefault(sku, 0) > before) toast("已加入购物车");
        int y = scroll.getScrollY();
        render();
        scroll.post(() -> scroll.scrollTo(0, y));
    }

    void empty(String title) {
        gap(page, 60);
        TextView empty = label(title, 18, MUTED, true);
        empty.setGravity(Gravity.CENTER);
        page.addView(empty);
        gap(page, 20);
        page.addView(button("去逛逛", true, () -> go(0)));
    }

    void basket() {
        if (cart.isEmpty()) { empty("购物车还是空的"); return; }
        if (offline) { page.addView(label("连接后可核对商品和结算", 16, MUTED, false)); return; }
        long total = 0;
        JSONArray items = new JSONArray();
        for (String sku : cart.keySet()) {
            int quantity = cart.get(sku);
            long price = price(sku);
            total += quantity * price;
            items.put(json("sku", sku, "quantity", quantity, "cents", price));
            LinearLayout row = box(true, 10);
            round(row, WHITE, 16);
            row.addView(photo(sku), dp(78), dp(78));
            gap(row, 10);
            LinearLayout info = box(false, 0);
            info.addView(label(products.get(sku).optString("name"), 16, INK, true));
            LinearLayout amount = box(true, 0);
            flex(amount, label(money(price), 15, CLAY, true));
            amount.addView(button(quantity == 1 ? "删" : "−", false, () -> { change(sku, quantity-1); render(); }));
            amount.addView(label("  " + quantity + "  ", 15, INK, true));
            amount.addView(button("＋", false, () -> { change(sku, quantity+1); render(); }));
            info.addView(amount);
            flex(row, info);
            page.addView(row);
            gap(page, 12);
        }
        String sum = money(total);
        page.addView(label("合计  " + sum, 20, INK, true));
        page.addView(label("模拟结算，不收款、不实际发货", 14, MUTED, false));
        gap(page, 12);
        page.addView(button(placing ? "正在提交…" : "去结算", true, () -> {
            if (placing || loading) { toast("请稍候"); return; }
            new AlertDialog.Builder(this).setTitle("确认模拟订单").setMessage(name + "　合计 " + sum + "\n不会产生真实扣款。")
                .setNegativeButton("取消", null).setPositiveButton("提交订单", (d,w) -> checkout(items)).show();
        }));
    }

    void checkout(JSONArray items) {
        placing = true;
        render();
        JSONObject body = json("items", items, "request_id", prefs.getString(api.store + ":request", ""));
        request("/mall/orders", body, data -> {
            placing = false;
            for (String sku : new ArrayList<>(cart.keySet())) change(sku, 0);
            toast("订单已提交  " + data.optString("number"));
            go(2);
        }, reason -> {
            placing = false;
            toast(reason);
            render();
            refresh();
        });
    }

    void history() {
        if (orders.length() == 0) { empty("还没有订单"); return; }
        for (int i = 0; i < orders.length(); i++) {
            JSONObject order = orders.optJSONObject(i);
            String number = order.optString("number");
            LinearLayout card = box(false, 16);
            round(card, WHITE, 18);
            card.addView(label(order.optString("status") + "  ·  " + order.optString("created"), 13, GREEN, true));
            card.addView(label(order.optString("name"), 17, INK, true));
            card.addView(label("订单号  " + number, 13, MUTED, false));
            gap(card, 10);
            LinearLayout row = box(true, 0);
            flex(row, label(money(order.optLong("total")), 18, CLAY, true));
            row.addView(button("问客服查物流", false, () -> ask("查物流 " + number)));
            card.addView(row);
            page.addView(card);
            gap(page, 12);
        }
    }

    void chat(String draft) {
        page.addView(label("您好，我是" + name + "的客服。想了解商品、退换货，还是查物流？", 16, INK, false));
        for (JSONObject m : messages) {
            boolean mine = m.optBoolean("mine");
            LinearLayout row = box(true, 4);
            row.setGravity(mine ? Gravity.END : Gravity.START);
            TextView bubble = label(m.optString("text"), 15, mine ? WHITE : INK, false);
            bubble.setMaxWidth((int)(getResources().getDisplayMetrics().widthPixels * 0.79));
            bubble.setPadding(dp(14), dp(12), dp(14), dp(12));
            bubble.setTextIsSelectable(true);
            round(bubble, mine ? GREEN : WHITE, 16);
            row.addView(bubble);
            page.addView(row);
            JSONArray citations = m.optJSONArray("citations");
            if (citations != null) for (int i = 0; i < citations.length(); i++) {
                JSONObject c = citations.optJSONObject(i);
                page.addView(button("查看依据 · " + c.optString("title"), false, () ->
                    new AlertDialog.Builder(this).setTitle(c.optString("title")).setMessage(c.optString("text"))
                        .setPositiveButton("关闭", null).show()));
            }
            if (m.has("handoff")) page.addView(button("提交人工工单", false, () -> ticket(m.optString("handoff"))));
        }
        if (sending) page.addView(label("正在查询…", 14, MUTED, false));
        LinearLayout quick = box(true, 4);
        flex(quick, button("退货期限", false, () -> ask("退货期限是多久？")));
        gap(quick, 5);
        flex(quick, button("查物流", false, () -> { if (orders.length() > 0) go(2); else ask("查物流"); }));
        gap(quick, 5);
        flex(quick, button(ticketId == null ? "转人工" : "工单回复", false, () -> {
            if (ticketId == null) ask("转人工客服");
            else request("/tickets/" + ticketId + "?token=" + ticketToken, null, data ->
                new AlertDialog.Builder(this).setTitle("工单 " + ticketId)
                    .setMessage(data.isNull("agent_reply") || data.optString("agent_reply").isEmpty()
                            ? "暂未收到回复" : data.optString("agent_reply")).setPositiveButton("关闭", null).show(), this::toast);
        }));
        root.addView(quick, MATCH_PARENT, WRAP_CONTENT);
        LinearLayout compose = box(true, 8);
        input = new EditText(this);
        input.setHint("输入你的问题");
        input.setText(draft);
        input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(300)});
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEND) return false;
            ask(v.getText().toString());
            return true;
        });
        flex(compose, input);
        compose.addView(button("发送", true, () -> ask(input.getText().toString())));
        root.addView(compose, MATCH_PARENT, WRAP_CONTENT);
        scroll.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> v.scrollTo(0, page.getHeight()));
    }

    void ask(String text) {
        String q = text.trim();
        if (q.isEmpty()) return;
        if (offline || sending) { toast(offline ? "请先连接商城服务" : "请等待上一条回复"); return; }
        if (input != null) input.setText("");
        messages.add(json("mine", true, "text", q));
        sending = true;
        go(3);
        request("/chat", json("question", q, "product_id", product, "follow_up_to", follow,
                "product_question", pending), data -> {
            sending = false;
            conversation = data.optString("conversation_token");
            product = data.optString("product_id", product);
            follow = data.optString("follow_up_to", null);
            pending = data.optString("product_question", null);
            String answer = data.optString("answer");
            if (data.has("shipment") && !data.optBoolean("remote")) answer = "模拟物流\n" + answer;
            messages.add(json("text", answer, "citations", data.optJSONArray("citations"),
                    "handoff", "handoff".equals(data.optString("action")) ? q : null));
            if (tab == 3) { render(); poll(); }
        }, reason -> {
            sending = false;
            messages.add(json("text", "发送失败，" + reason));
            if (tab == 3) render();
        });
    }

    void ticket(String question) {
        StringBuilder history = new StringBuilder();
        for (JSONObject m : messages) {
            history.append(m.optBoolean("mine") ? "顾客：" : "客服：").append(m.optString("text")).append('\n');
        }
        String summary = history.substring(Math.max(0, history.length() - 2000));
        new AlertDialog.Builder(this).setTitle("把问题和最近的对话提交给本店人工客服？").setMessage(question)
            .setNegativeButton("取消", null).setPositiveButton("确认提交", (d,w) ->
                request("/tickets", json("question", question, "summary", summary), data -> {
                    ticketId = data.optString("ticket_id");
                    ticketToken = data.optString("access_token");
                    prefs.edit().putString(api.store + ":ticket", ticketId)
                        .putString(api.store + ":access", ticketToken).apply();
                    messages.add(json("text", "已提交 " + ticketId + "，可点击下方“工单回复”查看进度。"));
                    if (tab == 3) render();
                }, this::toast)).show();
    }

    final Runnable checkAgent = this::poll;

    void poll() {
        handler.removeCallbacks(checkAgent);
        if (tab != 3 || conversation.isEmpty() || isFinishing()) return;
        request("/chat/updates?after=" + lastReply, null, data -> {
            JSONArray replies = data.optJSONArray("replies");
            int previous = lastReply;
            for (int i = 0; i < replies.length(); i++) {
                JSONObject reply = replies.optJSONObject(i);
                if (reply.optInt("id") <= lastReply) continue;
                lastReply = reply.optInt("id");
                messages.add(json("text", "人工客服\n" + reply.optString("body")));
            }
            if (tab == 3 && previous != lastReply) render();
        }, ignored -> {});
        handler.postDelayed(checkAgent, 4000);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(checkAgent);
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        poll();
    }

    @Override protected void onDestroy() {
        api = null;
        handler.removeCallbacksAndMessages(null);
        network.shutdownNow();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (tab != 0 || detail != null) go(0);
        else super.onBackPressed();
    }
}
