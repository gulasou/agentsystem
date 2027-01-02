package cn.songyu.mall;

import android.app.AlertDialog;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.EditText;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;
import org.json.JSONArray;
import org.junit.Test;
import java.util.UUID;
import java.time.Instant;
import static cn.songyu.mall.Api.json;
import static cn.songyu.mall.MainActivity.*;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;

import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@Config(sdk = 35, qualifiers = "w390dp-h844dp-xxhdpi")
public class MallTest {
    private static void screenshot(View view, String name) throws Exception {
        shadowOf(Looper.getMainLooper()).idle();
        int w = 1170, h = 2532;
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, w, h);
        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(0xfffaf9f5);
        view.draw(new android.graphics.Canvas(bitmap));
        var dir = java.nio.file.Path.of(System.getenv().getOrDefault("TEMP", System.getProperty("java.io.tmpdir")),
                name.startsWith("p5_") ? "songyu-p5-screenshots" : name.startsWith("p4_") ? "songyu-p4-screenshots" : "songyu-legacy-screenshots");
        if (name.startsWith("p6_")) dir = java.nio.file.Path.of(System.getenv().getOrDefault("MALL_P6_SHOTS",
                System.getProperty("java.io.tmpdir") + "/songyu-p6-screenshots"));
        var file = dir.resolve(name + ".png");
        java.nio.file.Files.createDirectories(file.getParent());
        try (var out = new java.io.FileOutputStream(file.toFile())) {
            android.graphics.Bitmap.createScaledBitmap(bitmap, 390, 844, true)
                .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
        }
    }
    private static void await(BooleanSupplier condition) throws Exception {
        for (int i = 0; i < 750 && !condition.getAsBoolean(); i++) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(20);
        }
        assertTrue("等待界面更新超时", condition.getAsBoolean());
    }

    private static View find(View root, String text) {
        if (text.equals(root.getContentDescription()) || root instanceof TextView t && text.contentEquals(t.getText()))
            return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), text);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static void click(View root, String title) {
        View view = find(root, title);
        assertNotNull(title, view);
        while (!view.isClickable()) view = (View) view.getParent();
        assertTrue(view.performClick());
    }

    @org.junit.Before public void isolateDefaultServer() {
        org.robolectric.RuntimeEnvironment.getApplication().getSharedPreferences("mall", 0).edit()
                .putString(ServiceUrl.KEY, "http://127.0.0.1:1").commit();
    }

    private static org.robolectric.android.controller.ActivityController<MainActivity> start() {
        return start(MainActivity.class);
    }

    private static <T extends MainActivity> org.robolectric.android.controller.ActivityController<T> start(Class<T> type) {
        String port = System.getenv("MALL_PORT");
        assumeTrue("请用 android/check.py 运行隔离联调", "1".equals(System.getenv("MALL_INTEGRATION")) && port != null);
        org.robolectric.RuntimeEnvironment.getApplication().getSharedPreferences("mall", 0).edit()
                .putString(ServiceUrl.KEY, Phase2TestSupport.baseUrl()).commit();
        return Robolectric.buildActivity(type).setup();
    }

    @Test public void acP3Ui01_buildTypePolicy() throws Exception {
        assertEquals(BuildConfig.DEBUG, BuildConfig.ALLOW_ENV_SWITCH);
        assertTrue(ServiceUrl.valid("https://api.songyu.example"));
        for (String invalid : new String[]{"", "ftp://example.org", "http://192.168.1.9:8000", "http://127.0.0.1.example.org",
                "http://localhost@evil.example", "https://bad host", "https://example.org:99999", "https://example.org?token=x"})
            assertFalse(invalid, ServiceUrl.valid(invalid));
        for (String loop : new String[]{"127.0.0.1", "10.0.2.2", "localhost"})
            assertEquals(BuildConfig.DEBUG, ServiceUrl.valid("http://" + loop + ":8075"));
        String override = "http://127.0.0.1:1234";
        try (var controller = Robolectric.buildActivity(MainActivity.class)) {
            MainActivity activity = controller.get();
            activity.api = new Api("", "", override);
            assertEquals(BuildConfig.DEBUG ? override : BuildConfig.API_BASE_URL.replaceFirst("/+$", ""), activity.api.baseUrl);
            activity.page = activity.box(false, 0);
            activity.user = json("nickname", "林知夏");
            activity.account();
            assertEquals(BuildConfig.DEBUG, find(activity.page, "开发者环境（Debug）") != null);
            assertEquals(BuildConfig.DEBUG, find(activity.page, "DEBUG") != null);
            if (!BuildConfig.DEBUG) {
                assertEquals(find(activity.page, "退出登录"), activity.page.getChildAt(activity.page.getChildCount() - 1));
            }
        }
    }

    @Test public void acP3Ui02_probeAndSwitch() throws Exception {
        try (var controller = start()) {
            MainActivity activity = controller.get();
            await(() -> !activity.loading);
            String base = activity.api.baseUrl;
            assertEquals(Phase2TestSupport.baseUrl(), base);
            activity.user = json("id", "demo", "nickname", "林知夏", "phone_masked", "138****1234");
            activity.show(ACCOUNT);
            shot(activity, "account_debug_entry");
            click(activity.root, "开发者环境（Debug）");
            assertEquals(DebugEnvScreen.TITLE, activity.screen);
            for (String preset : new String[]{"127.0.0.1:8075", "10.0.2.2:8075", "预发 HTTPS", "生产 HTTPS"}) {
                click(activity.root, preset);
                assertTrue(find(activity.root, "保存并生效").isEnabled());
            }
            click(activity.root, "清空");
            assertFalse(find(activity.root, "保存并生效").isEnabled());
            type(activity.root, "服务地址", "http://192.168.1.9:8000");
            assertFalse(find(activity.root, "保存并生效").isEnabled());
            assertFalse(find(activity.root, "立即检测").isEnabled());
            assertTrue(Phase2TestSupport.containsText(activity.root, "已拦截"));
            for (String label : new String[]{"保存并生效", "立即检测"}) {
                TextView button = (TextView) find(activity.root, label);
                assertFalse(button.isClickable());
                assertEquals(0xff55645d, button.getCurrentTextColor());
                assertEquals(0xffe6ece8, ((android.graphics.drawable.GradientDrawable) button.getBackground()).getColor().getDefaultColor());
            }
            screenshot(activity.root, "p4_debug_env_blocked");
            type(activity.root, "服务地址", base + "/invalid");
            click(activity.root, "立即检测");
            await(() -> find(activity.root, "立即检测") != null);
            for (String path : new String[]{"/healthz", "/readyz"})
                assertTrue(Phase2TestSupport.containsText((View) find(activity.root, "GET " + path).getParent(), "失败 · 404"));
            type(activity.root, "服务地址", base);
            click(activity.root, "立即检测");
            assertFalse(find(activity.root, "检测中…").isEnabled());
            await(() -> find(activity.root, "立即检测") != null);
            for (String path : new String[]{"/healthz", "/readyz"})
                assertTrue(Phase2TestSupport.containsText((View) find(activity.root, "GET " + path).getParent(), "正常 · "));
            shot(activity, "debug_env_ok");
            type(activity.root, "服务地址", base + "/probe");
            click(activity.root, "立即检测");
            await(() -> find(activity.root, "立即检测") != null);
            assertTrue(Phase2TestSupport.containsText(activity.root, "正常 · "));
            assertTrue(Phase2TestSupport.containsText(activity.root, "失败 · 503 · "));
            assertTrue(Phase2TestSupport.containsText(activity.root, "服务依赖未就绪"));
            assertFalse(Phase2TestSupport.containsText(activity.root, "Service Unavailable"));
            assertFalse(Phase2TestSupport.containsText(activity.root, "Exception"));
            screenshot(activity.root, "p4_debug_env_probe_503");
            assertEquals(" · <1 ms", DebugEnvScreen.elapsed(999999));
            assertEquals(" · 1 ms", DebugEnvScreen.elapsed(1000000));
            for (String path : new String[]{"/healthz", "/readyz"}) {
                ViewGroup row = (ViewGroup) find(activity.root, "GET " + path).getParent();
                TextView value = (TextView) row.getChildAt(row.getChildCount() - 1);
                assertEquals("tnum", value.getFontFeatureSettings());
                assertEquals(android.graphics.Typeface.DEFAULT, value.getTypeface());
                assertFalse(value.getText().toString().contains(" · 0 ms"));
            }
            // Exercise the sub-millisecond presentation independently of host scheduling.
            activity.page.removeAllViews();
            activity.root.removeViewAt(activity.root.getChildCount() - 1);
            activity.root.removeViewAt(activity.root.getChildCount() - 1);
            DebugEnvScreen probe = new DebugEnvScreen(activity);
            probe.render();
            type(activity.root, "服务地址", base + "/probe");
            probe.complete(0, "", 510000);
            probe.complete(1, "503", 870000);
            assertNotNull(find(activity.root, "失败 · 503 · <1 ms"));
            screenshot(activity.root, "p5_fix_debug_probe_503");
            type(activity.root, "服务地址", base);
            for (String action : new String[]{"保存并生效", "恢复默认"}) {
                activity.bearer = activity.conversation = activity.ticketToken = "private";
                activity.cart.rows.put("sku_P-01_default", json("qty", 1));
                activity.order = json("order_no", "1234");
                activity.orders.put(activity.order);
                activity.p2.payRequestId = "key";
                activity.prefs.edit().putString("session", "private").putString(":access", "private")
                        .putInt(":cart:P-01", 1).putString(":request", "key").commit();
                click(activity.root, action);
                assertNull(activity.user);
                assertNull(activity.order);
                assertEquals(0, activity.orders.length());
                assertTrue(activity.api.bearer.isEmpty() && activity.ticketToken.isEmpty() && activity.conversation.isEmpty());
                assertTrue(activity.p2.payRequestId.isEmpty() && activity.cart.rows.isEmpty());
                for (String key : new String[]{"session", ":access", ":cart:P-01", ":request"}) assertFalse(activity.prefs.contains(key));
                assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("请重新登录"));
                if (action.equals("保存并生效")) {
                    assertEquals(base, activity.prefs.getString(ServiceUrl.KEY, ""));
                    activity.user = json("id", "demo");
                    activity.show(ACCOUNT);
                    click(activity.root, "开发者环境（Debug）");
                } else {
                    assertFalse(activity.prefs.contains(ServiceUrl.KEY));
                    assertEquals(BuildConfig.API_BASE_URL.replaceFirst("/+$", ""), activity.api.baseUrl);
                }
            }
        }
    }

    private static int fill(View view) {
        return ((android.graphics.drawable.GradientDrawable) view.getBackground()).getColor().getDefaultColor();
    }

    private static void shot(MainActivity activity, String name) throws Exception {
        screenshot(activity.root, "phase3-screenshots/p3_" + name);
    }

    @Test public void acP3Ui03_maintenancePreservesReturnForm() throws Exception {
        assumeTrue("回环 HTTP 仅限 Debug", BuildConfig.DEBUG);
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup(); ServerSocket gateway = new ServerSocket()) {
            MainActivity activity = controller.get();
            gateway.bind(new InetSocketAddress("127.0.0.1", 0));
            gateway.setSoTimeout(4000);
            activity.api = new Api("", "", "http://127.0.0.1:" + gateway.getLocalPort());
            activity.p2.afterSale = json("after_sale_no", "sale-3", "order_no", "order-3", "status", "AWAITING_RETURN_SHIPMENT");
            activity.show(AfterSaleScreens.AFTER_SALE_DETAIL);
            type(activity.root, "退货快递公司", "顺丰速运");
            type(activity.root, "退货快递单号", "SF-RET-889900");
            for (String action : new String[]{"刷新", "重试"}) {
                click(activity.root, action);
                try (var socket = gateway.accept()) {
                    socket.setSoTimeout(4000);
                    var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    assertEquals("GET /api/v1/stores/default/after-sales/sale-3 HTTP/1.1", reader.readLine());
                    while (!reader.readLine().isEmpty()) {}
                    socket.getOutputStream().write(("HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\n\r\n"
                            + "ERR_MAINTENANCE").getBytes(StandardCharsets.US_ASCII));
                }
                await(() -> !activity.reading);
                assertNotNull(find(activity.root, "松屿服务正在维护升级"));
                assertNotNull(find(activity.root, "SF-RET-889900"));
                assertFalse(Phase2TestSupport.containsText(activity.root, "ERR_"));
            }
        }
    }

    @Test public void acP3Ui03_networkFailures() throws Exception {
        for (Throwable cause : new Throwable[]{new javax.net.ssl.SSLHandshakeException("ERR_TLS"),
                new javax.net.ssl.SSLPeerUnverifiedException("ERR_TLS"), new javax.net.ssl.SSLException("ERR_TLS"),
                new java.io.IOException(new java.security.cert.CertPathValidatorException())})
            assertEquals(NetworkIssue.TLS, NetworkIssue.from(Api.Failure.from(cause)));
        for (Throwable cause : new Throwable[]{new java.net.UnknownHostException(), new java.net.ConnectException(),
                new java.net.SocketTimeoutException()})
            assertEquals(NetworkIssue.OFFLINE, NetworkIssue.from(Api.Failure.from(cause)));
        assertEquals(NetworkIssue.MAINTENANCE, NetworkIssue.from(new Api.Failure(500, json("code", "SERVICE_UNAVAILABLE"))));
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            activity.tab = 2;
            activity.offline = false;
            activity.screen = ORDER;
            Api.Failure[] failures = {Api.Failure.from(new javax.net.ssl.SSLHandshakeException("ERR_TLS")),
                    Api.Failure.from(new java.net.SocketTimeoutException()), new Api.Failure(503, json("message", "Service Unavailable"))};
            String[] names = {"error_tls", "error_offline", "error_503"};
            for (int index = 0; index < failures.length; index++) {
                NetworkIssue issue = NetworkIssue.values()[index];
                activity.failedPage(failures[index]);
                assertNotNull(find(activity.root, issue.title));
                assertNotNull(find(activity.root, issue.body));
                assertNotNull(find(activity.root, issue.retry));
                if (!issue.contact.isEmpty()) assertNotNull(find(activity.root, issue.contact));
                for (String raw : new String[]{"忽略", "Exception", "ERR_", "Service Unavailable"})
                    assertFalse(Phase2TestSupport.containsText(activity.root, raw));
                shot(activity, names[index]);
                activity.show(LOGIN);
                type(activity.root, "手机号", "13800000001");
                boolean[] retried = {false};
                activity.error(failures[index], () -> retried[0] = true);
                assertNotNull(find(activity.root, issue.title));
                click(activity.root, "重试");
                assertTrue(retried[0]);
                assertNotNull(find(activity.root, "13800000001"));
                activity.screen = ORDER;
            }
            activity.failedPage(new Api.Failure(502, json("code", "ERR_UNKNOWN", "message", "出错：java.net.SocketException Bad Gateway")));
            assertNotNull(find(activity.root, "操作失败，请稍后重试"));
            assertFalse(Phase2TestSupport.containsText(activity.root, "Exception"));
        }
    }

    @Test @Config(sdk = 35, qualifiers = "w360dp-h780dp-xxhdpi")
    public void acP3Ui04_compactRefundCard() throws Exception {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            activity.order = Phase2TestSupport.sampleOrder("SY202612290011", "SHIPPED");
            AfterSaleScreens.openApply(activity, activity.order);
            int width = activity.dp(360), height = activity.dp(780);
            activity.root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            activity.root.layout(0, 0, width, height);
            assertAmountCard(activity);
        }
    }

    private static void assertAmountCard(MainActivity activity) {
        ViewGroup amount = (ViewGroup) activity.page.getChildAt(4);
        assertNotNull(find(amount, "系统核算 · 不可修改"));
        assertFalse(Phase2TestSupport.hasEditTextContaining(amount, ""));
        assertNotNull(find(activity.page.getChildAt(6), "申请原因 *"));
        assertTrue(amount.getBottom() > 0 && amount.getBottom() <= activity.scroll.getHeight());
        TextView value = (TextView) find(amount, money(activity.order.optLong("payable_cents")));
        assertEquals(CLAY, value.getCurrentTextColor());
    }

    @Test public void acP3Ui04_paymentRetryAndDuplicateRefund() throws Exception {
        try (var controller = start()) {
            MainActivity activity = controller.get();
            checkoutP2(activity, "13800000031");
            click(activity.root, "提交订单（待支付）");
            await(() -> !activity.placing && !activity.loading && ORDER.equals(activity.screen));
            String number = activity.order.getString("order_no");
            sandbox(activity);
            Api original = activity.api;
            try (ServerSocket timeout = new ServerSocket()) {
                timeout.bind(new InetSocketAddress("127.0.0.1", 0));
                timeout.setSoTimeout(4000);
                activity.api = orderProxy(original, timeout);
                click(activity.root, "沙箱演练支付 ¥69.00");
                try (var ignored = timeout.accept()) {
                    await(() -> !activity.busy);
                }
            } finally { activity.api = original; }
            assertTrue(Phase2TestSupport.containsText(activity.root, "请勿重复下单"));
            String requestId = activity.p2.lastPayRequestId;
            assertFalse(requestId.isEmpty());
            assertEquals(requestId, activity.p2.payRequestId);
            JSONObject intent = activity.api.call("POST", activity.api.shop + "/orders/" + number + "/payment-intents",
                    json("client_request_id", requestId, "provider", "SANDBOX"), "");
            click(activity.root, "重试");
            await(() -> !activity.busy && CashierScreens.PAY_RESULT.equals(activity.screen));
            assertEquals(requestId, activity.p2.lastPayRequestId);
            assertEquals(intent.getString("intent_id"), activity.p2.intent.getString("intent_id"));
            String admin = Phase2TestSupport.adminLogin();
            Phase2TestSupport.adminCall("POST", "/admin/api/stores/default/orders/" + number + "/ship",
                    json("logistics_company", "顺丰速运", "logistics_no", "SF-2026122901"), admin);
            assertEquals("DUPLICATE_PAYMENT_REFUND_QUEUED", Phase2TestSupport.sendSignedWebhook(number, 711).getString("reconcile_action"));
            for (boolean refunded : new boolean[]{false, true}) {
                activity.go(2);
                await(() -> !activity.reading);
                String status = refunded ? "DUPLICATE_PAID_REFUNDED" : "DUPLICATE_PAID_PENDING_REFUND";
                assertEquals(status, activity.orders.getJSONObject(0).getJSONObject("duplicate_payment").getString("status"));
                assertNotNull(find(activity.root, refunded ? "重复扣款已原路退回" : "重复扣款原路退回中"));
                activity.loadOrder(number);
                await(() -> !activity.reading);
                JSONObject duplicate = activity.order.getJSONObject("duplicate_payment");
                assertEquals(status, duplicate.getString("status"));
                assertEquals("SHIPPED", activity.order.getString("status"));
                assertNotNull(find(activity.root, "已发货"));
                assertNotNull(find(activity.root, "原订单正常有效"));
                assertNotNull(find(activity.root, refunded ? "重复扣款已原路退回" : "检测到重复扣款 · 已安排原路退回"));
                assertFalse(Phase2TestSupport.containsText(activity.root, "迟到支付"));
                assertTrue(Phase2TestSupport.containsText(activity.root, "¥7.11"));
                if (refunded) assertTrue(Phase2TestSupport.containsText(activity.root, activity.localTime(duplicate.getString("refunded_at"))));
                else assertNotNull(find(activity.root, "状态：原路退回处理中"));
                click(activity.root, refunded ? "复制退款号" : "复制单号");
                var clip = activity.getSystemService(android.content.ClipboardManager.class).getPrimaryClip();
                assertEquals(duplicate.getString(refunded ? "provider_refund_no" : "provider_trade_no"), clip.getItemAt(0).getText().toString());
                shot(activity, refunded ? "order_dup_refunded" : "order_dup_pending");
                View bar = activity.root.getChildAt(activity.root.getChildCount() - 1);
                assertEquals(activity.dp(68), bar.getHeight());
                for (String action : new String[]{"查看物流", "确认收货", "申请退货退款"}) assertTrue(find(bar, action).isEnabled());
                if (!refunded) Phase2TestSupport.adminCall("POST", "/admin/api/stores/default/reconciliation/refunds/"
                        + duplicate.getString("refund_id") + "/execute", json(), admin);
            }
        }
    }

    @Test public void acP4App02_buildVariantsAndChannelKeys() throws Exception {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            a.api = new Api("", "", BuildConfig.API_BASE_URL);
            a.user = json("id", "demo", "nickname", "林知夏", "phone_masked", "138****1234");
            a.show(ACCOUNT);
            assertFalse(find(a.root, "v" + BuildConfig.VERSION_NAME).isClickable());
            assertEquals(BuildConfig.DEBUG, find(a.root, ">") != null);
            if (!BuildConfig.DEBUG) assertEquals(a.dp(32), a.page.getPaddingBottom());
            screenshot(a.root, BuildConfig.DEBUG ? "p4_account_debug_entry" : "p4_account_release");

            a.p2.payOrderNo = "SY202612300018";
            a.order = Phase2TestSupport.sampleOrder(a.p2.payOrderNo, "PENDING_PAYMENT");
            var channels = new org.json.JSONArray()
                    .put(json("provider", "WECHAT_PAY", "display_name", "微信支付", "enabled", true, "recommended", true))
                    .put(json("provider", "ALIPAY", "display_name", "支付宝", "enabled", true))
                    .put(json("provider", "SANDBOX", "is_sandbox", true, "enabled", true))
                    .put(json("provider", "OTHER", "enabled", true, "recommended", true));
            CashierScreens.channels(a.p2, channels);
            a.show(CashierScreens.CASHIER);
            assertEquals(BuildConfig.DEBUG ? 3 : 2, a.p2.channels.size());
            assertEquals(BuildConfig.DEBUG, Phase2TestSupport.containsText(a.root, "沙箱"));
            assertEquals(BuildConfig.DEBUG, Phase2TestSupport.containsText(a.root, "仅非生产"));
            assertEquals(BuildConfig.DEBUG, Phase2TestSupport.containsText(a.root, "仅用于调试联调"));
            assertEquals(BuildConfig.DEBUG, find(a.root, "DEBUG") != null);
            assertEquals("WECHAT_PAY", a.p2.provider);
            screenshot(a.root, BuildConfig.DEBUG ? "p4_checkout_debug" : "p4_checkout_release");
            String first = a.p2.payRequestId;
            click(a.root, "支付宝");
            assertNotEquals(first, a.p2.payRequestId);
            assertNotNull(find(a.root, "支付宝支付 ¥89.00"));
            click(a.root, "微信支付");
            assertNotEquals(first, a.p2.payRequestId);
            channels.getJSONObject(0).put("enabled", false);
            channels.getJSONObject(1).put("display_name", "沙箱支付");
            channels.getJSONObject(2).put("enabled", false);
            CashierScreens.channels(a.p2, channels);
            a.render();
            assertEquals("ALIPAY", a.p2.provider);
            assertFalse(Phase2TestSupport.containsText(a.root, "沙箱"));
            assertEquals(BuildConfig.DEBUG, Phase2Tokens.errorMessage("SANDBOX_DISABLED", "").contains("沙箱"));
            assertEquals(PaymentChannelLauncher.Result.NO_APP, PaymentChannelLauncher.launchApp(a, "ALIPAY",
                    json("scheme_url", "alipays://platformapi/startapp?url=x%2By")));
            assertEquals(PaymentChannelLauncher.Result.FAILED, PaymentChannelLauncher.launchApp(a, "WECHAT_PAY",
                    json("scheme_url", "https://example.org")));
        }
    }

    @Test public void acP4App02_refundRoutes() throws Exception {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            for (String[] route : new String[][]{
                    {"ALIPAY", "原路退回 · 支付宝"}, {"WECHAT_PAY", "原路退回 · 微信支付"},
                    {null, "原路退回"}, {"", "原路退回"}, {"OTHER", "原路退回"},
                    {"SANDBOX", BuildConfig.DEBUG ? "原路退回 · 沙箱演练支付" : "原路退回"}}) {
                JSONObject refund = json("refund_id", "RF001", "refund_cents", 8900).put("provider", route[0]);
                a.p2.afterSale = json("after_sale_no", "AS001", "order_no", "SY001", "type", "REFUND_ONLY",
                        "status", "REFUNDED", "refund_cents", 8900, "refund", refund);
                a.show(AfterSaleScreens.AFTER_SALE_DETAIL);
                assertRefundRoute(a, route[1]);

                a.order = Phase2TestSupport.sampleOrder("SY002", "CANCELED").put("late_payment",
                        json("status", "LATE_PAID_REFUNDED", "paid_cents", 8900).put("provider", route[0]));
                a.show(ORDER);
                assertRefundRoute(a, route[1]);

                a.order = Phase2TestSupport.sampleOrder("SY003", "PAID").put("duplicate_payment",
                        json("status", "DUPLICATE_PAID_REFUNDED", "paid_cents", 8900, "refund_id", "RF003")
                                .put("provider", route[0]));
                a.show(ORDER);
                assertRefundRoute(a, route[1]);

                a.p2.payOrderNo = "SY003";
                a.p2.payOutcome = "SUCCEEDED";
                a.p2.payResult = json("provider", "WECHAT_PAY", "order_status", "PAID",
                        "duplicate_payment", a.order.getJSONObject("duplicate_payment"));
                a.show(CashierScreens.PAY_RESULT);
                assertRefundRoute(a, route[1]);
            }
        }
    }

    private static void assertRefundRoute(MainActivity a, String expected) {
        assertEquals(expected.contains("沙箱"), Phase2TestSupport.containsText(a.root, "沙箱"));
        assertNotNull(a.screen + " " + expected, find(a.root, expected));
    }

    @Test public void acP4App03_realPaymentIntentsAndResume() throws Exception {
        for (boolean wechat : new boolean[]{true, false}) {
            org.robolectric.RuntimeEnvironment.getApplication().getSharedPreferences("mall", 0).edit().clear().commit();
            try (var controller = start()) {
                MainActivity a = controller.get();
                checkoutProduct(a, wechat ? "13800000041" : "13800000042", "晨雾保温杯");
                click(a.root, "提交订单（待支付）");
                await(() -> !a.placing && !a.loading && ORDER.equals(a.screen));
                click(a.root, "立即支付");
                await(() -> !a.reading);
                assertEquals(3, a.p2.channels.size());
                assertEquals("WECHAT_PAY", a.p2.provider);
                if (!wechat) click(a.root, "支付宝");
                a.launcher = (activity, provider, params) -> {
                    assertEquals(wechat ? "WECHAT_PAY" : "ALIPAY", provider);
                    assertEquals(provider, params.optString("channel"));
                    assertTrue(params.optString("scheme_url").startsWith(wechat ? "weixin://" : "alipays://"));
                    assertFalse(params.optString("out_trade_no").isEmpty());
                    if (wechat) {
                        for (String field : new String[]{"app_id", "partner_id", "prepay_id", "package", "nonce_str", "timestamp", "sign"})
                            assertFalse(params.optString(field).isEmpty());
                    } else assertEquals(params.optString("order_string"),
                            android.net.Uri.parse(params.optString("scheme_url")).getQueryParameter("url"));
                    return PaymentChannelLauncher.Result.LAUNCHED;
                };
                click(a.root, wechat ? "微信支付 ¥89.00" : "支付宝支付 ¥89.00");
                assertTrue(a.busy);
                assertFalse(find(a.root, "返回").isEnabled());
                a.onBackPressed();
                assertEquals(CashierScreens.CASHIER, a.screen);
                await(() -> a.p2.awaitingReturn);
                controller.pause().resume();
                await(() -> "SUCCEEDED".equals(a.p2.payOutcome));
                assertTrue(a.p2.payResult.getBoolean("synced_from_provider"));
                await(() -> find(a.root, "支付时间") != null);
                assertEquals("PAID", a.p2.payResult.getString("order_status"));
                click(a.root, "复制单号");
                assertEquals(a.p2.payResult.getString("provider_trade_no"),
                        a.getSystemService(android.content.ClipboardManager.class).getPrimaryClip().getItemAt(0).getText());
                shadowOf(Looper.getMainLooper()).idleFor(5, java.util.concurrent.TimeUnit.SECONDS);
                await(() -> !a.reading && ORDER.equals(a.screen));
                assertEquals("PAID", a.order.getString("status"));
            }
        }
    }

    private static class PaymentApi extends Api {
        int calls, successAt;
        final java.util.List<Long> times = new java.util.ArrayList<>();
        boolean unavailable, late;

        PaymentApi() { super("", "", "http://127.0.0.1:1"); }

        @Override JSONObject call(String method, String path, JSONObject body, String token) throws java.io.IOException {
            if (path.endsWith("/payment")) return json("order_status", "PENDING_PAYMENT", "available_channels",
                    new org.json.JSONArray().put(json("provider", "WECHAT_PAY", "enabled", true, "recommended", true))
                            .put(json("provider", "ALIPAY", "enabled", true)));
            if (path.endsWith("/payment-intents")) {
                String provider = body.optString("provider");
                return json("provider", provider, "client_pay_params", json("channel", provider,
                        "scheme_url", "weixin://app/demo/pay/", "out_trade_no", "123456", "prepay_id", "123",
                        "order_string", "a%2Bb", "expires_at", Instant.now().plusSeconds(90).toString()));
            }
            assertTrue(path.endsWith("/payment/sync"));
            assertEquals("POST", method);
            assertEquals("{}", body.toString());
            times.add(android.os.SystemClock.uptimeMillis());
            calls++;
            if (unavailable) throw new Failure(503, json("message", "Service Unavailable"));
            if (late) return json("order_status", "CANCELED", "payment_status", "SUCCEEDED",
                    "late_payment", json("status", "LATE_PAID_PENDING_REFUND"));
            if (calls == successAt) return json("order_status", "PAID", "payment_status", "SUCCEEDED",
                    "provider", "WECHAT_PAY", "synced_from_provider", true, "paid_at", Instant.now().toString(),
                    "provider_trade_no", "4200002026123016320188461029");
            return json("payment_status", "PENDING", "order_status", "PENDING_PAYMENT");
        }
    }

    @Test public void acP4App03_launchFallbackAndBoundedPolling() throws Exception {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            PaymentApi api = new PaymentApi();
            a.api = api;
            a.order = Phase2TestSupport.sampleOrder("SY202612300018", "PENDING_PAYMENT");
            CashierScreens.openCashier(a, true);
            await(() -> !a.reading);
            a.launcher = (activity, provider, params) -> PaymentChannelLauncher.Result.NO_APP;
            click(a.root, "微信支付 ¥89.00");
            a.onBackPressed();
            assertTrue(a.busy);
            await(() -> !a.busy);
            assertNotNull(find(a.root, "未检测到微信客户端"));
            screenshot(a.root, "p4_checkout_no_app");
            click(a.root, "切换支付宝支付");
            assertEquals("ALIPAY", a.p2.provider);
            click(a.root, "支付宝支付 ¥89.00");
            await(() -> !a.busy);
            assertNotNull(find(a.root, "未检测到支付宝客户端"));
            a.launcher = (activity, provider, params) -> PaymentChannelLauncher.Result.CANCELED;
            click(a.root, "重新拉起");
            await(() -> !a.busy);
            assertNotNull(find(a.root, "您已取消本次支付"));
            screenshot(a.root, "p4_checkout_canceled");
            click(a.root, "继续支付");
            await(() -> !a.reading);
            click(a.root, "微信支付");
            a.launcher = (activity, provider, params) -> PaymentChannelLauncher.Result.LAUNCHED;
            click(a.root, "微信支付 ¥89.00");
            await(() -> a.p2.awaitingReturn);
            screenshot(a.root, "p4_checkout_launching");
            assertNotNull(find(a.root, "正在拉起微信支付…"));
            assertNotNull(find(a.root, "推荐"));
            assertEquals(.6f, a.root.findViewWithTag("channel").getAlpha(), .01f);
            assertFalse(a.root.findViewWithTag("channel").isClickable());
            screenshot(a.root, "p5_fix_checkout_launching");
            long returned = android.os.SystemClock.uptimeMillis();
            controller.pause().resume();
            var clock = shadowOf(Looper.getMainLooper());
            // Native animations can advance Robolectric's clock while draining the main looper.
            for (int i = 0; i <= 3; i++) {
                await(() -> !a.p2.syncing);
                if ("MANUAL".equals(a.p2.payOutcome)) break;
                clock.idleFor(2, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertEquals(api.times.toString(), 4, api.calls);
            assertTrue(api.times.get(0) - returned < 2000);
            for (int i = 1; i <= 3; i++) assertTrue(api.times.toString(), api.times.get(i) - api.times.get(i - 1) >= 2000);
            clock.idleFor(20, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(4, api.calls);
            assertEquals("MANUAL", a.p2.payOutcome);
            api.unavailable = true;
            click(a.root, "立即刷新状态");
            await(() -> !a.p2.syncing);
            assertTrue(Phase2TestSupport.containsText(a.root, "暂时无法核对"));
            assertFalse(Phase2TestSupport.containsText(a.root, "Service Unavailable"));
            api.unavailable = false;
            api.late = true;
            click(a.root, "立即刷新状态");
            await(() -> !a.p2.syncing);
            assertEquals("CLOSED", a.p2.payOutcome);
            assertNull(find(a.root, "支付成功"));
            assertTrue(Phase2TestSupport.containsText(a.root, "原路退回"));
            screenshot(a.root, "p4_checkout_timeout");
            View clockIcon = find(a.root, "支付超时");
            assertEquals(a.dp(22), clockIcon.getWidth() - 2 * clockIcon.getPaddingLeft());
            screenshot(a.root, "p5_fix_checkout_timeout");
            a.p2.payResult = null;
            a.p2.payOutcome = "PENDING";
            a.p2.rechecks = 2;
            a.render();
            assertNotNull(find(a.root, "主动查单中 · 第 2/3 次核对"));
            screenshot(a.root, "p4_checkout_polling");
        }
    }

    @Test public void acP4App03_successAfterTwoPending() throws Exception {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            PaymentApi api = new PaymentApi();
            api.successAt = 3;
            a.api = api;
            a.order = Phase2TestSupport.sampleOrder("SY202612300018", "PENDING_PAYMENT");
            CashierScreens.openCashier(a, true);
            await(() -> !a.reading);
            a.launcher = (activity, provider, params) -> PaymentChannelLauncher.Result.LAUNCHED;
            click(a.root, "微信支付 ¥89.00");
            await(() -> a.p2.awaitingReturn);
            controller.pause().resume();
            for (int i = 0; i < 2; i++) {
                await(() -> !a.p2.syncing);
                shadowOf(Looper.getMainLooper()).idleFor(2, java.util.concurrent.TimeUnit.SECONDS);
            }
            await(() -> !a.p2.syncing);
            assertEquals(3, api.calls);
            assertNotNull(find(a.root, "支付成功"));
            screenshot(a.root, "p4_checkout_success");
        }
    }

    @Test public void acP4App04_logisticsSourcesAndRefreshFailure() throws Exception {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            a.api = new Api("", "", "http://127.0.0.1:1") {
                @Override JSONObject call(String method, String path, JSONObject body, String token) throws java.io.IOException {
                    throw new Failure(503, json("code", "KD100_504"));
                }
            };
            JSONObject info = Phase2TestSupport.sampleOrder("SY202612300018", "SHIPPED")
                    .put("logistics_company", "顺丰速运").put("logistics_no", "SF1692847503128")
                    .put("logistics_status", "IN_TRANSIT").put("shipped_at", "2026-12-30T11:30:00+08:00");
            var local = new org.json.JSONArray()
                    .put(json("occurred_at", "2026-12-30T11:30:00+08:00", "event_status", "IN_TRANSIT",
                            "description", "商家已发货，交由顺丰速运揽收"))
                    .put(json("occurred_at", "2026-12-30T10:20:00+08:00", "event_status", "PENDING",
                            "description", "仓库已完成打包出库"));
            a.order = a.p2.logistics = info;
            a.p2.syncedAt = a.p2.orderSyncedAt = "14:32";
            for (String source : new String[]{"LOCAL", "THIRD_PARTY", "LOCAL_FALLBACK"}) {
                boolean fallback = source.equals("LOCAL_FALLBACK"), live = source.equals("THIRD_PARTY");
                var events = new org.json.JSONArray();
                if (live) events.put(json("time", "2026-12-30 14:32:00", "description", "快件已到达杭州西湖分拨中心",
                        "source", "KUAIDI100", "status", "在途"));
                info.put("track_source", source).put("degraded", fallback)
                        .put("events", events.put(local.get(0)).put(local.get(1)));
                String badge = live ? "快递100 · 实时轨迹" : fallback ? "本地节点 · 降级展示" : "商家登记轨迹";
                a.show(ORDER);
                assertNotNull(find(a.root, badge));
                for (String action : new String[]{"查看物流", "确认收货", "申请退货退款"})
                    assertTrue(find(a.root, action).isEnabled());
                a.show(LogisticsScreen.LOGISTICS);
                assertNotNull(find(a.root, badge));
                assertEquals(fallback, find(a.root, "重试") != null);
                assertNotNull(find(a.root, "商家已发货，交由顺丰速运揽收"));
                if (live) assertNotNull(find(a.root, "2026-12-30 14:32:00"));
                if (live || fallback) screenshot(a.root, "p4_logistics_" + (live ? "realtime" : "fallback"));
                if (fallback) {
                    TextView copy = (TextView) find(a.root, "包裹正常配送中，可稍后重试或复制运单号核对");
                    assertNotNull(copy);
                    assertTrue(copy.getText().length() - copy.getLayout().getLineStart(copy.getLineCount() - 1) > 2);
                    screenshot(a.root, "p5_fix_logistics_fallback");
                }
                click(a.root, fallback ? "重试" : "刷新");
                assertNotNull(find(a.root, badge));
                await(() -> !a.reading);
                assertNotNull(find(a.root, badge));
                assertFalse(Phase2TestSupport.containsText(a.root, "KD100_504"));
                click(a.root, "复制单号");
                assertEquals("SF1692847503128", a.getSystemService(android.content.ClipboardManager.class)
                        .getPrimaryClip().getItemAt(0).getText());
                assertTrue(find(a.root, "确认收货").isEnabled());
                assertTrue(find(a.root, "刷新").isEnabled());
            }
        }
    }

    @Test public void moneyKeepsIntegerCents() {
        assertEquals("¥0.00", money(0));
        assertEquals("¥19.90", money(1990));
        assertEquals("¥92233720368547758.07", money(Long.MAX_VALUE));
    }

    @Test public void countdownRoundsUpAndStopsAtZero() {
        long end = Instant.parse("2026-12-24T00:30:00Z").toEpochMilli();
        assertEquals(1800, remainingSeconds(end, end - 1800000));
        assertEquals(1, remainingSeconds(end, end - 1));
        assertEquals(0, remainingSeconds(end, end));
        assertEquals(0, remainingSeconds(end, end + 60000));
    }

    private static void type(View root, String key, String text) {
        EditText v = (EditText) find(root, key);
        assertNotNull(key, v);
        v.setText(text);
    }

    private static void positive() {
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static void account(MainActivity a, String phone, boolean register) throws Exception {
        if (register) click(a.root, "注册");
        type(a.root, "手机号", phone);
        type(a.root, "密码", "Test12345");
        if (register) type(a.root, "确认密码", "Test12345");
        click(a.root, register ? "提交注册并登录" : "提交登录");
        await(() -> a.user != null && !a.reading && !a.loading && !a.cart.pending);
    }

    private static void checkout(MainActivity a, String phone) throws Exception {
        await(() -> !a.loading);
        assertFalse(a.offline);
        click(a.root, "加入购物车 晨雾保温杯");
        await(() -> !a.cart.pending);
        click(a.root, "购物车 1");
        click(a.root, "去结算");
        account(a, phone, true);
        assertEquals(CHECKOUT, a.screen);
        assertFalse(find(a.root, "提交订单（待支付）").isEnabled());
        click(a.root, "选择收货地址");
        await(() -> !a.reading);
        click(a.root, "新增收货地址");
        assertNotNull(find(a.root, "首个地址将自动设为默认地址"));
        type(a.root, "收货人", "林知夏");
        type(a.root, "手机号", phone);
        type(a.root, "省份", "浙江省");
        type(a.root, "城市", "杭州市");
        type(a.root, "区县", "西湖区");
        type(a.root, "详细地址", "松屿路 12 号");
        click(a.root, "保存地址");
        await(() -> !a.busy && !a.reading);
        assertEquals(CHECKOUT, a.screen);
        assertTrue(a.isDefault(a.selected));
    }

    @Test public void acUi01GuestCheckoutLoginAndExpiredSession() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            String phone = "13800000001";
            checkout(a, phone);
            String before = a.checkoutBody().getString("client_request_id");
            assertEquals(4, UUID.fromString(before).version());
            a.api.call("POST", Api.CUSTOMER + "/logout", json(), "");
            click(a.root, "提交订单（待支付）");
            await(() -> LOGIN.equals(a.screen));
            assertNull(a.user);
            assertTrue(a.addresses.isEmpty());
            assertNull(a.order);
            assertFalse(a.prefs.contains("session"));
            screenshot(a.root, "login");
            account(a, phone, false);
            assertEquals(CHECKOUT, a.screen);
            assertEquals(Integer.valueOf(1), a.cart.rows.get("sku_P-01_default").opt("qty"));
            assertEquals(before, a.checkoutBody().getString("client_request_id"));
            a.cart.rows.put("sku_P-01_default", ShoppingCart.item(a.products.get("P-01"), null, 2));
            String after = a.checkoutBody().getString("client_request_id");
            assertNotEquals(before, after);
            a.selectAddress(json("id", "different"));
            assertNotEquals(after, a.checkoutBody().getString("client_request_id"));
        }
    }

    @Test public void acUi02SoldOutPriceAndStockConflict() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            await(() -> !a.loading);
            assertTrue(a.hasNext);
            screenshot(a.root, "page-one");
            a.scroll.scrollTo(0, a.page.getHeight());
            await(() -> !a.loading && !a.hasNext);
            assertEquals(11, a.products.size());
            assertNotNull(find(a.root, "已展示全部商品"));
            assertNotNull(find(a.root, "仅剩 3 件"));
            assertNotNull(find(a.root, "松屿好物"));
            assertNotNull(find(a.root, "已售罄"));
            assertFalse(find(a.root, "加入购物车 测试商品11").isEnabled());
            click(a.root, "测试商品11");
            assertFalse(find(a.root, "暂时缺货").isEnabled());
            screenshot(a.root, "sold-out");
            a.onBackPressed();
            checkout(a, "13800000002");
            String key = a.checkoutBody().getString("client_request_id");
            a.cart.rows.get("sku_P-01_default").put("unit_price_cents", 7001);
            a.render();
            click(a.root, "提交订单（待支付）");
            await(() -> !a.placing);
            await(() -> !a.reading);
            assertEquals("商品价格已更新", shadowOf(ShadowAlertDialog.getLatestAlertDialog()).getTitle());
            assertEquals(8900, a.cart.rows.get("sku_P-01_default").optLong("unit_price_cents"));
            assertNotNull(find(a.root, "¥89.00"));
            assertEquals(key, a.checkoutBody().getString("client_request_id"));
            positive();
            a.cart.rows.put("sku_P-01_default", ShoppingCart.item(a.products.get("P-01"), null, 99));
            a.cart.rows.get("sku_P-01_default").put("stock_qty", 99);
            a.render();
            click(a.root, "提交订单（待支付）");
            await(() -> !a.placing);
            assertEquals("部分商品库存不足", shadowOf(ShadowAlertDialog.getLatestAlertDialog()).getTitle());
            assertFalse(find(a.root, "提交订单（待支付）").isEnabled());
            positive();
            assertEquals(1, a.tab);
        }
    }

    @Test public void acUi03CheckoutSnapshotAndCancel() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            checkout(a, "13800000003");
            screenshot(a.root, "checkout");
            click(a.root, "提交订单（待支付）");
            assertFalse(find(a.root, "正在提交订单…").isEnabled());
            assertFalse(find(a.root, "选择收货地址").isEnabled());
            assertFalse(find(a.root, "返回").isEnabled());
            a.onBackPressed();
            assertEquals(CHECKOUT, a.screen);
            await(() -> !a.placing && !a.loading);
            assertEquals(ORDER, a.screen);
            assertTrue(a.cart.rows.isEmpty());
            assertFalse(a.order.getBoolean("idempotent_replay"));
            assertNotNull(find(a.root, "待支付"));
            assertNotNull(find(a.root, "浙江省 杭州市 西湖区 松屿路 12 号"));
            assertNull(find(a.root, "查看物流"));
            assertNotNull(find(a.root, "问客服"));
            assertNotNull(find(a.root, "立即支付"));
            screenshot(a.root, "pending");
            assertTrue(a.timer.getText().toString().matches("剩余支付时间  (30:00|29:[0-5][0-9])"));
            click(a.root, "取消订单");
            assertEquals("确认取消订单？", shadowOf(ShadowAlertDialog.getLatestAlertDialog()).getTitle());
            positive();
            await(() -> !a.busy && !a.reading && !a.loading && "CANCELED".equals(a.order.optString("status")));
            assertEquals("CANCELED", a.order.getString("status"));
            assertNotNull(find(a.root, "已取消"));
            assertNull(find(a.root, "取消订单"));
            assertNull(find(a.root, "查看物流"));
            screenshot(a.root, "canceled");
            a.onBackPressed();
            await(() -> !a.reading);
            assertEquals("", a.status);
            screenshot(a.root, "orders");
            View all = find(a.root, "全部");
            assertEquals(0, all.getLeft());
            assertEquals(0, ((View) all.getParent().getParent()).getScrollX());
            click(a.root, "已取消");
            await(() -> !a.reading);
            assertEquals(1, a.orders.length());
            click(a.root, "全部");
            await(() -> !a.reading);
            assertEquals("", a.status);
        }
    }

    private static Api orderProxy(Api source, ServerSocket server) {
        Api proxy = new Api(source.bearer, source.store, "http://127.0.0.1:" + server.getLocalPort());
        return new Api(source.bearer, source.store, source.baseUrl) {
            @Override JSONObject call(String method, String path, JSONObject body, String credential)
                    throws java.io.IOException, org.json.JSONException {
                Api target = method.equals("POST") && path.startsWith(shop + "/orders") ? proxy : source;
                return target.call(method, path, body, credential);
            }
        };
    }

    // Hold the response open past Api's read timeout, optionally before forwarding the POST.
    private static JSONObject submit(MainActivity a, int expected, boolean timeout) throws Exception {
        Api original = a.api;
        String host = original.baseUrl;
        try (ServerSocket proxy = new ServerSocket()) {
            proxy.bind(new InetSocketAddress("127.0.0.1", 0));
            proxy.setSoTimeout(4000);
            a.api = orderProxy(original, proxy);
            long start = System.nanoTime();
            click(a.root, "提交订单（待支付）");
            try (var socket = proxy.accept()) {
                socket.setSoTimeout(4000);
                var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                assertEquals("POST " + a.api.shop + "/orders HTTP/1.1", reader.readLine());
                int length = 0;
                for (String line; !(line = reader.readLine()).isEmpty(); )
                    if (line.regionMatches(true, 0, "Content-Length:", 0, 15))
                        length = Integer.parseInt(line.substring(15).trim());
                assertTrue(length > 0);
                char[] body = new char[length];
                for (int pos = 0; pos < length; ) {
                    int count = reader.read(body, pos, length - pos);
                    assertTrue(count > 0);
                    pos += count;
                }
                JSONObject response = null;
                if (expected != 0) {
                    var conn = (HttpURLConnection) new URL(host + a.api.shop + "/orders").openConnection();
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Authorization", "Bearer " + a.bearer);
                    conn.setRequestProperty("Content-Type", "application/json");
                    try (var out = conn.getOutputStream()) { out.write(new String(body).getBytes(StandardCharsets.ISO_8859_1)); }
                    assertEquals(expected, conn.getResponseCode());
                    byte[] result;
                    try (var in = conn.getInputStream()) { result = in.readAllBytes(); }
                    conn.disconnect();
                    response = new JSONObject(new String(result, StandardCharsets.UTF_8));
                    if (!timeout) {
                        var out = socket.getOutputStream();
                        out.write(("HTTP/1.1 " + expected + " OK\r\nContent-Length: " + result.length
                                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        out.write(result);
                    }
                }
                await(() -> !a.placing && !a.loading);
                if (timeout) {
                    assertTrue(System.nanoTime() - start >= 9_900_000_000L);
                    assertEquals(CHECKOUT, a.screen);
                    assertNull(a.order);
                    assertTrue(find(a.root, "提交订单（待支付）").isEnabled());
                }
                return response;
            }
        } finally { a.api = original; }
    }

    private static void onePending(MainActivity a) throws Exception {
        assertFalse(a.prefs.contains(a.scope() + ":request"));
        JSONObject orders = a.api.call("GET", a.api.shop + "/orders", null, "");
        assertEquals(1, orders.getInt("total"));
        assertEquals("PENDING_PAYMENT", orders.getJSONArray("items").getJSONObject(0).getString("status"));
        assertEquals(49, a.stock("P-01"));
        a.api.call("POST", a.api.shop + "/orders/" + a.order.getString("order_no") + "/cancel", json(), "");
    }

    @Test public void readTimeoutLogoutLoginReplaysOneOrder() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            String phone = "13800000009";
            checkout(a, phone);
            assertEquals(50, a.stock("P-01"));
            JSONObject before = a.checkoutBody();
            JSONObject first = submit(a, 201, true);
            a.onBackPressed();
            click(a.root, "商城");
            click(a.root, "账号");
            click(a.root, "退出登录");
            positive();
            await(() -> a.user == null && !a.loading);
            assertNull(a.selected);
            assertTrue(a.addresses.isEmpty() && a.cart.rows.isEmpty());
            assertFalse(a.prefs.contains("session"));
            assertFalse(a.prefs.getAll().toString().contains("松屿路"));
            assertFalse(a.prefs.getAll().toString().contains(phone));
            assertFalse(a.prefs.getAll().toString().contains("林知夏"));
            click(a.root, "登录");
            account(a, phone, false);
            await(() -> !a.cart.pending);
            click(a.root, "购物车 1");
            await(() -> !a.cart.pending);
            click(a.root, "去结算");
            await(() -> !a.reading);
            JSONObject after = a.checkoutBody();
            assertEquals(before.getString("address_id"), after.getString("address_id"));
            assertEquals(before.getJSONArray("items").toString(), after.getJSONArray("items").toString());
            submit(a, 200, false);
            assertEquals(before.getString("client_request_id"), after.getString("client_request_id"));
            assertTrue(a.order.getBoolean("idempotent_replay"));
            assertEquals(first.getString("order_no"), a.order.getString("order_no"));
            onePending(a);
        }
    }

    @Test public void editedAddressAfterCommitWarnsAboutOldSnapshot() throws Exception {
        retryEditedAddress(true);
    }

    @Test public void editedAddressBeforeDeliveryUsesNewSnapshot() throws Exception {
        retryEditedAddress(false);
    }

    private static void retryEditedAddress(boolean committed) throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            checkout(a, committed ? "13800000010" : "13800000011");
            assertEquals(50, a.stock("P-01"));
            JSONObject before = a.checkoutBody();
            JSONObject first = submit(a, committed ? 201 : 0, true);
            String digestKey = a.scope() + ":request:snapshot";
            String originalDigest = a.prefs.getString(digestKey, "");
            assertFalse(originalDigest.isEmpty());
            click(a.root, "选择收货地址");
            await(() -> !a.reading);
            click(a.root, "编辑");
            type(a.root, "详细地址", "松屿路 21 号");
            click(a.root, "保存地址");
            await(() -> !a.busy && !a.reading);
            assertNotNull(find(a.root, "浙江省 杭州市 西湖区 松屿路 21 号"));
            assertEquals(before.toString(), a.checkoutBody().toString());
            assertNotEquals(originalDigest, a.prefs.getString(digestKey, ""));
            AlertDialog previous = ShadowAlertDialog.getLatestAlertDialog();
            submit(a, committed ? 200 : 201, false);
            assertEquals(committed, a.order.getBoolean("idempotent_replay"));
            assertEquals(committed ? "松屿路 12 号" : "松屿路 21 号",
                    a.order.getJSONObject("address_snapshot").getString("detail_address"));
            AlertDialog warning = ShadowAlertDialog.getLatestAlertDialog();
            if (committed) {
                assertEquals(first.getString("order_no"), a.order.getString("order_no"));
                assertTrue(warning.isShowing());
                assertEquals("原订单已按修改前地址生成，新地址未生效；如需改用新地址，请先取消原订单再重新下单",
                        shadowOf(warning).getMessage().toString());
                positive();
            } else assertSame(previous, warning);
            onePending(a);
        }
    }

    @Test public void requestIdentityTracksStoreSkuQuantityAndAddressId() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            checkout(a, "13800000012");
            JSONObject address = a.selected;
            String original = a.checkoutBody().getString("client_request_id");
            JSONObject product = a.products.get("P-01");
            JSONObject merchant = a.api.call("POST", "/auth/register",
                    json("username", "test_branch", "name", "测试分店", "password", "Test12345"), "");
            var conn = (HttpURLConnection) new URL(a.api.baseUrl + "/admin/api/store").openConnection();
            conn.setRequestProperty("X-Agent-Token", merchant.getString("token"));
            try (var in = conn.getInputStream()) {
                a.openStore(new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getString("id"));
            } finally { conn.disconnect(); }
            await(() -> !a.loading);
            assertFalse(a.offline);
            assertTrue(a.cart.rows.isEmpty());
            assertEquals("", a.addressId);
            assertNull(a.selected);
            // Compare identical inputs without publishing a product in the empty branch.
            a.products.put("P-01", product);
            a.cart.rows.put("sku_P-01_default", ShoppingCart.item(a.products.get("P-01"), null, 1));
            a.selectAddress(address);
            assertNotEquals(original, a.checkoutBody().getString("client_request_id"));
            a.openStore("");
            await(() -> !a.loading);
            assertEquals(Integer.valueOf(1), a.cart.rows.get("sku_P-01_default").opt("qty"));
            assertEquals(address.getString("id"), a.addressId);
            a.selectAddress(address);
            a.cart.rows.put("sku_P-01_default", ShoppingCart.item(a.products.get("P-01"), null, 1));
            assertEquals(original, a.checkoutBody().getString("client_request_id"));
            a.cart.rows.clear();
            a.cart.rows.put("sku_P-02_default", ShoppingCart.item(a.products.get("P-02"), null, 1));
            String replaced = a.checkoutBody().getString("client_request_id");
            assertNotEquals(original, replaced);
            a.cart.rows.put("sku_P-02_default", ShoppingCart.item(a.products.get("P-02"), null, 2));
            String increased = a.checkoutBody().getString("client_request_id");
            assertNotEquals(replaced, increased);
            a.selectAddress(new JSONObject(address.toString()).put("id", "different"));
            assertNotEquals(increased, a.checkoutBody().getString("client_request_id"));
        }
    }

    @Test public void replayLostResponseAndRefreshAtUtcDeadline() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            checkout(a, "13800000004");
            JSONObject first = a.api.call("POST", a.api.shop + "/orders", a.checkoutBody(), "");
            click(a.root, "提交订单（待支付）");
            await(() -> !a.placing && !a.loading);
            assertTrue(a.order.getBoolean("idempotent_replay"));
            assertEquals(first.getString("order_no"), a.order.getString("order_no"));
            a.api.call("POST", a.api.shop + "/orders/" + first.getString("order_no") + "/cancel", json(), "");
            a.order.put("payment_deadline_at", Instant.now().minusSeconds(1).toString());
            a.render();
            await(() -> !a.reading && !a.loading && "CANCELED".equals(a.order.optString("status")));
            assertNotNull(find(a.root, "已取消"));
        }
    }

    @Test public void claimLegacyAndManageAddresses() throws Exception {
        var prefs = org.robolectric.RuntimeEnvironment.getApplication().getSharedPreferences("mall", 0);
        prefs.edit().putString("customer", System.getenv("MALL_DEVICE")).commit();
        try (var controller = start()) {
            MainActivity a = controller.get();
            await(() -> !a.loading);
            click(a.root, "登录");
            account(a, "13800000005", true);
            await(() -> a.preview != null);
            assertEquals(1, a.preview.optInt("count"));
            assertEquals("发现本机历史订单", shadowOf(ShadowAlertDialog.getLatestAlertDialog()).getTitle());
            positive();
            await(() -> a.claimed == 1 && a.preview != null);
            click(a.root, "订单");
            await(() -> !a.reading);
            assertEquals(1, a.orders.length());
            click(a.root, "查看订单 1000000000000001");
            await(() -> !a.reading && !a.loading);
            assertEquals("LEGACY_DEMO", a.order.getString("canceled_reason"));
            assertNotNull(find(a.root, "历史订单未记录收货地址"));
            assertNull(find(a.root, "取消订单"));
            a.onBackPressed();
            await(() -> !a.reading);
            click(a.root, "账号");
            screenshot(a.root, "account");
            for (int i = 0; i < 11; i++) {
                a.api.call("POST", Api.ADDRESSES, json("recipient_name", "林知夏", "recipient_phone", "13800000005",
                        "province", "浙江省", "city", "杭州市", "district", "西湖区", "detail_address", "松屿路 " + i + " 号"), "");
            }
            click(a.root, "收货地址管理");
            await(() -> !a.reading);
            assertEquals(11, a.addresses.size());
            click(a.root, "设为默认");
            await(() -> !a.busy && !a.reading);
            assertEquals("松屿路 10 号", a.addresses.get(0).optString("detail_address"));
            screenshot(a.root, "addresses");
            click(a.root, "编辑");
            assertNotNull(find(a.root, "当前已是默认地址"));
            type(a.root, "详细地址", "松屿路 20 号");
            screenshot(a.root, "address-form");
            click(a.root, "保存地址");
            await(() -> !a.busy && !a.reading);
            assertEquals("松屿路 20 号", a.addresses.get(0).optString("detail_address"));
            click(a.root, "删除");
            positive();
            await(() -> !a.busy && !a.reading && a.addresses.size() == 10);
            assertEquals(10, a.addresses.size());
            assertTrue(a.isDefault(a.addresses.get(0)));
            a.onBackPressed();
            click(a.root, "退出登录");
            positive();
            await(() -> a.user == null && !a.loading);
            assertTrue(a.addresses.isEmpty());
            assertNull(a.preview);
            assertEquals(0, a.orders.length());
            assertFalse(prefs.contains("session"));
        }
    }

    @Test public void restartAndSwitchAccountKeepsCartsPrivate() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            checkout(a, "13800000007");
            String originalAddress = a.addressId;
            String request = a.checkoutBody().getString("client_request_id");
            controller.recreate();
            MainActivity restored = controller.get();
            await(() -> !restored.loading);
            assertNotNull(restored.user);
            assertEquals(request, restored.checkoutBody().getString("client_request_id"));
            click(restored.root, "账号");
            click(restored.root, "退出登录");
            positive();
            await(() -> restored.user == null && !restored.loading);
            assertTrue(restored.cart.rows.isEmpty());
            click(restored.root, "登录");
            account(restored, "13800000008", true);
            assertTrue(restored.cart.rows.isEmpty());
            click(restored.root, "订单");
            await(() -> !restored.reading);
            assertEquals(0, restored.orders.length());
            click(restored.root, "账号");
            click(restored.root, "收货地址管理");
            await(() -> !restored.reading);
            assertTrue(restored.addresses.isEmpty());
            assertEquals("", restored.addressId);
            restored.cart.rows.put("sku_P-01_default", ShoppingCart.item(restored.products.get("P-01"), null, 1));
            restored.selectAddress(json("id", originalAddress));
            assertNotEquals(request, restored.checkoutBody().getString("client_request_id"));
        }
    }

    @Test public void browseOrderAndChat() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            await(() -> !a.loading);
            assertFalse(a.offline);
            screenshot(a.root, "home");
            click(a.root, "晨雾保温杯");
            screenshot(a.root, "product");
            click(a.root, "咨询客服");
            await(() -> !a.sending);
            assertTrue(a.messages.get(1).optString("text").contains("480"));
            a.input.setText("有几种颜色？");
            click(a.root, "发送");
            await(() -> !a.sending);
            assertTrue(a.messages.get(3).optString("text").contains("松绿"));
            screenshot(a.root, "chat");
            click(a.root, "商城");
            click(a.root, "加入购物车 晨雾保温杯");
            await(() -> !a.cart.pending);
            click(a.root, "加入购物车 林间帆布包");
            await(() -> !a.cart.pending);
            click(a.root, "购物车 2");
            assertNotNull(find(a.root, "合计  ¥158.00"));
            screenshot(a.root, "cart");
            click(a.root, "客服");
            click(a.root, "转人工");
            await(() -> !a.sending);
            click(a.root, "提交人工工单");
            positive();
            await(() -> a.ticketId != null);
            assertNotNull(find(a.root, "工单回复"));
            assertFalse(a.ticketToken.isEmpty());
        }
    }

    // AC-UI-04: check.py intercepts both calls and rejects credentials outside X-Ticket-Token.
    @Test public void acUi04TicketHeaderAndAppend() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            await(() -> !a.loading);
            click(a.root, "登录");
            account(a, "13800000006", true);
            click(a.root, "客服");
            a.ticket("测试补充问题");
            positive();
            await(() -> a.ticketId != null);
            String key = a.scope() + ":access";
            String token = a.prefs.getString(key, "");
            assertFalse(token.isEmpty());
            AlertDialog old = ShadowAlertDialog.getLatestAlertDialog();
            click(a.root, "工单回复");
            await(() -> ShadowAlertDialog.getLatestAlertDialog() != old);
            AlertDialog details = ShadowAlertDialog.getLatestAlertDialog();
            ((EditText) shadowOf(details).getView()).setText("请核对包装");
            positive();
            await(() -> ShadowAlertDialog.getLatestAlertDialog() != details);
            assertTrue(shadowOf(ShadowAlertDialog.getLatestAlertDialog()).getMessage().toString().contains("请核对包装"));
            assertTrue(token.equals(a.prefs.getString(key, "")));
            ShadowAlertDialog.getLatestAlertDialog().dismiss();
            click(a.root, "商城");
            click(a.root, "账号");
            click(a.root, "退出登录");
            positive();
            await(() -> a.user == null && !a.loading);
            assertFalse(a.prefs.contains(key));
            assertNull(a.ticketId);
            assertTrue(a.messages.isEmpty());
        }
    }

    @Test public void acUi2_01_orderDetailMatrixAndFusionRules() throws Exception {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            // 1. PENDING_PAYMENT
            a.order = Phase2TestSupport.sampleOrder("SY202612240001", "PENDING_PAYMENT");
            a.show(ORDER);
            assertNotNull(find(a.root, "待支付"));
            assertNotNull(find(a.root, "取消订单"));
            assertEquals(RED, ((TextView) find(a.root, "取消订单")).getCurrentTextColor());
            assertNotNull(find(a.root, "问客服"));
            assertNotNull(find(a.root, "立即支付"));
            assertNull(find(a.root, "查看物流"));
            assertNull(find(a.root, "确认收货"));
            Phase2TestSupport.screenshotP2(a.root, "p2_order_pending");

            // 2. CANCELED (normal)
            a.order = Phase2TestSupport.sampleOrder("SY202612240002", "CANCELED").put("canceled_reason", "CUSTOMER_CANCEL");
            a.show(ORDER);
            assertNotNull(find(a.root, "已取消"));
            assertNotNull(find(a.root, "联系客服"));
            assertNotNull(find(a.root, "重新逛逛"));
            assertNull(find(a.root, "立即支付"));
            assertNull(find(a.root, "去支付"));
            assertNull(find(a.root, "查看物流"));

            // 3. CANCELED + late_payment (PENDING_REFUND & REFUNDED)
            a.order = Phase2TestSupport.sampleOrder("SY202612240003", "CANCELED")
                    .put("canceled_reason", "PAYMENT_TIMEOUT")
                    .put("late_payment", json("status", "LATE_PAID_PENDING_REFUND", "paid_cents", 8900));
            a.show(ORDER);
            assertTrue(Phase2TestSupport.containsText(a.root, "迟到支付待退回"));
            assertTrue(Phase2TestSupport.containsText(a.root, "待退款"));
            assertNotNull(find(a.root, "联系客服"));
            assertNull(find(a.root, "立即支付"));
            assertNull(find(a.root, "去支付"));
            Phase2TestSupport.screenshotP2(a.root, "p2_order_late_payment");

            a.order.put("late_payment", json("status", "LATE_PAID_REFUNDED", "paid_cents", 8900));
            a.show(ORDER);
            assertTrue(Phase2TestSupport.containsText(a.root, "迟到支付已退回"));
            assertTrue(Phase2TestSupport.containsText(a.root, "已退回"));
            assertNull(find(a.root, "立即支付"));

            // 4. PAID + Fusion Rule #3 (locked REFUND_ONLY, readonly amount no EditText)
            a.order = Phase2TestSupport.sampleOrder("SY202612240004", "PAID").put("paid_at", Instant.now().toString());
            a.show(ORDER);
            assertNotNull(find(a.root, "待发货"));
            assertNotNull(find(a.root, "申请退款"));
            assertNull(find(a.root, "查看物流"));
            assertNull(find(a.root, "确认收货"));
            Phase2TestSupport.screenshotP2(a.root, "p2_order_paid");
            click(a.root, "申请退款");
            assertEquals(AfterSaleScreens.AFTER_SALE_APPLY, a.screen);
            assertEquals("REFUND_ONLY", a.p2.applyType);
            assertTrue(Phase2TestSupport.containsText(a.root, "申请仅退款（已锁定）"));
            assertFalse(Phase2TestSupport.hasEditTextContaining(a.root, "89"));
        }
    }

    @Test public void acUi2_01b_orderDetailShippedCompletedAfterSaleRefunded() throws Exception {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            // 5. SHIPPED
            a.order = Phase2TestSupport.sampleOrder("SY202612240005", "SHIPPED")
                    .put("logistics_company", "顺丰速运").put("logistics_no", "SF-2026122401")
                    .put("auto_confirm_deadline_at", Instant.now().plusSeconds(86400 * 5).toString());
            a.show(ORDER);
            assertNotNull(find(a.root, "已发货"));
            assertNotNull(find(a.root, "申请退货退款"));
            assertNotNull(find(a.root, "查看物流"));
            assertNotNull(find(a.root, "确认收货"));
            assertNull(find(a.root, "取消订单"));
            Phase2TestSupport.screenshotP2(a.root, "p2_order_shipped");

            // 6. COMPLETED (within 7d window -> shows 申请退货退款 & locks RETURN_REFUND)
            a.order = Phase2TestSupport.sampleOrder("SY202612240006", "COMPLETED")
                    .put("after_sale_deadline_at", Instant.now().plusSeconds(86400 * 5).toString());
            a.show(ORDER);
            assertNotNull(find(a.root, "已完成"));
            assertNotNull(find(a.root, "查看物流"));
            assertNotNull(find(a.root, "申请退货退款"));
            assertNull(find(a.root, "确认收货"));
            Phase2TestSupport.screenshotP2(a.root, "p2_order_completed");
            click(a.root, "申请退货退款");
            assertEquals("RETURN_REFUND", a.p2.applyType);
            assertFalse(Phase2TestSupport.hasEditTextContaining(a.root, "69"));

            // 7. COMPLETED (expired > 7d window -> MUST hide 申请退货退款)
            a.order.put("after_sale_deadline_at", Instant.now().minusSeconds(3600).toString());
            a.show(ORDER);
            assertTrue(Phase2TestSupport.containsText(a.root, "已过 7 天售后申请期"));
            assertNull(find(a.root, "申请退货退款"));
            assertNotNull(find(a.root, "查看物流"));

            // 8-12. AFTER_SALE_OPEN sub-states
            a.order = Phase2TestSupport.sampleOrder("SY202612240008", "AFTER_SALE_OPEN")
                    .put("after_sale", json("after_sale_no", "AS001", "type", "RETURN_REFUND", "status", "REQUESTED", "refund_cents", 8900));
            a.show(ORDER);
            assertNotNull(find(a.root, "撤回申请"));
            assertNotNull(find(a.root, "查看售后进度"));
            assertNull(find(a.root, "确认收货"));
            Phase2TestSupport.screenshotP2(a.root, "p2_order_after_sale");

            a.order.put("after_sale", json("after_sale_no", "AS001", "type", "RETURN_REFUND", "status", "AWAITING_RETURN_SHIPMENT", "refund_cents", 8900));
            a.show(ORDER);
            assertNotNull(find(a.root, "待寄回"));
            assertNotNull(find(a.root, "撤回申请"));
            assertNotNull(find(a.root, "填写退货单号"));

            for (String[] sub : new String[][]{
                    {"RETURN_IN_TRANSIT", "退货寄回中"}, {"REFUNDING", "退款处理中"}, {"REFUND_FAILED", "退款待重试"}}) {
                a.order.put("after_sale", json("after_sale_no", "AS001", "type", "RETURN_REFUND", "status", sub[0], "refund_cents", 8900));
                a.show(ORDER);
                assertNotNull(find(a.root, sub[1]));
                assertNull(find(a.root, "撤回申请"));
                assertNull(find(a.root, "确认收货"));
                assertNotNull(find(a.root, "查看售后进度"));
            }

            // 13. REFUNDED
            a.order = Phase2TestSupport.sampleOrder("SY202612240013", "REFUNDED")
                    .put("refunded_amount_cents", 8900).put("refunded_at", Instant.now().toString())
                    .put("after_sale", json("after_sale_no", "AS001", "type", "REFUND_ONLY", "status", "REFUNDED", "refund_cents", 8900));
            a.show(ORDER);
            assertNotNull(find(a.root, "已退款"));
            assertNotNull(find(a.root, "查看退款详情"));
            assertNull(find(a.root, "立即支付"));
            assertNull(find(a.root, "申请退货退款"));
            Phase2TestSupport.screenshotP2(a.root, "p2_order_refunded");
        }
    }

    private static void sandbox(MainActivity a) throws Exception {
        click(a.root, "立即支付");
        await(() -> !a.reading);
        click(a.root, "沙箱演练支付");
    }

    private static void checkoutP2(MainActivity a, String phone) throws Exception {
        checkoutProduct(a, phone, "林间帆布包");
    }

    private static void checkoutProduct(MainActivity a, String phone, String product) throws Exception {
        await(() -> !a.loading);
        assertFalse(a.offline);
        click(a.root, "加入购物车 " + product);
        await(() -> !a.cart.pending);
        click(a.root, "购物车 1");
        click(a.root, "去结算");
        account(a, phone, true);
        assertEquals(CHECKOUT, a.screen);
        click(a.root, "选择收货地址");
        await(() -> !a.reading);
        click(a.root, "新增收货地址");
        type(a.root, "收货人", "林知夏");
        type(a.root, "手机号", phone);
        type(a.root, "省份", "浙江省");
        type(a.root, "城市", "杭州市");
        type(a.root, "区县", "西湖区");
        type(a.root, "详细地址", "松屿路 12 号");
        click(a.root, "保存地址");
        await(() -> !a.busy && !a.reading);
        assertEquals(CHECKOUT, a.screen);
    }

    @Test public void acUi2_02_sandboxCashierPayRetryAndSuccess() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            checkoutP2(a, "13800000021");
            click(a.root, "提交订单（待支付）");
            await(() -> !a.placing && !a.loading && ORDER.equals(a.screen));
            sandbox(a);
            assertEquals(CashierScreens.CASHIER, a.screen);
            assertNotNull(find(a.root, "仅非生产"));
            Phase2TestSupport.screenshotP2(a.root, "p2_cashier");

            // Simulate payment failure first -> then retry MUST use a new client_request_id
            click(a.root, "模拟失败");
            click(a.root, "沙箱演练支付 ¥69.00");
            String firstReqId = a.p2.lastPayRequestId;
            await(() -> !a.busy && CashierScreens.PAY_RESULT.equals(a.screen));
            assertEquals("FAILED", a.p2.payOutcome);
            assertNotNull(find(a.root, "支付未完成"));
            Phase2TestSupport.screenshotP2(a.root, "p2_pay_failed");

            // Retry payment -> succeed
            click(a.root, "重新支付");
            await(() -> !a.reading);
            assertEquals(CashierScreens.CASHIER, a.screen);
            click(a.root, "沙箱演练支付 ¥69.00");
            String secondReqId = a.p2.lastPayRequestId;
            assertNotEquals("失败后重付必须使用新的 client_request_id", firstReqId, secondReqId);
            await(() -> !a.busy && CashierScreens.PAY_RESULT.equals(a.screen));
            assertEquals("SUCCEEDED", a.p2.payOutcome);
            assertNotNull(find(a.root, "支付成功"));
            Phase2TestSupport.screenshotP2(a.root, "p2_pay_success");

            // Navigate to order detail and confirm PAID state
            click(a.root, "查看订单详情");
            await(() -> !a.reading && ORDER.equals(a.screen) && "PAID".equals(a.order.optString("status")));
            assertNotNull(find(a.root, "待发货"));
            assertNotNull(find(a.root, "申请退款"));
        }
    }

    @Test public void acUi2_03_logisticsCopyAndConfirmReceipt() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            checkoutP2(a, "13800000022");
            click(a.root, "提交订单（待支付）");
            await(() -> !a.placing && !a.loading && ORDER.equals(a.screen));
            String orderNo = a.order.getString("order_no");
            sandbox(a);
            click(a.root, "沙箱演练支付 ¥69.00");
            await(() -> !a.busy && CashierScreens.PAY_RESULT.equals(a.screen));
            click(a.root, "查看订单详情");
            await(() -> !a.reading && "PAID".equals(a.order.optString("status")));

            String adminToken = Phase2TestSupport.adminLogin();
            Phase2TestSupport.adminCall("POST", "/admin/api/stores/default/orders/" + orderNo + "/ship",
                    json("logistics_company", "顺丰速运", "logistics_no", "SF-2026122401"), adminToken);
            Phase2TestSupport.adminCall("PUT", "/admin/api/stores/default/orders/" + orderNo + "/logistics",
                    json("logistics_company", "顺丰速运", "logistics_no", "SF-2026122401",
                            "logistics_status", "IN_TRANSIT", "event_description", "杭州转运中心已发往目的地"), adminToken);

            a.loadOrder(orderNo);
            await(() -> !a.reading && "SHIPPED".equals(a.order.optString("status")));
            click(a.root, "查看物流");
            await(() -> !a.reading && LogisticsScreen.LOGISTICS.equals(a.screen));
            assertNotNull(find(a.root, "顺丰速运"));
            assertNotNull(find(a.root, "快递100 · 实时轨迹"));
            assertTrue(Phase2TestSupport.containsText(a.root, "已抵达分拨中心"));
            assertTrue(Phase2TestSupport.containsText(a.root, "SF-2026122401"));
            assertTrue(Phase2TestSupport.containsText(a.root, "杭州转运中心已发往目的地"));
            Phase2TestSupport.screenshotP2(a.root, "p2_logistics");
            click(a.root, "复制单号");
            var clip = a.getSystemService(android.content.ClipboardManager.class).getPrimaryClip();
            assertEquals("SF-2026122401", clip.getItemAt(0).getText().toString());

            a.onBackPressed();
            await(() -> !a.reading && ORDER.equals(a.screen));
            click(a.root, "确认收货");
            assertEquals("确认已收到商品？", shadowOf(ShadowAlertDialog.getLatestAlertDialog()).getTitle());
            positive();
            await(() -> !a.busy && !a.reading && "COMPLETED".equals(a.order.optString("status")));
            assertNotNull(find(a.root, "已完成"));
            assertNotNull(find(a.root, "申请退货退款"));
        }
    }

    @Test public void acUi2_04_afterSaleRefundOnlyAndReturnRefund() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            String adminToken = Phase2TestSupport.adminLogin();
            // Part A: PAID -> REFUND_ONLY -> cancel -> re-apply -> approve -> REFUNDED
            checkoutP2(a, "13800000023");
            click(a.root, "提交订单（待支付）");
            await(() -> !a.placing && !a.loading && ORDER.equals(a.screen));
            String order1 = a.order.getString("order_no");
            sandbox(a);
            click(a.root, "沙箱演练支付 ¥69.00");
            await(() -> !a.busy && CashierScreens.PAY_RESULT.equals(a.screen));
            click(a.root, "查看订单详情");
            await(() -> !a.reading && "PAID".equals(a.order.optString("status")));

            click(a.root, "申请退款");
            assertEquals("REFUND_ONLY", a.p2.applyType);
            assertFalse(Phase2TestSupport.hasEditTextContaining(a.root, "69"));
            click(a.root, "不想要了 / 拍错了");
            click(a.root, "提交售后申请");
            await(() -> !a.busy && AfterSaleScreens.AFTER_SALE_DETAIL.equals(a.screen));
            assertEquals("REQUESTED", a.p2.afterSale.getString("status"));
            click(a.root, "撤回申请");
            positive();
            await(() -> !a.busy && !a.reading && ORDER.equals(a.screen) && "PAID".equals(a.order.optString("status")));

            // Part B: SHIPPED -> RETURN_REFUND -> approve with return address -> fill return shipment -> confirm return -> REFUNDED
            Phase2TestSupport.adminCall("POST", "/admin/api/stores/default/orders/" + order1 + "/ship",
                    json("logistics_company", "顺丰速运", "logistics_no", "SF-2026122402"), adminToken);
            a.loadOrder(order1);
            await(() -> !a.reading && "SHIPPED".equals(a.order.optString("status")));
            click(a.root, "申请退货退款");
            assertEquals("RETURN_REFUND", a.p2.applyType);
            assertFalse(Phase2TestSupport.hasEditTextContaining(a.root, "69"));
            click(a.root, "商品破损或质量问题");
            type(a.root, "补充说明", "外包装轻微压痕");
            assertNotNull(find(a.root, "7/200"));
            type(a.root, "凭证链接", "https://img.example/receipt.jpg");
            click(a.root, "其他原因");
            assertNotNull(find(a.root, "外包装轻微压痕"));
            assertNotNull(find(a.root, "https://img.example/receipt.jpg"));
            click(a.root, "商品破损或质量问题");
            Phase2TestSupport.screenshotP2(a.root, "p2_after_sale_apply");
            shot(a, "after_sale_apply");
            assertAmountCard(a);
            click(a.root, "提交售后申请");
            await(() -> !a.busy && AfterSaleScreens.AFTER_SALE_DETAIL.equals(a.screen));
            String saleNo = a.p2.afterSale.getString("after_sale_no");

            Phase2TestSupport.adminCall("POST", "/admin/api/stores/default/after-sales/" + saleNo + "/review",
                    json("decision", "APPROVE", "return_address", json("recipient_name", "松屿售后仓",
                            "recipient_phone", "13800009999", "detail_address", "浙江省杭州市西湖区松屿退货仓 8 号")), adminToken);
            AfterSaleScreens.openDetail(a, saleNo, false);
            await(() -> !a.reading && "AWAITING_RETURN_SHIPMENT".equals(a.p2.afterSale.optString("status")));
            assertTrue(Phase2TestSupport.containsText(a.root, "松屿退货仓 8 号"));
            Phase2TestSupport.screenshotP2(a.root, "p2_after_sale_return_form");
            shot(a, "after_sale_return_form");
            ViewGroup timeline = (ViewGroup) find(a.root, "售后处理进度").getParent();
            assertTrue(timeline.getTop() + timeline.getChildAt(4).getTop() + a.dp(20) <= a.scroll.getHeight());
            assertNotNull(find(timeline, "商家审核 · 已同意退货"));
            for (int index = 0; index < 5; index++) {
                ViewGroup rail = (ViewGroup) ((ViewGroup) timeline.getChildAt(index + 2)).getChildAt(0);
                ViewGroup node = (ViewGroup) rail.getChildAt(0);
                for (int layer = 0; layer < node.getChildCount(); layer++) {
                    View dot = node.getChildAt(layer);
                    assertEquals(rail.getWidth(), dot.getLeft() + dot.getRight());
                }
                if (index < 4) assertEquals(rail.getWidth(), rail.getChildAt(1).getLeft() + rail.getChildAt(1).getRight());
                if (index < 2) {
                    assertNotNull(find(node, "✓"));
                    assertEquals(Phase2Tokens.DONE_FG, fill(node.getChildAt(0)));
                } else if (index == 2) {
                    assertEquals(a.dp(18), node.getChildAt(0).getWidth());
                    assertEquals(0xffeae0ee, fill(node.getChildAt(0)));
                    assertEquals(a.dp(10), node.getChildAt(1).getWidth());
                    assertEquals(Phase2Tokens.AS_FG, fill(node.getChildAt(1)));
                }
            }
            click(a.root, "复制地址");
            var clip = a.getSystemService(android.content.ClipboardManager.class).getPrimaryClip();
            assertTrue(clip.getItemAt(0).getText().toString().contains("松屿退货仓 8 号"));

            type(a.root, "退货快递公司", "顺丰速运");
            type(a.root, "退货快递单号", "SF-RET-889900");
            click(a.root, "提交退货单号");
            await(() -> !a.busy && "RETURN_IN_TRANSIT".equals(a.p2.afterSale.optString("status")));

            Phase2TestSupport.adminCall("POST", "/admin/api/stores/default/after-sales/" + saleNo + "/confirm-return",
                    json("decision", "APPROVE"), adminToken);
            AfterSaleScreens.openDetail(a, saleNo, false);
            await(() -> !a.reading && "REFUNDED".equals(a.p2.afterSale.optString("status")));
            assertTrue(Phase2TestSupport.containsText(a.root, "原路退款凭证"));
            assertTrue(Phase2TestSupport.containsText(a.root, a.p2.afterSale.getJSONObject("refund").getString("provider_refund_no")));
            Phase2TestSupport.screenshotP2(a.root, "p2_after_sale_refunded");
            shot(a, "after_sale_refunded");
            TextView copy = (TextView) find(a.root, "复制退款单号");
            assertEquals(WHITE, fill(copy));
            assertEquals(Phase2Tokens.DONE_FG, copy.getCurrentTextColor());
            assertNotNull(find(a.root, "款项已按原支付路径退回，可凭下方退款流水号核对到账"));
        }
    }

    @Test public void acUi2_05_errorMicrocopyAndCashierExpired() throws Exception {
        String expiredMsg = Phase2Tokens.errorMessage("ORDER_PAYMENT_EXPIRED", "ORDER_PAYMENT_EXPIRED");
        assertTrue(expiredMsg.contains("30 分钟"));
        assertFalse(expiredMsg.contains("ORDER_PAYMENT_EXPIRED"));
        String winMsg = Phase2Tokens.errorMessage("AFTER_SALE_WINDOW_EXPIRED", "AFTER_SALE_WINDOW_EXPIRED");
        assertTrue(winMsg.contains("7 天"));
        assertFalse(winMsg.contains("AFTER_SALE_WINDOW_EXPIRED"));
        String openMsg = Phase2Tokens.errorMessage("AFTER_SALE_ALREADY_OPEN", "AFTER_SALE_ALREADY_OPEN");
        assertFalse(openMsg.contains("AFTER_SALE_ALREADY_OPEN"));

        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            a.order = Phase2TestSupport.sampleOrder("SY202612240099", "PENDING_PAYMENT")
                    .put("payment_deadline_at", Instant.now().minusSeconds(10).toString());
            CashierScreens.openCashier(a, true);
            assertTrue(Phase2TestSupport.containsText(a.root, "支付已超时，订单已自动取消"));
            assertNotNull(find(a.root, "订单支付已超时"));
            assertNull(find(a.root, "立即支付"));
        }
    }

    @Test public void acUi2_05b_rejectReasonAndLatePaymentRealBackend() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            String adminToken = Phase2TestSupport.adminLogin();
            // 1. Real backend late-payment on canceled order
            checkoutP2(a, "13800000024");
            click(a.root, "提交订单（待支付）");
            await(() -> !a.placing && !a.loading && ORDER.equals(a.screen));
            String lateOrderNo = a.order.getString("order_no");
            click(a.root, "取消订单");
            positive();
            await(() -> !a.busy && !a.reading && "CANCELED".equals(a.order.optString("status")));
            JSONObject hookRes = Phase2TestSupport.sendSignedWebhook(lateOrderNo, 6900);
            assertEquals("LATE_PAYMENT_REFUND_QUEUED", hookRes.getString("reconcile_action"));
            a.loadOrder(lateOrderNo);
            await(() -> !a.reading && a.order.optJSONObject("late_payment") != null);
            assertEquals("CANCELED", a.order.getString("status"));
            assertTrue(Phase2TestSupport.containsText(a.root, "迟到支付待退回"));
            assertNull(find(a.root, "立即支付"));
            assertNull(find(a.root, "去支付"));

            // 2. Real backend reject reason microcopy
            a.go(0);
            await(() -> !a.loading);
            click(a.root, "加入购物车 林间帆布包");
            await(() -> !a.cart.pending);
            click(a.root, "购物车 1");
            await(() -> !a.cart.pending);
            click(a.root, "去结算");
            await(() -> !a.reading && CHECKOUT.equals(a.screen));
            click(a.root, "提交订单（待支付）");
            await(() -> !a.placing && !a.loading && ORDER.equals(a.screen));
            String rejOrderNo = a.order.getString("order_no");
            sandbox(a);
            click(a.root, "沙箱演练支付 ¥69.00");
            await(() -> !a.busy && CashierScreens.PAY_RESULT.equals(a.screen));
            click(a.root, "查看订单详情");
            await(() -> !a.reading && "PAID".equals(a.order.optString("status")));
            click(a.root, "申请退款");
            click(a.root, "其他原因");
            click(a.root, "提交售后申请");
            await(() -> !a.busy && AfterSaleScreens.AFTER_SALE_DETAIL.equals(a.screen));
            String saleNo = a.p2.afterSale.getString("after_sale_no");
            Phase2TestSupport.adminCall("POST", "/admin/api/stores/default/after-sales/" + saleNo + "/review",
                    json("decision", "REJECT", "reject_reason", "商品已备货完成请核实"), adminToken);
            a.loadOrder(rejOrderNo);
            await(() -> !a.reading && "PAID".equals(a.order.optString("status")));
            assertTrue(Phase2TestSupport.containsText(a.root, "商家已驳回本次申请，原因：商品已备货完成请核实"));
        }
    }

    private static final String ADMIN_PRODUCTS = "/admin/api/stores/default/products/";

    private static JSONObject variation(String size, String style, int price, int stock) {
        return json("spec_name", size + " · " + style, "spec_attrs", json("容量", size, "包装", style),
                "price_cents", price, "stock_qty", stock);
    }

    private static JSONObject product(String code, String title, String group, int qty, String token,
                                      org.json.JSONArray variations) throws Exception {
        JSONObject body = json("name", title, "category", group, "price_cents", 6900, "stock_qty", qty,
                "summary", "轻盈随行，留住日常的温度。", "status", "ACTIVE");
        if (variations != null) body.put("skus", variations);
        return Phase2TestSupport.adminCall("PUT", ADMIN_PRODUCTS + code, body, token);
    }

    private static String upload(MainActivity a, String token, String code, int resource) throws Exception {
        var bitmap = android.graphics.Bitmap.createBitmap(1200, 1200, android.graphics.Bitmap.Config.ARGB_8888);
        var art = a.getDrawable(resource);
        art.setBounds(0, 0, 1200, 1200);
        art.draw(new android.graphics.Canvas(bitmap));
        var conn = (HttpURLConnection) new URL(a.api.baseUrl + ADMIN_PRODUCTS + code + "/images").openConnection();
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=SY5");
        conn.setDoOutput(true);
        try {
            try (var out = conn.getOutputStream()) {
                out.write(("--SY5\r\nContent-Disposition: form-data; name=\"file\"; filename=\"test.png\"\r\n"
                        + "Content-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
                out.write("\r\n--SY5--\r\n".getBytes(StandardCharsets.UTF_8));
            }
            assertEquals(201, conn.getResponseCode());
            try (var in = conn.getInputStream()) {
                return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getJSONObject("image").getString("url");
            }
        } finally { conn.disconnect(); }
    }

    private static void imagesReady(MainActivity a) throws Exception {
        var latch = new java.util.concurrent.CountDownLatch(2);
        for (int i = 0; i < 2; i++) a.photos.downloads.execute(() -> {
            latch.countDown();
            try { latch.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        assertTrue(latch.await(10, java.util.concurrent.TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();
    }

    @Test public void acP5LegacyCartScopedMerge() throws Exception {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            await(() -> !a.loading);
            a.prefs.edit().putInt(":u:cart:P-01", 2).putInt(":v:cart:P-02", 3)
                    .putInt("branch:u:cart:P-01", 4).putInt("branch:v:cart:P-02", 5).apply();
            var catalog = new org.json.JSONArray().put(json("code", "P-01", "default_sku_id", "s1"))
                    .put(json("code", "P-02", "default_sku_id", "s2"));
            class CartApi extends Api {
                int merges, failure;
                JSONObject sent;
                CartApi(String store) { super("token", store, "http://127.0.0.1:1"); }
                @Override JSONObject call(String method, String path, JSONObject body, String token) throws Failure {
                    if (path.equals("/mall")) return json("products", catalog);
                    if (path.startsWith(shop + "/products?")) return json("items", catalog);
                    var valid = new org.json.JSONArray();
                    var cart = json("valid_items", valid, "invalid_items", new org.json.JSONArray());
                    if (path.equals(shop + "/cart")) return cart;
                    assertEquals(shop + "/cart/merge", path);
                    assertEquals("POST", method);
                    merges++;
                    sent = body;
                    if (failure != 0) throw new Failure(failure, json());
                    valid.put(body.optJSONArray("items").optJSONObject(0));
                    return json("cart", cart, "warnings", new org.json.JSONArray(), "merged_count", 1);
                }
            }
            a.user = json("id", "u");
            CartApi api = new CartApi("");
            a.api = api;
            a.restoreCart();
            a.refresh();
            await(() -> !a.loading);
            assertEquals(1, api.merges);
            assertEquals(1, api.sent.getJSONArray("items").length());
            assertEquals(2, a.cart.rows.get("s1").getInt("qty"));
            assertEquals(2, a.cart.count());
            assertFalse(a.prefs.contains(":u:cart:P-01"));
            assertEquals(3, a.prefs.getInt(":v:cart:P-02", 0));
            assertEquals(4, a.prefs.getInt("branch:u:cart:P-01", 0));

            CartApi branch = new CartApi("branch");
            a.api = branch;
            a.restoreCart();
            a.refresh();
            await(() -> !a.loading);
            assertEquals(1, branch.merges);
            assertEquals(4, a.cart.count());
            assertFalse(a.prefs.contains("branch:u:cart:P-01"));
            assertEquals(5, a.prefs.getInt("branch:v:cart:P-02", 0));

            a.api = api;
            a.prefs.edit().putInt(":u:cart:P-01", 2).apply();
            api.failure = 401;
            a.restoreCart();
            a.refresh();
            await(() -> a.user == null);
            assertEquals(2, a.prefs.getInt(":u:cart:P-01", 0));
            assertEquals(0, a.cart.count());
            a.user = json("id", "u");
            a.api = api;
            for (int status : new int[]{409, 503, 503}) {
                api.failure = status;
                a.restoreCart();
                a.refresh();
                await(() -> !a.loading);
                assertEquals(2, a.prefs.getInt(":u:cart:P-01", 0));
                assertEquals(3, a.prefs.getInt(":v:cart:P-02", 0));
                a.user = null;
                a.restoreCart();
                assertEquals(0, a.cart.count());
                a.user = json("id", "u");
            }
            assertEquals(4, api.merges); // A lost acknowledgement must not replay an additive merge.
            a.user = null;
            a.prefs.edit().putInt(":cart:P-01", 2).apply();
            a.restoreCart();
            a.refresh();
            await(() -> !a.loading);
            assertEquals(2, a.cart.rows.get("s1").getInt("qty"));
            assertFalse(a.prefs.contains(":cart:P-01"));
            assertEquals(2, a.prefs.getInt(":u:cart:P-01", 0));
        }
    }

    @Test public void acP5LegacyDetailStopsAfterOneRequest() throws Exception {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            await(() -> !a.loading);
            a.offline = false;
            JSONObject product = json("code", "P-01", "price_cents", 100, "stock_qty", 3);
            for (boolean choose : new boolean[]{false, true}) {
                var api = new Api("", "", "http://127.0.0.1:1") {
                    int calls;
                    @Override JSONObject call(String method, String path, JSONObject body, String token) throws Failure {
                        assertEquals(shop + "/products/P-01", path);
                        if (++calls > 1) throw new Failure(503, json());
                        return json("code", "P-01", "price_cents", 100, "stock_qty", 3);
                    }
                };
                a.api = api;
                org.robolectric.shadows.ShadowToast.reset();
                if (choose) a.showSheet(product);
                else a.cart.add(product, null, 1);
                await(() -> org.robolectric.shadows.ShadowToast.getTextOfLatestToast() != null);
                assertEquals(1, api.calls);
                assertFalse(a.cart.pending);
                assertNull(a.sheet);
                assertEquals(0, a.cart.count());
            }
        }
    }

    @Test public void acP5ImageLruAndSingleGallery() throws Exception {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            await(() -> !a.loading);
            var cache = new java.io.File(a.getCacheDir(), "products");
            cache.mkdirs();
            var old = new java.io.File(cache, "old");
            var recent = new java.io.File(cache, "recent");
            try (var file = new java.io.RandomAccessFile(old, "rw")) { file.setLength(Photos.LIMIT); }
            old.setLastModified(1000);
            try (var file = new java.io.RandomAccessFile(recent, "rw")) { file.setLength(1); }
            Photos.trim(cache);
            assertFalse(old.exists());
            assertTrue(recent.exists());
            a.photos.clear();
            imagesReady(a);
            assertFalse(recent.exists());
            a.offline = false;
            a.prefs.edit().putInt(":cart:one", 2).apply();
            a.cart.migrate(new org.json.JSONArray().put(json("code", "one", "default_sku_id", "s1",
                    "name", "单图", "price_cents", 100, "stock_qty", 3)));
            assertFalse(a.prefs.contains(":cart:one"));
            assertEquals(2, a.cart.rows.get("s1").getInt("qty"));
            a.cart.select("s1", false);
            a.cart.restore();
            assertTrue(a.cart.selected().isEmpty());
            a.products.put("one", json("code", "one", "name", "单图", "stock_qty", 1,
                    "skus", new org.json.JSONArray().put(json("spec_name", "简装", "stock_qty", 1, "sku_id", "s1"))));
            a.detail = "one";
            a.show(PRODUCT);
            assertNull(find(a.root, "1/1"));
            click(a.root, "已选");
            assertNotNull(find(a.root, "规格"));
            assertFalse(find(a.sheet.overlay.getChildAt(2), "+").isEnabled());
            a.onBackPressed();
            assertNull(a.sheet);
        }
    }

    @Test public void acP5CatalogCartAndSkuSnapshot() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            await(() -> !a.loading);
            String token = Phase2TestSupport.adminLogin();
            String image = upload(a, token, "P-08", R.drawable.cup);
            for (int i = 0; i < 3; i++) upload(a, token, "P-08", R.drawable.cup);
            upload(a, token, "P-09", R.drawable.tote);
            var skus = new org.json.JSONArray()
                    .put(variation("350ml", "简装", 6900, 12).put("is_default", true).put("image_url", "/missing.png"))
                    .put(variation("500ml", "礼盒装", 8900, 3))
                    .put(variation("750ml", "简装", 9900, 0));
            product("P-08", "山岚随行保温杯", "随行好物", 15, token, skus);
            product("P-09", "松林棉麻手提袋", "随行好物", 7, token, null);
            a.refresh();
            await(() -> !a.loading);
            click(a.root, "随行好物");
            await(() -> !a.loading);
            assertEquals(2, a.products.size());
            click(a.root, "价格");
            await(() -> !a.loading);
            assertEquals("price_asc", a.sort);
            imagesReady(a);
            screenshot(a.root, "p5_home_catalog");
            click(a.root, "价格");
            await(() -> !a.loading);
            assertEquals("price_desc", a.sort);
            EditText search = (EditText) find(a.root, "搜索商品名称或规格");
            search.setText("礼盒装");
            search.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
            await(() -> !a.loading);
            assertEquals(1, a.products.size());
            click(a.root, "×");
            await(() -> !a.loading);
            assertEquals(2, a.products.size());
            search = (EditText) find(a.root, "搜索商品名称或规格");
            search.setText("竹编茶席");
            search.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
            await(() -> !a.loading);
            assertNotNull(find(a.root, "未找到符合条件的商品"));
            screenshot(a.root, "p5_home_empty");
            click(a.root, "重置筛选");
            await(() -> !a.loading);
            assertEquals("default", a.sort);
            assertEquals("", a.filter + a.category);
            click(a.root, "随行好物");
            await(() -> !a.loading);
            click(a.root, "山岚随行保温杯");
            await(() -> a.products.get("P-08").has("skus"));
            imagesReady(a);
            assertNotNull(find(a.root, "1/4"));
            screenshot(a.root, "p5_detail_gallery");
            click(a.root, "已选");
            click(a.root, "500ml");
            assertNotNull(find(a.root, "仅剩 3 件"));
            assertFalse(find(a.root, "750ml  缺货").isEnabled());
            String sku = a.chosen.getString("sku_id");
            View sheet = a.sheet.overlay.getChildAt(2);
            click(sheet, "+");
            imagesReady(a);
            screenshot(a.root, "p5_sku_sheet");
            click(a.sheet.overlay.getChildAt(2), "加入购物车");
            a.onBackPressed();
            click(a.root, "加入购物车 松林棉麻手提袋");
            await(() -> !a.cart.pending);
            a.go(1);
            imagesReady(a);
            screenshot(a.root, "p5_cart_guest");
            assertEquals(3, a.cart.count());
            product("P-09", "松林棉麻手提袋", "随行好物", 0, token, null);
            click(a.root, "登录以跨设备同步购物车");
            account(a, "13800000051", true);
            assertFalse(a.prefs.contains(":guest"));
            assertFalse(a.prefs.contains(a.scope() + ":merging"));
            assertTrue(a.cart.warning);
            assertEquals(1, a.cart.invalid.length());
            assertEquals(17800, a.cart.total());
            String url = ADMIN_PRODUCTS + "P-08/skus/" + sku;
            Phase2TestSupport.adminCall("PUT", url, variation("500ml", "礼盒装", 8900, 1), token);
            click(a.root, "刷新");
            await(() -> !a.cart.pending);
            assertEquals(2, a.cart.rows.get(sku).getInt("qty"));
            assertFalse(find(a.root, "去结算").isEnabled());
            imagesReady(a);
            screenshot(a.root, "p5_cart_cloud_merged");
            click(a.root, "调至 1 件");
            await(() -> !a.cart.pending);
            click(a.root, "×");
            click(a.root, "一键清理");
            assertEquals("确认清空全部失效商品？", shadowOf(ShadowAlertDialog.getLatestAlertDialog()).getTitle());
            positive();
            await(() -> !a.cart.pending);
            assertNull(find(a.root, "一键清理"));
            assertEquals(8900, a.cart.total());
            imagesReady(a);
            screenshot(a.root, "p5_cart_invalid_cleared");
            // Desktop HttpURLConnection rejects PATCH. Send the Android request over the isolated loopback socket.
            Api original = a.api;
            a.api = new Api(a.bearer, "", original.baseUrl) {
                @Override JSONObject call(String method, String path, JSONObject body, String credential)
                        throws java.io.IOException, org.json.JSONException {
                    if (!method.equals("PATCH")) return super.call(method, path, body, credential);
                    try (var socket = new java.net.Socket("127.0.0.1", new URL(baseUrl).getPort())) {
                        socket.setSoTimeout(5000);
                        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                        var out = socket.getOutputStream();
                        out.write(("PATCH " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + bearer
                                + "\r\nContent-Type: application/json\r\nContent-Length: " + bytes.length
                                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        out.write(bytes);
                        String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                        if (!response.startsWith("HTTP/1.1 200")) throw new java.io.IOException();
                        return super.call("GET", shop + "/cart", null, "");
                    }
                }
            };
            click(a.root, "切换全选");
            await(() -> !a.cart.pending);
            assertEquals(0, a.cart.total());
            click(a.root, "选择 500ml · 礼盒装");
            await(() -> !a.cart.pending);
            assertEquals(8900, a.cart.total());
            a.api = original;
            click(a.root, "删");
            await(() -> !a.cart.pending);
            assertEquals(0, a.cart.count());
            a.go(0);
            click(a.root, "选规格");
            await(() -> a.sheet != null);
            click(a.root, "500ml");
            click(a.sheet.overlay.getChildAt(2), "加入购物车");
            await(() -> !a.cart.pending);
            assertEquals(1, a.cart.count());
            String small = a.products.get("P-08").getString("default_sku_id");
            a.api.call("PUT", a.api.shop + "/cart/items/" + small, json("qty", 1), "");
            a.go(1);
            await(() -> !a.cart.pending);
            click(a.root, "去结算");
            await(() -> !a.reading);
            click(a.root, "选择收货地址");
            await(() -> !a.reading);
            click(a.root, "新增收货地址");
            type(a.root, "收货人", "林知夏");
            type(a.root, "手机号", "13800000051");
            type(a.root, "省份", "浙江省");
            type(a.root, "城市", "杭州市");
            type(a.root, "区县", "西湖区");
            type(a.root, "详细地址", "松屿路 12 号");
            click(a.root, "保存地址");
            await(() -> !a.busy && !a.reading);
            var ordered = a.checkoutBody().getJSONArray("items");
            assertEquals(2, ordered.length());
            int index = ordered.getJSONObject(0).getString("sku_id").equals(sku) ? 0 : 1;
            assertEquals(sku, ordered.getJSONObject(index).getString("sku_id"));
            assertEquals(small, ordered.getJSONObject(1 - index).getString("sku_id"));
            click(a.root, "提交订单（待支付）");
            await(() -> !a.placing && !a.loading);
            var lines = a.order.getJSONArray("items");
            assertEquals(2, lines.length());
            JSONObject line = lines.getJSONObject(lines.getJSONObject(0).getString("sku_id").equals(sku) ? 0 : 1);
            assertEquals(sku, line.getString("sku_id"));
            assertEquals(image, line.getString("sku_image_snapshot"));
            assertEquals("500ml · 礼盒装", line.getString("sku_name_snapshot"));
            imagesReady(a);
            screenshot(a.root, "p5_order_sku_snapshot");
            a.go(0);
            click(a.root, "山岚随行保温杯");
            await(() -> a.products.get("P-08").has("skus"));
            var options = a.products.get("P-08").getJSONArray("skus");
            for (int i = 0; i < options.length(); i++) options.getJSONObject(i).put("stock_qty", 0);
            click(a.root, "已选");
            imagesReady(a);
            screenshot(a.root, "p5_sku_sheet_soldout");
            assertNull(find(a.sheet.overlay.getChildAt(2), "立即购买"));
            a.onBackPressed();
            a.onBackPressed();
            a.products.get("P-08").put("primary_image_url", "/missing.png");
            assertEquals(0xffefefe9, fill(a.photos.view("/missing.png", 173, false, 16)));
            a.render();
            imagesReady(a);
            assertTrue(find(a.root, "松屿好物").isShown());
            assertNotNull(find(a.root, "已售罄"));
            screenshot(a.root, "p5_home_states");
            var bitmap = a.photos.fetch(a.api.baseUrl, image, 100, Photos.generation);
            assertTrue(bitmap.getWidth() < 200);
            assertSame(bitmap, a.photos.fetch(a.api.baseUrl, image, 100, Photos.generation));
            a.photos.cache.evictAll();
            var disk = new java.io.File(a.getCacheDir(), "products");
            assertTrue(java.util.Arrays.stream(disk.listFiles()).anyMatch(f -> f.getName().matches("[0-9a-f]{64}") && f.length() > 0));
            var uploaded = a.products.get("P-08").getJSONArray("images").getJSONObject(0);
            Phase2TestSupport.adminCall("DELETE", ADMIN_PRODUCTS + "P-08/images/" + uploaded.getString("id"), null, token);
            // The source is now gone, so only the disk tier can return this image.
            assertEquals(bitmap.getWidth(), a.photos.fetch(a.api.baseUrl, image, 100, Photos.generation).getWidth());
        }
    }

    @Test public void acP6ReviewPrivacyAndEligibility() throws Exception {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            await(() -> !a.loading);
            a.order = Phase2TestSupport.sampleOrder("abc", "SHIPPED");
            JSONObject item = a.order.getJSONArray("items").getJSONObject(0).put("can_review", true).put("order_item_id", 3);
            a.show(ORDER);
            assertNull(find(a.root, "去评价"));
            a.order.put("status", "COMPLETED");
            a.render();
            click(a.root, "去评价");
            for (int i = 1; i <= 5; i++) {
                click(a.root, i + "星");
                assertEquals(i, a.reviews.rating);
            }
            type(a.root, "评语", "松".repeat(501));
            assertNotNull(find(a.root, "500/500"));
            a.onBackPressed();
            item.put("review_id", "done");
            a.render();
            assertNull(find(a.root, "去评价"));
            assertFalse(find(a.root, "已评价").isClickable());
            JSONObject review = json("author_name", "13812345678", "created_at", Instant.now().toString(), "rating", 4);
            a.reviews.entry(a.card(), review);
            assertNotNull(find(a.root, "138****5678"));
            assertNotNull(find(a.root, "该买家未填写文字评价"));
            a.reviews.entry(a.card(), review.put("is_anonymous", true));
            assertNotNull(find(a.root, "匿名买家"));
            assertFalse(Phase2TestSupport.containsText(a.root, "13812345678"));
        }
    }

    @Test public void acP6CouponIdentityAndSkuOrder() throws Exception {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            await(() -> !a.loading);
            JSONObject p = json("code", "test", "skus", new JSONArray()
                    .put(variation("750ml", "简装", 9900, 0).put("sort_order", 3))
                    .put(variation("500ml", "礼盒装", 8900, 2).put("sort_order", 2))
                    .put(variation("350ml", "简装", 6900, 5).put("sort_order", 1)));
            a.showSheet(p);
            assertEquals("350ml · 简装", a.chosen.getString("spec_name"));
            assertEquals(2, a.sheet.options.get(1).getInt("sort_order"));
            assertFalse(find(a.root, "750ml  缺货").isEnabled());
            a.cart.direct = ShoppingCart.item(p, a.chosen, 1);
            String plain = a.checkoutBody().getString("client_request_id");
            a.coupons.selected = json("id", "first", "discount_cents", 6899);
            JSONObject first = a.checkoutBody();
            assertNotEquals(plain, first.getString("client_request_id"));
            assertEquals(first.toString(), a.checkoutBody().toString());
            assertEquals(1, a.cart.total() - first.getLong("expected_coupon_discount_cents"));
            a.coupons.selected.put("id", "second");
            assertNotEquals(first.getString("client_request_id"), a.checkoutBody().getString("client_request_id"));
            for (String code : new String[]{"COUPON_EXPIRED", "COUPON_NOT_AVAILABLE", "COUPON_DISCOUNT_CHANGED",
                    "COUPON_THRESHOLD_NOT_MET", "REVIEW_ALREADY_SUBMITTED", "REVIEW_WINDOW_EXPIRED", "VALIDATION_ERROR"})
                assertFalse(Phase2Tokens.errorMessage(code, "java.io.IOException").matches(".*[A-Za-z].*"));
        }
    }

    public static class MergeActivity extends MainActivity {
        final java.util.List<String> attempts = new java.util.ArrayList<>();
        int loseAckAt;

        @Override void request(String method, String path, JSONObject body, java.util.function.Consumer<JSONObject> done,
                               java.util.function.Consumer<Api.Failure> failed) {
            if (path.endsWith("/cart/merge")) {
                attempts.add(body.toString());
                if (attempts.size() == loseAckAt) {
                    super.request(method, path, body, data -> failed.accept(Api.Failure.from(new java.io.IOException())), failed);
                    return;
                }
                if (loseAckAt == 0 && attempts.size() == 1) {
                    failed.accept(new Api.Failure(503, json()));
                    return;
                }
            }
            super.request(method, path, body, done, failed);
        }
    }

    private static void signOut(MainActivity a) throws Exception {
        a.go(0);
        click(a.root, "账号");
        click(a.root, "退出登录");
        positive();
        await(() -> a.user == null && !a.loading);
    }

    @Test public void acP6MergeOverlappingGuests() throws Exception {
        try (var controller = start(MergeActivity.class)) {
            MergeActivity a = controller.get();
            await(() -> !a.loading);
            a.cart.add(a.products.get("P-01"), null, 1);
            await(() -> !a.cart.pending);
            click(a.root, "登录");
            account(a, "13800000064", true);
            String key = a.scope() + ":mergeBody";
            String original = a.attempts.get(0);
            a.go(1);
            await(() -> !a.cart.pending);
            click(a.root, "×");
            assertEquals(original, a.prefs.getString(key, ""));
            signOut(a);
            a.cart.add(a.products.get("P-02"), null, 1);
            await(() -> !a.cart.pending);
            click(a.root, "登录");
            account(a, "13800000064", false);
            assertFalse(a.prefs.contains(":guest"));
            assertEquals(original, a.prefs.getString(key, ""));
            a.go(1);
            await(() -> !a.cart.pending);
            assertNotNull(find(a.root, "本地购物车暂未同步（2 件），可核对明细后重试"));
            click(a.root, "查看明细");
            assertNotNull(find(a.cart.modal, "晨雾保温杯"));
            assertNotNull(find(a.cart.modal, "林间帆布包"));
            click(a.root, "我知道了");
            click(a.root, "重试同步");
            await(() -> !a.cart.pending);
            JSONObject first = a.api.call("GET", a.api.shop + "/cart", null, "");
            assertFalse(a.prefs.contains(":guest"));
            assertFalse(a.prefs.contains(key));
            assertFalse(a.prefs.contains(a.scope() + ":mergeQueue"));
            assertEquals(2, first.getInt("total_qty"));
            assertEquals(2, first.getJSONArray("valid_items").length());
            for (String code : new String[]{"P-01", "P-02"})
                assertEquals(1, a.cart.rows.get("sku_" + code + "_default").getInt("qty"));
            signOut(a);
            click(a.root, "登录");
            account(a, "13800000065", true);
            a.go(1);
            await(() -> !a.cart.pending);
            JSONObject second = a.api.call("GET", a.api.shop + "/cart", null, "");
            assertEquals(0, second.getInt("total_qty"));
            assertEquals(3, a.attempts.size());
            assertEquals(original, a.attempts.get(1));
            assertNotEquals(new JSONObject(original).getString("merge_request_id"),
                    new JSONObject(a.attempts.get(2)).getString("merge_request_id"));
        }
    }

    @Test public void acP6MergeQueueSurvivesRestartAndLostReplies() throws Exception {
        String scope, original, queued;
        try (var controller = start(MergeActivity.class)) {
            MergeActivity a = controller.get();
            await(() -> !a.loading);
            a.loseAckAt = 1;
            a.cart.add(a.products.get("P-01"), null, 1);
            await(() -> !a.cart.pending);
            click(a.root, "登录");
            account(a, "13800000066", true);
            scope = a.scope();
            original = a.attempts.get(0);
            signOut(a);
            a.cart.add(a.products.get("P-01"), null, 1);
            await(() -> !a.cart.pending);
            a.prefs.edit().putInt(scope + ":cart:P-02", 1).commit();
            click(a.root, "登录");
            account(a, "13800000066", false);
            assertFalse(a.prefs.contains(scope + ":cart:P-02"));
            assertFalse(a.prefs.contains(":guest"));
            queued = a.prefs.getString(scope + ":mergeQueue", "");
            assertEquals(2, new JSONArray(queued).length());
            a.go(1);
            await(() -> !a.cart.pending);
            assertNotNull(find(a.root, "本地购物车暂未同步（3 件），可核对明细后重试"));
            click(a.root, "×");
            assertEquals(queued, a.prefs.getString(scope + ":mergeQueue", ""));
        }
        // Discard the process-wide preferences cache so the next Activity must read disk.
        org.robolectric.shadows.ShadowContextImpl.reset();
        try (var controller = start(MergeActivity.class)) {
            MergeActivity a = controller.get();
            await(() -> !a.loading);
            assertEquals(scope, a.scope());
            assertEquals(original, a.prefs.getString(scope + ":mergeBody", ""));
            assertEquals(queued, a.prefs.getString(scope + ":mergeQueue", ""));
            JSONObject merchant = a.api.call("POST", "/auth/register",
                    json("username", "queue_branch", "name", "合并分店", "password", "Test12345"), "");
            a.openStore(Phase2TestSupport.adminCall("GET", "/admin/api/store", null, merchant.getString("token")).getString("id"));
            await(() -> !a.loading);
            assertFalse(a.offline);
            assertEquals(0, a.cart.count());
            assertFalse(a.prefs.contains(a.scope() + ":mergeBody"));
            a.openStore("");
            await(() -> !a.loading);
            a.go(1);
            await(() -> !a.cart.pending);
            assertEquals(1, a.cart.count());
            a.loseAckAt = 2;
            click(a.root, "重试同步");
            await(() -> !a.cart.pending);
            assertEquals(original, a.attempts.get(0));
            String next = a.attempts.get(1);
            assertEquals(next, a.prefs.getString(scope + ":mergeBody", ""));
            assertNotNull(find(a.root, "本地购物车暂未同步（2 件），可核对明细后重试"));
            signOut(a);
            click(a.root, "登录");
            account(a, "13800000067", true);
            assertEquals(0, a.api.call("GET", a.api.shop + "/cart", null, "").getInt("total_qty"));
            assertEquals(next, a.prefs.getString(scope + ":mergeBody", ""));
            signOut(a);
            click(a.root, "登录");
            account(a, "13800000066", false);
            a.go(1);
            await(() -> !a.cart.pending);
            click(a.root, "重试同步");
            await(() -> !a.cart.pending);
            assertEquals(java.util.List.of(original, next, next), a.attempts);
            assertEquals(3, a.api.call("GET", a.api.shop + "/cart", null, "").getInt("total_qty"));
            assertEquals(2, a.cart.rows.get("sku_P-01_default").getInt("qty"));
            assertFalse(a.prefs.contains(scope + ":mergeBody"));
            assertFalse(a.prefs.contains(scope + ":mergeQueue"));
            assertFalse(a.prefs.contains(scope + ":cart:P-02"));
        }
    }

    @Test public void acP6MergeLostAcknowledgement() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            await(() -> !a.loading);
            click(a.root, "登录");
            account(a, "13800000061", true);
            String key = a.scope() + ":mergeBody";
            JSONArray guest = new JSONArray().put(ShoppingCart.item(a.products.get("P-01"), null, 1));
            a.prefs.edit().putString(":guest", guest.toString()).putInt(a.scope() + ":cart:P-02", 1).commit();
            class Lost extends Api {
                final java.util.List<String> bodies = new java.util.ArrayList<>();
                Lost() { super(a.bearer, "", a.api.baseUrl); }
                @Override JSONObject call(String method, String path, JSONObject body, String credential)
                        throws java.io.IOException, org.json.JSONException {
                    JSONObject result = super.call(method, path, body, credential);
                    if (path.endsWith("/cart/merge")) {
                        bodies.add(body.toString());
                        if (bodies.size() == 1) throw new java.io.IOException();
                        assertTrue(result.getBoolean("idempotent_replay"));
                        if (bodies.size() == 2) throw new Failure(503, json());
                    }
                    return result;
                }
            }
            Lost lost = new Lost();
            a.api = lost;
            a.go(1);
            await(() -> !a.cart.pending);
            String saved = a.prefs.getString(key, "");
            assertEquals(4, UUID.fromString(new JSONObject(saved).getString("merge_request_id")).version());
            click(a.root, "×");
            assertNull(find(a.root, "查看明细"));
            assertEquals(saved, a.prefs.getString(key, ""));
            assertEquals(guest.toString(), a.prefs.getString(a.scope() + ":merging", ""));
            a.go(0);
            a.restoreCart();
            a.go(1);
            await(() -> !a.cart.pending);
            assertEquals(2, a.cart.count());
            screenshot(a.root, "p6_cart_merge_recover");
            View sum = find(a.root, "合计");
            View price = find(a.root, "合计  ¥158.00");
            assertEquals(a.dp(5), price.getLeft() - sum.getRight());
            click(a.root, "查看明细");
            assertNotNull(find(a.cart.modal.getChildAt(2), "晨雾保温杯"));
            screenshot(a.root, "p6_cart_merge_detail_modal");
            click(a.root, "我知道了");
            click(a.root, "重试同步");
            await(() -> !a.cart.pending);
            assertEquals(saved, a.prefs.getString(key, ""));
            click(a.root, "重试同步");
            await(() -> !a.cart.pending);
            assertEquals(java.util.List.of(saved, saved, saved), lost.bodies);
            assertFalse(a.prefs.contains(key));
            assertFalse(a.prefs.contains(a.scope() + ":merging"));
            assertFalse(a.prefs.contains(a.scope() + ":cart:P-02"));
            assertEquals(2, a.cart.count());
        }
    }

    private static String template(String token, String name, int threshold, int discount, int quota, int days) throws Exception {
        return Phase2TestSupport.adminCall("POST", "/admin/api/stores/default/coupons",
                json("name", name, "min_spend_cents", threshold, "discount_cents", discount,
                        "total_quota", quota, "validity_type", "DAYS_AFTER_CLAIM", "valid_days", days),
                token).getJSONObject("template").getString("id");
    }

    private static void pick(MainActivity a, int resource) throws Exception {
        var bitmap = android.graphics.Bitmap.createBitmap(300, 300, android.graphics.Bitmap.Config.ARGB_8888);
        var art = a.getDrawable(resource);
        art.setBounds(0, 0, 300, 300);
        art.draw(new android.graphics.Canvas(bitmap));
        var bytes = new java.io.ByteArrayOutputStream();
        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bytes);
        var uri = android.net.Uri.parse("content://gallery/" + UUID.randomUUID());
        shadowOf(a.getContentResolver()).registerInputStream(uri, new java.io.ByteArrayInputStream(bytes.toByteArray()));
        int before = a.reviews.photos.size();
        a.onActivityResult(Reviews.PICK, MainActivity.RESULT_OK, new android.content.Intent().setData(uri));
        await(() -> !a.busy);
        assertEquals(before + 1, a.reviews.photos.size());
    }

    @Test public void acP6CouponsFavoritesAndReview() throws Exception {
        try (var controller = start()) {
            MainActivity a = controller.get();
            checkout(a, "13800000062");
            String token = Phase2TestSupport.adminLogin();
            String shop = a.api.shop;
            String premium = template(token, "松屿满减礼券", 9900, 1500, 48, 2);
            String small = template(token, "初见好礼", 5000, 500, 100, 15);
            String high = template(token, "山林茶器礼券", 19900, 3500, 40, 30);
            String limited = template(token, "限量新春礼券", 7900, 1000, 1, 10);
            var other = a.api.call("POST", Api.CUSTOMER + "/register", json("phone", "13800000063", "password", "Test12345"), "");
            new Api(other.getString("access_token"), "", a.api.baseUrl).call("POST", shop + "/coupons/" + limited + "/claim", json(), "");
            a.api.call("POST", shop + "/coupons/" + high + "/claim", json(), "");
            a.api.call("POST", shop + "/coupons/" + small + "/claim", json(), "");
            a.go(0);
            click(a.root, "领券中心");
            await(() -> !a.reading);
            assertFalse(find(a.root, "已抢光").isEnabled());
            assertFalse(find(a.root, "已领取").isEnabled());
            screenshot(a.root, "p6_coupon_center");
            click(a.root, "立即领取");
            await(() -> !a.busy && !a.reading);
            click(a.root, "我的券");
            await(() -> !a.reading);
            assertNotNull(find(a.root, "即将过期"));
            assertEquals(premium, a.customer.rows.get(0).getString("template_id"));
            screenshot(a.root, "p6_my_coupons_avail");
            click(a.root, "已过期 (0)");
            await(() -> !a.reading);
            assertNotNull(find(a.root, "去领券中心"));
            a.go(0);

            var variants = new JSONArray()
                    .put(variation("500ml", "礼盒装", 8900, 8).put("sort_order", 2).put("is_default", true))
                    .put(variation("750ml", "简装", 9900, 0).put("sort_order", 3))
                    .put(variation("350ml", "简装", 6900, 10).put("sort_order", 1));
            product("P-06", "山岚随行保温杯", "随行茶器", 18, token, variants);
            product("P-07", "松林棉麻手提袋", "日常好物", 9, token, null);
            upload(a, token, "P-06", R.drawable.cup);
            upload(a, token, "P-07", R.drawable.tote);
            upload(a, token, "P-03", R.drawable.cup);
            a.refresh();
            await(() -> !a.loading);
            click(a.root, "山岚随行保温杯");
            await(() -> a.reviews.productReviews != null);
            assertNotNull(find(a.root, "暂无买家评价，欢迎收货后分享体验"));
            click(a.root, "收藏");
            await(() -> !a.busy);
            assertNotNull(find(a.root, "已收藏"));
            for (String code : new String[]{"P-06", "P-07", "P-03"})
                a.api.call("PUT", shop + "/favorites/" + code, null, "");
            JSONObject off = json("name", "雾松茶盏", "category", "随行茶器", "price_cents", 3900, "stock_qty", 3, "status", "OFF_SHELF");
            Phase2TestSupport.adminCall("PUT", ADMIN_PRODUCTS + "P-03", off, token);
            a.go(0);
            click(a.root, "账号");
            click(a.root, "我的收藏");
            await(() -> !a.reading);
            assertEquals(3, a.customer.rows.size());
            assertNotNull(find(a.root, "商品已下架"));
            imagesReady(a);
            screenshot(a.root, "p6_favorites_list");
            click(a.root, "清理已下架");
            assertEquals("确认清理全部已下架收藏商品？", shadowOf(ShadowAlertDialog.getLatestAlertDialog()).getTitle());
            positive();
            await(() -> !a.busy && !a.reading);
            assertEquals(2, a.customer.rows.size());
            Phase2TestSupport.adminCall("PUT", ADMIN_PRODUCTS + "P-03", off.put("status", "ACTIVE"), token);
            a.api.call("DELETE", shop + "/cart/items/sku_P-01_default", null, "");
            click(a.root, "加购");
            await(() -> !a.cart.pending);
            click(a.root, "选规格");
            await(() -> a.sheet != null);
            click(a.root, "500ml");
            imagesReady(a);
            screenshot(a.root, "p6_fix_sku_sheet_order");
            View first = find(a.root, "350ml"), second = find(a.root, "500ml"), last = find(a.root, "750ml  缺货");
            assertTrue(first.getLeft() < second.getLeft() && second.getLeft() < last.getLeft());
            click(a.sheet.overlay.getChildAt(2), "加入购物车");
            await(() -> !a.cart.pending);
            assertEquals(15800, a.cart.total());
            for (int i = 0; i < 2; i++) {
                click(a.root, "取消收藏");
                await(() -> !a.busy && !a.reading);
            }
            screenshot(a.root, "p6_favorites_empty");
            a.go(1);
            await(() -> !a.cart.pending);
            click(a.root, "去结算");
            await(() -> !a.reading);
            assertEquals(1500, a.coupons.discount());
            imagesReady(a);
            screenshot(a.root, "p6_checkout_coupon");
            click(a.root, "优惠券");
            assertNotNull(find(a.root, "还差 ¥41.00 可用"));
            screenshot(a.root, "p6_coupon_sheet");
            click(a.root, "不使用优惠券");
            click(a.root, "确认使用");
            assertFalse(a.checkoutBody().has("user_coupon_id"));
            click(a.root, "优惠券");
            click(a.coupons.overlay.getChildAt(2), "初见好礼");
            click(a.root, "确认使用");
            assertEquals(500, a.coupons.discount());
            a.coupons.selected.put("discount_cents", 501);
            click(a.root, "提交订单（待支付）");
            await(() -> !a.placing && !a.reading);
            assertEquals(1500, a.coupons.discount());
            String id = a.checkoutBody().getString("user_coupon_id");
            click(a.root, "提交订单（待支付）");
            await(() -> !a.placing && !a.loading);
            assertEquals(14300, a.order.getLong("payable_cents"));
            assertEquals(id, a.order.getString("user_coupon_id"));
            click(a.root, "取消订单");
            positive();
            await(() -> !a.busy && !a.reading && !a.loading);
            assertEquals("CANCELED", a.order.getString("status"));
            JSONObject wallet = a.api.call("GET", shop + "/customer/coupons?status=AVAILABLE", null, "");
            assertEquals(3, wallet.getInt("total"));
            JSONArray lines = a.order.getJSONArray("items");
            for (int i = 0; i < lines.length(); i++)
                a.api.call("PUT", shop + "/cart/items/" + lines.getJSONObject(i).getString("sku_id"), json("qty", 1, "selected", true), "");
            a.go(1);
            await(() -> !a.cart.pending);
            click(a.root, "去结算");
            await(() -> !a.reading);
            assertEquals(id, a.checkoutBody().getString("user_coupon_id"));
            click(a.root, "提交订单（待支付）");
            await(() -> !a.placing && !a.loading);
            String number = a.order.getString("order_no");
            Phase2TestSupport.sendSignedWebhook(number, 14300);
            Phase2TestSupport.adminCall("POST", "/admin/api/stores/default/orders/" + number + "/ship",
                    json("logistics_company", "顺丰速运", "logistics_no", "SF-2027010106"), token);
            a.loadOrder(number);
            await(() -> !a.reading);
            click(a.root, "确认收货");
            positive();
            await(() -> !a.busy && !a.reading);
            assertEquals("COMPLETED", a.order.getString("status"));
            lines = a.order.getJSONArray("items");
            int idx = lines.getJSONObject(0).getString("product_code").equals("P-06") ? 0 : 1;
            ViewGroup line = (ViewGroup)find(a.root, "山岚随行保温杯").getParent().getParent();
            click(line, "去评价");
            click(a.root, "4星");
            assertNotNull(find(a.root, "比较满意"));
            click(a.root, "5星");
            pick(a, R.drawable.cup);
            pick(a, R.drawable.tote);
            pick(a, R.drawable.cup);
            assertNull(find(a.root, "添加图片"));
            click(a.root, "删除晒单图");
            assertEquals(2, a.reviews.photos.size());
            var anonymous = (android.widget.Switch)find(a.root, "切换匿名评价");
            anonymous.performClick();
            assertTrue(anonymous.isChecked());
            imagesReady(a);
            screenshot(a.root, "p6_review_compose");
            pick(a, R.drawable.cup);
            type(a.root, "评语", "握感轻巧，杯盖密封得很好。礼盒包装也很用心。");
            click(a.root, "提交评价");
            await(() -> !a.busy && !a.reading);
            assertEquals(ORDER, a.screen);
            assertNotNull(find(a.root, "已评价"));
            assertNotNull(find(a.root, "去评价"));
            imagesReady(a);
            screenshot(a.root, "p6_order_review_entry");
            String review = a.order.getJSONArray("items").getJSONObject(idx).getString("review_id");
            Phase2TestSupport.adminCall("PUT", "/admin/api/stores/default/reviews/" + review + "/reply",
                    json("reply", "谢谢你的分享，愿每次出行都有温暖相伴。"), token);
            a.go(0);
            click(a.root, "我的优惠券");
            await(() -> !a.reading);
            click(a.root, "已使用 (1)");
            await(() -> !a.reading);
            assertNotNull(find(a.root, "已使用"));
            screenshot(a.root, "p6_my_coupons_muted");
            template(token, "随行茶器新客券", 6900, 800, 30, 7);
            a.api.call("PUT", shop + "/favorites/P-06", null, "");
            a.go(0);
            a.openProduct("P-06", false);
            await(() -> a.reviews.productReviews != null && !a.coupons.offers.isEmpty());
            assertNotNull(find(a.root, "已收藏"));
            assertNotNull(find(a.root, "好评率 100%"));
            assertNotNull(find(a.root, "匿名买家"));
            assertTrue(Phase2TestSupport.containsText(a.root, "商家回复：谢谢你的分享"));
            imagesReady(a);
            a.scroll.scrollTo(0, a.dp(350));
            screenshot(a.root, "p6_detail_p6");
            click(a.root, "查看全部 ›");
            await(() -> !a.reading);
            click(a.root, "有图");
            await(() -> !a.reading);
            assertEquals(3, a.customer.rows.get(0).getJSONArray("images").length());
            assertFalse(a.customer.rows.get(0).has("customer_id"));
            imagesReady(a);
            screenshot(a.root, "p6_reviews_list");
        }
    }
}
