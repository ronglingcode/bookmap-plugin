package com.bookmap.plugin.rong.miniviteapp.core.controllers;

import com.bookmap.plugin.rong.miniviteapp.core.algorithms.RiskManager;
import com.bookmap.plugin.rong.miniviteapp.core.algorithms.EntrySizing;
import com.bookmap.plugin.rong.miniviteapp.core.algorithms.TakeProfit;
import com.bookmap.plugin.rong.miniviteapp.libraries.broker.schwab.OrderFactory;
import com.bookmap.plugin.rong.miniviteapp.models.Models;
import com.bookmap.plugin.rong.miniviteapp.core.configuration.EntryAreas;
import com.bookmap.plugin.rong.miniviteapp.models.Models.*;
import com.google.gson.JsonObject;

/** Flat equity entry slice of controllers/orderFlow.ts. */
public final class OrderFlow {
    private OrderFlow() { }
    public static Plan submitEntry(Snapshot state, JsonObject context, JsonObject definition, JsonObject action,
            boolean isLong, boolean market, double entryPrice, double stopPrice, double multiplier, int requestedCount, String method) {
        // Market orders use the executable side of the quote, including chart-digit entries.
        if (market && context.has(EntryAreas.contextKey(isLong))) {
            double quote = isLong ? state.ask : state.bid;
            if (Models.positive(quote)) entryPrice = isLong ? Math.max(entryPrice, quote) : Math.min(entryPrice, quote);
        }
        EntryAreas.check(context, EntryAreas.contextKey(isLong), entryPrice, isLong);
        long requestedShares = EntrySizing.fixedShares(method);
        double fixed = requestedShares > 0 ? requestedShares : method.isEmpty() ? Models.number(context, "fixedQuantity") : 0;
        double riskPrice = stopPrice;
        boolean selected = Models.bool(context, "selectedStopRequired");
        if (selected) Models.require(Models.positive(stopPrice) && (isLong ? stopPrice < entryPrice : stopPrice > entryPrice),
                "Stop must be below long entry / above short entry; select stop again with Z");
        String type = market ? "MARKET" : (isLong ? state.currentPrice > entryPrice : state.currentPrice < entryPrice) ? "LIMIT" : "STOP";
        double orderEntry = EntryAreas.orderPrice(context, isLong, entryPrice,
                isLong ? RiskManager.addCents(entryPrice) : RiskManager.minusCents(entryPrice));
        double orderStop = selected ? stopPrice : isLong ? RiskManager.minusCents(stopPrice) : RiskManager.addCents(stopPrice);
        int count = requestedShares > 0 ? EntrySizing.FIXED_SHARE_PARTIALS : requestedCount;
        double shares = fixed > 0 ? fixed : RiskManager.calculateTotalShares(orderEntry, riskPrice, multiplier, Models.number(context, "riskDollars"));
        double cap = Models.number(context, "maxQuantity");
        if (!(fixed > 0) && cap > 0) shares = Math.min(shares, cap);
        JsonObject walls = action.has("orderbook") ? action.getAsJsonObject("orderbook") : null;
        var targets = TakeProfit.getEntryProfitTargets(shares, orderEntry, fixed > 0 ? orderStop : riskPrice, isLong, walls, count, context);
        double total = 0; for (var element : targets) total += Models.number(element.getAsJsonObject(), "quantity");
        double buyingPower = Models.number(context, "availableBuyingPower");
        Plan plan = new Plan("wall_reversal_entry");
        Models.require(Double.isFinite(buyingPower), "buying-power sizing input missing");
        if (requestedShares == 0) {
            JsonObject allocation = Workflows.buyingPowerTargets(targets, orderEntry, buyingPower); targets = allocation.getAsJsonArray("targets"); total = allocation.get("totalQuantity").getAsDouble();
            if (allocation.get("insufficient").getAsBoolean()) plan.warnings.add("Native warning: estimated buying power insufficient after half sizing; broker will decide");
        }
        plan.requests.add(new Request("POST", null, OrderFactory.createOneEntryWithMultipleExits(state.symbol, isLong, type, total, orderEntry, targets, orderStop)));
        JsonObject basePlan = definition.getAsJsonObject("basePlan").deepCopy();
        if (!basePlan.has("planConfigs") || !basePlan.get("planConfigs").isJsonObject()) basePlan.add("planConfigs", new JsonObject());
        basePlan.getAsJsonObject("planConfigs").addProperty("sizingCount", count);
        if (!method.isEmpty()) basePlan.addProperty("entryMethod", method);
        JsonObject submit = new JsonObject(); submit.addProperty("totalQuantity", total); submit.add("profitTargets", targets);
        submit.addProperty("isSingleOrder", false); submit.addProperty("tradeBookID", Models.string(definition, "tradebookID"));
        plan.entry = new JsonObject(); plan.entry.addProperty("isLong", isLong); plan.entry.addProperty("useMarketOrder", market);
        plan.entry.addProperty("entryPrice", entryPrice); plan.entry.addProperty("stopOutPrice", stopPrice);
        plan.entry.addProperty("multiplier", multiplier); plan.entry.add("basePlan", basePlan); plan.entry.add("submitEntryResult", submit);
        return plan;
    }
}
