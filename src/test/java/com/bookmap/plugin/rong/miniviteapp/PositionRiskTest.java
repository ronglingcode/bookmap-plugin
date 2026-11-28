package com.bookmap.plugin.rong.miniviteapp;

import com.bookmap.plugin.rong.miniviteapp.core.algorithms.PositionRisk;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.ExtendedEntryRules;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.NativeViews;
import com.bookmap.plugin.rong.miniviteapp.models.Models.Snapshot;
import com.google.gson.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PositionRiskTest {
    private JsonObject pair(String id, boolean buy, double price, double quantity) {
        JsonObject stop = new JsonObject();
        stop.addProperty("orderID", id); stop.addProperty("isBuy", buy);
        stop.addProperty("price", price); stop.addProperty("quantity", quantity);
        JsonObject pair = new JsonObject(); pair.add("STOP", stop); return pair;
    }

    private JsonArray pairs(JsonObject... pairs) {
        JsonArray result = new JsonArray(); for (JsonObject pair : pairs) result.add(pair); return result;
    }

    private double risk(double net, double average, JsonArray pairs, double low, double high) {
        double display = NativeViews.positionRisk(net, average, pairs, low, high);
        JsonObject state = ExtendedExecutionPlanTest.longState();
        state.addProperty("netQuantity", net); state.addProperty("averagePrice", average); state.add("pairs", pairs);
        state.getAsJsonObject("entryContext").addProperty("lowOfDay", low);
        state.getAsJsonObject("entryContext").addProperty("highOfDay", high);
        if (Double.isFinite(display)) assertEquals(display, ExtendedEntryRules.positionRisk(new Snapshot(state)), 1e-9);
        else assertThrows(IllegalArgumentException.class, () -> ExtendedEntryRules.positionRisk(new Snapshot(state)));
        return display;
    }

    @Test void screenshotPositionHasNoRemainingEntryRisk() {
        assertEquals(0, risk(200, 17.04, pairs(pair("1", false, 17.18, 100), pair("2", false, 17.18, 100)), 15, 18));
    }

    @Test void bothDirectionsHandleLossBreakevenAndProfitStops() {
        for (boolean longSide : new boolean[]{true, false}) {
            double net = longSide ? 200 : -200;
            assertEquals(200, risk(net, 10, pairs(pair("s", !longSide, longSide ? 9 : 11, 200)), 8, 12));
            assertEquals(0, risk(net, 10, pairs(pair("s", !longSide, 10, 200)), 8, 12));
            assertEquals(0, risk(net, 10, pairs(pair("s", !longSide, longSide ? 11 : 9, 200)), 8, 12));
            // Protected gains must not offset loss exposure on another partial.
            assertEquals(100, risk(net, 10, pairs(pair("profit", !longSide, longSide ? 11 : 9, 100),
                    pair("loss", !longSide, longSide ? 9 : 11, 100)), 8, 12));
        }
    }

    @Test void uncoveredSharesUseDayExtremeAndBadCoverageDoesNotHideThem() {
        assertEquals(170, risk(-100, 10, pairs(pair("s", true, 11, 30)), 8, 12));
        assertEquals(200, risk(100, 10, pairs(pair("wrong", true, 11, 100), pair("negative", false, 9, -100),
                pair("zero", false, 0, 100)), 8, 12));
        assertTrue(Double.isNaN(risk(100, 10, new JsonArray(), 0, 12)));
        assertTrue(Double.isNaN(risk(100, 10, new JsonArray(), 11, 12)));
        assertTrue(Double.isNaN(risk(-100, 10, new JsonArray(), 8, 9)));
        assertTrue(Double.isNaN(risk(100, 0, pairs(pair("s", false, 9, 100)), 8, 12)));
        assertEquals(0, risk(0, 0, new JsonArray(), 0, 0));
    }

    @Test void clipsExcessCoverageConservativelyRegardlessOfOrderAndDeduplicatesIds() {
        JsonObject tight = pair("tight", false, 11, 100), loose = pair("loose", false, 9, 100);
        assertEquals(30, risk(30, 10, pairs(tight, loose), 8, 12));
        assertEquals(30, risk(30, 10, pairs(loose, tight), 8, 12));
        assertEquals(170, risk(100, 10, pairs(pair("same", false, 9, 30), pair("same", false, 9, 30)), 8, 12));
    }

    @Test void pendingRiskCannotSilentlyTreatInvalidStopsAsFreeRisk() {
        assertEquals(100, PositionRisk.pendingRisk(true, 10, 9, 100));
        assertEquals(100, PositionRisk.pendingRisk(false, 10, 11, 100));
        assertTrue(Double.isNaN(PositionRisk.pendingRisk(true, 10, 11, 100)));
        assertTrue(Double.isNaN(PositionRisk.pendingRisk(false, 10, 9, 100)));
        assertTrue(Double.isNaN(PositionRisk.pendingRisk(true, 10, 0, 100)));
    }

    @Test void labelsKeepZeroUnknownTinyAndLargeRisksDistinct() {
        assertEquals("0R", PositionRisk.formatR(0));
        assertEquals("<0.01R", PositionRisk.formatR(.0001));
        assertEquals("0.43R", PositionRisk.formatR(.43));
        assertEquals("10.43R", PositionRisk.formatR(10.43));
        assertEquals("n/a", PositionRisk.formatR(Double.NaN));
        assertEquals("n/a", PositionRisk.formatR(Double.POSITIVE_INFINITY));
    }

    private JsonObject view() {
        JsonArray fixtures = JsonParser.parseReader(new java.io.InputStreamReader(getClass()
                .getResourceAsStream("/state-fixtures.json"), java.nio.charset.StandardCharsets.UTF_8)).getAsJsonArray();
        for (JsonElement item : fixtures) {
            JsonObject fixture = item.getAsJsonObject();
            if (fixture.get("name").getAsString().equals("local views: local execution inputs long with captured sizing and stop-only pair"))
                return fixture.getAsJsonArray("args").get(0).getAsJsonObject().deepCopy();
        }
        throw new AssertionError("view fixture missing");
    }

    private JsonObject projectedPosition(JsonObject view) {
        return NativeViews.project(view).stream().filter(message -> message.get("type").getAsString().equals("account_state"))
                .findFirst().orElseThrow().getAsJsonObject("position");
    }

    @Test void accountProjectionPublishesZeroAndUnknownWithoutInventingOneRValue() {
        JsonObject view = view(), account = view.getAsJsonObject("account");
        JsonObject position = account.getAsJsonObject("positions").getAsJsonObject("AAPL");
        position.addProperty("netQuantity", 200); position.addProperty("averagePrice", 17.04);
        account.getAsJsonObject("exitPairs").add("AAPL", pairs(pair("a", false, 17.18, 100), pair("b", false, 17.18, 100)));
        assertEquals("0R", projectedPosition(view).get("riskText").getAsString());
        assertEquals(0, projectedPosition(view).get("riskPercent").getAsDouble());
        view.getAsJsonObject("policy").addProperty("riskDollars", 0);
        assertEquals("n/a", projectedPosition(view).get("riskText").getAsString());
        assertTrue(projectedPosition(view).get("riskPercent").isJsonNull());
        view.getAsJsonObject("policy").addProperty("riskDollars", 1000);
        account.getAsJsonObject("exitPairs").add("AAPL", new JsonArray());
        view.getAsJsonObject("market").remove("lowOfDay");
        assertEquals("n/a", projectedPosition(view).get("riskText").getAsString());
        position.addProperty("averagePrice", 0);
        assertNotNull(projectedPosition(view));
        assertEquals("n/a", projectedPosition(view).get("riskText").getAsString());
    }
}
