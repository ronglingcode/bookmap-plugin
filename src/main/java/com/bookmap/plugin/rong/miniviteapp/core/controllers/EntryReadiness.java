package com.bookmap.plugin.rong.miniviteapp.core.controllers;

import com.bookmap.plugin.rong.miniviteapp.core.configuration.EntryAreas;
import com.bookmap.plugin.rong.miniviteapp.core.configuration.TradingConfig;
import com.bookmap.plugin.rong.miniviteapp.core.algorithms.EntrySizing;
import com.google.gson.*;
import static com.bookmap.plugin.rong.miniviteapp.models.DomainJson.*;

/** Read-only standing blockers for normal entries; never claims an order will be accepted. */
public final class EntryReadiness {
    private EntryReadiness() { }

    public static JsonObject evaluate(JsonObject plan, JsonObject context) {
        JsonObject result = new JsonObject();
        JsonArray common = new JsonArray(); result.add("common", common);
        JsonArray checks = new JsonArray(); result.add("checks", checks);
        if (!bool(context, "runtimeReady")) common.add("Broker account / native runtime not ready");
        if (!string(context, "runtimeProblem").isEmpty()) common.add(string(context, "runtimeProblem"));
        if (!string(context, "configurationWarning").isEmpty()) checks.add(string(context, "configurationWarning"));
        if (bool(context, "extendedControls")) common.add("Use the separate extended-hours limit controls");
        if (plan == null) common.add("No valid selected trading plan");
        if (plan == null && !string(context, "planProblem").isEmpty()) common.add(string(context, "planProblem"));
        String startup = string(context, "startupBlockReason");
        if (!startup.isEmpty()) common.add(startup);
        double pnl = number(context, "realizedPnl"), loss = number(context, "dailyMaxLoss");
        if (pnl < 0 && -pnl >= loss) common.add("Daily max loss reached: realized P&L " + pnl + ", limit " + loss);
        if (bool(context, "marketReady") && number(context, "liquidityScale") == 0)
            common.add("Regular-session minute volume / dollar gate not met (separate from Bookmap fills)");
        boolean stopReady = bool(context, "selectedStopReady");
        if (!stopReady) checks.add("Z-based entries: select a fresh stop for this symbol (hover + Z, valid 30 seconds, one opening). Flat chart digits select their own hovered stop.");
        if (bool(context, "chartEntryCutoff")) checks.add("Chart B/S entry hotkeys are disabled from 10:00 ET; use entry buttons.");
        for (String side : new String[]{"long", "short"}) {
            JsonArray reasons = new JsonArray(); result.add(side, reasons);
            if (bool(context, side + "TargetLockout")) reasons.add("Target Override locks this direction for the Eastern trading day");
            double net = number(context, "netQuantity");
            if (net != 0 && (net > 0) == side.equals("long")) {
                if (!bool(context, "positionRiskAvailable")) reasons.add("Existing-position risk inputs unavailable");
                else if (number(context, "riskDollars") <= 0 || number(context, "maxRiskMultipleWithExistingPosition") <= 0)
                    reasons.add("Existing-position sizing inputs unavailable");
                else if (number(context, "maxRiskMultipleWithExistingPosition") * number(context, "riskDollars")
                        - number(context, "positionRisk") + 1e-12 * number(context, "riskDollars") < .1 * number(context, "riskDollars"))
                    reasons.add("Existing position leaves less than 0.1R of normal-entry risk budget");
            }
            if (plan == null) continue;
            int definitions = 0;
            for (JsonElement item : TradingConfig.createTradebookDefinitions(plan))
                if (bool(item.getAsJsonObject(), "isLong") == side.equals("long")) definitions++;
            boolean enabled = definitions > 0;
            if (definitions > 1) checks.add(side + " flat digit / generic directional entry: multiple tradebooks configured; use the intended entry button.");
            if (!enabled) reasons.add("No enabled " + side + " entry tradebook");
            JsonObject direction = object(plan, side);
            JsonElement areas = direction.has("entryAreas") ? direction.get("entryAreas") : new JsonArray();
            String error = EntryAreas.validationError(areas);
            if (!error.isEmpty()) reasons.add("Invalid entry areas: " + error);
            else if (areas.getAsJsonArray().isEmpty()) reasons.add("No entry areas configured");
            else if (enabled) {
                boolean isLong = side.equals("long");
                double current = number(context, "currentPrice"), quote = number(context, isLong ? "ask" : "bid");
                double marketEntry = quote > 0 ? isLong ? Math.max(current, quote) : current > 0 ? Math.min(current, quote) : quote : current;
                double breakout = number(context, "customEntryPrice");
                if (breakout <= 0) breakout = number(context, isLong ? "highOfDay" : "lowOfDay");
                if (quote > 0 && breakout > 0) breakout = isLong ? Math.max(breakout, quote) : Math.min(breakout, quote);
                if (context.has("currentPrice")) {
                    candidate(checks, direction, context, isLong, marketEntry, side + " market now", stopReady);
                    candidate(checks, direction, context, isLong, breakout, side + " breakout now", stopReady);
                }
            }
        }
        if (context.has("bid") && !(number(context, "bid") > 0 && number(context, "ask") > number(context, "bid")))
            checks.add("Flat chart-digit entries: valid bid < ask required.");
        if (plan != null && EntrySizing.entryMethods(array(plan, "fixedShares")).size() == EntrySizing.RISK_METHODS.size())
            checks.add("Flat chart digits: no fixed-share buttons configured; use risk buttons.");
        if (number(context, "pendingEntryCount") > 0) checks.add("Flat chart digits: cancel the pending entry before using a share-entry hotkey.");
        if (context.has("netQuantity") && number(context, "netQuantity") != 0) {
            if (bool(context, "partialGateActive")) {
                if (bool(context, "needsStopTighten")) checks.add("Add Partial: tighten the required stops before adding.");
                if (!bool(context, "pendingRiskAvailable")) checks.add("Add Partial: pending-entry risk inputs unavailable.");
                if (pnl - number(context, "positionRisk") < -loss || pnl <= -loss)
                    checks.add("Add Partial: realized P&L plus existing risk exhausts the daily-loss budget.");
            }
            if (!bool(context, "swapInputsReady")) checks.add("Swap: captured base plan / sizing / day range not ready.");
        }
        return result;
    }

