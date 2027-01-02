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
import static cn.songyu.mall.CustomerPages.*;

public class MainActivity extends Activity {
    static final int INK = 0xff182f28, GREEN = 0xff215b46, LIGHT = 0xffe5eee6,
            MUTED = 0xff61716a, WHITE = 0xffffffff, CLAY = 0xffa34625;
    static final String[] TABS = {"商城", "购物车", "订单", "客服"};
    static final int[] ICONS = {R.drawable.home, R.drawable.bag, R.drawable.orders, R.drawable.chat};
    final ExecutorService network = Executors.newFixedThreadPool(2);
    final Handler handler = new Handler(Looper.getMainLooper());
    final Map<String, JSONObject> products = new LinkedHashMap<>();
    CustomerPages customer = new CustomerPages(this);
    Coupons coupons = new Coupons(this);
    Reviews reviews = new Reviews(this);
    boolean fromFavorites;
    final ShoppingCart cart = new ShoppingCart(this);
    final List<String> categories = new ArrayList<>();
    String category = "", sort = "default";
    int catalogPage, queryId;
    boolean hasNext, pageFailed;
    SkuSheet sheet;
    JSONObject chosen;
    int units = 1;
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
        cart.restore();
        addressId = prefs.getString(scope() + ":address", prefs.getString(scope() + ":request:address", ""));
        changed.clear();
    }

    void openStore(String store) {
        String base = ServiceUrl.SWITCH ? prefs.getString(ServiceUrl.KEY, BuildConfig.API_BASE_URL) : BuildConfig.API_BASE_URL;
        boolean switched = api != null && !api.baseUrl.equals(base);
        api = new Api(bearer, store, base);
        prefs.edit().putString("store", store).apply();
        name = store.isEmpty() ? "松屿生活" : "店铺";
        resetPrivate(switched);
        restoreCart();
        products.clear();
        tab = 0;
        offline = true;
        detail = null;
        filter = category = screen = "";
        sort = "default";
        categories.clear();
        hasNext = pageFailed = false;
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

    void resetPrivate(boolean switched) {
        if (switched) photos.clear();
        customer = new CustomerPages(this);
        coupons = new Coupons(this);
        reviews = new Reviews(this);
        fromFavorites = false;
        sheet = null;
        chosen = null;
        units = 1;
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
        resetPrivate(false);
    }

    void request(String path, JSONObject body, Consumer<JSONObject> done, Consumer<Api.Failure> failed) {
        request(body == null ? "GET" : "POST", path, body, done, failed);
    }

    void request(String method, String path, JSONObject body, Consumer<JSONObject> done, Consumer<Api.Failure> failed) {
        request(method, path, body, null, done, failed);
    }

    @Override protected void onActivityResult(int request, int result, android.content.Intent data) {
        super.onActivityResult(request, result, data);
        if (request == Reviews.PICK && result == RESULT_OK && data != null) reviews.upload(data.getData());
    }

    void request(String method, String path, JSONObject body, android.net.Uri image,
                 Consumer<JSONObject> done, Consumer<Api.Failure> failed) {
        Api source = api;
        String token = path.startsWith("/chat") ? conversation : path.startsWith("/tickets/") ? ticketToken :
                path.equals(PREVIEW) ? prefs.getString("customer", "") : "";
        network.execute(() -> {
            try {
                JSONObject response;
                if (image == null) response = source.call(method, path, body, token);
                else try (var input = getContentResolver().openInputStream(image)) {
                    if (input == null) throw new IOException();
                    response = source.upload(input);
                }
                handler.post(() -> { if (api == source) done.accept(response); });
            } catch (IOException | JSONException | SecurityException e) {
                Api.Failure failure = Api.Failure.from(e);
                handler.post(() -> {
                    if (api != source) return;
                    if (failure.status == 401 && path.equals(CUSTOMER + "/logout")) { logout(); return; }
                    if (failure.status == 401 && user != null && !path.startsWith("/tickets/")
                            && !path.startsWith("/chat/updates")) {
                        if (path.equals(source.shop + "/cart/merge")) failed.accept(failure);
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

    // Accumulate small address books before replacing the current view.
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
        if (!offline && tab == 1 && user != null) { cart.sync(this::render); return; }
        loading = true;
        int id = ++queryId;
        request("/mall", null, data -> {
            if (id != queryId) return;
            name = data.optString("name");
            JSONArray catalog = data.optJSONArray("products");
            if (user != null) cart.sync(catalog, () -> catalog(1));
            else {
                cart.migrate(catalog);
                catalog(1);
            }
        }, e -> {
            if (id != queryId) return;
            offline = true;
            loading = false;
            if (screen.isEmpty() || screen.equals(PRODUCT)) {
                render();
                error(e, this::refresh);
            }
        });
    }

    void catalog(int number) {
        int id = ++queryId;
        loading = true;
        pageFailed = false;
        String path = api.shop + "/products?page=" + number + "&page_size=10&sort=" + sort
                + "&q=" + android.net.Uri.encode(filter) + "&category=" + android.net.Uri.encode(category);
        request(path, null, data -> {
            if (id != queryId) return;
            loading = offline = false;
            if (number == 1) {
                products.clear();
                categories.clear();
                JSONArray groups = data.optJSONArray("categories");
                for (int i = 0; groups != null && i < groups.length(); i++)
                    categories.add(groups.optJSONObject(i).optString("name"));
            }
            JSONArray items = data.optJSONArray("items");
            for (int i = 0; i < items.length(); i++) {
                JSONObject p = items.optJSONObject(i);
                products.put(p.optString("code"), p);
            }
            catalogPage = number;
            hasNext = data.optBoolean("has_more");

            if (screen.isEmpty()) redraw(number > 1);
        }, e -> {
            if (id != queryId) return;
            loading = false;
            pageFailed = true;
            catalogPage = number - 1;
            if (number == 1) products.clear();
            if (screen.isEmpty()) redraw(number > 1);
        });
    }

    void redraw(boolean preserve) {
        int y = preserve ? scroll.getScrollY() : 0;
        render();
        ScrollView current = scroll;
        if (y > 0) current.post(() -> current.scrollTo(0, y));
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
        divider(root, LINE);
        LinearLayout bar = box(true, 12);
        bar.setBackgroundColor(WHITE);
        root.addView(bar, MATCH_PARENT, dp(68));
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

    void startingPrice(TextView price) {
        var suffix = new android.text.SpannableString(" 起");
        suffix.setSpan(new android.text.style.AbsoluteSizeSpan(11, true), 0, 2, 0);
        suffix.setSpan(new android.text.style.ForegroundColorSpan(MUTED), 0, 2, 0);
        price.append(suffix);
    }

    int stock(String code) {
        JSONObject p = products.get(code);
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
        boolean compact = CustomerPages.owns(screen) || screen.equals(ACCOUNT) || screen.equals(CashierScreens.CASHIER)
                || screen.equals(CashierScreens.PAY_RESULT) || screen.equals(LogisticsScreen.LOGISTICS);
        LinearLayout top = box(true, 14);
        if (compact) top.setPadding(dp(16), 0, dp(16), 0);
        if (!screen.equals(PRODUCT)) root.addView(top, MATCH_PARENT, compact ? dp(56) : WRAP_CONTENT);
        if (!screen.isEmpty()) {
            TextView back = button("‹", false, this::onBackPressed);
            back.setContentDescription("返回");
            back.setTag("back");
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
        if (CustomerPages.owns(screen)) customer.title(top);
        else if (screen.isEmpty() && (tab == 0 || tab == 2)) {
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
        } else if (ServiceUrl.SWITCH && screen.equals(DebugEnvScreen.TITLE)) {
            new DebugEnvScreen(this).render();
        } else switch (screen) {
            case LOGIN -> auth();
            case ACCOUNT -> account();
            case ADDR -> addressList();
            case EDIT -> addressForm();
            case CENTER, WALLET, FAVORITES, REVIEWS -> customer.render();
            case COMPOSE -> reviews.compose();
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
                else if (tab == 1) cart.render();
                else if (tab == 2) history();
                else chat(draft);
            }
        }
        if (!screen.isEmpty()) return;
        LinearLayout nav = box(true, 4);
        nav.setBackgroundColor(WHITE);
        for (int i = 0; i < TABS.length; i++) {
            int index = i;
            int count = cart.count();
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
        sheet = null;
        cart.direct = null;
        coupons.reset();
        fromFavorites = false;
        tab = index;
        detail = null;
        choosing = false;
        show("");
        if (tab == 1 && user != null) cart.sync(this::render);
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
        String store = api.store;
        JSONObject direct = cart.direct;
        resetPrivate(false);
        user = session.optJSONObject("customer");
        bearer = session.optString("access_token");
        api = new Api(bearer, store, api.baseUrl);
        prefs.edit().putString("session", session.toString()).apply();
        restoreCart();
        cart.direct = direct;
        choosing = pick;
        reading = true;
        render();
        cart.sync(() -> {
            reading = false;
            if ((resume.equals(CHECKOUT) || choosing) && cart.selected().isEmpty()) go(1);
            else if (resume.equals(CHECKOUT) || resume.equals(ADDR)) loadAddresses(resume);
            else if (resume.equals(ACCOUNT)) show(ACCOUNT);
            else if (resume.equals(PRODUCT) && detail != null) openProduct(detail, false);
            else if (resume.equals(CENTER) || resume.equals(WALLET) || resume.equals(FAVORITES)) customer.open(resume);
            else if (tab == 1) show("");
            else go(tab);
            if (offline) refresh();
            preview(true);
        });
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
        LinearLayout links = box(true, 0);
        for (String title : new String[]{CENTER, WALLET, FAVORITES}) {
            TextView link = label(title, 13, GREEN, true);
            link.setGravity(Gravity.CENTER);
            link.setOnClickListener(v -> customer.open(title));
            flex(links, link);
        }
        settings.addView(links, MATCH_PARENT, dp(48));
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
            if (target.equals(CHECKOUT) && !cart.selected().isEmpty()) {
                if (selected != null) selectAddress(selected);
                coupons.preview();
                return;
            }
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
                card.setOnClickListener(v -> { selectAddress(a); loadAddresses(CHECKOUT); });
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

    int width() { return getResources().getConfiguration().screenWidthDp - 32; }

    TextView chip(String text, int size, int color, int bg, int pad) {
        TextView v = label(text, size, color, true);
        v.setGravity(Gravity.CENTER);
        v.setSingleLine();
        v.setEllipsize(android.text.TextUtils.TruncateAt.END);
        v.setPadding(dp(pad), 0, dp(pad), 0);
        round(v, bg, 24);
        return v;
    }

    void home() {
        gap(page, 6);
        LinearLayout search = box(true, 0);
        search.setPadding(dp(14), 0, dp(14), 0);
        outline(search, WHITE, LINE, 20);
        search.addView(imageSearch(), dp(16), dp(16));
        gap(search, 8);
        EditText query = new EditText(this);
        query.setHint("搜索商品名称或规格");
        query.setContentDescription("搜索商品名称或规格");
        query.setHintTextColor(FAINT);
        query.setTextColor(INK);
        query.setBackground(null);
        query.setTextSize(13);
        query.setSingleLine();
        query.setFilters(new InputFilter[]{new InputFilter.LengthFilter(60)});
        query.setText(filter);
        query.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        query.setOnFocusChangeListener((v, focus) -> outline(search, WHITE, focus ? GREEN : LINE, 20));
        query.setOnEditorActionListener((v, action, event) -> {
            filter = query.getText().toString().trim();
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(v.getWindowToken(), 0);
            catalog(1);
            return true;
        });
        flex(search, query);
        TextView clear = chip("×", 15, MUTED, 0xffeceee9, 0);
        clear.setVisibility(filter.isEmpty() ? View.GONE : View.VISIBLE);
        watch(query, text -> clear.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE));
        clear.setOnClickListener(v -> { query.setText(""); filter = ""; catalog(1); });
        search.addView(clear, dp(20), dp(20));
        page.addView(search, MATCH_PARENT, dp(40));
        LinearLayout perks = box(true, 0);
        gap(page, 8);
        perks.addView(customer.link(CENTER, () -> customer.open(CENTER)), WRAP_CONTENT, dp(28));
        gap(perks, 8);
        perks.addView(customer.link(WALLET, () -> customer.open(WALLET)), WRAP_CONTENT, dp(28));
        page.addView(perks);
        gap(page, 10);
        HorizontalScrollView strip = new HorizontalScrollView(this);
        strip.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = box(true, 0);
        strip.addView(chips);
        List<String> groups = new ArrayList<>(categories);
        groups.add(0, "");
        for (String group : groups) {
            boolean active = category.equals(group);
            TextView v = chip(group.isEmpty() ? "全部" : group, 12, active ? WHITE : MUTED, active ? GREEN : WHITE, 14);
            if (!active) { outline(v, WHITE, LINE, 16); v.setTypeface(Typeface.DEFAULT); }
            else strip.post(() -> strip.scrollTo(Math.max(0, v.getLeft() - dp(60)), 0));
            v.setOnClickListener(x -> { category = group; filter = query.getText().toString().trim(); catalog(1); });
            chips.addView(v, WRAP_CONTENT, dp(32));
            gap(chips, 8);
        }
        page.addView(strip);
        gap(page, 8);
        LinearLayout sorts = box(true, 0);
        String[] ids = {"default", sort.equals("price_asc") ? "price_desc" : "price_asc", "newest", "sales_desc"};
        String[] names = {"综合", "价格", "最新", "销量"};
        for (int i = 0; i < ids.length; i++) {
            String id = ids[i];
            boolean active = i == 1 ? sort.startsWith("price") : sort.equals(id);
            TextView v = label(names[i], 13, active ? GREEN : MUTED, active);
            if (i == 1) {
                v.setContentDescription("价格");
                var arrows = new android.text.SpannableString("价格 ▲▼");
                arrows.setSpan(new android.text.style.RelativeSizeSpan(.7f), 3, 5, 0);
                for (int n = 3; n < 5; n++) arrows.setSpan(new android.text.style.ForegroundColorSpan(
                        sort.equals(n == 3 ? "price_asc" : "price_desc") ? GREEN : 0xffaeb7b3), n, n+1, 0);
                v.setText(arrows);
            }
            v.setGravity(Gravity.CENTER);
            v.setOnClickListener(x -> { sort = id; filter = query.getText().toString().trim(); catalog(1); });
            flex(sorts, v);
        }
        page.addView(sorts, MATCH_PARENT, dp(36));
        divider(page, 0xffeceee9);
        LinearLayout row = null;
        int i = 0;
        for (JSONObject p : products.values()) {
            if (i++ % 2 == 0) {
                gap(page, 12);
                row = box(true, 0);
                page.addView(row);
            } else gap(row, 12);
            flex(row, productCard(p));
        }
        if (i % 2 == 1) { gap(row, 12); flex(row, new Space(this)); }
        if (offline) return;
        if (i == 0 && !pageFailed && !loading) {
            gap(page, 16);
            LinearLayout empty = card();
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            gap(empty, 12);
            ImageView icon = imageSearch();
            icon.setPadding(dp(14), dp(14), dp(14), dp(14));
            round(icon, 0xfff2f1ec, 26);
            empty.addView(icon, dp(52), dp(52));
            gap(empty, 12);
            empty.addView(label("未找到符合条件的商品", 15, INK, true), WRAP_CONTENT, WRAP_CONTENT);
            empty.addView(label("试试更换关键词或清空当前分类与排序筛选", 12, MUTED, false), WRAP_CONTENT, WRAP_CONTENT);
            gap(empty, 16);
            TextView reset = chip("重置筛选", 13, GREEN, LIGHT, 18);
            reset.setOnClickListener(v -> { category = filter = ""; sort = "default"; catalog(1); });
            empty.addView(reset, WRAP_CONTENT, dp(38));
            gap(empty, 12);
            return;
        }
        LinearLayout foot = box(true, 0);
        foot.setGravity(Gravity.CENTER);
        TextView end = label(pageFailed ? "加载未完成，点击重试" : hasNext ? "正在加载更多…" : "已展示全部商品",
                12, pageFailed ? WARN : FAINT, false);
        if (pageFailed) end.setOnClickListener(v -> catalog(catalogPage + 1));
        else if (hasNext) {
            foot.addView(Phase2Ui.spinner(this, GREEN), dp(14), dp(14));
            gap(foot, 6);
            scroll.setOnScrollChangeListener((v,x,y,ox,oy) -> {
                if (v == scroll && !loading && !pageFailed && !v.canScrollVertically(1)) catalog(catalogPage + 1);
            });
        } else rule(foot);
        foot.addView(end);
        if (!pageFailed && !hasNext) rule(foot);
        page.addView(foot, MATCH_PARENT, dp(52));
    }

    void rule(LinearLayout foot) {
        gap(foot, 8);
        View line = new View(this);
        line.setBackgroundColor(LINE);
        foot.addView(line, dp(28), dp(1));
        gap(foot, 8);
    }

    ImageView imageSearch() {
        ImageView v = new ImageView(this);
        v.setImageResource(android.R.drawable.ic_menu_search);
        v.setColorFilter(FAINT);
        return v;
    }

    LinearLayout productCard(JSONObject p) {
        String title = p.optString("name"), code = p.optString("code");
        int size = (width() - 12) / 2, count = stock(code);
        boolean multi = p.optBoolean("has_multi_sku"), sold = !offline && count == 0;
        LinearLayout card = box(false, 0);
        round(card, WHITE, 16);
        card.addView(photos.view(Phase2Tokens.str(p, "primary_image_url"), size, sold, 16), MATCH_PARENT, dp(size));
        LinearLayout info = box(false, 10);
        TextView name = label(title, 14, sold ? FAINT : INK, true);
        name.setPadding(0, 0, 0, 0);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(name, MATCH_PARENT, dp(38));
        if (!offline) {
            gap(info, 4);
            LinearLayout attrs = box(true, 0);
            if (multi) {
                TextView badge = chip("多规格", 10, GREEN, TINT, 5);
                round(badge, TINT, 5);
                attrs.addView(badge, WRAP_CONTENT, dp(18));
                gap(attrs, 6);
            }
            boolean low = count > 0 && count <= 5;
            TextView hint = chip(low ? "仅剩 " + count + " 件" : p.optString("category"), 11, low ? WARN : MUTED, WHITE, 0);
            attrs.addView(hint, WRAP_CONTENT, dp(18));
            info.addView(attrs);
            gap(info, 8);
            LinearLayout actions = box(true, 0);
            TextView price = amount(p.optLong("price_cents"), 17, sold);
            price.setPadding(0, 0, 0, 0);
            if (multi) startingPrice(price);
            price.setAutoSizeTextTypeUniformWithConfiguration(10, 17, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
            price.setSingleLine();
            actions.addView(price, new LinearLayout.LayoutParams(0, dp(28), 1));
            price.setGravity(Gravity.CENTER_VERTICAL);
            TextView plus = chip(multi ? "选规格" : "+", multi ? 11 : 19, GREEN, LIGHT, multi ? 9 : 0);
            plus.setContentDescription("加入购物车 " + title);
            plus.setOnClickListener(v -> {
                if (multi) openProduct(code, true);
                else cart.add(p, null, 1);
            });
            plus.setEnabled(!sold);
            if (sold) plus.setVisibility(View.INVISIBLE);
            actions.addView(plus, multi ? WRAP_CONTENT : dp(28), dp(multi ? 26 : 28));
            info.addView(actions);
        }
        card.addView(info);
        card.setOnClickListener(v -> openProduct(code, false));
        return card;
    }

    void empty(String title) {
        gap(page, 60);
        TextView empty = label(title, 18, MUTED, true);
        empty.setGravity(Gravity.CENTER);
        page.addView(empty);
        gap(page, 20);
        page.addView(button("去逛逛", true, () -> go(0)));
    }

    void requestProduct(String code, Consumer<JSONObject> done, Consumer<Api.Failure> failed) {
        request(api.shop + "/products/" + android.net.Uri.encode(code), null, data -> {
            // A missing field on a detail response must not look like an unfetched list item.
            if (!data.has("skus")) put(data, "skus", JSONObject.NULL);
            done.accept(data);
        }, failed);
    }

    boolean unavailableSpecs(JSONObject p) {
        if (!p.has("skus") || p.optJSONArray("skus") != null) return false;
        toast("商品规格暂不可用，请稍后再试");
        return true;
    }

    void openProduct(String code, boolean choose) {
        detail = code;
        chosen = null;
        units = 1;
        if (!choose) {
            if (!CustomerPages.owns(screen) || FAVORITES.equals(screen)) fromFavorites = FAVORITES.equals(screen);
            coupons.offers.clear();
            reviews.productReviews = null;
            show(PRODUCT);
        }
        if (offline) return;
        int current = ++navigation;
        requestProduct(code, data -> {
            if (current != navigation) return;
            products.put(code, data);
            if (choose) showSheet(data);
            else {
                render();
                coupons.loadOffers(current, 1);
                reviews.load(current);
            }
        }, e -> {
            if (current != navigation) return;
            if (e.status == 404) { products.remove(code); go(0); }
            error(e, () -> openProduct(code, choose));
        });
    }

    void showSheet(JSONObject p) {
        if (unavailableSpecs(p)) return;
        if (p.optJSONArray("skus") == null) { openProduct(p.optString("code"), true); return; }
        if (p.optJSONArray("skus").length() == 0) { toast("当前规格已售罄"); return; }
        sheet = new SkuSheet(this, p);
        sheet.show();
    }

    void details() {
        JSONObject p = products.get(detail);
        String title = p.optString("name");
        int size = width() + 32;
        List<String> urls = new ArrayList<>();
        JSONArray images = p.optJSONArray("images");
        for (int i = 0; images != null && i < images.length(); i++) urls.add(images.optJSONObject(i).optString("url"));
        if (urls.isEmpty()) {
            String primary = Phase2Tokens.str(p, "primary_image_url");
            if (!primary.isEmpty()) urls.add(primary);
            JSONArray gallery = p.optJSONArray("gallery_urls");
            for (int i = 0; gallery != null && i < gallery.length(); i++)
                if (!urls.contains(gallery.optString(i))) urls.add(gallery.optString(i));
        }
        if (urls.isEmpty()) urls.add("");
        boolean sold = !offline && stock(detail) == 0;
        FrameLayout gallery = new FrameLayout(this);
        HorizontalScrollView carousel = new HorizontalScrollView(this);
        carousel.setHorizontalScrollBarEnabled(false);
        LinearLayout slides = box(true, 0);
        carousel.addView(slides);
        for (String url : urls) slides.addView(photos.view(url, size, sold, 0), dp(size), dp(size));
        gallery.addView(carousel, MATCH_PARENT, MATCH_PARENT);
        page.setPadding(0, 0, 0, 0);
        page.addView(gallery, MATCH_PARENT, dp(size));
        TextView back = chip("‹", 24, INK, 0xe6ffffff, 0);
        outline(back, 0xe6ffffff, LINE, 18);
        back.setContentDescription("返回");
        back.setOnClickListener(v -> onBackPressed());
        var pos = new FrameLayout.LayoutParams(dp(36), dp(36));
        pos.leftMargin = pos.topMargin = dp(16);
        gallery.addView(back, pos);
        if (urls.size() > 1) {
            TextView position = chip("1/" + urls.size(), 11, WHITE, 0xad182f28, 9);
            position.setFontFeatureSettings("tnum");
            var badge = new FrameLayout.LayoutParams(WRAP_CONTENT, dp(22), Gravity.END | Gravity.BOTTOM);
            badge.rightMargin = dp(16);
            badge.bottomMargin = dp(14);
            gallery.addView(position, badge);
            carousel.setOnScrollChangeListener((v,x,y,ox,oy) ->
                    position.setText((1 + Math.round((float)x / dp(size))) + "/" + urls.size()));
            carousel.setOnTouchListener((v, event) -> {
                if (event.getAction() != android.view.MotionEvent.ACTION_UP) return false;
                carousel.smoothScrollTo(Math.round((float) carousel.getScrollX() / dp(size)) * dp(size), 0);
                return true;
            });
        }
        LinearLayout content = box(false, 16);
        page.addView(content);
        LinearLayout info = box(false, 16);
        round(info, WHITE, 16);
        content.addView(info);
        if (!offline) {
            LinearLayout price = box(true, 0);
            TextView value = amount((chosen == null ? p : chosen).optLong("price_cents"), 24, sold);
            if (chosen == null && p.optBoolean("has_multi_sku")) startingPrice(value);
            flex(price, value);
            price.addView(label("已售 " + p.optInt("sold_count") + " 件", 11, FAINT, false));
            info.addView(price);
        }
        if (!offline) coupons.strip(info);
        LinearLayout heading = box(true, 0);
        flex(heading, label(title, 17, INK, true));
        if (!offline) customer.toggle(heading, p);
        info.addView(heading);
        if (!p.optString("category").isEmpty()) info.addView(tag(p.optString("category"), TINT, GREEN), WRAP_CONTENT, WRAP_CONTENT);
        if (!p.optString("summary").isEmpty()) info.addView(label(p.optString("summary"), 13, MUTED, false));
        if (!offline) {
            gap(content, 12);
            LinearLayout entry = box(true, 16);
            round(entry, WHITE, 16);
            entry.addView(label("已选", 13, MUTED, false), dp(42), WRAP_CONTENT);
            TextView selection = label(chosen == null ? "请选择规格" : chosen.optString("spec_name") + "，" + units + " 件", 13, INK, true);
            selection.setSingleLine();
            selection.setEllipsize(android.text.TextUtils.TruncateAt.END);
            flex(entry, selection);
            entry.addView(label("›", 18, FAINT, false));
            entry.setOnClickListener(v -> showSheet(p));
            content.addView(entry);
            reviews.preview(content, p);
            gap(content, 12);
            LinearLayout links = box(true, 0);
            links.addView(customer.link(CENTER, () -> customer.open(CENTER)), WRAP_CONTENT, dp(30));
            gap(links, 8);
            links.addView(customer.link(WALLET, () -> customer.open(WALLET)), WRAP_CONTENT, dp(30));
            content.addView(links);
        }
        LinearLayout actions = Phase2Ui.stickyBar(this);
        actions.addView(button("咨询客服", false, () -> ask("介绍一下" + title)));
        gap(actions, 8);
        TextView add = action(sold ? "暂时缺货" : "加入购物车", () -> {
            if (chosen == null && p.optBoolean("has_multi_sku")) showSheet(p);
            else cart.add(p, chosen, units);
        }, !sold && !offline);
        if (add.isEnabled()) { round(add, LIGHT, 24); add.setTextColor(GREEN); }
        flex(actions, add);
        if (!sold && !offline) {
            gap(actions, 8);
            flex(actions, button("立即购买", true, () -> showSheet(p)));
        }
    }

    LinearLayout stepper(int qty, int max, boolean delete, Consumer<Integer> change) {
        LinearLayout row = box(true, 0);
        round(row, 0xfff2f1ec, 16);
        for (int n = -1; n <= 1; n++) {
            int next = qty + n;
            boolean enabled = n < 0 ? qty > 1 || delete : n > 0 && qty < max;
            TextView v = chip(n < 0 ? next == 0 && delete ? "删" : "−" : n > 0 ? "+" : "" + qty,
                    13, enabled || n == 0 ? INK : 0xffaeb7b3, 0, 0);
            v.setFontFeatureSettings("tnum");
            if (enabled) v.setOnClickListener(x -> change.accept(next));
            else v.setEnabled(false);
            row.addView(v, dp(delete ? 28 : 32), dp(delete ? 28 : 32));
        }
        return row;
    }

    static String skuLabel(JSONObject row, String key) {
        String name = Phase2Tokens.str(row, key);
        return name.isEmpty() ? "" : "规格：" + name;
    }

    LinearLayout line(LinearLayout card, String url, String title, String spec, long unit, int qty, String issue) {
        LinearLayout row = box(true, 4);
        if (!issue.isEmpty()) round(row, PINK, 10);
        row.addView(photos.view(url, 56, false, 10), dp(56), dp(56));
        gap(row, 8);
        LinearLayout info = box(false, 0);
        info.addView(label(title, 14, INK, true));
        if (!spec.isEmpty()) info.addView(label(spec, 12, MUTED, false));
        LinearLayout price = box(true, 0);
        flex(price, amount(unit, 15, false));
        price.addView(label("×" + qty, 13, MUTED, false));
        info.addView(price);
        if (!issue.isEmpty()) info.addView(label(issue, 12, RED, true));
        flex(row, info);
        card.addView(row);
        return row;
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
        long sum = cart.total();
        List<JSONObject> lines = cart.selected();
        boolean valid = selected != null && !lines.isEmpty() && !offline && sum >= 0;
        LinearLayout items = card();
        items.addView(label(name + " · 商品清单", 14, GREEN, true));
        for (JSONObject row : lines) {
            int qty = row.optInt("qty"), stock = row.optInt("stock_qty");
            long unit = row.optLong("unit_price_cents");
            String issue = "";
            if (qty > stock) {
                valid = false;
                issue = "库存不足，当前仅剩 " + stock + " 件，请返回调整";
            } else if (changed.contains(row.optString("sku_id"))) issue = "价格已更新，请确认后再提交";
            line(items, Phase2Tokens.str(row, "image_url"), row.optString("product_name"),
                    skuLabel(row, "sku_name"), unit, qty, issue);
        }
        if (sum < 0) { page.addView(label("订单金额超出范围", 14, RED, true)); return; }
        LinearLayout totals = card();
        coupons.entry(totals);
        sum = coupons.subtotal(sum);
        long payable = sum - coupons.discount();
        valid &= payable >= 1;
        coupons.totals(totals, sum, coupons.discount(), Phase2Tokens.str(coupons.selected, "coupon_name"), 0, Math.max(1, payable));
        page.addView(label("提交后将为你锁定库存，请在 30 分钟内完成支付", 12, MUTED, false));
        LinearLayout actions = bar();
        flex(actions, amount(Math.max(1, payable), 22, false));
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

    JSONArray checkoutItems() {
        JSONArray items = new JSONArray();
        for (JSONObject row : cart.selected()) {
            String sku = row.optString("sku_id");
            items.put(json("product_code", row.optString("product_code"), "sku_id", sku,
                    "qty", row.optInt("qty"), "expected_unit_price_cents", row.optLong("unit_price_cents")));
        }
        return items;
    }

    String quantityDigest() {
        JSONArray quantities = new JSONArray();
        for (JSONObject row : cart.selected()) quantities.put(row.optString("sku_id")).put(row.optInt("qty"));
        return digest(quantities);
    }

    JSONObject checkoutBody() {
        String key = scope() + ":request";
        String quantities = quantityDigest();
        String contents = quantities;
        if (coupons.selected != null) contents += ":" + coupons.selected.optString("id") + ":" + coupons.discount();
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
        JSONObject body = json("client_request_id", id, "address_id", addressId, "items", checkoutItems());
        if (coupons.selected != null) {
            put(body, "user_coupon_id", coupons.selected.optString("id"));
            put(body, "expected_coupon_discount_cents", coupons.discount());
        }
        return body;
    }

    void checkout() {
        if (busy || placing || selected == null || cart.selected().isEmpty()) return;
        placing = busy = true;
        render();
        JSONObject body = checkoutBody();
        String key = scope() + ":request";
        String current = prefs.getString(key + ":snapshot", "");
        request(api.shop + "/orders", body, data -> {
            placing = busy = false;
            for (JSONObject row : cart.selected()) cart.rows.remove(row.optString("sku_id"));
            cart.direct = null;
            coupons.reset();
            prefs.edit().remove(key + ":quantities").remove(key + ":coupon").remove(key + ":retry").remove(scope() + ":address").remove(key).remove(key + ":address")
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
            if (NetworkIssue.from(e) != null || e.status >= 500) {
                prefs.edit().putString(key + ":retry", new JSONArray(cart.selected()).toString())
                        .putString(key + ":quantities", quantityDigest())
                        .putString(key + ":coupon", coupons.selected == null ? "{}" : coupons.selected.toString()).apply();
                render();
                error(e, this::checkout);
                return;
            }
            prefs.edit().remove(key + ":retry").remove(key + ":coupon").remove(key + ":quantities").apply();
            if (e.status == 409 && e.code.startsWith("COUPON_")) {
                coupons.reset();
                toast("所选优惠券已失效或不可用，已为你重新核算金额");
                coupons.preview();
                return;
            }
            String title = Phase2Tokens.errorMessage(e), message = "", button = "我知道了";
            String sku = e.details.optString("sku_id");
            JSONObject affected = cart.direct != null ? cart.direct : cart.rows.get(sku);
            switch (e.code) {
                case "PRICE_CHANGED" -> {
                    JSONArray items = e.details.optJSONArray("changed_items");
                    changed.clear();
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject item = items.optJSONObject(i);
                        String code = item.optString("sku_id");
                        JSONObject row = cart.direct != null ? cart.direct : cart.rows.get(code);
                        if (row != null) put(row, "unit_price_cents", item.optLong("current_price_cents"));
                        changed.add(code);
                    }
                    title = "商品价格已更新";
                    message = "部分商品售价已变动，已为你刷新最新价格，请核对后重新提交。";
                }
                case "INSUFFICIENT_STOCK" -> {
                    long available = e.details.optLong("available_stock");
                    if (affected != null) put(affected, "stock_qty", available);
                    title = "部分商品库存不足";
                    message = Phase2Tokens.str(affected, "product_name") + " " + Phase2Tokens.str(affected, "sku_name") + " 当前仅剩 " + available + " 件，请调整数量后重试。";
                    button = "返回调整";
                }
                case "PRODUCT_UNAVAILABLE", "SKU_UNAVAILABLE" -> { go(1); toast("商品或规格已下架，请重新选择"); return; }
                case "ADDRESS_NOT_FOUND" -> { error(e); loadAddresses(CHECKOUT); return; }
                case "DUPLICATE_REQUEST_CONFLICT" -> title = "订单信息已变更，请刷新确认后重新提交";
            }
            render();
            if (e.code.equals("PRICE_CHANGED")) {
                coupons.reset();
                coupons.preview();
            }
            if (message.isEmpty()) toast(title);
            else new AlertDialog.Builder(this).setTitle(title).setMessage(message)
                    .setPositiveButton(button, (d,w) -> {
                        if (!e.code.equals("INSUFFICIENT_STOCK")) return;
                        if (cart.direct == null) go(1);
                        else {
                            String code = cart.direct.optString("product_code");
                            cart.direct = null;
                            openProduct(code, false);
                        }
                    }).show();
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
        if (cart.modal != null) { cart.closeModal(); return; }
        if (coupons.overlay != null) { coupons.close(); return; }
        if (sheet != null) { sheet.close(); return; }
        if (ServiceUrl.SWITCH && screen.equals(DebugEnvScreen.TITLE)) { show(ACCOUNT); return; }
        switch (screen) {
            case COMPOSE -> show(ORDER);
            case REVIEWS -> show(PRODUCT);
            case CENTER, WALLET -> {
                if (PRODUCT.equals(customer.origin)) openProduct(detail, false);
                else show(customer.origin);
            }
            case FAVORITES -> show(ACCOUNT);
            case PRODUCT -> { if (fromFavorites) customer.open(FAVORITES); else go(0); }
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
            case ACCOUNT, LOGIN -> go(tab);
            default -> { if (tab != 0 || !screen.isEmpty()) go(0); else super.onBackPressed(); }
        }
    }
}
