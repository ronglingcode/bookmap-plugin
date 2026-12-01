package com.bookmap.plugin.rong;

import com.bookmap.plugin.rong.miniviteapp.core.controllers.NativeViews;
import com.bookmap.plugin.rong.pricelines.PriceZoneStore;
import com.google.gson.*;
import java.awt.Color;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EntryAreaZonesTest {
    private static JsonObject json(String text) { return JsonParser.parseString(text).getAsJsonObject(); }
    private static JsonObject view() {
        return json("{\"type\":\"market_ready\",\"symbol\":\"TEST\",\"plan\":{\"long\":{\"enabled\":true,\"entryAreas\":[],\"gapAndGoPlan\":{\"support\":{\"low\":10,\"high\":20}}},\"short\":{\"enabled\":true,\"entryAreas\":[],\"gapAndCrapPlan\":{\"resistance\":{\"low\":30,\"high\":40}}},\"rangeBoundReversalPlan\":{\"support\":{\"low\":5,\"high\":8},\"resistance\":{\"low\":50,\"high\":60}}}}");
    }
    private static JsonArray zones(JsonObject view) {
        return NativeViews.project(view).stream().filter(value -> value.get("type").getAsString().equals("key_levels_config"))
                .findFirst().orElseThrow().getAsJsonArray("zones");
    }

    @Test void colorsAndBoundsReachTheZoneStoreIncludingZeroAndSinglePriceAreas() {
        JsonObject view = view(), plan = view.getAsJsonObject("plan");
        plan.getAsJsonObject("long").add("entryAreas", JsonParser.parseString("[{\"low\":100,\"high\":105},{\"low\":110,\"high\":999999},{\"low\":100,\"high\":105}]"));
        plan.getAsJsonObject("short").add("entryAreas", JsonParser.parseString("[{\"low\":100,\"high\":105},{\"low\":0,\"high\":90},{\"low\":95,\"high\":95}]"));
        PriceZoneStore store = new PriceZoneStore(); KeyZoneManager manager = new KeyZoneManager(store);
        manager.onInstrumentInitialized("TEST", 0.01);
        SignalWebSocketServer server = new SignalWebSocketServer(0, 90);
        server.registerKeyZoneConfigListener(manager);
        NativeViews.project(view).forEach(server::acceptLocalMessage);
        var rendered = store.getZones("TEST");
        assertEquals(5, rendered.size());
        assertEquals(Color.GREEN, rendered.get(0).getColor());
        assertEquals(100, rendered.get(0).getRealLowPrice());
        assertEquals(105, rendered.get(0).getRealHighPrice());
        assertEquals(999999, rendered.get(1).getRealHighPrice());
        assertEquals(Color.RED, rendered.get(2).getColor());
        assertEquals("Short entry area", rendered.get(2).getLabel());
        assertEquals(0, rendered.get(3).getRealLowPrice());
        assertEquals(95, rendered.get(4).getRealLowPrice());
        assertEquals(95, rendered.get(4).getRealHighPrice());
        plan.getAsJsonObject("long").add("entryAreas", new JsonArray());
        plan.getAsJsonObject("short").add("entryAreas", new JsonArray());
        NativeViews.project(view).forEach(server::acceptLocalMessage);
        assertTrue(store.getZones("TEST").isEmpty(), "Clearing entry areas must remove stale zones");
    }

    @Test void emptyMissingDisabledAndMalformedAreasNeverDrawSetupZones() {
        JsonObject view = view(), direction = view.getAsJsonObject("plan").getAsJsonObject("long");
        assertTrue(zones(view).isEmpty());
        direction.remove("entryAreas"); assertTrue(zones(view).isEmpty());
        direction.add("entryAreas", JsonParser.parseString("[{\"low\":100,\"high\":105}]"));
        direction.addProperty("enabled", false); assertTrue(zones(view).isEmpty());
        direction.addProperty("enabled", true);
        direction.add("entryAreas", JsonParser.parseString("[{\"low\":105,\"high\":100}]"));
        assertTrue(zones(view).isEmpty());
        direction.add("entryAreas", JsonParser.parseString("[{\"low\":100}]"));
        assertTrue(zones(view).isEmpty());
    }

    @Test void customKeyZonesRemainIndependentOfEntryZones() {
        JsonObject view = view(), plan = view.getAsJsonObject("plan");
        plan.add("keyLevels", json("{\"zones\":[{\"low\":100,\"high\":105,\"label\":\"daily zone\",\"color\":\"blue\"}]}"));
        plan.getAsJsonObject("long").add("entryAreas", JsonParser.parseString("[{\"low\":100,\"high\":105}]"));
        assertEquals(2, zones(view).size());
        assertEquals("blue", zones(view).get(0).getAsJsonObject().get("color").getAsString());
        assertEquals("green", zones(view).get(1).getAsJsonObject().get("color").getAsString());
    }
}
