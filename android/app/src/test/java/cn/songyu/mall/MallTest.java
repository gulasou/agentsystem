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
            assertNotNull(find(a.root, "去支付（即将开放）"));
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
}
