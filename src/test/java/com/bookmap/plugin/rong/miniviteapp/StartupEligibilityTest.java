package com.bookmap.plugin.rong.miniviteapp;

import com.bookmap.plugin.rong.miniviteapp.core.marketdata.StartupEligibility;
import com.google.gson.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StartupEligibilityTest {
    @Test void retiredMarketCapAndPremarketFiltersCannotRejectAnyTicker() {
        for (String symbol : new String[]{"META", "AAPL", "AMD", "SMALL"}) {
            JsonObject plan = new JsonObject(); plan.addProperty("symbol", symbol);
            plan.addProperty("marketCapInMillions", 1);
            JsonObject stats = new JsonObject(); stats.addProperty("lastDayShares", 0);
            stats.addProperty("previousDaysSharesAverage", 10000000);
            assertEquals("", StartupEligibility.evaluate(plan, .1, 1, stats, new JsonArray()), symbol);
            assertEquals("", StartupEligibility.evaluate(plan, Double.NaN, Double.NaN, new JsonObject(), new JsonArray()), symbol);
        }
    }
    @Test void consolidationValidationStillRejectsInvalidOrBrokenRanges() {
        JsonObject plan = JsonParser.parseString("{\"symbol\":\"META\",\"marketCapInMillions\":1,\"rangeBoundReversalPlan\":{}}").getAsJsonObject();
        JsonArray daily = JsonParser.parseString("[{\"symbol\":\"META\",\"datetime\":1790775000000,\"open\":10,\"high\":12,\"low\":9,\"close\":12,\"volume\":100}]").getAsJsonArray();
        assertTrue(StartupEligibility.evaluate(plan, daily).contains("missing previous consolidation area"));
        plan.getAsJsonObject("rangeBoundReversalPlan").add("previousConsolidationArea", JsonParser.parseString("{\"low\":9,\"high\":11}"));
        assertTrue(StartupEligibility.evaluate(plan, daily).contains("previous consolidation breakout"));
        daily.get(0).getAsJsonObject().addProperty("close", 10);
        assertEquals("", StartupEligibility.evaluate(plan, daily));
    }
}
