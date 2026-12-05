package com.bookmap.plugin.rong.miniviteapp;

import com.bookmap.plugin.rong.miniviteapp.core.configuration.EntryAreas;
import com.bookmap.plugin.rong.miniviteapp.core.configuration.TradingConfig;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.*;
import com.bookmap.plugin.rong.miniviteapp.core.state.TradeState;
import com.bookmap.plugin.rong.miniviteapp.core.tradebooks.BookmapWallReversal;
import com.bookmap.plugin.rong.miniviteapp.models.Models.Snapshot;
import com.google.gson.*;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EntryAreasTest {
    private static JsonArray fixtures(String file) {
        return JsonParser.parseReader(new InputStreamReader(EntryAreasTest.class.getResourceAsStream(file),
                StandardCharsets.UTF_8)).getAsJsonArray();
    }
    private static JsonObject json(String text) { return JsonParser.parseString(text).getAsJsonObject(); }
    private static JsonObject entryState() {
        return fixtures("/direct-entry-fixtures.json").get(0).getAsJsonObject().getAsJsonObject("state").deepCopy();
    }
    private static JsonObject action(boolean isLong, boolean market) {
        JsonObject action = new JsonObject();
        action.addProperty("tradebook_id", isLong ? "RangeBoundBidReversal" : "RangeBoundOfferReversal");
        action.addProperty("use_market_order", market);
        return action;
    }
    private static void configure(JsonObject state, boolean isLong, String ranges) {
        JsonObject context = state.getAsJsonObject("entryContext");
        context.add(EntryAreas.contextKey(isLong), JsonParser.parseString(ranges));
        for (JsonElement item : context.getAsJsonArray("definitions")) {
            JsonObject definition = item.getAsJsonObject();
            if (definition.get("isLong").getAsBoolean() == isLong)
                definition.add("entryAreas", JsonParser.parseString(ranges));
        }
    }

    @Test void multipleAreasAcceptInclusiveEdgesAndRejectGapsForEitherDirection() {
        JsonObject owner = json("{\"entryAreas\":[{\"low\":110,\"high\":999999},{\"low\":100,\"high\":105}]}");
        for (boolean isLong : new boolean[]{true, false}) {
            for (double price : new double[]{100, 102, 105, 110, 120, 999999})
                assertTrue(EntryAreas.check(owner, "entryAreas", price, isLong));
            for (double price : new double[]{0, 99.99, 105.01, 109.99, 1000000, Double.NaN, Double.POSITIVE_INFINITY})
                assertThrows(IllegalArgumentException.class, () -> EntryAreas.check(owner, "entryAreas", price, isLong));
        }
        JsonObject point = json("{\"entryAreas\":[{\"low\":100,\"high\":100}]}");
        assertTrue(EntryAreas.check(point, "entryAreas", 100, true));
        assertTrue(EntryAreas.check(json("{\"entryAreas\":[{\"low\":0,\"high\":90}]}"), "entryAreas", 1, false));
    }

    @Test void malformedAreasRejectTheWholePolicyEvenWhenAnotherAreaMatches() {
        for (String invalid : new String[]{"null", "{}", "1", "[null]", "[1]", "[{}]",
                "[{\"low\":1}]", "[{\"high\":10}]", "[{\"low\":null,\"high\":10}]",
                "[{\"low\":\"1\",\"high\":10}]", "[{\"low\":true,\"high\":10}]",
                "[{\"low\":11,\"high\":10}]", "[{\"low\":1,\"high\":1e999}]",
                "[{\"low\":1,\"high\":10},{\"low\":11}]"}) {
            JsonElement areas = JsonParser.parseString(invalid);
            assertFalse(EntryAreas.validationError(areas).isEmpty(), invalid);
            JsonObject owner = new JsonObject(); owner.add("entryAreas", areas);
            assertThrows(IllegalArgumentException.class, () -> EntryAreas.check(owner, "entryAreas", 5, true), invalid);
        }
    }

    @Test void omittedAreasBlockAndConfiguredAreasReplaceLegacyBounds() {
        JsonObject definition = json("{\"entryArea\":{\"low\":100,\"high\":105,\"requireEntryWithinRange\":true}}");
        assertThrows(IllegalArgumentException.class, () -> BookmapWallReversal.checkEntryPrice(definition, 100, true));
        assertThrows(IllegalArgumentException.class, () -> BookmapWallReversal.checkEntryPrice(definition, 120, true));
        definition.add("entryAreas", JsonParser.parseString("[{\"low\":110,\"high\":999999}]"));
        assertDoesNotThrow(() -> BookmapWallReversal.checkEntryPrice(definition, 120, true));
        assertThrows(IllegalArgumentException.class, () -> BookmapWallReversal.checkEntryPrice(definition, 100, true));
        definition.add("entryAreas", new JsonArray());
        assertThrows(IllegalArgumentException.class, () -> BookmapWallReversal.checkEntryPrice(definition, 120, true));
    }

    @Test void gapSetupsDoNotRequireLegacySupportResistanceBounds() {
        for (JsonElement item : fixtures("/state-fixtures.json")) {
            JsonObject fixture = item.getAsJsonObject();
            if (!fixture.get("name").getAsString().equals("valid plan with live add target before history loads")) continue;
            JsonObject plan = fixture.getAsJsonArray("args").get(0).getAsJsonObject().deepCopy();
            plan.getAsJsonObject("long").getAsJsonObject("gapAndGoPlan").remove("support");
            plan.getAsJsonObject("long").add("entryAreas", JsonParser.parseString("[{\"low\":20,\"high\":21}]"));
            assertEquals("", TradingConfig.validateTradingPlan(plan));
            JsonObject legacyCount = new JsonObject(); legacyCount.addProperty("sizingCount", 2);
            plan.getAsJsonObject("long").getAsJsonObject("gapAndGoPlan").add("planConfigs", legacyCount);
            JsonArray definitions = TradingConfig.createTradebookDefinitions(plan);
            assertEquals(1, definitions.size());
            assertFalse(definitions.get(0).getAsJsonObject().getAsJsonObject("basePlan").has("planConfigs"));
            assertDoesNotThrow(() -> BookmapWallReversal.checkEntryPrice(definitions.get(0).getAsJsonObject(), 20, true));
            assertThrows(IllegalArgumentException.class, () -> BookmapWallReversal.checkEntryPrice(definitions.get(0).getAsJsonObject(), 10, true));
            return;
        }
        fail("missing valid plan fixture");
    }

    @Test void rangeReversalUsesDirectionAreasWithoutSupportResistanceOrDisabledEntries() {
        for (JsonElement item : fixtures("/state-fixtures.json")) {
            JsonObject fixture = item.getAsJsonObject();
            if (!fixture.get("name").getAsString().equals("valid plan with live add target before history loads")) continue;
            JsonObject plan = fixture.getAsJsonArray("args").get(0).getAsJsonObject().deepCopy();
            JsonObject longPlan = plan.getAsJsonObject("long"), shortPlan = plan.getAsJsonObject("short");
            JsonObject range = longPlan.getAsJsonObject("gapAndGoPlan").deepCopy();
            longPlan.remove("gapAndGoPlan"); plan.add("rangeBoundReversalPlan", range);
            longPlan.add("entryAreas", JsonParser.parseString("[{\"low\":20,\"high\":21}]"));
            shortPlan.addProperty("enabled", true); shortPlan.addProperty("firstTargetToAdd", "vwap");
            shortPlan.add("finalTargets", longPlan.get("finalTargets").deepCopy());
            shortPlan.add("entryAreas", JsonParser.parseString("[{\"low\":30,\"high\":31}]"));
            assertEquals("", TradingConfig.validateTradingPlan(plan));
            JsonArray definitions = TradingConfig.createTradebookDefinitions(plan);
            assertEquals(2, definitions.size());
            for (JsonElement definition : definitions) {
                boolean isLong = definition.getAsJsonObject().get("isLong").getAsBoolean();
                assertDoesNotThrow(() -> BookmapWallReversal.checkEntryPrice(definition.getAsJsonObject(), isLong ? 20 : 30, isLong));
                assertThrows(IllegalArgumentException.class, () -> BookmapWallReversal.checkEntryPrice(definition.getAsJsonObject(), 25, isLong));
            }
            shortPlan.addProperty("enabled", false);
            definitions = TradingConfig.createTradebookDefinitions(plan);
            assertEquals(1, definitions.size());
            assertTrue(definitions.get(0).getAsJsonObject().get("isLong").getAsBoolean());
            return;
        }
        fail("missing valid plan fixture");
    }

    @Test void configuredAreasReachDefinitionsAndDetachedExecutionContext() {
        for (JsonElement item : fixtures("/state-fixtures.json")) {
            JsonObject fixture = item.getAsJsonObject();
            if (!fixture.get("kind").getAsString().equals("inputs")) continue;
            JsonArray args = fixture.getAsJsonArray("args").deepCopy();
            JsonObject plan = args.get(1).getAsJsonObject();
            plan.getAsJsonObject("long").add("entryAreas", JsonParser.parseString("[{\"low\":100,\"high\":105}]"));
            plan.getAsJsonObject("short").add("entryAreas", new JsonArray());
            TradeState saved = new TradeState("2026-10-01", 25000, args.get(10).getAsLong() - 1000,
                    args.get(6).isJsonNull() ? null : args.get(6).getAsJsonObject());
            JsonObject context = ExecutionInputs.create(args.get(0).getAsString(), plan, args.get(2).getAsJsonObject(),
                    args.get(3).getAsJsonObject(), args.get(4).getAsJsonObject(), args.get(5).getAsJsonObject(), saved,
                    args.get(7).getAsJsonArray(), args.get(8).getAsJsonObject(), args.get(9).getAsJsonObject(),
                    args.get(10).getAsLong(), args.get(11).getAsLong(), args.get(12).getAsJsonObject()).getAsJsonObject("entryContext");
            for (JsonElement value : context.getAsJsonArray("definitions")) {
                JsonObject definition = value.getAsJsonObject();
                String side = definition.get("isLong").getAsBoolean() ? "long" : "short";
                assertEquals(plan.getAsJsonObject(side).get("entryAreas"), definition.get("entryAreas"));
            }
            plan.getAsJsonObject("long").getAsJsonArray("entryAreas").get(0).getAsJsonObject().addProperty("low", 1);
            assertEquals(100, context.getAsJsonArray("longEntryAreas").get(0).getAsJsonObject().get("low").getAsDouble());
            assertEquals(new JsonArray(), context.get("shortEntryAreas"));
            return;
        }
        fail("missing inputs fixture");
    }

    @Test void missingDirectionAreasDefaultToEmptyAndBlockEntriesAtLegacySupport() {
        JsonObject plan = json("{\"long\":{\"enabled\":true,\"gapAndGoPlan\":{\"support\":{\"low\":100,\"high\":105}}},\"short\":{\"enabled\":true,\"gapAndCrapPlan\":{\"resistance\":{\"low\":100,\"high\":105}}}}");
        JsonArray definitions = TradingConfig.createTradebookDefinitions(plan);
        assertEquals(2, definitions.size());
        for (JsonElement item : definitions) {
            JsonObject definition = item.getAsJsonObject();
            assertEquals(new JsonArray(), definition.get("entryAreas"));
            assertThrows(IllegalArgumentException.class, () -> BookmapWallReversal.checkEntryPrice(definition, 102, definition.get("isLong").getAsBoolean()));
        }
    }

    @Test void selectedPlanValidationRejectsMissingBoundsAndAcceptsEmptyAreas() {
        for (JsonElement item : fixtures("/state-fixtures.json")) {
            JsonObject fixture = item.getAsJsonObject();
            if (!fixture.get("kind").getAsString().equals("config")
                    || !fixture.get("method").getAsString().equals("validateTradingPlan")
                    || !new JsonPrimitive("").equals(fixture.get("result"))) continue;
            JsonObject plan = fixture.getAsJsonArray("args").get(0).getAsJsonObject().deepCopy();
            plan.getAsJsonObject("long").add("entryAreas", JsonParser.parseString("[{\"low\":100}]"));
            assertTrue(TradingConfig.validateTradingPlan(plan).contains("long entryAreas [0] high"));
            plan.getAsJsonObject("long").add("entryAreas", new JsonArray());
            assertEquals("", TradingConfig.validateTradingPlan(plan));
            return;
        }
        fail("missing valid plan fixture");
    }

    @Test void bothSidesCheckMarketQuotesAndEstimatedPricesBeforeSubmitting() {
        for (boolean isLong : new boolean[]{true, false}) {
            JsonObject state = entryState();
            configure(state, isLong, "[{\"low\":9.9,\"high\":10.1}]");
            JsonObject action = action(isLong, true);
            assertEquals(1, EntryHandler.handleEntry(new Snapshot(state), action, "").requests.size());
            action.addProperty("estimated_entry_price", isLong ? 10.11 : 9.89);
            assertThrows(IllegalArgumentException.class, () -> EntryHandler.handleEntry(new Snapshot(state), action, ""));
            action.remove("estimated_entry_price");
            state.addProperty(isLong ? "ask" : "bid", isLong ? 10.11 : 9.89);
            assertThrows(IllegalArgumentException.class, () -> EntryHandler.handleEntry(new Snapshot(state), action, ""));
        }
    }

    @Test void nonMarketEntriesCheckAdjustedQuotesAndCapBufferAtInclusiveEdge() {
        for (boolean isLong : new boolean[]{true, false}) {
            JsonObject state = entryState();
            configure(state, isLong, "[{\"low\":10,\"high\":10}]");
            state.getAsJsonObject("entryContext").addProperty("customEntryPrice", 10);
            var plan = EntryHandler.handleEntry(new Snapshot(state), action(isLong, false), "");
            assertEquals(10, plan.requests.get(0).body.get("stopPrice").getAsDouble());
            state.addProperty(isLong ? "ask" : "bid", isLong ? 10.01 : 9.99);
            assertThrows(IllegalArgumentException.class, () -> EntryHandler.handleEntry(new Snapshot(state), action(isLong, false), ""));
        }
    }

    @Test void emptyAreasBlockOnlyTheConfiguredDirection() {
        JsonObject state = entryState(); configure(state, true, "[]");
        assertThrows(IllegalArgumentException.class, () -> EntryHandler.handleEntry(new Snapshot(state), action(true, true), ""));
        assertEquals(1, EntryHandler.handleEntry(new Snapshot(state), action(false, true), "").requests.size());
    }

    @Test void reloadCannotBypassRangesViaLowRiskOverrideOrMissingTradebook() {
        for (boolean isLong : new boolean[]{true, false}) for (boolean market : new boolean[]{true, false}) {
            JsonObject state = ExtendedExecutionPlanTest.longState();
            state.addProperty("netQuantity", isLong ? 100 : -100);
            JsonObject context = state.getAsJsonObject("entryContext");
            context.addProperty("reloadIsLong", isLong);
            context.addProperty("allowAddIfBelow", 1000000);
            context.getAsJsonObject(isLong ? "longState" : "shortState").addProperty("tradebookID", "missing");
            configure(state, isLong, "[]");
            assertThrows(IllegalArgumentException.class, () -> ExtendedHandler.reload(new Snapshot(state), market, 10));
        }
    }

    @Test void swapReentryCannotBypassConfiguredAreas() {
        JsonObject state = ExtendedExecutionPlanTest.longState(); configure(state, true, "[]");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> ExtendedHandler.swap(new Snapshot(state)))
                .getMessage().contains("entryAreas"));
    }

    @Test void pendingReplacementCannotBypassConfiguredAreasAndExitsStayAvailable() {
        JsonObject state = ExtendedExecutionPlanTest.longState();
        state.addProperty("netQuantity", 0); state.add("pairs", new JsonArray());
        state.add("entries", JsonParser.parseString("[{\"orderID\":\"101\",\"orderType\":\"STOP\",\"quantity\":10,\"price\":10.5,\"exitStopPrice\":9.5,\"isBuy\":true}]"));
        state.getAsJsonObject("entryContext").add("longTrade", WorkflowExecutionTest.active());
        state.getAsJsonObject("entryContext").addProperty("lowOfDay", 9);
        assertEquals(1, WorkflowHandler.handle(new Snapshot(state), "RefreshEntryStop", false).requests.size());
        configure(state, true, "[]");
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> WorkflowHandler.handle(new Snapshot(state), "RefreshEntryStop", false)).getMessage().contains("entryAreas"));
        assertEquals("DELETE", KeyboardHandler.handleKeyPressed(new Snapshot(state), "KeyC", false, 0).requests.get(0).method);
    }

    @Test void chartDigitAndSameDirectionAddsUseTheSameAreas() {
        JsonObject state = entryState();
        state.getAsJsonObject("entryContext").add("fixedShares", JsonParser.parseString("[50]"));
        state.addProperty("ask", 10.01); state.addProperty("bid", 9.99);
        configure(state, true, "[{\"low\":10,\"high\":10.01}]");
        JsonObject digit = json("{\"source\":\"bookmap_chart_hotkey\",\"price\":9.5}");
        JsonObject prepared = HoverShareEntry.prepare(new Snapshot(state), digit, "Digit1");
        assertEquals(1, EntryHandler.handleEntry(new Snapshot(state), prepared, "").requests.size());
        state.addProperty("ask", 10.02);
        assertThrows(IllegalArgumentException.class, () -> EntryHandler.handleEntry(new Snapshot(state), prepared, ""));

        JsonObject held = ExtendedExecutionPlanTest.longState(); configure(held, true, "[]");
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> EntryHandler.handleEntry(new Snapshot(held), action(true, true), "", true)).getMessage().contains("entryAreas"));
    }
}
