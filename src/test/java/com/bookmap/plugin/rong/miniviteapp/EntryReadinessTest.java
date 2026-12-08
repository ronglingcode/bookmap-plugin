package com.bookmap.plugin.rong.miniviteapp;

import com.bookmap.plugin.rong.miniviteapp.core.controllers.EntryReadiness;
import com.google.gson.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EntryReadinessTest {
    private JsonObject json(String text) { return JsonParser.parseString(text).getAsJsonObject(); }
    private JsonObject plan() { return json("{\"symbol\":\"META\",\"long\":{\"enabled\":true,\"entryAreas\":[{\"low\":600,\"high\":650}]},\"short\":{\"enabled\":true,\"entryAreas\":[{\"low\":600,\"high\":650}]},\"rangeBoundReversalPlan\":{\"previousConsolidationArea\":{\"low\":600,\"high\":650}}}"); }
    private JsonObject ready() { return json("{\"runtimeReady\":true,\"marketReady\":true,\"liquidityScale\":1,\"dailyMaxLoss\":4000,\"realizedPnl\":0}"); }

    @Test void surfacesEveryStandingBlockBeforeAnOrderAndKeepsLocksDirectionSpecific() {
        JsonObject context = ready();
        context.addProperty("startupBlockReason", "previous consolidation breakout");
        context.addProperty("realizedPnl", -4000); context.addProperty("liquidityScale", 0);
        context.addProperty("longTargetLockout", true);
        JsonObject result = EntryReadiness.evaluate(plan(), context);
        assertEquals(3, result.getAsJsonArray("common").size());
        assertTrue(result.getAsJsonArray("common").get(0).getAsString().contains("previous consolidation breakout"));
        assertEquals(1, result.getAsJsonArray("long").size());
        assertTrue(result.getAsJsonArray("short").isEmpty());
        context.remove("startupBlockReason"); context.addProperty("realizedPnl", 0);
        context.addProperty("liquidityScale", 1); context.addProperty("longTargetLockout", false);
        result = EntryReadiness.evaluate(plan(), context);
        for (String field : new String[]{"common", "long", "short"}) assertTrue(result.getAsJsonArray(field).isEmpty());
    }

    @Test void distinguishesMissingAreasDisabledDirectionAndUnavailableRuntime() {
        JsonObject plan = plan(); plan.getAsJsonObject("long").remove("entryAreas");
        plan.getAsJsonObject("short").addProperty("enabled", false);
        JsonObject result = EntryReadiness.evaluate(plan, ready());
        assertEquals("No entry areas configured", result.getAsJsonArray("long").get(0).getAsString());
        assertEquals("No enabled short entry tradebook", result.getAsJsonArray("short").get(0).getAsString());
        result = EntryReadiness.evaluate(null, new JsonObject());
        assertEquals(2, result.getAsJsonArray("common").size());
    }

    @Test void normalAddRiskBudgetMatchesThePointOneRBoundary() {
        JsonObject context = ready(); context.addProperty("netQuantity", 100);
        context.addProperty("riskDollars", 1000); context.addProperty("maxRiskMultipleWithExistingPosition", 1.2);
        context.addProperty("positionRiskAvailable", true); context.addProperty("positionRisk", 1100);
        assertTrue(EntryReadiness.evaluate(plan(), context).getAsJsonArray("long").isEmpty());
        context.addProperty("positionRisk", 1101);
        JsonObject result = EntryReadiness.evaluate(plan(), context);
        assertEquals(1, result.getAsJsonArray("long").size());
        assertTrue(result.getAsJsonArray("short").isEmpty());
    }

    @Test void candidatePriceTargetAndStopChecksAreNamedForTheirAction() {
        JsonObject context = ready(); context.addProperty("currentPrice", 660);
        context.addProperty("ask", 660.1); context.addProperty("bid", 660);
        context.addProperty("highOfDay", 665); context.addProperty("lowOfDay", 630);
        context.addProperty("selectedStopReady", true); context.addProperty("selectedStopPrice", 661);
        JsonObject plan = plan();
        plan.getAsJsonObject("long").add("finalTargets", JsonParser.parseString("[{\"partialCount\":2,\"level\":650}]"));
        JsonObject result = EntryReadiness.evaluate(plan, context);
        String checks = result.getAsJsonArray("checks").toString();
        assertTrue(checks.contains("long market now: long entry price"));
        assertTrue(checks.contains("selected stop is on the wrong side"));
        assertTrue(checks.contains("planned target 650.0 is behind"));
        assertTrue(result.getAsJsonArray("long").isEmpty(), "Market-only failures must not be mislabeled as all-long-entry prohibitions");
    }
}
