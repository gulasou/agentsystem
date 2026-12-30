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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.time.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import static android.view.ViewGroup.LayoutParams.*;
import static cn.songyu.mall.Api.*;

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
    LinearLayout root, page, warning;
    Api.Failure problem;
    Runnable retryPage;
    boolean retrying, refreshingPage;
    ScrollView scroll;
    EditText input;

    static final int WARN = 0xff9a5b13, AMBER = 0xfffdf3e3, RED = 0xffb63b2e, PINK = 0xfffbece9,
            FAINT = 0xff8e9a95, TINT = 0xfff2f7f3, LINE = 0xffe2e5e0;
    static final String LOGIN = "账号登录", ACCOUNT = "账号与设置", ADDR = "收货地址", EDIT = "编辑收货地址",
            CHECKOUT = "确认订单", ORDER = "订单详情", PRODUCT = "商品详情";
    static final String[] STATES = {"", "PENDING_PAYMENT", "PAID", "SHIPPED", "COMPLETED", "CANCELED",
            "AFTER_SALE_OPEN", "REFUNDED"};
    static final String[] STATE_NAMES = {"全部", "待支付", "待发货", "已发货", "已完成", "已取消", "售后中", "已退款"};
    static final String[] ADDRESS_FIELDS = {"recipient_name", "recipient_phone", "province", "city", "district", "detail_address"};
    final Photos photos = new Photos(this);
    PaymentChannelLauncher launcher = PaymentChannelLauncher::launchApp;
    final Phase2State p2 = new Phase2State();
    final List<JSONObject> addresses = new ArrayList<>();
    final Set<String> changed = new HashSet<>();
    JSONObject user, order, editing, selected, preview;
    String screen = "", resume = "", status = "", addressId = "", expiredNumber = "", bearer = "";
    int navigation, orderPage, claimed;
    boolean choosing, register, busy, more, reading;
    TextView timer;
    Runnable tick;
    AlertDialog claimPrompt;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("mall", MODE_PRIVATE);
        if (prefs.contains("session")) {
            try {
                JSONObject session = new JSONObject(prefs.getString("session", ""));
                if (OffsetDateTime.parse(session.getString("expires_at")).toInstant().isAfter(Instant.now())) {
                    user = session.getJSONObject("customer");
                    bearer = session.getString("access_token");
                } else clearSession();
            } catch (JSONException | DateTimeException e) { clearSession(); }
        }
        root = box(false, 0);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        setContentView(root);
        openStore(prefs.getString("store", ""));
    }

    String scope() { return api.store + (user == null ? "" : ":" + user.optString("id")); }

    void restoreCart() {
        cart.clear();
        String prefix = scope() + ":cart:";
        for (String key : prefs.getAll().keySet())
            if (key.startsWith(prefix)) cart.put(key.substring(prefix.length()), prefs.getInt(key, 0));
        addressId = prefs.getString(scope() + ":address", prefs.getString(scope() + ":request:address", ""));
        changed.clear();
    }

    void openStore(String store) {
        String base = ServiceUrl.SWITCH ? prefs.getString(ServiceUrl.KEY, BuildConfig.API_BASE_URL) : BuildConfig.API_BASE_URL;
        api = new Api(bearer, store, base);
        prefs.edit().putString("store", store).apply();
        name = store.isEmpty() ? "松屿生活" : "店铺";
        resetPrivate();
        restoreCart();
        products.clear();
        tab = 0;
        offline = true;
        detail = null;
        filter = screen = "";
        ticketId = prefs.getString(scope() + ":ticket", null);
        ticketToken = prefs.getString(scope() + ":access", "");
        if (store.isEmpty()) {
            try (Scanner file = new Scanner(getAssets().open("products.json"), "UTF-8")) {
                JSONObject demo = new JSONObject(file.useDelimiter("\\A").next());
                for (Iterator<String> it = demo.keys(); it.hasNext();) {
                    String sku = it.next();
                    products.put(sku, demo.getJSONObject(sku).put("code", sku));
                }
            } catch (IOException | JSONException e) { toast("未能加载本地样品"); }
        }
        render();
        refresh();
        preview(false);
    }

    void resetPrivate() {
        if (claimPrompt != null) claimPrompt.dismiss();
        if (tick != null) handler.removeCallbacks(tick);
        tick = null;
        timer = null;
        expiredNumber = "";
        navigation++;
        orders = new JSONArray();
        addresses.clear();
        order = editing = selected = preview = null;
        p2.reset();
        placing = sending = loading = busy = reading = choosing = false;
        conversation = status = "";
        retryPage = null;
        retrying = refreshingPage = false;
        problem = null;
        product = follow = pending = ticketId = null;
        ticketToken = "";
        lastReply = claimed = 0;
        messages.clear();
        input = null;
        handler.removeCallbacks(checkAgent);
    }

    void clearSession() {
        SharedPreferences.Editor edit = prefs.edit().remove("session");
        for (String key : prefs.getAll().keySet())
            if (key.endsWith(":access") || key.endsWith(":ticket")) edit.remove(key);
        edit.apply();
        user = null;
        bearer = "";
        resetPrivate();
    }

    void request(String path, JSONObject body, Consumer<JSONObject> done, Consumer<Api.Failure> failed) {
        request(body == null ? "GET" : "POST", path, body, done, failed);
    }

    void request(String method, String path, JSONObject body, Consumer<JSONObject> done, Consumer<Api.Failure> failed) {
        Api source = api;
        String token = path.startsWith("/chat") ? conversation : path.startsWith("/tickets/") ? ticketToken :
                path.equals(PREVIEW) ? prefs.getString("customer", "") : "";
        network.execute(() -> {
            try {
                JSONObject response = source.call(method, path, body, token);
                handler.post(() -> { if (api == source) done.accept(response); });
            } catch (IOException | JSONException e) {
                Api.Failure failure = Api.Failure.from(e);
                handler.post(() -> {
                    if (api != source) return;
                    if (failure.status == 401 && path.equals(CUSTOMER + "/logout")) { logout(); return; }
                    if (failure.status == 401 && user != null && !path.startsWith("/tickets/")
                            && !path.startsWith("/chat/updates")) {
                        String target = screen.equals(EDIT) ? ADDR : screen.equals(ORDER) ? "" : screen;
                        boolean picking = choosing;
                        clearSession();
                        api = new Api("", source.store, source.baseUrl);
                        restoreCart();
                        choosing = picking;
                        toast("登录已失效，请重新登录");
                        login(target);
                    } else failed.accept(failure);
                });
            }
        });
    }

    void error(Api.Failure failure) { toast(Phase2Tokens.errorMessage(failure)); }

    void error(Api.Failure failure, Runnable retry) {
        NetworkIssue issue = NetworkIssue.from(failure);
        if (issue == null) error(failure);
        else issue.banner(this, retry);
    }

    // Accumulate small address books and the local searchable catalog before replacing the current view.
    void pages(String path, int number, List<JSONObject> rows, Consumer<List<JSONObject>> done,
               Consumer<Api.Failure> failed) {
        request(path + "?page=" + number + "&page_size=10", null, data -> {
            JSONArray items = data.optJSONArray("items");
            for (int i = 0; i < items.length(); i++) rows.add(items.optJSONObject(i));
            if (data.optBoolean("has_more") && data.optInt("page") * data.optInt("page_size") < data.optInt("total"))
                pages(path, number + 1, rows, done, failed);
            else done.accept(rows);
        }, failed);
    }

    void refresh() {
        if (loading || placing) return;
        loading = true;
        Consumer<Api.Failure> failed = e -> {
            loading = false;
            offline = true;
            if (screen.isEmpty() || screen.equals(PRODUCT)) {
                render();
                error(e, this::refresh);
            }
        };
        request("/mall", null, data -> {
            name = data.optString("name");
            Map<String, JSONObject> specs = new HashMap<>();
            JSONArray items = data.optJSONArray("products");
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                specs.put(item.optString("code"), item.optJSONObject("specs"));
            }
            pages(api.shop + "/products", 1, new ArrayList<>(), rows -> {
                loading = offline = false;
                products.clear();
                for (JSONObject item : rows) {
                    String sku = item.optString("code");
                    put(item, "specs", specs.get(sku));
                    products.put(sku, item);
                }
                if (screen.equals(PRODUCT) && !products.containsKey(detail)) { go(0); return; }
                if (screen.isEmpty() || screen.equals(PRODUCT)) render();
            }, failed);
        }, failed);
    }

    static void put(JSONObject object, String key, Object value) {
        try { object.put(key, value); } catch (JSONException e) { throw new IllegalArgumentException(e); }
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
        android.graphics.drawable.StateListDrawable states = new android.graphics.drawable.StateListDrawable();
        round(v, primary ? 0xff194a3d : 0xffd5e4d8, 24);
        states.addState(new int[]{android.R.attr.state_pressed}, v.getBackground());
        round(v, primary ? GREEN : LIGHT, 24);
        states.addState(new int[]{}, v.getBackground());
        v.setBackground(states);
        v.setOnClickListener(ignored -> { if (!busy && v.isEnabled()) action.run(); });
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

    void outline(View v, int bg, int border, int radius) {
        round(v, bg, radius);
        ((GradientDrawable) v.getBackground()).setStroke(dp(1), border);
    }

    TextView tag(String text, int bg, int color) {
        TextView v = label(text, 12, color, true);
        v.setPadding(dp(9), dp(4), dp(9), dp(4));
        v.setGravity(Gravity.CENTER);
        round(v, bg, 16);
        if (bg == AMBER || bg == PINK) outline(v, bg, bg == AMBER ? 0xfff0d5a8 : 0xffefc6bf, 16);
        return v;
    }

    LinearLayout card() {
        LinearLayout card = box(false, 16);
        round(card, WHITE, 16);
        page.addView(card);
        gap(page, 12);
        return card;
    }

    void divider(LinearLayout parent, int color) {
        View line = new View(this);
        line.setBackgroundColor(color);
        parent.addView(line, MATCH_PARENT, dp(1));
    }

    LinearLayout bar() {
        if (screen.equals(ADDR) || screen.equals(CHECKOUT) || screen.equals(ORDER)) divider(root, LINE);
        LinearLayout bar = box(true, 12);
        bar.setBackgroundColor(WHITE);
        root.addView(bar, MATCH_PARENT, WRAP_CONTENT);
        return bar;
    }

    TextView action(String title, Runnable run, boolean enabled) {
        TextView v = button(title, true, run);
        if (!enabled) {
            v.setEnabled(false);
            v.setTextColor(0xff8fa398);
            round(v, 0xffdce3de, 24);
        }
        return v;
    }

    void progress(TextView button, String title) {
        busy = true;
        button.setText(title);
        button.setEnabled(false);
        button.setAlpha(.85f);
        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(WHITE));
        var icon = spinner.getIndeterminateDrawable();
        icon.setBounds(0, 0, dp(16), dp(16));
        button.setCompoundDrawables(icon, null, null, null);
        button.setCompoundDrawablePadding(dp(3));
        if (icon instanceof android.graphics.drawable.Animatable anim) anim.start();
    }

    void unlock(TextView button, String title) {
        busy = false;
        button.setEnabled(true);
        button.setAlpha(1);
        button.setText(title);
        button.setCompoundDrawables(null, null, null, null);
    }

    @Override public boolean dispatchTouchEvent(android.view.MotionEvent event) {
        return busy || (reading && refreshingPage && !screen.equals(LogisticsScreen.LOGISTICS)) || super.dispatchTouchEvent(event);
    }

    static String money(long cents) { return String.format(Locale.ROOT, "¥%d.%02d", cents / 100, cents % 100); }

    TextView amount(long cents, int size, boolean sold) {
        var value = new android.text.SpannableStringBuilder(money(cents));
        value.setSpan(new android.text.style.RelativeSizeSpan(.72f), 0, 1, 0);
        value.setSpan(new android.text.style.RelativeSizeSpan(.72f), value.length() - 3, value.length(), 0);
        TextView v = label("", size, sold ? FAINT : CLAY, true);
        v.setFontFeatureSettings("tnum");
        v.setText(value);
        return v;
    }

    long price(String sku) { return products.get(sku).optLong("price_cents"); }

    int stock(String sku) {
        JSONObject p = products.get(sku);
        return p == null ? 0 : (int) Math.min(Integer.MAX_VALUE, p.optLong("stock_qty"));
    }

    void show(String next) {
        navigation++;
        reading = refreshingPage = false;
        problem = null;
        screen = next;
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(), 0);
        render();
    }

    void render() {
        refreshingPage = false;
        if (tick != null) handler.removeCallbacks(tick);
        String draft = input == null ? "" : input.getText().toString();
        input = null;
        root.removeAllViews();
        warning = null;
        boolean compact = screen.equals(ACCOUNT) || screen.equals(CashierScreens.CASHIER)
                || screen.equals(CashierScreens.PAY_RESULT) || screen.equals(LogisticsScreen.LOGISTICS);
        LinearLayout top = box(true, 14);
        if (compact) top.setPadding(dp(16), 0, dp(16), 0);
        root.addView(top, MATCH_PARENT, compact ? dp(56) : WRAP_CONTENT);
        if (!screen.isEmpty()) {
            TextView back = button("‹", false, this::onBackPressed);
            back.setContentDescription("返回");
            back.setEnabled(!busy);
            back.setClickable(!busy);
            if (compact) {
                back.setPadding(0, 0, 0, 0);
                back.setTextSize(21);
                top.addView(back, dp(34), dp(34));
            } else top.addView(back);
        } else top.addView(image(R.drawable.pine), dp(36), dp(36));
        gap(top, 10);
        String title = screen.isEmpty() ? (tab == 0 ? name : TABS[tab]) : screen;
        if (screen.equals(EDIT) && editing == null) title = "新增收货地址";
        if (screen.equals(ADDR) && choosing) title = "选择收货地址";
        TextView heading = label(title, compact ? 18 : 20, INK, true);
        heading.setMaxLines(2);
        flex(top, heading);
        if (screen.isEmpty() && (tab == 0 || tab == 2)) {
            if (tab == 0) top.addView(button("切换店铺", false, this::switchStore));
            else if (user != null) top.addView(button("刷新", false, () -> loadOrders(1)));
            gap(top, 6);
            String accountTitle = user == null ? "登录" : width() < 350 ? "账号" : user.optString("phone_masked");
            TextView account = button(accountTitle, false,
                    () -> { if (user == null) login(""); else { show(ACCOUNT); preview(false); } });
            if (user != null) account.setContentDescription("账号");
            top.addView(account);
        } else if (screen.isEmpty() && tab == 1) top.addView(button("刷新", false, this::refresh));
        else if (ServiceUrl.SWITCH && screen.equals(DebugEnvScreen.TITLE)) top.addView(Phase2Ui.sandboxBadge(this, "DEBUG"));
        else if (screen.equals(ORDER) && order != null && !reading && problem == null)
            top.addView(button("刷新", false, () -> loadOrder(order.optString("order_no"))));
        else if (screen.equals(LogisticsScreen.LOGISTICS) && p2.logistics != null && !reading && problem == null) {
            TextView refresh = button("刷新", false, () -> LogisticsScreen.open(this, p2.logistics.optString("order_no")));
            refresh.setTag(LogisticsScreen.LOGISTICS);
            refresh.setPadding(dp(12), 0, dp(12), 0);
            top.addView(refresh, WRAP_CONTENT, dp(30));
        } else if (screen.equals(AfterSaleScreens.AFTER_SALE_DETAIL) && p2.afterSale != null)
            top.addView(button("刷新", false, () -> AfterSaleScreens.openDetail(this, p2.afterSale.optString("after_sale_no"), false)));
        else if (!compact && !screen.equals(LOGIN)) {
            TextView shop = label(name, 13, MUTED, false);
            shop.setMaxWidth(dp(108));
            shop.setMaxLines(2);
            top.addView(shop);
        }
        scroll = new ScrollView(this);
        root.addView(scroll, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        page = box(false, 16);
        page.setPadding(dp(16), 0, dp(16), dp(16));
        scroll.addView(page, MATCH_PARENT, WRAP_CONTENT);
        if (offline && screen.isEmpty() && problem == null && !reading) {
            page.addView(button(loading ? "正在加载…" : "离线预览  ·  点击重连电脑端服务", false, this::refresh));
            gap(page, 14);
        }
        if (reading) {
            page.addView(new ProgressBar(this), dp(32), dp(32));
            page.addView(label(retrying ? "重试中…" : "正在加载…", 14, MUTED, false));
            retrying = false;
        } else if (problem != null) {
            NetworkIssue issue = NetworkIssue.from(problem);
            if (issue != null) issue.page(this, () -> { retrying = true; retryPage.run(); });
            else {
                card().addView(label(Phase2Tokens.errorMessage(problem), 15, RED, true));
                page.addView(button("重新加载", true, retryPage));
            }
        } else switch (screen) {
            case LOGIN -> auth();
            case ACCOUNT -> account();
            case DebugEnvScreen.TITLE -> { if (ServiceUrl.SWITCH) new DebugEnvScreen(this).render(); }
            case ADDR -> addressList();
            case EDIT -> addressForm();
            case PRODUCT -> details();
            case CHECKOUT -> confirmation();
            case ORDER -> OrderDetailScreen.render(this);
            case CashierScreens.CASHIER -> CashierScreens.renderCashier(this);
            case CashierScreens.PAY_RESULT -> CashierScreens.renderPayResult(this);
            case LogisticsScreen.LOGISTICS -> LogisticsScreen.render(this);
            case AfterSaleScreens.AFTER_SALE_APPLY -> AfterSaleScreens.renderApply(this);
            case AfterSaleScreens.AFTER_SALE_DETAIL -> AfterSaleScreens.renderDetail(this);
            default -> {
                if (tab == 0) home();
                else if (tab == 1) basket();
                else if (tab == 2) history();
                else chat(draft);
            }
        }
        if (!screen.isEmpty()) return;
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
        root.addView(nav, MATCH_PARENT, dp(67));
    }

    void go(int index) {
        if (busy) return;
        tab = index;
        detail = null;
        choosing = false;
        show("");
        if (tab == 2 && user != null) { loadOrders(1); preview(false); }
        if (tab == 3) poll();
    }

    void login(String target) {
        resume = target;
        register = false;
        show(LOGIN);
    }

    EditText field(LinearLayout parent, String name, String hint, String value, int type) {
        parent.addView(label(name + " *", 13, INK, true));
        EditText v = new EditText(this);
        v.setSingleLine();
        v.setInputType(type);
        v.setTextSize(14);
        v.setTextColor(INK);
        v.setHintTextColor(FAINT);
        v.setHint(hint);
        v.setContentDescription(name);
        v.setText(value);
        v.setPadding(dp(12), dp(8), dp(12), dp(8));
        outline(v, WHITE, LINE, 12);
        v.setOnFocusChangeListener((view, focus) -> outline(view, WHITE, focus ? GREEN : LINE, 12));
        parent.addView(v, MATCH_PARENT, dp(46));
        TextView error = label("", 12, RED, false);
        error.setVisibility(View.GONE);
        parent.addView(error);
        v.setTag(error);
        gap(parent, 8);
        return v;
    }

    static void watch(EditText field, Consumer<String> changed) {
        field.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            public void onTextChanged(CharSequence text, int start, int before, int count) {}
            public void afterTextChanged(android.text.Editable text) { changed.accept(text.toString()); }
        });
    }

    boolean invalid(EditText v, String reason) {
        TextView error = (TextView) v.getTag();
        error.setText(reason);
        error.setVisibility(reason == null ? View.GONE : View.VISIBLE);
        outline(v, WHITE, reason == null ? LINE : RED, 12);
        return reason != null;
    }

    void auth() {
        page.addView(image(R.drawable.pine), dp(44), dp(44));
        page.addView(label("登录松屿商城", 20, INK, true));
        page.addView(label("登录后可同步订单与收货地址，换机不丢失", 13, MUTED, false));
        if (prefs.getString("customer", "").matches("[0-9a-f]{32}"))
            page.addView(tag("登录后可查看并认领本机历史订单", TINT, GREEN));
        gap(page, 16);
        LinearLayout form = card(), tabs = box(true, 4);
        round(tabs, 0xffefefe9, 12);
        for (String mode : new String[]{"登录", "注册"}) {
            boolean signup = mode.equals("注册");
            TextView choice = button(mode, false, () -> { register = signup; render(); });
            round(choice, register == signup ? WHITE : 0, 10);
            choice.setMinHeight(dp(36));
            flex(tabs, choice);
        }
        form.addView(tabs);
        gap(form, 12);
        EditText phone = field(form, "手机号", "请填写 11 位大陆手机号", "", InputType.TYPE_CLASS_PHONE);
        int secret = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
        EditText password = field(form, "密码", "8–64 位，含字母和数字", "", secret);
        TextView toggle = tag("显示", TINT, GREEN);
        toggle.setOnClickListener(v -> {
            boolean visible = toggle.getText().toString().equals("显示");
            password.setInputType(visible ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD : secret);
            password.setSelection(password.length());
            toggle.setText(visible ? "隐藏" : "显示");
        });
        int index = form.indexOfChild(password);
        form.removeView(password);
        FrameLayout passwordBox = new FrameLayout(this);
        password.setPadding(dp(12), 0, dp(70), 0);
        passwordBox.addView(password, MATCH_PARENT, MATCH_PARENT);
        passwordBox.addView(toggle, new FrameLayout.LayoutParams(dp(60), dp(42), Gravity.END | Gravity.CENTER_VERTICAL));
        form.addView(passwordBox, index, new LinearLayout.LayoutParams(MATCH_PARENT, dp(46)));
        EditText repeat = register ? field(form, "确认密码", "请再次输入密码", "", secret) : null;
        TextView issue = tag("", PINK, RED);
        issue.setVisibility(View.GONE);
        form.addView(issue);
        gap(form, 12);
        String title = register ? "注册并登录" : "登录";
        TextView submit = button(title, true, () -> {});
        submit.setContentDescription("提交" + title);
        form.addView(submit);
        submit.setOnClickListener(v -> {
            if (busy) return;
            String mobile = phone.getText().toString().trim(), pass = password.getText().toString();
            boolean bad = invalid(phone, mobile.matches("1[3-9][0-9]{9}") ? null : "请输入正确的 11 位手机号");
            bad |= invalid(password, pass.matches("(?=.*[a-zA-Z])(?=.*[0-9]).{8,64}") ? null : "密码需为 8–64 位且包含字母和数字");
            if (repeat != null) bad |= invalid(repeat, pass.contentEquals(repeat.getText()) ? null : "两次密码不一致");
            if (bad) return;
            progress(submit, "登录中…");
            phone.setEnabled(false);
            password.setEnabled(false);
            if (repeat != null) repeat.setEnabled(false);
            request(CUSTOMER + (register ? "/register" : "/login"), json("phone", mobile, "password", pass),
                    this::signedIn, e -> {
                unlock(submit, title);
                phone.setEnabled(true);
                password.setEnabled(true);
                if (repeat != null) repeat.setEnabled(true);
                if (NetworkIssue.from(e) != null) error(e, submit::performClick);
                else {
                    issue.setText(Phase2Tokens.errorMessage(e));
                    issue.setVisibility(View.VISIBLE);
                }
            });
        });
        page.addView(button("暂不登录，先逛逛", false, () -> go(0)));
    }

    void signedIn(JSONObject session) {
        boolean pick = choosing;
        Map<String, Integer> guest = new TreeMap<>(cart);
        String store = api.store;
        resetPrivate();
        user = session.optJSONObject("customer");
        bearer = session.optString("access_token");
        api = new Api(bearer, store, api.baseUrl);
        SharedPreferences.Editor edit = prefs.edit().putString("session", session.toString());
        restoreCart();
        for (String sku : guest.keySet()) {
            edit.remove(store + ":cart:" + sku);
            change(sku, Math.min(99, guest.get(sku) + cart.getOrDefault(sku, 0)));
        }
        edit.apply();
        choosing = pick;
        if ((resume.equals(CHECKOUT) || choosing) && cart.isEmpty()) go(1);
        else if (resume.equals(CHECKOUT) || resume.equals(ADDR)) loadAddresses(resume);
        else if (resume.equals(ACCOUNT)) show(ACCOUNT);
        else go(tab);
        if (offline) refresh();
        preview(true);
    }

    void account() {
        page.setPadding(dp(16), dp(4), dp(16), dp(ServiceUrl.SWITCH ? 12 : 32));
        LinearLayout profile = card();
        profile.addView(label(user.optString("nickname"), 18, INK, true));
        profile.addView(label(user.optString("phone_masked"), 14, MUTED, false));
        claimBar();
        LinearLayout settings = card();
        settings.setPadding(dp(16), 0, dp(16), 0);
        TextView addresses = label("收货地址管理", 14, INK, true);
        addresses.setGravity(Gravity.CENTER_VERTICAL);
        addresses.setOnClickListener(v -> { choosing = false; loadAddresses(ADDR); });
        settings.addView(addresses, MATCH_PARENT, dp(48));
        divider(settings, 0xffeceee9);
        LinearLayout version = box(true, 0);
        flex(version, label("当前版本", 14, INK, false));
        version.addView(label("v" + BuildConfig.VERSION_NAME, 14, MUTED, false));
        settings.addView(version, MATCH_PARENT, dp(48));
        gap(page, 8);
        TextView exit = button("退出登录", false, () -> confirm("退出登录",
                "退出后将清除本机登录状态，已提交订单可在重新登录后查看。", "确认退出", () -> {
            busy = true;
            request(CUSTOMER + "/logout", json(), data -> logout(), e -> {
                logout();
                toast("本机已退出，服务端会话吊销未确认");
            });
        }));
        exit.setTextColor(RED);
        outline(exit, WHITE, 0xffefc6bf, 22);
        page.addView(exit);
        if (ServiceUrl.SWITCH) DebugEnvScreen.entry(this);
    }

    void logout() {
        String store = api.store;
        SharedPreferences.Editor edit = prefs.edit();
        for (String key : prefs.getAll().keySet())
            if (key.endsWith(":" + user.optString("id") + ":address")) edit.remove(key);
        edit.apply();
        clearSession();
        openStore(store);
    }

    void confirm(String title, String text, String yes, Runnable run) {
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(title).setMessage(text)
                .setNegativeButton(yes.equals("确认取消") ? "暂不取消" : "取消", null)
                .setPositiveButton(yes, (d, w) -> run.run()).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(RED);
    }

    void preview(boolean prompt) {
        if (user == null || !prefs.getString("customer", "").matches("[0-9a-f]{32}")) return;
        request(PREVIEW, null, data -> {
            preview = data;
            if (!busy && !reading && (screen.equals(ACCOUNT) || (screen.isEmpty() && tab == 2))) render();
            if (prompt && data.optInt("count") > 0) claimDialog();
        }, e -> { if (screen.equals(ACCOUNT)) error(e, () -> preview(prompt)); });
    }

    void claimBar() {
        if (claimed == 0 && (preview == null || preview.optInt("count") == 0)) return;
        LinearLayout banner = card();
        boolean success = claimed > 0;
        outline(banner, success ? 0xffe5f3eb : TINT, success ? 0xffbfe0cd : 0xffc7ddd0, 12);
        banner.addView(label(success ? "✓ 已成功认领 " + claimed + " 笔历史订单" :
                "发现本机 " + preview.optInt("count") + " 笔历史订单", 14, GREEN, true));
        banner.addView(label("归属到当前账号，换机不丢失", 12, MUTED, false));
        banner.addView(button(success ? "去查看" : "一键认领", true, () -> {
            if (success) { claimed = 0; status = ""; go(2); }
            else claimDialog();
        }));
    }

    void claimDialog() {
        JSONArray stores = preview.optJSONArray("stores");
        String[] options = new String[stores.length() + 1];
        options[0] = "全部店铺";
        for (int i = 0; i < stores.length(); i++) {
            JSONObject store = stores.optJSONObject(i);
            options[i+1] = store.optString("name") + " · " + store.optInt("count") + " 笔";
        }
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("发现本机历史订单")
                .setSingleChoiceItems(options, 0, null).setNegativeButton("稍后再说", null)
                .setPositiveButton("立即认领", null).create();
        TextView notice = label("本机有 " + preview.optInt("count") + " 笔未绑定账号的历史订单。认领后归属当前账号，换机也能查看，且不可撤销。", 14, INK, false);
        notice.setPadding(dp(24), dp(12), dp(24), dp(12));
        dialog.setView(notice);
        claimPrompt = dialog;
        dialog.setOnDismissListener(d -> claimPrompt = null);
        dialog.show();
        TextView button = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        button.setOnClickListener(v -> {
            if (busy) return;
            progress(button, "认领中…");
            dialog.setCancelable(false);
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
            int index = dialog.getListView().getCheckedItemPosition();
            JSONObject body = json("device_id", prefs.getString("customer", ""));
            if (index > 0) put(body, "store_id", stores.optJSONObject(index-1).optString("store_id"));
            request(CUSTOMER + "/device-orders/claim", body, data -> {
                busy = false;
                dialog.dismiss();
                claimed = data.optInt("claimed_count");
                preview = null;
                toast("已成功认领 " + claimed + " 笔历史订单");
                if (tab == 2 && screen.isEmpty()) loadOrders(1);
                else if (screen.equals(ACCOUNT)) render();
                preview(false);
            }, e -> {
                unlock(button, "立即认领");
                dialog.setCancelable(true);
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(true);
                error(e);
            });
        });
    }

    int beginPage(String target, Runnable retry, boolean cached) {
        refreshingPage = cached && screen.equals(target) && problem == null && !reading;
        retryPage = retry;
        screen = target;
        reading = true;
        problem = null;
        int current = ++navigation;
        if (!refreshingPage) render();
        return current;
    }

    void failedPage(Api.Failure failure) {
        reading = busy = false;
        if (refreshingPage && NetworkIssue.from(failure) != null) {
            refreshingPage = false;
            error(failure, retryPage);
            return;
        }
        problem = failure;
        if (retryPage == null) retryPage = () -> loadOrders(1);
        render();
    }

    void loadAddresses(String target) {
        int current = beginPage(target, () -> loadAddresses(target), !addresses.isEmpty());
        pages(ADDRESSES, 1, new ArrayList<>(), rows -> {
            if (navigation != current) return;
            reading = false;
            addresses.clear();
            addresses.addAll(rows);
            selected = rows.isEmpty() ? null : rows.get(0);
            for (JSONObject row : rows) if (addressId.equals(row.optString("id"))) selected = row;
            if (target.equals(CHECKOUT) && selected != null) selectAddress(selected);
            render();
        }, e -> { if (navigation == current) failedPage(e); });
    }

    void selectAddress(JSONObject address) {
        selected = address;
        String id = address.optString("id");
        if (id.equals(addressId)) return;
        addressId = id;
        prefs.edit().putString(scope() + ":address", id).apply();
    }

    boolean isDefault(JSONObject address) { return address.optInt("is_default") == 1 || address.optBoolean("is_default"); }

    void addressInfo(LinearLayout card, JSONObject address) {
        if (address == null || address.length() == 0) {
            card.addView(label("历史订单未记录收货地址", 14, MUTED, false));
            return;
        }
        LinearLayout row = box(true, 0);
        flex(row, label(address.optString("recipient_name"), 15, INK, true));
        row.addView(label(address.optString("recipient_phone").replaceFirst("^(...)(....)", "$1****"), 14, MUTED, false));
        if (isDefault(address)) { gap(row, 8); row.addView(tag("默认", LIGHT, GREEN)); }
        card.addView(row);
        card.addView(label(address.optString("province") + " " + address.optString("city") + " "
                + address.optString("district") + " " + address.optString("detail_address"), 14, INK, false));
    }

    void addressList() {
        if (addresses.isEmpty()) {
            LinearLayout empty = card();
            empty.setGravity(Gravity.CENTER);
            empty.addView(image(R.drawable.pine), dp(48), dp(48));
            empty.addView(label("还没有收货地址", 16, INK, true));
            empty.addView(label("添加常用地址后，下单时可一键带入", 13, MUTED, false));
        }
        for (JSONObject a : addresses) {
            LinearLayout card = card();
            if (choosing) {
                if (a == selected) {
                    outline(card, TINT, GREEN, 16);
                    card.addView(label("✓ 已选中", 12, GREEN, true));
                }
                card.setOnClickListener(v -> { selectAddress(a); show(CHECKOUT); });
            }
            addressInfo(card, a);
            LinearLayout row = box(true, 0);
            gap(card, 8);
            divider(card, 0xffeceee9);
            gap(card, 8);
            if (!isDefault(a)) row.addView(button("设为默认", false, () -> {
                busy = true;
                request(ADDRESSES + "/" + a.optString("id") + "/default", json(), data -> {
                    busy = false;
                    loadAddresses(ADDR);
                }, this::failedPage);
            }));
            else row.addView(label("默认地址", 12, GREEN, true));
            flex(row, new Space(this));
            row.addView(button("编辑", false, () -> { editing = a; show(EDIT); }));
            gap(row, 6);
            TextView remove = button("删除", false, () -> deleteAddress(a));
            remove.setTextColor(RED);
            round(remove, WHITE, 20);
            row.addView(remove);
            card.addView(row);
        }
        bar().addView(button("新增收货地址", true, () -> {
            if (addresses.size() >= 20) { toast("最多可保存 20 条收货地址"); return; }
            editing = null;
            show(EDIT);
        }), MATCH_PARENT, WRAP_CONTENT);
    }

    void deleteAddress(JSONObject a) {
        confirm("删除收货地址", "删除后不影响已提交的订单收货信息，确认删除该地址？", "确认删除", () -> {
            busy = true;
            request("DELETE", ADDRESSES + "/" + a.optString("id"), null, data -> {
                busy = false;
                loadAddresses(ADDR);
            }, e -> { busy = false; error(e); });
        });
    }

    void addressForm() {
        LinearLayout form = card();
        String[] keys = ADDRESS_FIELDS;
        String[] names = {"收货人", "手机号", "省份", "城市", "区县", "详细地址"};
        String[] hints = {"请填写真实姓名，2–20 字", "请填写 11 位大陆手机号", "省或直辖市", "所在城市", "所在区县", "街道、小区、楼栋与门牌号"};
        EditText[] fields = new EditText[keys.length];
        for (int i = 0; i < keys.length; i++)
            fields[i] = field(form, names[i], hints[i], editing == null ? "" : editing.optString(keys[i]),
                    i == 1 ? InputType.TYPE_CLASS_PHONE : InputType.TYPE_CLASS_TEXT);
        fields[5].setSingleLine(false);
        fields[5].setGravity(Gravity.TOP);
        fields[5].getLayoutParams().height = dp(88);
        Switch primary = new Switch(this);
        primary.setText("设为默认收货地址");
        primary.setChecked(addresses.isEmpty() || editing != null && isDefault(editing));
        primary.setEnabled(!primary.isChecked());
        primary.setTextColor(primary.isEnabled() ? INK : MUTED);
        primary.setThumbTintList(android.content.res.ColorStateList.valueOf(GREEN));
        primary.setTrackTintList(android.content.res.ColorStateList.valueOf(0xffc7ddd0));
        LinearLayout defaults = card();
        defaults.addView(primary);
        if (!primary.isEnabled())
            defaults.addView(label(addresses.isEmpty() ? "首个地址将自动设为默认地址" : "当前已是默认地址", 12, MUTED, false));
        if (editing != null) {
            TextView remove = button("删除该地址", false, () -> deleteAddress(editing));
            remove.setTextColor(RED);
            round(remove, WHITE, 22);
            page.addView(remove);
        }
        TextView save = button("保存地址", true, () -> {});
        bar().addView(save, MATCH_PARENT, WRAP_CONTENT);
        save.setOnClickListener(v -> {
            if (busy) return;
            JSONObject body = json("is_default", primary.isChecked());
            boolean bad = false;
            for (int i = 0; i < fields.length; i++) {
                String value = fields[i].getText().toString().trim();
                int length = value.codePointCount(0, value.length());
                boolean ok = switch (i) {
                    case 0 -> length >= 2 && length <= 20;
                    case 1 -> value.matches("1[3-9][0-9]{9}");
                    case 5 -> length >= 5 && length <= 120;
                    default -> length >= 1 && length <= 100;
                };
                if (!ok && !bad) fields[i].requestFocus();
                bad |= invalid(fields[i], ok ? null : i == 5 ? "请填写 5–120 字的详细地址" : hints[i]);
                put(body, keys[i], value);
            }
            if (bad) return;
            progress(save, "保存中…");
            for (EditText field : fields) field.setEnabled(false);
            request(editing == null ? "POST" : "PUT", ADDRESSES + (editing == null ? "" : "/" + editing.optString("id")),
                    body, data -> {
                busy = false;
                if (choosing) selectAddress(data);
                loadAddresses(choosing ? CHECKOUT : ADDR);
            }, e -> {
                unlock(save, "保存地址");
                JSONArray invalidFields = e.details.optJSONArray("fields");
                for (int i = 0; i < fields.length; i++) {
                    fields[i].setEnabled(true);
                    if (invalidFields != null) for (int j = 0; j < invalidFields.length(); j++)
                        if (keys[i].equals(invalidFields.optString(j))) invalid(fields[i], hints[i]);
                }
                error(e, save::performClick);
            });
        });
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
            copy.addView(button("查看单品  ›", true, () -> openProduct("P-01")), WRAP_CONTENT, WRAP_CONTENT);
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
            int size = (width() - 12) / 2;
            int count = stock(sku);
            boolean sold = !offline && count == 0;
            card.addView(photos.view(p.optString("primary_image_url"), size, sold, 16), MATCH_PARENT, dp(size));
            LinearLayout info = box(false, 10);
            info.addView(label(title, 15, sold ? FAINT : INK, true));
            if (count > 0 && count <= 5) info.addView(tag("仅剩 " + count + " 件", AMBER, WARN), WRAP_CONTENT, WRAP_CONTENT);
            else info.addView(label(spec(p), 12, MUTED, false));
            LinearLayout actions = box(true, 0);
            if (offline) flex(actions, label(p.optJSONObject("specs").optString("售价"), 15, MUTED, false));
            else flex(actions, amount(price(sku), 18, sold));
            TextView add = action("＋", () -> add(sku), !sold && !offline);
            add.setPadding(0, 0, 0, 0);
            add.setContentDescription("加入购物车 " + title);
            actions.addView(add, dp(36), dp(36));
            info.addView(actions);
            card.addView(info);
            card.setOnClickListener(v -> openProduct(sku));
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

    int width() { return getResources().getConfiguration().screenWidthDp - 32; }

    String spec(JSONObject p) {
        JSONObject specs = p.optJSONObject("specs");
        String unit = p.optString("unit_spec");
        return !unit.isEmpty() ? unit : specs == null ? "" : specs.optString("颜色");
    }

    void openProduct(String sku) {
        detail = sku;
        show(PRODUCT);
        if (offline) return;
        int current = navigation;
        request(api.shop + "/products/" + android.net.Uri.encode(sku), null, data -> {
            if (current != navigation) return;
            put(data, "specs", products.get(sku).optJSONObject("specs"));
            products.put(sku, data);
            render();
        }, e -> {
            if (current != navigation) return;
            if (e.status == 404) { products.remove(sku); go(0); }
            error(e, () -> openProduct(sku));
        });
    }

    void details() {
        JSONObject p = products.get(detail);
        String title = p.optString("name");
        int size = Math.min(320, width());
        List<String> urls = new ArrayList<>();
        String primary = p.optString("primary_image_url");
        if (!primary.isEmpty()) urls.add(primary);
        JSONArray gallery = p.optJSONArray("gallery_urls");
        if (gallery != null) for (int i = 0; i < gallery.length(); i++) {
            String url = gallery.optString(i);
            if (!url.isEmpty() && !urls.contains(url)) urls.add(url);
        }
        if (urls.isEmpty()) urls.add("");
        int count = stock(detail);
        boolean sold = !offline && count == 0;
        HorizontalScrollView carousel = new HorizontalScrollView(this);
        carousel.setHorizontalScrollBarEnabled(false);
        LinearLayout slides = box(true, 0);
        carousel.addView(slides);
        for (String url : urls) slides.addView(photos.view(url, size, sold, 12), dp(size), dp(size));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(size), dp(size));
        params.gravity = Gravity.CENTER_HORIZONTAL;
        page.addView(carousel, params);
        if (urls.size() > 1) {
            TextView position = label("1/" + urls.size(), 12, MUTED, false);
            position.setGravity(Gravity.CENTER);
            page.addView(position);
            carousel.setOnScrollChangeListener((v,x,y,oldX,oldY) ->
                    position.setText((1 + Math.round((float)x / dp(size))) + "/" + urls.size()));
            carousel.setOnTouchListener((v, event) -> {
                if (event.getAction() != android.view.MotionEvent.ACTION_UP) return false;
                carousel.smoothScrollTo(Math.round((float) carousel.getScrollX() / dp(size)) * dp(size), 0);
                return true;
            });
        }
        gap(page, 12);
        if (!offline) {
            LinearLayout price = box(true, 0);
            flex(price, amount(price(detail), 24, sold));
            if (sold) price.addView(tag("已售罄", PINK, RED));
            else if (count <= 5) price.addView(tag("仅剩 " + count + " 件", AMBER, WARN));
            else price.addView(label("库存充足 · 现货 " + count + " 件", 12, 0xff1f6e4a, true));
            page.addView(price);
        }
        page.addView(label(title, 20, sold ? FAINT : INK, true));
        if (!p.optString("summary").isEmpty()) page.addView(label(p.optString("summary"), 14, MUTED, false));
        if (!p.optString("unit_spec").isEmpty()) page.addView(label(p.optString("unit_spec"), 14, INK, true));
        JSONObject specs = p.optJSONObject("specs");
        if (specs != null) for (Iterator<String> it = specs.keys(); it.hasNext();) {
            String k = it.next();
            if (offline || !k.equals("售价")) page.addView(label(k + "　" + specs.optString(k), 15, INK, false));
        }
        LinearLayout actions = bar();
        flex(actions, button("咨询客服", false, () -> ask("介绍一下" + title)));
        gap(actions, 10);
        flex(actions, action(sold ? "暂时缺货" : "加入购物车", () -> add(detail), !sold && !offline));
    }

    void change(String sku, int count) {
        if (placing) return;
        if (count > 99) { toast("每款最多购买 99 件"); return; }
        SharedPreferences.Editor edit = prefs.edit();
        String key = scope() + ":cart:" + sku;
        if (count <= 0) { cart.remove(sku); edit.remove(key); }
        else { cart.put(sku, count); edit.putInt(key, count); }
        changed.remove(sku);
        edit.apply();
    }

    void add(String sku) {
        if (offline) { toast("请先连接商城服务"); return; }
        int before = cart.getOrDefault(sku, 0);
        if (before >= stock(sku)) { toast("库存不足"); return; }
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

    String stockIssue(String sku) {
        if (!products.containsKey(sku)) return "商品已下架";
        if (stock(sku) == 0) return "已售罄";
        if (stock(sku) < cart.get(sku)) return "库存不足，当前仅剩 " + stock(sku) + " 件";
        return "";
    }

    long total() {
        long sum = 0;
        for (String sku : cart.keySet()) if (products.containsKey(sku)) {
            try { sum = Math.addExact(sum, Math.multiplyExact(price(sku), (long)cart.get(sku))); }
            catch (ArithmeticException e) { return -1; }
        }
        return sum;
    }

    void basket() {
        if (cart.isEmpty()) { empty("购物车还是空的"); return; }
        if (offline) { page.addView(label("连接后可核对商品和结算", 16, MUTED, false)); return; }
        long sum = total();
        boolean valid = sum >= 0 && !loading;
        for (String sku : cart.keySet()) {
            int quantity = cart.get(sku);
            JSONObject p = products.getOrDefault(sku, json("name", sku));
            String issue = stockIssue(sku);
            valid &= issue.isEmpty();
            LinearLayout row = box(true, 10);
            round(row, issue.isEmpty() ? WHITE : PINK, 16);
            row.addView(photos.view(p.optString("primary_image_url"), 78, false, 10), dp(78), dp(78));
            gap(row, 10);
            LinearLayout info = box(false, 0);
            info.addView(label(p.optString("name"), 16, INK, true));
            if (!issue.isEmpty()) info.addView(label(issue, 12, RED, true));
            if (changed.contains(sku)) info.addView(label("商品价格已更新", 12, RED, true));
            LinearLayout amount = box(true, 0);
            flex(amount, amount(p.optLong("price_cents"), 16, false));
            amount.addView(button(quantity == 1 ? "删" : "−", false, () -> { change(sku, quantity-1); render(); }));
            amount.addView(label("  " + quantity + "  ", 15, INK, true));
            TextView plus = button("＋", false, () -> add(sku));
            plus.setEnabled(quantity < Math.min(99, stock(sku)));
            if (!plus.isEnabled()) plus.setAlpha(.4f);
            amount.addView(plus);
            info.addView(amount);
            flex(row, info);
            page.addView(row);
            gap(page, 12);
        }
        page.addView(label(sum < 0 ? "订单金额超出范围" : "合计  " + money(sum), 20, INK, true));
        gap(page, 12);
        page.addView(action("去结算", () -> {
            if (user == null) { toast("请先登录后再提交订单"); login(CHECKOUT); }
            else loadAddresses(CHECKOUT);
        }, valid));
    }

    void line(LinearLayout card, String url, String title, String spec, long unit, int qty, long subtotal, String issue) {
        LinearLayout row = box(true, 4);
        if (!issue.isEmpty()) round(row, PINK, 10);
        row.addView(photos.view(url, 56, false, 10), dp(56), dp(56));
        gap(row, 8);
        LinearLayout info = box(false, 0);
        info.addView(label(title, 15, INK, true));
        if (!spec.isEmpty()) info.addView(label(spec, 12, MUTED, false));
        info.addView(label(money(unit) + " × " + qty, 13, MUTED, false));
        if (!issue.isEmpty()) info.addView(label(issue, 12, RED, true));
        flex(row, info);
        row.addView(amount(subtotal, 16, false));
        card.addView(row);
    }

    void pair(LinearLayout card, String key, String value) {
        LinearLayout row = box(true, 0);
        row.addView(label(key, 13, MUTED, false));
        gap(row, 10);
        TextView text = label(value, 14, INK, false);
        text.setGravity(Gravity.END);
        flex(row, text);
        card.addView(row);
    }

    void confirmation() {
        LinearLayout address = card();
        address.setContentDescription("选择收货地址");
        address.setEnabled(!placing);
        address.setOnClickListener(v -> { if (!placing) { choosing = true; loadAddresses(ADDR); } });
        address.addView(label(selected == null ? "请先添加收货地址  ›" : "收货地址  ›", 14, selected == null ? WARN : GREEN, true));
        if (selected != null) addressInfo(address, selected);
        else {
            outline(address, AMBER, 0xfff0d5a8, 16);
            address.addView(label("填好收货信息后即可提交订单", 13, WARN, false));
        }
        long sum = total();
        boolean valid = selected != null && !cart.isEmpty() && !offline && sum >= 0;
        for (String sku : cart.keySet()) {
            String issue = stockIssue(sku);
            if (!issue.isEmpty()) valid = false;
            else if (changed.contains(sku)) issue = "价格已更新，请确认后再提交";
            if (!issue.isEmpty()) {
                TextView banner = tag(products.getOrDefault(sku, json()).optString("name", sku) + " " + issue + " · 返回修改", PINK, RED);
                banner.setOnClickListener(v -> go(1));
                page.addView(banner);
                gap(page, 12);
            }
        }
        LinearLayout items = card();
        items.addView(label(name + " · 商品清单", 14, GREEN, true));
        for (String sku : cart.keySet()) {
            JSONObject p = products.getOrDefault(sku, json("name", sku));
            int qty = cart.get(sku);
            long unit = p.optLong("price_cents");
            line(items, p.optString("primary_image_url"), p.optString("name"), spec(p), unit, qty,
                    sum < 0 ? 0 : unit * qty, changed.contains(sku) ? "价格已更新" : stockIssue(sku));
        }
        if (sum < 0) { page.addView(label("订单金额超出范围", 14, RED, true)); return; }
        LinearLayout totals = card();
        pair(totals, "商品金额", money(sum));
        pair(totals, "运费", "免运费");
        pair(totals, "应付金额", money(sum));
        page.addView(label("提交后将为你锁定库存，请在 30 分钟内完成支付", 12, MUTED, false));
        LinearLayout actions = bar();
        flex(actions, amount(sum, 22, false));
        TextView submit = action("提交订单（待支付）", this::checkout, valid);
        actions.addView(submit, dp(178), WRAP_CONTENT);
        if (placing) progress(submit, "正在提交订单…");
    }

    static String digest(JSONArray fields) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(fields.toString().getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(bytes);
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    static String addressDigest(JSONObject address) {
        JSONArray values = new JSONArray();
        for (String field : ADDRESS_FIELDS) values.put(address.optString(field));
        return digest(values);
    }

    JSONObject checkoutBody() {
        JSONArray items = new JSONArray();
        JSONArray quantities = new JSONArray();
        // TreeMap keeps the same SKU order across restarts. Price corrections retain the request ID.
        for (String sku : cart.keySet()) {
            quantities.put(sku).put(cart.get(sku));
            items.put(json("product_code", sku, "qty", cart.get(sku), "expected_unit_price_cents", price(sku)));
        }
        String key = scope() + ":request";
        String contents = digest(quantities);
        String id = prefs.getString(key, null);
        boolean newRequest = id == null || !contents.equals(prefs.getString(key + ":items", ""))
                || !addressId.equals(prefs.getString(key + ":address", ""));
        String previous = prefs.getString(key + ":snapshot", "");
        String current = selected == null ? previous : addressDigest(selected);
        // An in-place edit changes the destination, but the server may already have committed this ID.
        if (newRequest || !current.equals(previous)) {
            if (newRequest) id = UUID.randomUUID().toString();
            prefs.edit().putString(key, id).putString(key + ":address", addressId)
                    .putString(key + ":items", contents).putString(key + ":snapshot", current).apply();
        }
        return json("client_request_id", id, "address_id", addressId, "items", items);
    }

    void checkout() {
        if (busy || placing || selected == null || cart.isEmpty()) return;
        placing = busy = true;
        render();
        JSONObject body = checkoutBody();
        String key = scope() + ":request";
        String current = prefs.getString(key + ":snapshot", "");
        request(api.shop + "/orders", body, data -> {
            placing = busy = false;
            for (String sku : new ArrayList<>(cart.keySet())) change(sku, 0);
            prefs.edit().remove(scope() + ":address").remove(key).remove(key + ":address")
                    .remove(key + ":items").remove(key + ":snapshot").apply();
            addressId = "";
            choosing = false;
            status = "";
            tab = 2;
            order = data;
            show(ORDER);
            if (data.optBoolean("idempotent_replay")) {
                if (!current.equals(addressDigest(data.optJSONObject("address_snapshot"))))
                    new AlertDialog.Builder(this).setTitle("收货地址未更新")
                            .setMessage("原订单已按修改前地址生成，新地址未生效；如需改用新地址，请先取消原订单再重新下单")
                            .setPositiveButton("我知道了", null).show();
                else toast("订单已提交，已为你打开原订单");
            }
            refresh();
        }, e -> {
            placing = busy = false;
            if (NetworkIssue.from(e) != null) {
                render();
                error(e, this::checkout);
                return;
            }
            String title = Phase2Tokens.errorMessage(e), message = "", button = "我知道了";
            String sku = e.details.optString("product_code");
            switch (e.code) {
                case "PRICE_CHANGED" -> {
                    JSONArray items = e.details.optJSONArray("changed_items");
                    changed.clear();
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject item = items.optJSONObject(i);
                        String code = item.optString("product_code");
                        put(products.get(code), "price_cents", item.optLong("current_price_cents"));
                        changed.add(code);
                    }
                    title = "商品价格已更新";
                    message = "部分商品售价已变动，已为你刷新最新价格，请核对后重新提交。";
                }
                case "INSUFFICIENT_STOCK" -> {
                    long available = e.details.optLong("available_stock");
                    put(products.get(sku), "stock_qty", available);
                    title = "部分商品库存不足";
                    message = products.get(sku).optString("name") + " 当前仅剩 " + available + " 件，请调整数量后重试。";
                    button = "返回调整";
                }
                case "PRODUCT_UNAVAILABLE" -> products.remove(sku);
                case "ADDRESS_NOT_FOUND" -> { error(e); loadAddresses(CHECKOUT); return; }
                case "DUPLICATE_REQUEST_CONFLICT" -> title = "订单信息已变更，请刷新确认后重新提交";
            }
            render();
            if (message.isEmpty()) toast(title);
            else new AlertDialog.Builder(this).setTitle(title).setMessage(message)
                    .setPositiveButton(button, (d,w) -> { if (e.code.equals("INSUFFICIENT_STOCK")) go(1); }).show();
        });
    }

    String statusName(String code) {
        int i = Arrays.asList(STATES).indexOf(code);
        return i < 0 ? "订单状态待确认" : STATE_NAMES[i];
    }

    String localTime(String utc) {
        return OffsetDateTime.parse(utc).atZoneSameInstant(ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    void loadOrders(int number) {
        int y = number == 1 ? 0 : scroll.getScrollY();
        int current = beginPage("", () -> loadOrders(number), orders.length() > 0);
        request(api.shop + "/orders?page=" + number + "&page_size=20" + (status.isEmpty() ? "" : "&status=" + status),
                null, data -> {
            if (current != navigation) return;
            reading = false;
            orderPage = data.optInt("page");
            more = data.optBoolean("has_more");
            if (number == 1) orders = new JSONArray();
            JSONArray items = data.optJSONArray("items");
            for (int i = 0; i < items.length(); i++) orders.put(items.optJSONObject(i));
            render();
            scroll.post(() -> scroll.scrollTo(0, y));
        }, e -> { if (navigation == current) failedPage(e); });
    }

    void history() {
        if (user == null) {
            card().addView(label("登录后查看你的全部订单", 16, INK, true));
            page.addView(button("去登录", true, () -> login("")));
            return;
        }
        claimBar();
        HorizontalScrollView filters = new HorizontalScrollView(this);
        LinearLayout choices = box(true, 0);
        filters.addView(choices);
        filters.setHorizontalScrollBarEnabled(false);
        for (int i = 0; i < STATES.length; i++) {
            String code = STATES[i];
            TextView choice = button(STATE_NAMES[i], code.equals(status), () -> { status = code; loadOrders(1); });
            choice.setTextSize(13);
            choice.setPadding(dp(8), dp(6), dp(8), dp(6));
            if (i > 0) gap(choices, 6);
            choices.addView(choice);
            if (code.equals(status)) filters.post(() -> filters.scrollTo(choice.getLeft(), 0));
        }
        page.addView(filters);
        gap(page, 12);
        if (orders.length() == 0) { empty("还没有订单"); return; }
        for (int i = 0; i < orders.length(); i++) {
            JSONObject entry = orders.optJSONObject(i);
            String number = entry.optString("order_no"), state = entry.optString("status");
            String asStatus = Phase2Tokens.afterSaleStatus(entry);
            String lpStatus = Phase2Tokens.latePaymentStatus(entry);
            int[] colors = Phase2Tokens.statusColors(state, asStatus);
            LinearLayout card = card(), row = box(true, 0);
            flex(row, label(localTime(entry.optString("created_at")), 12, MUTED, false));
            String badgeTitle = "AFTER_SALE_OPEN".equals(state) ? Phase2Tokens.afterSaleStatusTitle(asStatus) : statusName(state);
            row.addView(Phase2Ui.badge(this, badgeTitle, colors[0], colors[1], colors[2]));
            card.addView(row);
            OrderDetailScreen.duplicatePayment(this, entry, card);
            if ("CANCELED".equals(state) && !lpStatus.isEmpty()) {
                boolean refunded = "LATE_PAID_REFUNDED".equals(lpStatus);
                card.addView(Phase2Ui.badge(this, refunded ? "迟到支付已退回" : "迟到支付待退回",
                        refunded ? Phase2Tokens.DONE_BG : PINK,
                        refunded ? Phase2Tokens.DONE_BORDER : Phase2Tokens.FAIL_BORDER,
                        refunded ? Phase2Tokens.DONE_FG : RED), WRAP_CONTENT, WRAP_CONTENT);
            }
            card.addView(label(entry.isNull("name") ? "历史订单" : entry.optString("name"), 16, INK, true));
            card.addView(label("订单号  " + number, 13, MUTED, false));
            card.addView(amount(entry.optLong("payable_cents"), 18, false));
            card.setContentDescription("查看订单 " + number);
            card.setOnClickListener(v -> { order = entry; loadOrder(number); });
        }
        if (more) page.addView(button("加载更多", false, () -> loadOrders(orderPage + 1)));
    }

    void loadOrder(String number) {
        if (busy) return;
        int current = beginPage(ORDER, () -> loadOrder(number), order != null && number.equals(order.optString("order_no")));
        request(api.shop + "/orders/" + android.net.Uri.encode(number), null, data -> {
            if (navigation != current) return;
            reading = false;
            order = data;
            p2.orderSyncedAt = LogisticsScreen.now();
            render();
            if (data.optString("status").equals("CANCELED")) refresh();
        }, e -> { if (navigation == current) failedPage(e); });
    }

    static long remainingSeconds(long deadline, long now) {
        return Math.max(0, (deadline - now + 999) / 1000);
    }

    void cancelOrder(String number) {
        if (busy || !screen.equals(ORDER) || !number.equals(order.optString("order_no"))) return;
        busy = true;
        request(api.shop + "/orders/" + android.net.Uri.encode(number) + "/cancel", json(), data -> {
            busy = false;
            order = data;
            toast("订单已取消");
            loadOrder(number);
        }, e -> { busy = false; error(e); loadOrder(number); });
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
        flex(quick, button("查物流", false, () -> go(2)));
        gap(quick, 5);
        flex(quick, button(ticketId == null ? "转人工" : "工单回复", false, () -> {
            if (ticketId == null) ask("转人工客服");
            else request("/tickets/" + ticketId, null, this::ticketMessages, this::ticketError);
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
            messages.add(json("text", "发送失败，" + Phase2Tokens.errorMessage(reason)));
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
                    ticketToken = data.optString("ticket_token");
                    prefs.edit().putString(scope() + ":ticket", ticketId)
                        .putString(scope() + ":access", ticketToken).apply();
                    messages.add(json("text", "已提交 " + ticketId + "，可点击下方“工单回复”查看进度。"));
                    if (tab == 3) render();
                }, this::error)).show();
    }

    void ticketError(Api.Failure e) {
        if (e.status == 401 || e.status == 404) {
            ticketId = null;
            ticketToken = "";
            prefs.edit().remove(scope() + ":ticket").remove(scope() + ":access").apply();
            render();
        }
        error(e);
    }

    void ticketMessages(JSONObject data) {
        if (tab != 3) return;
        StringBuilder history = new StringBuilder(data.optString("question"));
        JSONArray entries = data.optJSONArray("messages");
        for (int i = 0; i < entries.length(); i++)
            history.append("\n补充：").append(entries.optJSONObject(i).optString("message"));
        history.append("\n客服：").append(data.isNull("agent_reply") || data.optString("agent_reply").isEmpty()
                ? "暂未收到回复" : data.optString("agent_reply"));
        EditText reply = new EditText(this);
        reply.setHint("补充问题");
        reply.setFilters(new InputFilter[]{new InputFilter.LengthFilter(1000)});
        new AlertDialog.Builder(this).setTitle("工单 " + ticketId).setMessage(history).setView(reply)
                .setNegativeButton("关闭", null).setPositiveButton("追加消息", (d,w) -> {
            String message = reply.getText().toString().trim();
            if (!message.isEmpty()) request("/tickets/" + ticketId + "/messages",
                    json("message", message), this::ticketMessages, this::ticketError);
        }).show();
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
        if (p2.awaitingReturn && screen.equals(CashierScreens.CASHIER)) CashierScreens.returned(this);
        poll();
    }

    @Override protected void onDestroy() {
        api = null;
        handler.removeCallbacksAndMessages(null);
        network.shutdownNow();
        photos.downloads.shutdownNow();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (busy || (reading && refreshingPage)) return;
        switch (screen) {
            case EDIT -> show(ADDR);
            case ADDR -> { if (choosing) loadAddresses(CHECKOUT); else show(ACCOUNT); }
            case CHECKOUT -> go(1);
            case ORDER -> go(2);
            case CashierScreens.CASHIER -> confirm("离开收银台？", "离开后订单将保留在待支付列表，超时将自动关闭。",
                    "离开", () -> loadOrder(p2.payOrderNo));
            case CashierScreens.PAY_RESULT, LogisticsScreen.LOGISTICS -> {
                if (order != null) loadOrder(order.optString("order_no"));
                else go(2);
            }
            case AfterSaleScreens.AFTER_SALE_APPLY -> show(ORDER);
            case AfterSaleScreens.AFTER_SALE_DETAIL -> {
                String no = p2.afterSale != null ? p2.afterSale.optString("order_no")
                        : (order != null ? order.optString("order_no") : "");
                if (!no.isEmpty()) loadOrder(no);
                else go(2);
            }
            case DebugEnvScreen.TITLE -> show(ACCOUNT);
            case ACCOUNT, LOGIN -> go(tab);
            default -> { if (tab != 0 || !screen.isEmpty()) go(0); else super.onBackPressed(); }
        }
    }
}
