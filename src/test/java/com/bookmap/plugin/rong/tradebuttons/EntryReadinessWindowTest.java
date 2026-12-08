package com.bookmap.plugin.rong.tradebuttons;

import com.google.gson.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EntryReadinessWindowTest {
    @Test void loadReportIncludesAllSelectedStocksAndActionDependentRestrictions() {
        Map<String, JsonObject> snapshots = new LinkedHashMap<>();
        snapshots.put("META", JsonParser.parseString("{\"common\":[\"History loading\"],\"long\":[\"Target Override\"],\"short\":[],\"checks\":[\"Long market now: price < area\"]}").getAsJsonObject());
        snapshots.put("AMD", JsonParser.parseString("{\"common\":[],\"long\":[],\"short\":[],\"checks\":[]}").getAsJsonObject());
        String html = EntryReadinessWindow.reportHtml(snapshots);
        for (String expected : new String[]{"META", "AMD", "History loading", "Target Override", "price &lt; area", "No standing normal-entry block", "fresh same-symbol stop", "52%", "two exit pairs", "cannot be predicted at load"})
            assertTrue(html.contains(expected), expected);
        assertEquals(1, html.split("Checks that depend on the action you submit", -1).length - 1);
    }
    @Test void missingRuntimeOrEmptyWatchlistNeverClaimsReadiness() {
        assertTrue(EntryReadinessWindow.reportHtml(Map.of("META", new JsonObject())).contains("unavailable"));
        assertTrue(EntryReadinessWindow.reportHtml(Map.of()).contains("Entries have not been verified"));
    }
    @Test void currentLiquidityAndRetestBlocksClearIndependentlyWithoutACommand() {
        var clock = new java.util.concurrent.atomic.AtomicLong(java.time.Instant.parse("2026-12-08T14:32:00Z").toEpochMilli());
        var server = new com.bookmap.plugin.rong.SignalWebSocketServer(0, 90, clock::get);
        JsonObject base = JsonParser.parseString("{\"common\":[],\"long\":[],\"short\":[],\"checks\":[]}").getAsJsonObject();
        server.setEntryReadiness(symbol -> base);
        server.acceptLocalMessage(JsonParser.parseString("{\"type\":\"key_levels_config\",\"symbol\":\"META\",\"waitForBidRetest\":\"yes\",\"waitForOfferRetest\":\"warning\",\"levels\":[]}").getAsJsonObject());
        JsonObject result = server.getEntryReadiness("META");
        assertTrue(result.getAsJsonArray("common").toString().contains("Bookmap STRICT"));
        assertTrue(result.getAsJsonArray("long").toString().contains("bid retest"));
        assertTrue(result.getAsJsonArray("short").isEmpty());
        assertTrue(base.getAsJsonArray("common").isEmpty(), "Projection must not mutate its provider's state");
        clock.set(java.time.Instant.parse("2026-12-08T14:36:00Z").toEpochMilli());
        assertTrue(server.getEntryReadiness("META").getAsJsonArray("common").isEmpty());
        server.markEntryRetestSatisfied("META", true);
        assertTrue(server.getEntryReadiness("META").getAsJsonArray("long").isEmpty());
    }
    @Test void reportRendersAsScrollableHtmlAndWritesPreview() throws Exception {
        JsonObject sample = JsonParser.parseString("{\"common\":[\"Regular-session minute volume / dollar gate not met\",\"Bookmap STRICT: qualifying fills required until 09:35 ET\"],\"long\":[\"Target Override locks this direction today\"],\"short\":[],\"checks\":[\"Z-based entries: select a fresh stop\",\"Long market now: price outside entry areas\"]}").getAsJsonObject();
        String html = EntryReadinessWindow.reportHtml(Map.of("META", sample, "AMD", new JsonObject()));
        javax.swing.SwingUtilities.invokeAndWait(() -> {
            var pane = new javax.swing.JEditorPane("text/html", html);
            pane.setEditable(false); pane.setSize(720, 3000);
            int height = pane.getPreferredSize().height;
            assertTrue(height > 300 && height < 3000, "All sections should lay out inside a scrollable report");
            pane.setSize(720, height);
            var image = new java.awt.image.BufferedImage(720, height, java.awt.image.BufferedImage.TYPE_INT_RGB);
            var graphics = image.createGraphics(); pane.paint(graphics); graphics.dispose();
            try {
                var path = java.nio.file.Path.of("build", "reports", "entry-check-preview.png");
                java.nio.file.Files.createDirectories(path.getParent());
                javax.imageio.ImageIO.write(image, "png", path.toFile());
            } catch (java.io.IOException error) { throw new AssertionError(error); }
        });
    }
}
