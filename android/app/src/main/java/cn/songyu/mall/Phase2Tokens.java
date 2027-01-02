package cn.songyu.mall;

import org.json.JSONObject;

import java.time.DateTimeException;
import java.time.OffsetDateTime;

final class Phase2Tokens {
    static final int PAID_BG = 0xffe5eee6, PAID_BORDER = 0xffc5dac9, PAID_FG = 0xff215b46, PAID_SUB = 0xff466357;
    static final int SHIPPED_BG = 0xffe7f1f6, SHIPPED_BORDER = 0xffbdd7e5, SHIPPED_FG = 0xff1d5a7a, SHIPPED_SUB = 0xff395c70;
    static final int DONE_BG = 0xffe5f3eb, DONE_BORDER = 0xffbfe0cd, DONE_FG = 0xff1f6e4a, DONE_SUB = 0xff3a614d;
    static final int AS_BG = 0xfff4eef6, AS_BORDER = 0xffdccce0, AS_FG = 0xff6b3e75, AS_SUB = 0xff5f4a64;
    static final int REFUND_BG = 0xffecefe9, REFUND_BORDER = 0xffd4dbd4, REFUND_FG = 0xff475852, REFUND_SUB = 0xff61716a;
    static final int CANCEL_BG = 0xfff2f1ec, CANCEL_BORDER = 0xffe2e5e0, CANCEL_FG = 0xff61716a;
    static final int HOLD_BG = 0xfffdf3e3, HOLD_BORDER = 0xffe5b974, HOLD_FG = 0xff9a5b13, HOLD_SUB = 0xff7a4b14;
    static final int FAIL_BG = 0xfffbece9, FAIL_BORDER = 0xffefc6bf, FAIL_FG = 0xffb63b2e, FAIL_SUB = 0xff8c3b32;
    static final int SANDBOX_BG = 0xffeef2f5, SANDBOX_BORDER = 0xffc7d4df, SANDBOX_FG = 0xff3a576b;
    static final int READONLY_BG = 0xfff7f7f4, READONLY_BORDER = 0xffe2e5e0;
    static final int GHOST_BORDER = 0xffc8d4cc, DANGER_BORDER = 0xffefc6bf;
    static final int TIMELINE_LINE = 0xffe2e5e0, TIMELINE_DOT = 0xffc6cec8, TIMELINE_IDLE = 0xff8e9a95;

    static final String[] REASON_CODES = {
            "BUYER_MIND_CHANGED", "DAMAGED", "WRONG_ITEM", "NOT_SHIPPED_TIMEOUT", "OTHER"
    };
    static final String[] REASON_LABELS = {
            "不想要了 / 拍错了", "商品破损或质量问题", "发错货 / 漏发", "长时间未发货", "其他原因"
    };

    static String reasonLabel(String code) {
        for (int i = 0; i < REASON_CODES.length; i++) {
            if (REASON_CODES[i].equals(code)) return REASON_LABELS[i];
        }
        return "其他原因";
    }

    static String errorMessage(Api.Failure failure) {
        NetworkIssue issue = NetworkIssue.from(failure);
        if (issue != null) return issue.title;
        return errorMessage(failure == null ? "" : failure.code, failure == null ? "" : failure.getMessage());
    }

    static String errorMessage(String code, String fallback) {
        if (code != null) switch (code) {
            case "COUPON_CLAIM_LIMIT_REACHED": return "已达每人限领张数";
            case "COUPON_OUT_OF_STOCK": return "该优惠券已领完";
            case "COUPON_NOT_AVAILABLE": case "COUPON_EXPIRED": return "优惠券已失效或不可用，请重新选择";
            case "COUPON_THRESHOLD_NOT_MET": return "当前金额未达用券门槛";
            case "COUPON_DISCOUNT_CHANGED": return "优惠金额已变动，请重新确认";
            case "ORDER_NOT_REVIEWABLE": return "当前订单暂不能评价";
            case "REVIEW_WINDOW_EXPIRED": return "已超过评价期限";
            case "REVIEW_ALREADY_SUBMITTED": return "该商品已评价，请勿重复提交";
            case "REVIEW_IMAGE_IN_USE": return "图片已使用，请重新添加";
            case "REVIEW_IMAGE_LIMIT_EXCEEDED": return "晒单图片过多，请减少图片后重试";
            case "INVALID_IMAGE_FORMAT": return "图片格式不支持，请选择静态照片";
            case "IMAGE_TOO_LARGE": return "图片太大，请选择较小的图片";
            case "PROVIDER_NOT_IMPLEMENTED": return "该服务通道尚未开通，请联系客服";
            case "INVALID_CREDENTIALS": return "手机号或密码错误";
            case "PHONE_ALREADY_REGISTERED": return "该手机号已注册";
            case "ORDER_PAYMENT_EXPIRED": return "订单已超过 30 分钟支付时限，已自动取消并释放库存";
            case "AFTER_SALE_WINDOW_EXPIRED": return "交易已完成，已超过收货后 7 天售后申请期";
            case "AFTER_SALE_ALREADY_OPEN": return "该订单已有进行中的售后申请，请勿重复提交";
            case "AFTER_SALE_NOT_ALLOWED": return "当前订单状态不支持申请此类售后";
            case "ORDER_IN_AFTER_SALE": return "订单售后处理中，当前无法执行此操作";
            case "REFUND_ALREADY_PROCESSED": return "退款已处理完成，请勿重复操作";
            case "REFUND_AMOUNT_EXCEEDED": return "退款金额超出订单可退上限";
            case "INVALID_LOGISTICS_INFO": return "请填写 2–40 字快递公司及 6–40 位字母、数字或连字符运单号";
            case "SANDBOX_DISABLED": return BuildConfig.DEBUG ? "当前环境未开启沙箱模拟支付" : "当前支付方式不可用";
            case "PAYMENT_AMOUNT_MISMATCH": return "实付金额与订单金额不一致，已记录异常挂账，请联系客服";
            case "PAYMENT_CALLBACK_CONFLICT": return "支付回调记录冲突，请刷新订单确认状态";
            case "PAYMENT_CONFIG_MISSING": return "支付验签服务暂未配置，请稍后再试";
            case "FORBIDDEN_CROSS_USER": return "无权操作他人订单或售后单";
            case "INVALID_STATUS_TRANSITION": return "当前状态暂不支持此操作，请刷新后重试";
            case "DUPLICATE_REQUEST_CONFLICT": return "请求信息已变更，请刷新后重新发起";
            default: break;
        }
        if (fallback != null && fallback.matches("[一-龥0-9，。！、：；（）…· –-]+") && fallback.matches(".*[一-龥].*")) return fallback;
        return "操作失败，请稍后重试";
    }

