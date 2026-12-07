package com.bookmap.plugin.rong.miniviteapp;

import com.bookmap.plugin.rong.miniviteapp.core.state.TradeState;
import com.bookmap.plugin.rong.miniviteapp.libraries.firestore.DocumentCodec;
import com.bookmap.plugin.rong.miniviteapp.ports.*;
import com.bookmap.plugin.rong.miniviteapp.runtime.TradingRuntime;
import com.google.gson.*;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FlattenEligibleRuntimeTest {
    private static JsonObject json(String text) { return JsonParser.parseString(text).getAsJsonObject(); }

    @Test void eligibleFlattenPreservesCoreAndFutureEntriesWhileOriginalFlattenStillLocks() throws Exception {
        for (String key : new String[]{"FlattenEligible", "KeyF"}) {
            JsonObject config = null;
            try (var reader = new InputStreamReader(getClass().getResourceAsStream("/state-fixtures.json"), StandardCharsets.UTF_8)) {
                for (JsonElement item : JsonParser.parseReader(reader).getAsJsonArray()) {
                    JsonObject fixture = item.getAsJsonObject();
                    if (fixture.get("name").getAsString().equals("stock selections config"))
                        config = fixture.getAsJsonArray("args").get(0).getAsJsonObject();
                }
            }
            assertNotNull(config);
            final JsonObject configData = config;
            long now = Instant.parse("2026-10-01T13:32:00Z").toEpochMilli();
            TradeState saved = new TradeState("2026-10-01", 25000, now, null);
            JsonObject active = saved.direction("AAPL", true);
            active.addProperty("hasValue", true); active.addProperty("entryPrice", 100);
            active.add("targetCommitment", json("{\"orderId\":\"opening\",\"isLong\":true,\"initialStop\":98,\"rows\":[{\"level\":110,\"partialCount\":1}],\"slots\":[{\"quantity\":10,\"target\":110,\"rowIndex\":0},{\"quantity\":10,\"target\":112}],\"originsComplete\":true,\"origins\":{\"stop1\":0,\"limit1\":0,\"stop2\":1,\"limit2\":1}}"));
            JsonObject opening = json("{\"orderId\":\"opening\",\"orderStrategyType\":\"TRIGGER\",\"orderType\":\"MARKET\",\"status\":\"FILLED\",\"quantity\":20,\"filledQuantity\":20,\"orderLegCollection\":[{\"instruction\":\"BUY\",\"instrument\":{\"symbol\":\"AAPL\",\"assetType\":\"EQUITY\"}}],\"orderActivityCollection\":[{\"activityType\":\"EXECUTION\",\"executionType\":\"FILL\",\"executionLegs\":[{\"price\":100,\"quantity\":20}]}],\"childOrderStrategies\":[]}");
            for (int i = 1; i <= 2; i++) {
                JsonObject oco = json("{\"orderStrategyType\":\"OCO\",\"status\":\"WORKING\",\"childOrderStrategies\":[]}");
                oco.addProperty("orderId", "oco" + i);
                for (String type : new String[]{"STOP", "LIMIT"}) {
                    JsonObject order = json("{\"orderStrategyType\":\"SINGLE\",\"status\":\"WORKING\",\"cancelable\":true,\"quantity\":10,\"filledQuantity\":0,\"orderLegCollection\":[{\"instruction\":\"SELL\",\"quantity\":10,\"instrument\":{\"symbol\":\"AAPL\",\"assetType\":\"EQUITY\"}}]}");
                    order.addProperty("orderId", type.toLowerCase() + i); order.addProperty("orderType", type);
                    order.addProperty(type.equals("STOP") ? "stopPrice" : "price", type.equals("STOP") ? 98 : i == 1 ? 110 : 112);
                    oco.getAsJsonArray("childOrderStrategies").add(order);
                }
                opening.getAsJsonArray("childOrderStrategies").add(oco);
            }
            List<String> mutations = new CopyOnWriteArrayList<>();
            List<JsonObject> events = new CopyOnWriteArrayList<>();
            HttpPort http = (uri, method, headers, body) -> {
                String path = uri.getPath();
                if (method.equals("PUT")) { mutations.add(path); return new HttpPort.Response(201, "", Map.of("Location", "https://fake.invalid/orders/replacement")); }
                if (path.endsWith(":runQuery")) {
                    JsonObject document = new JsonObject(); document.add("fields", DocumentCodec.encodeFields(configData));
                    JsonObject row = new JsonObject(); row.add("document", document); JsonArray rows = new JsonArray(); rows.add(row);
                    return new HttpPort.Response(200, rows.toString());
                }
                if (path.endsWith("/tradingState")) {
                    if (method.equals("PATCH")) return new HttpPort.Response(200, "{}");
                    JsonObject document = new JsonObject(); document.add("fields", DocumentCodec.encodeFields(saved.snapshot()));
                    return new HttpPort.Response(200, document.toString());
                }
                if (path.endsWith("/accounts")) return new HttpPort.Response(200, "[{\"securitiesAccount\":{\"positions\":[{\"instrument\":{\"symbol\":\"AAPL\",\"assetType\":\"EQUITY\"},\"longQuantity\":20,\"averagePrice\":100}],\"currentBalances\":{\"liquidationValue\":25000}}}]");
                if (path.endsWith("/orders")) { JsonArray orders = new JsonArray(); orders.add(opening); return new HttpPort.Response(200, orders.toString()); }
                if (path.endsWith("/userPreference")) return new HttpPort.Response(503, "{}");
                if (path.contains("/reference/")) return new HttpPort.Response(200, "{\"results\":{\"weighted_shares_outstanding\":1000000000}}");
                if (path.contains("/v3/trades/")) return new HttpPort.Response(200, "{\"results\":[]}");
                if (path.contains("/aggs/")) return new HttpPort.Response(200, "{\"results\":[{\"t\":1790861400000,\"o\":10,\"h\":11,\"l\":9,\"c\":10,\"v\":2000000,\"vw\":10}]}");
                throw new AssertionError("Unexpected route " + method + " " + path);
            };
            CredentialPort credentials = new CredentialPort() {
                public JsonObject loadSchwab() { return json("{\"access_token\":\"fake-token\",\"accountHashValue\":\"fake-account\",\"expires_at\":9999999999999}"); }
                public void saveSchwab(JsonObject value) { fail("Valid test token must not rotate"); }
            };
            try (TradingRuntime runtime = new TradingRuntime(http, credentials,
                    json("{\"firebaseConfig\":{\"projectId\":\"fake-project\"},\"massive\":{\"apiKey\":\"fake-massive\"}}"),
                    (uri, handlers) -> new SocketPort.Connection() { public void send(String value) {} public void close() {} },
                    (delay, task) -> () -> {}, Runnable::run, () -> now, new TradingRuntime.Events() {
                        public void message(JsonObject value) { events.add(value.deepCopy()); }
                        public void log(String symbol, String value) {}
                        public void notify(String symbol, String value) {}
                    })) {
                runtime.attachSymbol("AAPL"); runtime.start().get(2, TimeUnit.SECONDS);
                runtime.dispatch(json("{\"symbol\":\"AAPL\",\"keyCode\":\"" + key + "\"}"));
                runtime.pendingCommands().get(2, TimeUnit.SECONDS);
                assertTrue(events.stream().anyMatch(event -> event.has("outcome") && event.get("outcome").getAsString().equals("accepted")), events.toString());
                JsonObject symbolState = runtime.view("AAPL", "test").getAsJsonObject("state").getAsJsonObject("stateBySymbol").getAsJsonObject("AAPL");
                if (key.equals("FlattenEligible")) {
                    assertEquals(1, mutations.size()); assertTrue(mutations.get(0).endsWith("/limit2"));
                    assertFalse(symbolState.has("targetOverrideLong"));
                } else {
                    assertEquals(2, mutations.size());
                    assertEquals("Manual flatten", symbolState.getAsJsonObject("targetOverrideLong").get("reason").getAsString());
                }
            }
        }
    }
}
