package com.bookmap.plugin.rong.miniviteapp;

import com.bookmap.plugin.rong.miniviteapp.core.controllers.EntryHandler;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.EntryRulesChecker;
import com.bookmap.plugin.rong.miniviteapp.core.marketdata.StartupEligibility;
import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import com.bookmap.plugin.rong.miniviteapp.models.Models.Snapshot;
import com.google.gson.JsonParser;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EntryExecutionPlanTest {
    @Test void oneRiskUnitIsOneThousandDollars() {
        assertEquals(1000, com.bookmap.plugin.rong.miniviteapp.core.controllers.ExecutionInputs.defaultPolicy().get("riskDollars").getAsInt());
    }
    @Test void symbolShareOptionsReachExecutionInputs() {
        var fixtures = JsonParser.parseReader(new InputStreamReader(getClass().getResourceAsStream("/state-fixtures.json"), StandardCharsets.UTF_8)).getAsJsonArray();
        for (var item : fixtures) {
            var fixture = item.getAsJsonObject();
            if (!fixture.get("kind").getAsString().equals("inputs")) continue;
            var args = fixture.getAsJsonArray("args").deepCopy();
            args.get(1).getAsJsonObject().add("fixedShares", JsonParser.parseString("[100,50]"));
            var state = new com.bookmap.plugin.rong.miniviteapp.core.state.TradeState("2026-10-01", 25000, args.get(10).getAsLong() - 1000, args.get(6).isJsonNull() ? null : args.get(6).getAsJsonObject());
            var snapshot = com.bookmap.plugin.rong.miniviteapp.core.controllers.ExecutionInputs.create(args.get(0).getAsString(), args.get(1).getAsJsonObject(), args.get(2).getAsJsonObject(), args.get(3).getAsJsonObject(), args.get(4).getAsJsonObject(), args.get(5).getAsJsonObject(), state, args.get(7).getAsJsonArray(), args.get(8).getAsJsonObject(), args.get(9).getAsJsonObject(), args.get(10).getAsLong(), args.get(11).getAsLong(), args.get(12).getAsJsonObject());
            assertEquals(JsonParser.parseString("[100,50]"), snapshot.getAsJsonObject("entryContext").get("fixedShares"));
            args.get(1).getAsJsonObject().getAsJsonArray("fixedShares").add(200);
            assertEquals(JsonParser.parseString("[100,50]"), snapshot.getAsJsonObject("entryContext").get("fixedShares"));
            return;
        }
        fail("missing execution-input fixture");
    }

    @Test void nativePanelUsesConfiguredShareOptionsAndHidesThemForEmptyList() {
        var view = JsonParser.parseString("{\"type\":\"account_ready\",\"symbol\":\"AAPL\",\"timestamp\":1,\"plan\":{\"fixedShares\":[100,50],\"long\":{\"gapAndGoPlan\":{\"planConfigs\":{},\"support\":{\"low\":9,\"high\":10}}},\"short\":{}}}").getAsJsonObject();
        for (boolean empty : new boolean[]{false, true}) {
            if (empty) view.getAsJsonObject("plan").add("fixedShares", new JsonArray());
            var config = com.bookmap.plugin.rong.miniviteapp.core.controllers.NativeViews.project(view).get(0);
            var expected = JsonParser.parseString("[\"0.1 R\",\"0.2 R\",\"0.4 R\",\"1 R\"]").getAsJsonArray();
            if (!empty) { expected.add("100 sh"); expected.add("50 sh"); }
            assertEquals(expected, config.getAsJsonArray("tradebooks").get(0).getAsJsonObject().getAsJsonArray("entryMethods"));
        }
    }

    @Test void dailyPlanWithoutCountUsesTenAndCapturesActualEntryCount() {
        JsonObject state = entryState();
        for (var item : state.getAsJsonObject("entryContext").getAsJsonArray("definitions"))
            item.getAsJsonObject().getAsJsonObject("basePlan").remove("planConfigs");
        JsonObject action = JsonParser.parseString("{\"tradebook_id\":\"RangeBoundBidReversal\",\"entry_method\":\"1 R\"}").getAsJsonObject();
        var entry = EntryHandler.handleEntry(new Snapshot(state), action, "");
        assertEquals(10, entry.entry.getAsJsonObject("basePlan").getAsJsonObject("planConfigs").get("sizingCount").getAsInt());
        assertEquals(10, entry.entry.getAsJsonObject("submitEntryResult").getAsJsonArray("profitTargets").size());
        action.addProperty("entry_method", "");
        state.getAsJsonObject("entryContext").addProperty("fixedQuantity", 5);
        entry = EntryHandler.handleEntry(new Snapshot(state), action, "");
        assertEquals(5, entry.entry.getAsJsonObject("submitEntryResult").getAsJsonArray("profitTargets").size());
        assertEquals(5, entry.entry.getAsJsonObject("basePlan").getAsJsonObject("planConfigs").get("sizingCount").getAsInt());
    }

    @Test void configuredSharesUseTenPartialsForBothSidesAndOrderTypes() {
        for (int quantity : new int[]{50, 100, 75}) for (boolean isLong : new boolean[]{true, false}) for (boolean market : new boolean[]{true, false}) {
            JsonObject state = entryState();
            state.addProperty("batchCount", 5);
            JsonObject context = state.getAsJsonObject("entryContext");
            context.addProperty("customEntryPrice", 10);
            context.addProperty("fixedQuantity", 999);
            context.addProperty("liquidityScale", 0.5);
            context.addProperty("availableBuyingPower", 1);
            context.add("fixedShares", JsonParser.parseString("[50,100,75]"));
            JsonObject action = new JsonObject();
            action.addProperty("tradebook_id", isLong ? "RangeBoundBidReversal" : "RangeBoundOfferReversal");
            action.addProperty("entry_method", quantity + " sh");
            action.addProperty("use_market_order", market);
            var plan = EntryHandler.handleEntry(new Snapshot(state), action, "");
            JsonObject entry = plan.entry.getAsJsonObject("submitEntryResult");
            assertEquals(quantity, entry.get("totalQuantity").getAsInt());
            JsonArray targets = entry.getAsJsonArray("profitTargets");
            assertEquals(10, targets.size());
            int total = 0;
            for (var item : targets) { double size = item.getAsJsonObject().get("quantity").getAsDouble(); assertTrue(size > 0 && size == Math.floor(size)); total += size; }
            assertEquals(quantity, total);
            assertEquals(10, plan.entry.getAsJsonObject("basePlan").getAsJsonObject("planConfigs").get("sizingCount").getAsInt());
        }
    }

    @Test void unconfiguredSharesCannotEnter() {
        JsonObject action = JsonParser.parseString("{\"tradebook_id\":\"RangeBoundBidReversal\",\"entry_method\":\"50 sh\"}").getAsJsonObject();
        assertEquals("unconfigured fixed shares", assertThrows(IllegalArgumentException.class,
                () -> EntryHandler.handleEntry(new Snapshot(entryState()), action, "")).getMessage());
    }

    private JsonObject entryState() {
        return JsonParser.parseReader(new InputStreamReader(getClass().getResourceAsStream("/direct-entry-fixtures.json"), StandardCharsets.UTF_8))
                .getAsJsonArray().get(0).getAsJsonObject().getAsJsonObject("state").deepCopy();
    }
    @Test void entryRulesPreserveStartupAndWatchlistReasonsAndShowPriceAndRiskValues() {
        JsonObject context = entryState().getAsJsonObject("entryContext");
        String breakout = "previous consolidation breakout on 2026-10-05: open 630.605 inside [621, 631], close 631.75";
        context.addProperty("startupBlockReason", breakout);
        assertEquals("checkRule: startup eligibility: " + breakout, assertThrows(IllegalArgumentException.class,
                () -> EntryRulesChecker.checkBasicGlobalEntryRules(context)).getMessage());
        context.addProperty("startupBlockReason", "");
        context.addProperty("watchlistBlockReason", "more than 4 stocks in watchlist: AMD, AAPL, TSLA, MSFT, NVDA");
        assertEquals("checkRule: more than 4 stocks in watchlist: AMD, AAPL, TSLA, MSFT, NVDA", assertThrows(IllegalArgumentException.class,
                () -> EntryRulesChecker.checkBasicGlobalEntryRules(context)).getMessage());
        context.addProperty("watchlistBlockReason", "");
        context.addProperty("realizedPnl", -4000);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> EntryRulesChecker.checkBasicGlobalEntryRules(context)).getMessage()
                .contains("realized P&L=-4000.0, daily max loss=4000.0"));
        context.addProperty("realizedPnl", 0);
    }
    @Test void amdWithZeroPremarketVolumeCanBuildEntryWhileOtherStartupRulesStillApply() {
        JsonObject state = entryState(); state.addProperty("symbol", "AMD");
        JsonObject plan = JsonParser.parseString("{\"symbol\":\"AMD\",\"marketCapInMillions\":10000}").getAsJsonObject();
        JsonObject stats = JsonParser.parseString("{\"lastDayShares\":0,\"previousDaysSharesAverage\":1000000}").getAsJsonObject();
        String reason = StartupEligibility.evaluate(plan, 10, 100000000, stats, new JsonArray());
        assertEquals("", reason);
        state.getAsJsonObject("entryContext").addProperty("startupBlockReason", reason);
        JsonObject action = JsonParser.parseString("{\"tradebook_id\":\"RangeBoundBidReversal\",\"entry_method\":\"1 R\"}").getAsJsonObject();
        assertEquals(1, EntryHandler.handleEntry(new Snapshot(state), action, "").requests.size());
        plan.addProperty("symbol", "AAPL");
        assertEquals("premarket shares below 0.9M and 4x prior average", StartupEligibility.evaluate(plan, 10, 100000000, stats, new JsonArray()));
    }
    @Test void allRiskButtonsUseTenPartialsForBothSidesAndOrderTypes() {
        var stream = getClass().getResourceAsStream("/direct-entry-fixtures.json"); assertNotNull(stream);
        var fixture = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonArray().get(0).getAsJsonObject();
        for (boolean isLong : new boolean[]{true, false}) for (boolean market : new boolean[]{true, false}) {
            for (double risk : new double[]{0.1, 0.2, 0.4, 1}) {
                var action = fixture.getAsJsonObject("action").deepCopy();
                action.addProperty("entry_method", risk + " R");
                action.addProperty("use_market_order", market);
                action.addProperty("tradebook_id", isLong ? "RangeBoundBidReversal" : "RangeBoundOfferReversal");
                var state = fixture.getAsJsonObject("state").deepCopy();
                state.addProperty("batchCount", 5); // Risk buttons always request ten exit partials.
                state.getAsJsonObject("entryContext").addProperty("customEntryPrice", 10);
                state.getAsJsonObject("entryContext").addProperty("riskDollars",
                        com.bookmap.plugin.rong.miniviteapp.core.controllers.ExecutionInputs.defaultPolicy().get("riskDollars").getAsDouble());
                var plan = EntryHandler.handleEntry(new Snapshot(state), action, "");
                assertEquals(risk, plan.entry.get("multiplier").getAsDouble());
                int count = 10;
                assertEquals(count, plan.entry.getAsJsonObject("basePlan").getAsJsonObject("planConfigs").get("sizingCount").getAsInt());
                assertEquals(count, plan.entry.getAsJsonObject("submitEntryResult").getAsJsonArray("profitTargets").size());
                assertEquals(Math.floor(1960 * risk), plan.entry.getAsJsonObject("submitEntryResult").get("totalQuantity").getAsDouble());
                assertEquals(count, plan.toJson().get(0).getAsJsonObject().getAsJsonObject("body").getAsJsonArray("childOrderStrategies").size());
            }
        }
    }
    @Test void reducedLiquidityKeepsFullPartialCount() {
        var state = entryState();
        state.getAsJsonObject("entryContext").add("volumes", JsonParser.parseString("[500000,80000,60000]"));
        var action = JsonParser.parseString("{\"tradebook_id\":\"RangeBoundBidReversal\",\"entry_method\":\"0.2 R\"}").getAsJsonObject();
        var plan = EntryHandler.handleEntry(new Snapshot(state), action, "");
        assertEquals(0.1, plan.entry.get("multiplier").getAsDouble());
        assertEquals(10, plan.entry.getAsJsonObject("basePlan").getAsJsonObject("planConfigs").get("sizingCount").getAsInt());
        assertEquals(10, plan.entry.getAsJsonObject("submitEntryResult").getAsJsonArray("profitTargets").size());
    }
    @Test void fixturesMatchNativeEntryPolicy() {
        var stream = getClass().getResourceAsStream("/direct-entry-fixtures.json"); assertNotNull(stream);
        var fixtures = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonArray();
        for (var element : fixtures) {
            var fixture = element.getAsJsonObject(); var state = new Snapshot(fixture.getAsJsonObject("state"));
            var action = fixture.getAsJsonObject("action"); String key = fixture.get("key").getAsString(), name = fixture.get("name").getAsString();
            assertTrue(EntryHandler.supports(action, key), name);
            if (fixture.get("error").getAsBoolean()) assertThrows(IllegalArgumentException.class, () -> EntryHandler.handleEntry(state, action, key), name);
            else {
                var plan = EntryHandler.handleEntry(state, action, key);
                assertEquals(fixture.getAsJsonArray("requests"), plan.toJson(), name);
                for (var field : fixture.getAsJsonObject("entry").entrySet()) assertEquals(field.getValue(), plan.entry.get(field.getKey()), name + " " + field.getKey());
            }
        }
    }
    @Test void vwapProximityNoLongerReducesSizeButThinVolumeStillDoes() {
        for (double vwap : new double[]{9.9, 10, 10.1}) for (double seconds : new double[]{0, 300}) {
            JsonObject context = entryState().getAsJsonObject("entryContext");
            context.addProperty("vwap", vwap); context.addProperty("openPrice", 10);
            context.addProperty("secondsSinceMarketOpen", seconds);
            assertEquals(1, EntryRulesChecker.checkBasicGlobalEntryRules(context));
            context.add("volumes", JsonParser.parseString("[500000,80000,60000]"));
            assertEquals(0.5, EntryRulesChecker.checkBasicGlobalEntryRules(context));
        }
    }

    @Test void commonRulesDoNotAddInputQualityRestrictionsAbsentFromViteApp() {
        var stream = getClass().getResourceAsStream("/direct-entry-fixtures.json"); assertNotNull(stream);
        var fixtures = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonArray();
        var context = fixtures.get(0).getAsJsonObject().getAsJsonObject("state").getAsJsonObject("entryContext").deepCopy();
        context.addProperty("secondsSinceMarketOpen", Double.NaN);
        context.addProperty("openPrice", Double.NaN);
        context.addProperty("vwap", Double.NaN);
        context.addProperty("atr", -1);
        context.addProperty("dailyMaxLoss", 0); // ViteApp does not block nonnegative PnL.
        context.add("volumes", JsonParser.parseString("[-1, 300000, 250000]"));
        assertEquals(1, EntryRulesChecker.checkBasicGlobalEntryRules(context));
    }

}
