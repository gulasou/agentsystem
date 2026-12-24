package cn.songyu.mall;

import org.json.JSONObject;

final class Phase2State {
    JSONObject intent;
    JSONObject payResult;
    JSONObject logistics;
    JSONObject afterSale;
    String payOrderNo = "";
    String payRequestId = "";
    String lastPayRequestId = "";
    String payOutcome = "";
    String payError = "";
    int payChannel = 0; // 0=SUCCEEDED, 1=FAILED, 2=PENDING(hold)
    String applyType = "";
    String applyReasonCode = "";
    String applyReasonText = "";
    String applyEvidence = "";
    String applyError = "";
    boolean focusReturnForm;

    void reset() {
        intent = payResult = logistics = afterSale = null;
        payOrderNo = payRequestId = lastPayRequestId = payOutcome = payError = "";
        payChannel = 0;
        applyType = applyReasonCode = applyReasonText = applyEvidence = applyError = "";
        focusReturnForm = false;
    }

    void resetApply(String lockedType) {
        applyType = lockedType;
        applyReasonCode = "";
        applyReasonText = "";
        applyEvidence = "";
        applyError = "";
    }
}
