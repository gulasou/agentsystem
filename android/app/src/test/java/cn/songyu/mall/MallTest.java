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
        try (var out = new java.io.FileOutputStream("build/" + name + ".png")) {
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

    private static org.robolectric.android.controller.ActivityController<MainActivity> start() {
        String port = System.getenv("MALL_PORT");
        assumeTrue("请用 android/check.py 运行隔离联调", "1".equals(System.getenv("MALL_INTEGRATION")) && port != null);
        Api.host = "http://127.0.0.1:" + Integer.parseInt(port);
        return Robolectric.buildActivity(MainActivity.class).setup();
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
        await(() -> a.user != null && !a.reading && !a.loading);
    }

    private static void checkout(MainActivity a, String phone) throws Exception {
        await(() -> !a.loading);
        assertFalse(a.offline);
        click(a.root, "加入购物车 晨雾保温杯");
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
            assertEquals(Integer.valueOf(1), a.cart.get("P-01"));
            assertEquals(before, a.checkoutBody().getString("client_request_id"));
            a.change("P-01", 2);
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
            assertEquals(11, a.products.size());
            assertNotNull(find(a.root, "仅剩 3 件"));
            assertNotNull(find(a.root, "暂无商品图"));
            assertNotNull(find(a.root, "已售罄"));
            assertFalse(find(a.root, "加入购物车 测试商品11").isEnabled());
            click(a.root, "测试商品11");
            assertFalse(find(a.root, "暂时缺货").isEnabled());
            screenshot(a.root, "sold-out");
            a.onBackPressed();
            checkout(a, "13800000002");
            String key = a.checkoutBody().getString("client_request_id");
            a.products.get("P-01").put("price_cents", 7001);
            a.render();
            click(a.root, "提交订单（待支付）");
            await(() -> !a.placing);
            assertEquals("商品价格已更新", shadowOf(ShadowAlertDialog.getLatestAlertDialog()).getTitle());
            assertEquals(8900, a.price("P-01"));
            assertNotNull(find(a.root, "¥89.00"));
            assertEquals(key, a.checkoutBody().getString("client_request_id"));
            positive();
            a.change("P-01", 99);
            a.products.get("P-01").put("stock_qty", 99);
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
            assertTrue(a.cart.isEmpty());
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

    // Hold the response open past Api's read timeout, optionally before forwarding the POST.
    private static JSONObject submit(MainActivity a, int expected, boolean timeout) throws Exception {
        String host = Api.host;
        try (ServerSocket proxy = new ServerSocket()) {
            proxy.bind(new InetSocketAddress("127.0.0.1", 0));
            proxy.setSoTimeout(4000);
            Api.host = "http://127.0.0.1:" + proxy.getLocalPort();
            long start = System.nanoTime();
            click(a.root, "提交订单（待支付）");
            try (var socket = proxy.accept()) {
                Api.host = host;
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
        } finally { Api.host = host; }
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
            assertTrue(a.addresses.isEmpty() && a.cart.isEmpty());
            assertFalse(a.prefs.contains("session"));
            assertFalse(a.prefs.getAll().toString().contains("松屿路"));
            assertFalse(a.prefs.getAll().toString().contains(phone));
            assertFalse(a.prefs.getAll().toString().contains("林知夏"));
            click(a.root, "登录");
            account(a, phone, false);
            click(a.root, "购物车 1");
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
            var conn = (HttpURLConnection) new URL(Api.host + "/admin/api/store").openConnection();
            conn.setRequestProperty("X-Agent-Token", merchant.getString("token"));
            try (var in = conn.getInputStream()) {
                a.openStore(new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getString("id"));
            } finally { conn.disconnect(); }
            await(() -> !a.loading);
            assertFalse(a.offline);
            assertTrue(a.cart.isEmpty());
            assertEquals("", a.addressId);
            assertNull(a.selected);
            // Compare identical inputs without publishing a product in the empty branch.
            a.products.put("P-01", product);
            a.change("P-01", 1);
            a.selectAddress(address);
            assertNotEquals(original, a.checkoutBody().getString("client_request_id"));
            a.openStore("");
            await(() -> !a.loading);
            assertEquals(Integer.valueOf(1), a.cart.get("P-01"));
            assertEquals(address.getString("id"), a.addressId);
            a.selectAddress(address);
            a.change("P-01", 1);
            assertEquals(original, a.checkoutBody().getString("client_request_id"));
            a.change("P-01", 0);
            a.change("P-02", 1);
            String replaced = a.checkoutBody().getString("client_request_id");
            assertNotEquals(original, replaced);
            a.change("P-02", 2);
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
            assertTrue(restored.cart.isEmpty());
            click(restored.root, "登录");
            account(restored, "13800000008", true);
            assertTrue(restored.cart.isEmpty());
            click(restored.root, "订单");
            await(() -> !restored.reading);
            assertEquals(0, restored.orders.length());
            click(restored.root, "账号");
            click(restored.root, "收货地址管理");
            await(() -> !restored.reading);
            assertTrue(restored.addresses.isEmpty());
            assertEquals("", restored.addressId);
            restored.change("P-01", 1);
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
            click(a.root, "加入购物车 林间帆布包");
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

    private static void checkoutP2(MainActivity a, String phone) throws Exception {
        await(() -> !a.loading);
        assertFalse(a.offline);
        click(a.root, "加入购物车 林间帆布包");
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
            click(a.root, "立即支付");
            assertEquals(CashierScreens.CASHIER, a.screen);
            assertNotNull(find(a.root, "沙箱演示"));
            Phase2TestSupport.screenshotP2(a.root, "p2_cashier");

            // Simulate payment failure first -> then retry MUST use a new client_request_id
            click(a.root, "沙箱模拟失败通道");
            click(a.root, "确认支付 ¥69.00");
            String firstReqId = a.p2.lastPayRequestId;
            await(() -> !a.busy && CashierScreens.PAY_RESULT.equals(a.screen));
            assertEquals("FAILED", a.p2.payOutcome);
            assertNotNull(find(a.root, "支付未完成"));
            Phase2TestSupport.screenshotP2(a.root, "p2_pay_failed");

            // Retry payment -> succeed
            click(a.root, "重新支付");
            assertEquals(CashierScreens.CASHIER, a.screen);
            click(a.root, "确认支付 ¥69.00");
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
            click(a.root, "立即支付");
            click(a.root, "确认支付 ¥69.00");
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
            click(a.root, "立即支付");
            click(a.root, "确认支付 ¥69.00");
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
            Phase2TestSupport.screenshotP2(a.root, "p2_after_sale_apply");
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
            assertFalse(find(a.root, "订单已超时").isEnabled());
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
            click(a.root, "购物车 1");
            click(a.root, "去结算");
            await(() -> !a.reading && CHECKOUT.equals(a.screen));
            click(a.root, "提交订单（待支付）");
            await(() -> !a.placing && !a.loading && ORDER.equals(a.screen));
            String rejOrderNo = a.order.getString("order_no");
            click(a.root, "立即支付");
            click(a.root, "确认支付 ¥69.00");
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
}
