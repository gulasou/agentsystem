package cn.songyu.mall;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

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
    final Map<String, String> channels = new LinkedHashMap<>();
    String provider = "", recommended = "", sandboxOutcome = "SUCCEEDED";
    boolean awaitingReturn, syncing;
    int rechecks;
    String syncedAt = "", orderSyncedAt = "";
    String applyType = "";
    String applyReasonCode = "";
    String applyReasonText = "";
    String applyEvidence = "";
    String applyError = "";
    boolean focusReturnForm;

    void reset() {
        intent = payResult = logistics = afterSale = null;
        payOrderNo = payRequestId = lastPayRequestId = payOutcome = payError = "";
        channels.clear();
        provider = recommended = syncedAt = orderSyncedAt = "";
        sandboxOutcome = "SUCCEEDED";
        awaitingReturn = syncing = false;
        rechecks = 0;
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
