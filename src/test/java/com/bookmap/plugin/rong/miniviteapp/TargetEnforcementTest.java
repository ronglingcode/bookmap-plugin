package com.bookmap.plugin.rong.miniviteapp;

import com.bookmap.plugin.rong.miniviteapp.core.controllers.Handler;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.KeyboardHandler;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.TargetCommitment;
import com.bookmap.plugin.rong.miniviteapp.core.state.TradeState;
import com.bookmap.plugin.rong.miniviteapp.libraries.broker.schwab.OrderFactory;
import com.bookmap.plugin.rong.miniviteapp.models.Models.*;
import com.google.gson.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TargetEnforcementTest {
    private static JsonObject json(String text) { return JsonParser.parseString(text).getAsJsonObject(); }

    @Test void plannedBracketsAndExecutionLegsDriveActualHotkeyRequests() {
        JsonObject input = json("{\"symbol\":\"AMD\",\"netQuantity\":0,\"bid\":99.99,\"ask\":100,\"currentPrice\":100,\"splitPartials\":true,\"rulesSupported\":true,\"entries\":[],\"pairs\":[],\"entryContext\":{\"longTargetRows\":[{\"level\":110,\"partialCount\":1},{\"level\":120,\"partialCount\":1}]}}");
        JsonArray momentum = JsonParser.parseString("[{\"target\":105,\"quantity\":100}]").getAsJsonArray();
        JsonObject root = OrderFactory.createOneEntryWithMultipleExits("AMD", true, "MARKET", 100, 100, momentum, 98);
        Plan opening = new Plan("wall_reversal_entry"); opening.requests.add(new Request("POST", null, root));
        opening.entry = json("{\"entryPrice\":100,\"submitEntryResult\":{},\"basePlan\":{\"planConfigs\":{}}}");
        TargetCommitment.prepareOpening(new Snapshot(input), opening);
        JsonArray ocoOrders = root.getAsJsonArray("childOrderStrategies");
        assertEquals(10, ocoOrders.size());
        assertEquals(110, ocoOrders.get(0).getAsJsonObject().getAsJsonArray("childOrderStrategies").get(1).getAsJsonObject().get("price").getAsDouble());
        JsonObject capture = opening.entry.getAsJsonObject("targetCommitment");
        capture.addProperty("orderId", "original");
        root.addProperty("orderId", "original"); root.addProperty("status", "FILLED");
        attachFill(root, 100, 100);
        JsonArray history = new JsonArray(), pairs = new JsonArray(); history.add(root);
        populatePairs(ocoOrders, pairs, "original", 98);
        JsonObject add = OrderFactory.createOneEntryWithMultipleExits("AMD", true, "MARKET", 100, 101, capture.getAsJsonArray("slots"), 99);
        add.addProperty("orderId", "add"); history.add(add);
        populatePairs(add.getAsJsonArray("childOrderStrategies"), pairs, "add", 99);
        input.addProperty("netQuantity", 200); input.addProperty("currentPrice", 107); input.addProperty("bid", 106.99); input.addProperty("ask", 107.01);
        input.add("pairs", pairs);
        JsonObject context = input.getAsJsonObject("entryContext");
        context.add("targetPolicy", TargetCommitment.project(capture, history, pairs));
        assertEquals(18, KeyboardHandler.handleKeyPressed(new Snapshot(input), "KeyT", false, 106).requests.size());
        assertEquals(9, KeyboardHandler.handleKeyPressed(new Snapshot(input), "KeyG", false, 106).requests.size());
        assertThrows(IllegalArgumentException.class, () -> Handler.numberPadPressed(new Snapshot(input), "Numpad1"));
        input.addProperty("bid", 108.5); input.addProperty("currentPrice", 108.5);
        Plan priceBound = Handler.numberPadPressed(new Snapshot(input), "Numpad1");
        assertEquals("LIMIT", priceBound.requests.get(0).body.get("orderType").getAsString());
        assertEquals(108.5, priceBound.requests.get(0).body.get("price").getAsDouble());
        // A qualifying add exit gives no credit. Two individual original executions straddle the threshold.
        attachFill(add.getAsJsonArray("childOrderStrategies").get(2).getAsJsonObject().getAsJsonArray("childOrderStrategies").get(1).getAsJsonObject(), 120, 10);
        JsonObject originalLimit = ocoOrders.get(2).getAsJsonObject().getAsJsonArray("childOrderStrategies").get(1).getAsJsonObject();
        attachFill(originalLimit, 108.49, 5);
        originalLimit.getAsJsonArray("orderActivityCollection").get(0).getAsJsonObject().getAsJsonArray("executionLegs").add(json("{\"price\":108.50,\"quantity\":5}"));
        JsonObject livePolicy = TargetCommitment.project(capture, history, pairs);
        assertEquals(5, livePolicy.getAsJsonArray("credits").get(0).getAsJsonObject().get("credited").getAsInt());
        assertEquals(0, livePolicy.getAsJsonArray("credits").get(1).getAsJsonObject().get("credited").getAsInt());
        // Override state survives restoration and keeps the other direction available.
        TradeState persisted = new TradeState("2026-12-07", 25000, 1, null);
        persisted.targetOverride("AMD", true, "Offer cleared and bids held the retest", 2);
        TradeState restored = new TradeState("2026-12-07", 25000, 3, persisted.snapshot());
        assertTrue(restored.targetLocked("AMD", true)); assertFalse(restored.targetLocked("AMD", false));
        assertFalse(new TradeState("2026-12-08", 25000, 4, persisted.snapshot()).targetLocked("AMD", true));
        context.remove("targetPolicy"); context.addProperty("longTargetLockout", true);
        assertEquals(20, KeyboardHandler.handleKeyPressed(new Snapshot(input), "KeyT", false, 106).requests.size());
        assertThrows(IllegalArgumentException.class, () -> TargetCommitment.prepareOpening(new Snapshot(input), opening));
        input.add("entries", JsonParser.parseString("[{\"orderID\":\"pending-long\",\"orderType\":\"LIMIT\",\"isBuy\":true},{\"orderID\":\"pending-short\",\"orderType\":\"STOP\",\"isBuy\":false}]"));
        Plan cancel = KeyboardHandler.handleKeyPressed(new Snapshot(input), "CancelTargetLong", false, 0);
        assertEquals(1, cancel.requests.size()); assertEquals("pending-long", cancel.requests.get(0).orderId);
    }

    private static void attachFill(JsonObject order, double price, int quantity) {
        order.add("orderActivityCollection", JsonParser.parseString("[{\"activityType\":\"EXECUTION\",\"executionType\":\"FILL\",\"executionLegs\":[{\"price\":" + price + ",\"quantity\":" + quantity + "}]}]"));
    }

    private static void populatePairs(JsonArray orders, JsonArray pairs, String prefix, double stopPrice) {
        int index = 0;
        for (JsonElement item : orders) {
            JsonObject oco = item.getAsJsonObject(); oco.addProperty("orderId", prefix + index);
            JsonArray ordersInPair = oco.getAsJsonArray("childOrderStrategies");
            JsonObject stop = ordersInPair.get(0).getAsJsonObject(), limit = ordersInPair.get(1).getAsJsonObject();
            stop.addProperty("orderId", prefix + "S" + index); limit.addProperty("orderId", prefix + "L" + index);
            JsonObject pair = json("{\"originalPartial\":1}");
            JsonObject stopView = json("{\"orderType\":\"STOP\",\"quantity\":10,\"isBuy\":false}");
            JsonObject limitView = json("{\"orderType\":\"LIMIT\",\"quantity\":10,\"isBuy\":false}");
            stopView.addProperty("orderID", prefix + "S" + index); stopView.addProperty("price", stopPrice);
            limitView.addProperty("orderID", prefix + "L" + index); limitView.add("price", limit.get("price"));
            pair.add("STOP", stopView); pair.add("LIMIT", limitView); pairs.add(pair); index++;
        }
    }
}
