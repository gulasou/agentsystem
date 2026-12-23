package cn.songyu.mall;

import android.app.AlertDialog;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import org.junit.Test;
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
        for (int i = 0; i < 500 && !condition.getAsBoolean(); i++) {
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

    @Test public void browseOrderAndChat() throws Exception {
        assumeTrue("先启动隔离测试服务", "1".equals(System.getenv("MALL_INTEGRATION")));
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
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
            click(a.root, "商城");
            click(a.root, "加入购物车 晨雾保温杯");
            click(a.root, "加入购物车 林间帆布包");
            click(a.root, "购物车 2");
            assertNotNull(find(a.root, "合计  ¥158"));
            screenshot(a.root, "cart");
            click(a.root, "去结算");
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            await(() -> a.tab == 2 && !a.loading && !a.placing);
            assertTrue(a.cart.isEmpty());
            assertEquals(1, a.orders.length());
            screenshot(a.root, "orders");
            click(a.root, "问客服查物流");
            await(() -> !a.sending);
            String answer = a.messages.get(5).optString("text");
            screenshot(a.root, "chat");
            assertTrue(answer, answer.contains("待发货") && answer.contains(a.orders.getJSONObject(0).getString("number")));
            assertTrue(answer.contains("晨雾保温杯") && answer.contains("林间帆布包"));
            assertTrue(a.scroll.getScrollY() + a.scroll.getHeight() >= a.page.getHeight());
            click(a.root, "转人工");
            await(() -> !a.sending);
            click(a.root, "提交人工工单");
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            await(() -> a.ticketId != null);
            assertNotNull(find(a.root, "工单回复"));
        }
    }
}
