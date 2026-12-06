package com.bookmap.plugin.rong.miniviteapp.core.controllers;

import com.bookmap.plugin.rong.miniviteapp.models.Models;
import com.bookmap.plugin.rong.miniviteapp.models.Models.*;
import com.google.gson.*;
import static com.bookmap.plugin.rong.miniviteapp.models.DomainJson.*;

/** Additional manual/periodic workflows. Decisions mirror TS core, requests remain explicit. */
public final class WorkflowHandler {
    private WorkflowHandler() { }
    public static boolean supports(String key) { return key.equals("RefreshEntryStop"); }
    public static Plan handle(Snapshot state, String key, boolean shift) {
        Models.require(supports(key), "unsupported native workflow: " + key);
        Models.require(state.entryContext != null, "workflow inputs unavailable");
        Models.require(state.entries.size() == 1 && state.pairs.isEmpty(), "pending entry changed before refresh");
        Order existing = state.entries.get(0); boolean isLong = existing.isBuy; double stop = number(state.entryContext, isLong ? "lowOfDay" : "highOfDay");
        Models.require(Models.positive(stop) && (isLong ? stop < existing.exitStopPrice : stop > existing.exitStopPrice), "pending stop does not need widening");
        JsonObject saved = object(state.entryContext, isLong ? "longTrade" : "shortTrade");
        Models.require(bool(saved, "hasValue"), "pending entry has no captured trading state");
        JsonObject definition = new JsonObject(); definition.addProperty("tradebookID", string(object(saved, "submitEntryResult"), "tradeBookID")); definition.add("basePlan", object(saved, "plan"));
        double entry = isLong ? Math.max(existing.price, state.ask) : Math.min(existing.price, state.bid);
        Models.require(Models.positive(entry), "invalid pending replacement prices");
        int count = (int) number(object(object(saved, "plan"), "planConfigs"), "sizingCount");
        if (count <= 0) count = state.batchCount;
        Plan sized = OrderFlow.submitEntry(state, state.entryContext, definition, new JsonObject(), isLong, false, entry, stop, number(saved, "sizeMultipler"), count, string(object(saved, "plan"), "entryMethod"));
        Plan plan = new Plan("refresh_pending_entry"); plan.entry = sized.entry; plan.warnings.addAll(sized.warnings); plan.requests.add(new Request("PUT", existing, sized.requests.get(0).body)); return plan;
    }
}
