package cn.songyu.mall;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;

import org.json.JSONObject;

interface PaymentChannelLauncher {
    enum Result { LAUNCHED, NO_APP, CANCELED, FAILED }

    Result launch(Activity activity, String provider, JSONObject params);

    static Result launchApp(Activity activity, String provider, JSONObject params) {
        boolean wechat = "WECHAT_PAY".equals(provider);
        if (!wechat && !"ALIPAY".equals(provider)) return Result.FAILED;
        Uri uri = Uri.parse(params.optString("scheme_url"));
        if (!(wechat ? "weixin" : "alipays").equals(uri.getScheme())) return Result.FAILED;
        Intent intent = new Intent(Intent.ACTION_VIEW, uri)
                .setPackage(wechat ? "com.tencent.mm" : "com.eg.android.AlipayGphone");
        try {
            if (intent.resolveActivity(activity.getPackageManager()) == null) return Result.NO_APP;
            activity.startActivity(intent);
            return Result.LAUNCHED;
        } catch (ActivityNotFoundException e) {
            return Result.NO_APP;
        } catch (SecurityException e) {
            return Result.FAILED;
        }
    }
}
