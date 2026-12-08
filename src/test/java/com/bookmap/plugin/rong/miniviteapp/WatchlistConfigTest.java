package com.bookmap.plugin.rong.miniviteapp;

import com.bookmap.plugin.rong.miniviteapp.core.configuration.TradingConfig;
import com.google.gson.*;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WatchlistConfigTest {
    private JsonObject config(int count) {
        var fixtures = JsonParser.parseReader(new InputStreamReader(getClass().getResourceAsStream("/state-fixtures.json"), StandardCharsets.UTF_8)).getAsJsonArray();
        JsonObject template = null;
        for (var item : fixtures) if (item.getAsJsonObject().get("name").getAsString().equals("two selected stocks config"))
            template = item.getAsJsonObject().getAsJsonArray("args").get(0).getAsJsonObject().getAsJsonArray("plans").get(0).getAsJsonObject();
        assertNotNull(template);
        JsonObject raw = new JsonObject(); JsonArray plans = new JsonArray(), selections = new JsonArray();
        for (int i = 0; i < count; i++) {
            String symbol = "TEST" + i; JsonObject plan = template.deepCopy(); plan.addProperty("symbol", symbol);
            plans.add(plan); selections.add(symbol);
        }
        raw.add("plans", plans); raw.add("stockSelections", selections); return raw;
    }

    @Test void regularAndExtendedConfigKeepEverySelectedStockBeyondFormerLimit() {
        for (int count : new int[]{5, 8, 20}) {
            JsonObject raw = config(count);
            assertEquals(count, TradingConfig.readTradingConfig(raw).symbols.size());
            assertEquals(count, TradingConfig.readTradingConfig(raw, 1).symbols.size(), "Legacy count argument no longer blocks stocks");
            List<String> errors = new ArrayList<>();
            var available = TradingConfig.readAvailableTradingConfig(raw, errors::add);
            assertEquals(count, available.symbols.size()); assertEquals(count, available.plans.size());
            assertTrue(errors.isEmpty()); assertNotNull(available.plan("TEST" + (count - 1)));
        }
    }

    @Test void invalidLatePlanIsStillRejectedOrSkippedWithoutTruncatingOtherStocks() {
        JsonObject raw = config(8);
        raw.getAsJsonArray("plans").get(5).getAsJsonObject().getAsJsonObject("atr").addProperty("average", 0);
        assertEquals("TEST5 missing atr", assertThrows(IllegalArgumentException.class, () -> TradingConfig.readTradingConfig(raw)).getMessage());
        List<String> errors = new ArrayList<>(); var available = TradingConfig.readAvailableTradingConfig(raw, errors::add);
        assertEquals(7, available.symbols.size()); assertTrue(available.symbols.contains("TEST7"));
        assertEquals(List.of("TEST5 missing atr"), errors);
    }
}