    static String str(JSONObject obj, String key) {
        return obj == null || obj.isNull(key) ? "" : obj.optString(key);
    }

    static boolean isAfterSaleWindowExpired(JSONObject order, long nowMs) {
        if (order == null || !"COMPLETED".equals(str(order, "status"))) return false;
        if (order.optBoolean("after_sale_window_expired")) return true;
        String deadline = str(order, "after_sale_deadline_at");
        if (deadline.isEmpty()) return true;
        try {
            return OffsetDateTime.parse(deadline).toInstant().toEpochMilli() < nowMs;
        } catch (DateTimeException e) {
            return true;
        }
    }

    static String latePaymentStatus(JSONObject order) {
        JSONObject lp = order == null ? null : order.optJSONObject("late_payment");
        return str(lp, "status");
    }

    static long latePaymentCents(JSONObject order) {
        JSONObject lp = order == null ? null : order.optJSONObject("late_payment");
        return lp == null ? 0 : lp.optLong("paid_cents");
    }

    static String afterSaleStatus(JSONObject order) {
        JSONObject as = order == null ? null : order.optJSONObject("after_sale");
        return str(as, "status");
    }

    static String autoConfirmRemaining(String deadlineUtc, long nowMs) {
        if (deadlineUtc == null || deadlineUtc.isEmpty()) return "7 天 0 小时";
        try {
            long diffMs = Math.max(0, OffsetDateTime.parse(deadlineUtc).toInstant().toEpochMilli() - nowMs);
            long hours = diffMs / 3_600_000L;
            long days = hours / 24L;
            long remHours = hours % 24L;
            if (days == 0 && remHours == 0) return "不足 1 小时";
            return days + " 天 " + remHours + " 小时";
        } catch (DateTimeException e) {
            return "7 天 0 小时";
        }
    }

    static int[] statusColors(String state, String asStatus) {
        if ("PENDING_PAYMENT".equals(state)) return new int[]{MainActivity.AMBER, 0xfff0d5a8, MainActivity.WARN};
        if ("PAID".equals(state)) return new int[]{PAID_BG, PAID_BORDER, PAID_FG};
        if ("SHIPPED".equals(state)) return new int[]{SHIPPED_BG, SHIPPED_BORDER, SHIPPED_FG};
        if ("COMPLETED".equals(state)) return new int[]{DONE_BG, DONE_BORDER, DONE_FG};
        if ("REFUNDED".equals(state)) return new int[]{REFUND_BG, REFUND_BORDER, REFUND_FG};
        if ("CANCELED".equals(state)) return new int[]{CANCEL_BG, CANCEL_BORDER, CANCEL_FG};
        if ("AFTER_SALE_OPEN".equals(state)) {
            if ("AWAITING_RETURN_SHIPMENT".equals(asStatus)) return new int[]{MainActivity.AMBER, 0xfff0d5a8, MainActivity.WARN};
            if ("RETURN_IN_TRANSIT".equals(asStatus) || "RETURN_RECEIVED".equals(asStatus) || "REFUNDING".equals(asStatus))
                return new int[]{SHIPPED_BG, SHIPPED_BORDER, SHIPPED_FG};
            if ("REFUND_FAILED".equals(asStatus)) return new int[]{FAIL_BG, FAIL_BORDER, FAIL_FG};
            return new int[]{AS_BG, AS_BORDER, AS_FG};
        }
        return new int[]{MainActivity.LIGHT, PAID_BORDER, MainActivity.GREEN};
    }

    static String afterSaleStatusTitle(String status) {
        if (status == null) return "售后中";
        return switch (status) {
            case "REQUESTED" -> "售后中";
            case "AWAITING_RETURN_SHIPMENT" -> "待寄回";
            case "RETURN_IN_TRANSIT" -> "退货寄回中";
            case "RETURN_RECEIVED", "REFUNDING" -> "退款处理中";
            case "REFUND_FAILED" -> "退款待重试";
            case "REFUNDED" -> "已退款";
            case "REJECTED" -> "已驳回";
            case "CANCELED" -> "已撤回";
            default -> "售后中";
        };
    }
}