    private static void candidate(JsonArray checks, JsonObject direction, JsonObject context, boolean isLong,
            double price, String label, boolean stopReady) {
        if (!(price > 0)) { checks.add(label + ": entry price / day level unavailable."); return; }
        try { EntryAreas.check(direction, "entryAreas", price, isLong); }
        catch (IllegalArgumentException error) { checks.add(label + ": " + error.getMessage()); }
        if (stopReady && (isLong ? number(context, "selectedStopPrice") >= price : number(context, "selectedStopPrice") <= price))
            checks.add(label + ": selected stop is on the wrong side of entry.");
        for (JsonElement item : array(direction, "finalTargets")) {
            double target = number(item.getAsJsonObject(), "level");
            if (isLong ? target <= price : target >= price) checks.add(label + ": planned target " + target + " is behind / at entry.");
        }
    }

    /** Future action-dependent checks are disclosed at load, never presented as guaranteed passes. */
    public static String remainingChecks() {
        return "Depending on the action, submission checks the requested entry area, fresh same-symbol stop and stop side, valid prices/units/method/quantity, "
                + "risk and buying-power inputs, profitable targets and protective brackets (ten shares minimum when reserving ten partials), "
                + "consistent position/order sides and quantities, liquidity/retest/direction locks, broker reconciliation and account refresh. "
                + "Adds also check captured partial size/target, pending risk, daily/52% position-risk budgets and stop tightening where applicable. "
                + "Swap needs a position, captured base plan, day range and sizing; its pending-entry branch needs two exit pairs. "
                + "Extended-hours limits require enabled manual mode in 07:00–09:28 or 16:00–20:00 ET, valid shares/price/offset/quotes, "
                + "compatible working orders, confirmed cancellation and no triggered local stop or unresolved broker outcome; reserved-target restrictions apply. "
                + "Chart keys also require enabled keyboard events, chart hover/focus and configured unambiguous methods; B/S stops at 10:00 ET. "
                + "Queued actions may expire or be superseded by cancel/flatten. Queue/worker capacity, authentication, network and broker rejection "
                + "are checked when used and cannot be predicted at load. Protected exits/adjustments retain their target and quantity restrictions.";
    }
}
