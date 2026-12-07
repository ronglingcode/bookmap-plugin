package com.bookmap.plugin.rong.miniviteapp;

import com.bookmap.plugin.rong.miniviteapp.core.controllers.KeyboardHandler;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.TargetCommitment;
import com.bookmap.plugin.rong.miniviteapp.models.Models.*;
import com.google.gson.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FlattenEligibleTest {
    static JsonObject state(boolean isLong) {
        JsonObject state = JsonParser.parseString("{\"symbol\":\"AAPL\",\"netQuantity\":30,\"currentPrice\":105,\"bid\":104.99,\"ask\":105.01,\"splitPartials\":true,\"rulesSupported\":true,\"entries\":[{\"orderID\":\"pending\",\"orderType\":\"STOP\",\"quantity\":10,\"price\":110,\"isBuy\":true}],\"pairs\":[],\"entryContext\":{\"longTargetLockout\":false,\"shortTargetLockout\":false,\"targetPolicy\":{\"active\":true,\"rules\":{\"limit2\":{\"target\":110,\"threshold\":108.5},\"limit3\":{\"unresolved\":true}}}}}").getAsJsonObject();
        state.addProperty("netQuantity", isLong ? 30 : -30);
        for (int i = 1; i <= 3; i++) {
            JsonObject pair = new JsonObject(); pair.addProperty("originalPartial", i == 1 ? 1 : i + 6);
            for (String type : new String[]{"STOP", "LIMIT"}) {
                JsonObject order = new JsonObject();
                order.addProperty("orderID", type.toLowerCase() + i); order.addProperty("orderType", type);
                order.addProperty("quantity", 10); order.addProperty("isBuy", !isLong);
                order.addProperty("price", type.equals("STOP") ? isLong ? 98 : 102 : isLong ? 110 : 90);
                pair.add(type, order);
            }
            state.getAsJsonArray("pairs").add(pair);
        }
        if (!isLong) {
            state.addProperty("currentPrice", 95); state.addProperty("bid", 94.99); state.addProperty("ask", 95.01);
            JsonObject rule = state.getAsJsonObject("entryContext").getAsJsonObject("targetPolicy").getAsJsonObject("rules").getAsJsonObject("limit2");
            rule.addProperty("target", 90); rule.addProperty("threshold", 91.5);
        }
        return state;
    }

    private Plan plan(JsonObject input) {
        Snapshot snapshot = new Snapshot(input);
        Plan plan = KeyboardHandler.handleKeyPressed(snapshot, "FlattenEligible", false, 0);
        TargetCommitment.guardExits(snapshot, plan);
        return plan;
    }

    @Test void closesMomentumAndKeepsReservedAndUnresolvedCoreForBothDirections() {
        for (boolean isLong : new boolean[]{true, false}) {
            JsonObject input = state(isLong);
            // Uncovered shares must not turn this partial-only operation into a full flatten.
            input.addProperty("netQuantity", isLong ? 35 : -35); JsonObject before = input.deepCopy();
            Plan plan = plan(input);
            assertEquals("flatten_eligible", plan.action);
            assertEquals(1, plan.requests.size());
            assertEquals("limit1", plan.requests.get(0).orderId);
            assertEquals("MARKET", plan.requests.get(0).body.get("orderType").getAsString());
            assertFalse(plan.clearPending);
            assertNull(plan.entry);
            assertEquals(before, input, "Exit planning must not alter lockout, target state or pending entries");
            assertTrue(plan.warnings.get(0).contains("selected 1 partial(s); kept 2"));
        }
    }

    @Test void eligibleCoreUsesThresholdLimitAndExecutableQuoteForBothDirections() {
        for (boolean isLong : new boolean[]{true, false}) {
            JsonObject input = state(isLong);
            // Last trade crosses the threshold first; the executable quote must qualify, too.
            input.addProperty("currentPrice", isLong ? 109 : 91);
            assertEquals(1, plan(input).requests.size());
            input.addProperty(isLong ? "bid" : "ask", isLong ? 108.5 : 91.5);
            Plan plan = plan(input);
            assertEquals(2, plan.requests.size());
            Request core = plan.requests.get(1);
            assertEquals("limit2", core.orderId);
            assertEquals("LIMIT", core.body.get("orderType").getAsString());
            assertEquals(isLong ? 108.5 : 91.5, core.body.get("price").getAsDouble());
            assertTrue(plan.requests.stream().noneMatch(request -> request.orderId.equals("limit3") || request.orderId.startsWith("stop")));
        }
    }

    @Test void allProtectedIsAnExplainedNoOp() {
        JsonObject input = state(true); input.getAsJsonArray("pairs").remove(0);
        Plan plan = plan(input);
        assertTrue(plan.requests.isEmpty());
        assertTrue(plan.warnings.get(0).contains("selected 0 partial(s); kept 2"));
    }

    @Test void legacyCoreProtectionSkipsCoreRatherThanBlockingMomentumExits() {
        for (boolean isLong : new boolean[]{true, false}) {
            JsonObject input = state(isLong);
            input.getAsJsonObject("entryContext").remove("targetPolicy");
            input.addProperty("coreRuleEnabled", true); input.addProperty("hasPlan", true);
            input.addProperty("entryPrice", 100); input.addProperty("coreTarget", isLong ? 110 : 90); input.addProperty("coreCount", 7);
            assertEquals(1, plan(input).requests.size());
            input.addProperty("currentPrice", isLong ? 109 : 91);
            assertEquals(3, plan(input).requests.size());
            input.addProperty("coreRuleEnabled", false);
            assertEquals(3, plan(input).requests.size());
        }
    }

    @Test void inconsistentExposureAndUnsupportedPartialModeCannotSubmit() {
        JsonObject input = state(true); input.addProperty("netQuantity", 20);
        assertThrows(IllegalArgumentException.class, () -> plan(input));
        input.addProperty("netQuantity", 30); input.addProperty("splitPartials", false);
        assertThrows(IllegalArgumentException.class, () -> plan(input));
    }

    @Test void doesNotClearAnExistingLockoutOrBypassTheExitGuard() {
        JsonObject input = state(true);
        input.getAsJsonObject("entryContext").addProperty("longTargetLockout", true);
        assertEquals(1, plan(input).requests.size());
        assertThrows(IllegalArgumentException.class, () -> TargetCommitment.requireNoLock(new Snapshot(input), true));
        Plan unsafe = new Plan("flatten_eligible");
        var core = new Snapshot(input).pairs.get(1);
        com.bookmap.plugin.rong.miniviteapp.libraries.broker.Broker.instantOutOneExitPair(unsafe, core);
        assertThrows(IllegalArgumentException.class, () -> TargetCommitment.guardExits(new Snapshot(input), unsafe));
    }
}
