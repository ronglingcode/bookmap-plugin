package com.bookmap.plugin.rong.miniviteapp;

import com.bookmap.plugin.rong.miniviteapp.libraries.broker.schwab.Api;
import com.google.gson.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NativeExecutionTest {
    @Test void flattenEligibleButtonRoutesOnlyPermittedExitsWithoutAnOverride() throws Exception {
        for (boolean isLong : new boolean[]{true, false}) try (var rig = new Rig()) {
            rig.state = FlattenEligibleTest.state(isLong); rig.connect();
            JsonObject command = action("FlattenEligible");
            command.addProperty("type", "custom_button_click");
            command.addProperty("button_id", "hotkey:flatten_eligible");
            assertEquals(0, MiniViteApp.commandPriority(command));
            rig.engine.route(command);
            JsonObject result = rig.finish();
            assertEquals("accepted", result.get("outcome").getAsString(), rig.logs.toString());
            assertEquals("flatten_eligible", result.get("action").getAsString());
            assertTrue(rig.events.stream().filter(event -> event.get("type").getAsString().equals("execution_started"))
                    .noneMatch(event -> event.get("clearPending").getAsBoolean()));
            assertEquals(1, rig.mutations.get());
            assertEquals("MARKET", rig.bodies.get(0).get("orderType").getAsString());
            assertEquals(isLong ? "SELL" : "BUY_TO_COVER", rig.bodies.get(0).getAsJsonArray("orderLegCollection").get(0).getAsJsonObject().get("instruction").getAsString());
            assertTrue(rig.requests.stream().allMatch(request -> request.endsWith("/limit1")), rig.requests.toString());
            com.bookmap.plugin.rong.miniviteapp.core.controllers.TargetCommitment.requireNoLock(
                    new com.bookmap.plugin.rong.miniviteapp.models.Models.Snapshot(rig.state), isLong);
        }
    }

    @Test void brokenLogsAndDisplayCannotPreventSubmissionOrChangeBrokerOutcome() throws Exception {
        AtomicInteger mutations = new AtomicInteger(); List<JsonObject> results = new CopyOnWriteArrayList<>();
        var api = new Api((uri, method, headers, body) -> {
            mutations.incrementAndGet(); return new com.bookmap.plugin.rong.miniviteapp.ports.HttpPort.Response(204, "");
        }, (symbol, message) -> { throw new IllegalStateException("Logger unavailable"); });
        try (var engine = new MiniViteApp(api, (connection, event) -> {
            results.add(event.deepCopy()); throw new IllegalStateException("Display unavailable");
        }, (symbol, message) -> { throw new IllegalStateException("Logger unavailable"); }, String::trim)) {
            engine.enableRecovery(command -> {});
            engine.receive(this, json("{\"type\":\"execution_token\",\"accountHash\":\"fake\",\"accessToken\":\"fake\",\"expiresAt\":9999999999999}"));
            JsonObject update = json("{\"type\":\"execution_state\",\"symbols\":[]}");
            update.getAsJsonArray("symbols").add(fixture("market out smallest first tie")); engine.receive(this, update);
            engine.route(action("KeyM")); engine.pendingCommands().get(2, TimeUnit.SECONDS);
            assertEquals(1, mutations.get());
            assertTrue(results.stream().anyMatch(event -> event.has("outcome") && event.get("outcome").getAsString().equals("accepted")));
            assertTrue(engine.status().get("consumerFailures").getAsLong() > 0);
            engine.route(action("KeyM")); engine.pendingCommands().get(2, TimeUnit.SECONDS); assertEquals(2, mutations.get());
        }
    }
    @Test void productionRecoveryDoesNotReplayLostOpeningAndResumesAfterBrokerMatch() throws Exception {
        try (var rig = new Rig()) {
            JsonObject entry = rig.connectEntry();
            rig.engine.enableRecovery(command -> rig.updateState(System.currentTimeMillis()));
            rig.closeMutationResponse = true; rig.engine.route(entry);
            rig.engine.pendingCommands().get(3, TimeUnit.SECONDS);
            assertEquals("unknown", rig.finish().get("outcome").getAsString()); assertEquals(1, rig.mutations.get());
            rig.closeMutationResponse = false; rig.engine.route(entry); rig.engine.pendingCommands().get(3, TimeUnit.SECONDS);
            assertEquals(1, rig.mutations.get(), "Unconfirmed opening must not be replayed");
            assertTrue(rig.events.stream().anyMatch(event -> event.has("reason") && event.get("reason").getAsString().contains("Opening outcome still unconfirmed")));
            rig.engine.route(action("KeyC")); rig.engine.pendingCommands().get(3, TimeUnit.SECONDS);
            assertEquals("no_op", rig.finish(2).get("outcome").getAsString(), "Cancel remains usable");
            JsonObject observed = rig.bodies.get(0).deepCopy(); observed.addProperty("orderId", "999"); observed.addProperty("status", "FILLED");
            observed.addProperty("enteredTime", java.time.Instant.now().toString());
            JsonArray orders = new JsonArray(); orders.add(observed); rig.engine.observeBrokerOrders(orders);
            rig.engine.route(entry); rig.engine.pendingCommands().get(3, TimeUnit.SECONDS);
            assertEquals("accepted", rig.finish(3).get("outcome").getAsString()); assertEquals(2, rig.mutations.get());
        }
    }
    @Test void productionLaneSerializesRepeatedMarketExitsUntilFreshPreparation() throws Exception {
        try (var rig = new Rig()) {
            rig.state = fixture("market out smallest first tie"); rig.connect();
            AtomicInteger preparations = new AtomicInteger();
            rig.engine.enableRecovery(command -> { preparations.incrementAndGet(); rig.updateState(System.currentTimeMillis()); });
            rig.allowMutation = new CountDownLatch(1); rig.engine.route(action("KeyM"));
            assertTrue(rig.mutationEntered.await(3, TimeUnit.SECONDS)); rig.engine.route(action("KeyM"));
            assertEquals(1, preparations.get()); assertEquals(1, rig.mutations.get());
            rig.allowMutation.countDown(); rig.engine.pendingCommands().get(3, TimeUnit.SECONDS);
            assertEquals(2, preparations.get()); assertEquals(2, rig.mutations.get());
        }
    }
    @Test void localSizingRejectionDoesNotConsumeSelectedStop() throws Exception {
        try (var rig = new Rig()) {
            JsonObject action = rig.connectEntry();
            var stop = new com.bookmap.plugin.rong.miniviteapp.core.controllers.SelectedStop();
            rig.engine.requireSelectedStop(stop); stop.select("AAPL", 9.5);
            var context = rig.state.getAsJsonObject("entryContext");
            context.add("bookmapSizeCap", json("{\"mode\":\"PROPORTIONAL\",\"maxRiskMultiple\":0}"));
            rig.updateState(System.currentTimeMillis()); rig.engine.route(action);
            assertEquals(0, rig.mutations.get()); assertEquals(9.5, stop.view().get("price").getAsDouble());
            context.add("bookmapSizeCap", json("{\"mode\":\"PROPORTIONAL\",\"maxRiskMultiple\":1}"));
            rig.updateState(System.currentTimeMillis()); rig.engine.route(action);
            assertEquals("accepted", rig.finish().get("outcome").getAsString());
            assertEquals(0, stop.view().get("price").getAsDouble()); assertEquals(1, rig.mutations.get());
        }
    }
    @Test void wallOutButtonsRouteDirectlyAndReplaceOnlyOneOrTwoLimits() throws Exception {
        for (int count : new int[]{1, 2}) try (var rig = new Rig()) {
            rig.connect();
            JsonObject action = new JsonObject();
            action.addProperty("type", "custom_button_click"); action.addProperty("symbol", "AAPL");
            action.addProperty("button_id", "hotkey:wall_out_" + count);
            action.add("orderbook", json("{\"priceUnit\":\"real\",\"tickSize\":0.01,\"largeAsks\":[[105.1,5000]]}"));
            assertTrue(rig.engine.route(action));
            assertEquals("accepted", rig.finish().get("outcome").getAsString());
            assertEquals(count, rig.mutations.get());
            assertEquals(count, new HashSet<>(rig.requests).size());
            assertTrue(rig.requests.stream().allMatch(request -> request.startsWith("PUT ")));
            for (JsonObject body : rig.bodies) {
                assertEquals("LIMIT", body.get("orderType").getAsString());
                assertEquals(105.08, body.get("price").getAsDouble());
                assertEquals("SELL", body.getAsJsonArray("orderLegCollection").get(0).getAsJsonObject().get("instruction").getAsString());
            }
        }
    }

    @Test void strictBlocksMarketAndStopEntriesWhenOnlyUnfilledOutsideWallsAreAvailable() throws Exception {
        for (boolean isLong : new boolean[]{true, false}) for (boolean market : new boolean[]{true, false}) {
            try (var rig = new Rig()) {
                JsonObject action = rig.connectEntry();
                action.addProperty("tradebook_id", isLong ? "RangeBoundBidReversal" : "RangeBoundOfferReversal");
                action.addProperty("use_market_order", market);
                JsonObject cap = json("{\"mode\":\"STRICT\",\"available\":true,\"largestOrderSize\":1000,\"requiredOrderSize\":5000,\"maxRiskMultiple\":0.2,\"rangeLow\":9.5,\"rangeHigh\":10,\"upperStopOrders\":[{\"price\":10.01,\"size\":5000}],\"lowerStopOrders\":[{\"price\":9.49,\"size\":5000}]}");
                rig.state.getAsJsonObject("entryContext").add("bookmapSizeCap", cap);
                rig.updateState(System.currentTimeMillis()); rig.mutationStatus = 201;
                rig.engine.route(action);
                assertEquals(0, rig.mutations.get());
                assertTrue(rig.events.stream().anyMatch(event -> event.get("type").getAsString().equals("execution_blocked")
                        && event.get("reason").getAsString().contains("STRICT: ENTRY BLOCKED")));
            }
        }
    }
    @Test void repeatedEntriesWaitForAnAccountReadStartedAfterBrokerCompletion() throws Exception {
        try (var rig = new Rig()) {
            JsonObject action = rig.connectEntry();
            rig.state.getAsJsonObject("entryContext").add("bookmapSizeCap", json("{\"mode\":\"PROPORTIONAL\",\"maxRiskMultiple\":0.4}"));
            rig.state.getAsJsonObject("entryContext").addProperty("bookmapAccountReadStartedAt", 1);
            rig.updateState(System.currentTimeMillis()); rig.mutationStatus = 201;
            rig.engine.route(action); rig.finish();
            rig.updateState(System.currentTimeMillis()); // Price/plan updates cannot unlock the old account snapshot.
            rig.engine.route(action);
            assertEquals(1, rig.mutations.get());
            assertTrue(rig.events.stream().anyMatch(event -> event.get("type").getAsString().equals("execution_blocked")
                    && event.get("reason").getAsString().contains("wait for broker account refresh")));
            rig.state.getAsJsonObject("entryContext").addProperty("bookmapAccountReadStartedAt", System.currentTimeMillis() + 1);
            rig.updateState(System.currentTimeMillis()); rig.engine.route(action); rig.finish(2);
            assertEquals(2, rig.mutations.get());
        }
    }
    @Test void cutoffRemovesLiquidityAndItsOutstandingAccountRefreshWait() throws Exception {
        try (var rig = new Rig()) {
            JsonObject action = rig.connectEntry();
            JsonObject cap = json("{\"mode\":\"STRICT\",\"available\":true,\"requiredOrderSize\":5000,\"largestOrderSize\":5000}");
            var context = rig.state.getAsJsonObject("entryContext");
            context.add("bookmapSizeCap", cap); context.addProperty("bookmapAccountReadStartedAt", 1);
            rig.updateState(System.currentTimeMillis()); rig.engine.route(action);
            assertEquals("accepted", rig.finish().get("outcome").getAsString());
            rig.engine.route(action); assertEquals(1, rig.mutations.get());
            assertTrue(rig.events.stream().anyMatch(event -> event.has("reason")
                    && event.get("reason").getAsString().contains("wait for broker account refresh")));
            cap.addProperty("available", false); cap.addProperty("historyLoading", true);
            com.bookmap.plugin.rong.miniviteapp.core.controllers.BookmapSizeCap.setSessionTime(cap,
                    java.time.Instant.parse("2026-11-23T14:35:00Z").toEpochMilli());
            rig.updateState(System.currentTimeMillis()); rig.engine.route(action);
            assertEquals("accepted", rig.finish(2).get("outcome").getAsString());
            assertEquals(2, rig.mutations.get());
        }
    }

    @Test void bookmapCapReachesBrokerAndCapturedTradingState() throws Exception {
        try (var rig = new Rig()) {
            JsonObject action = rig.connectEntry();
            rig.state.getAsJsonObject("entryContext").add("bookmapSizeCap", json("{\"mode\":\"PROPORTIONAL\",\"maxRiskMultiple\":0.3333333333333333}"));
            rig.updateState(System.currentTimeMillis()); rig.mutationStatus = 201;
            rig.engine.route(action); JsonObject result = rig.finish();
            assertEquals("accepted", result.get("outcome").getAsString());
            JsonObject body = rig.bodies.get(0);
            double quantity = body.getAsJsonArray("orderLegCollection").get(0).getAsJsonObject().get("quantity").getAsDouble();
            double price = body.get(body.has("price") ? "price" : "stopPrice").getAsDouble();
            double stop = body.getAsJsonArray("childOrderStrategies").get(0).getAsJsonObject().getAsJsonArray("childOrderStrategies").get(0).getAsJsonObject().get("stopPrice").getAsDouble();
            assertTrue(quantity * Math.abs(price - stop) <= 1000.0 / 3);
            assertEquals(quantity, result.getAsJsonObject("entry").getAsJsonObject("submitEntryResult").get("totalQuantity").getAsDouble());
        }
    }
    @Test void zeroBookmapCapBlocksBeforeAnyBrokerRequest() throws Exception {
        try (var rig = new Rig()) {
            JsonObject action = rig.connectEntry();
            rig.state.getAsJsonObject("entryContext").add("bookmapSizeCap", json("{\"mode\":\"PROPORTIONAL\",\"maxRiskMultiple\":0}"));
            rig.updateState(System.currentTimeMillis()); rig.engine.route(action);
            assertEquals(0, rig.mutations.get());
            assertTrue(rig.events.stream().anyMatch(event -> event.get("type").getAsString().equals("execution_blocked")
                    && event.get("reason").getAsString().contains("Bookmap size cap")));
        }
    }
    @Test void oneParentEntryWithTenProtectivePairsProducesOneScreenResult() throws Exception {
        try (var rig = new Rig()) {
            JsonObject entry = rig.connectEntry();
            rig.mutationStatus = 201;
            rig.engine.route(entry);
            var result = rig.finish();
            assertEquals("accepted", result.get("outcome").getAsString());
            assertEquals(1, rig.mutations.get());
            assertEquals(10, rig.bodies.get(0).getAsJsonArray("childOrderStrategies").size());
            assertEquals(1, rig.screen.size(), rig.screen.toString());
            assertTrue(rig.screen.get(0).contains("1 request(s) (10 planned exit pairs)"));
            assertTrue(rig.screen.get(0).contains("final order state unconfirmed"));
            assertTrue(rig.logs.stream().anyMatch(line -> line.contains("plannedExitPairs=10")));
            assertTrue(rig.logs.stream().anyMatch(line -> line.contains("POST new order returned HTTP 201")));
        }
    }

    @Test void tenRequestsInOneActionRetainEveryRequestDetailAndOneScreenResult() throws Exception {
        try (var rig = new Rig()) {
            JsonObject template = rig.state.getAsJsonArray("entries").get(0).getAsJsonObject();
            JsonArray entries = new JsonArray();
            for (int i = 0; i < 10; i++) {
                JsonObject order = template.deepCopy(); order.addProperty("orderID", "" + (101 + i)); entries.add(order);
            }
            rig.state.add("entries", entries); rig.connect();
            rig.engine.route(action("KeyC"));
            var result = rig.finish();
            assertEquals(10, result.get("acknowledgedRequestCount").getAsInt());
            assertEquals(10, rig.mutations.get());
            assertEquals(1, rig.screen.size());
            assertTrue(rig.screen.get(0).contains("broker acknowledged 10 request(s)"));
            for (int i = 0; i < 10; i++) {
                String id = "" + (101 + i);
                assertTrue(rig.logs.stream().anyMatch(line -> line.contains("attempting DELETE order " + id)));
                assertTrue(rig.logs.stream().anyMatch(line -> line.contains("DELETE order " + id + " returned HTTP 204")));
            }
        }
    }

    @Test void emptyCancelPlanDoesNotClaimBrokerAcceptance() throws Exception {
        try (var rig = new Rig()) {
            rig.state.add("entries", new JsonArray()); rig.connect();
            rig.engine.route(action("KeyC"));
            var result = rig.finish();
            assertEquals("no_op", result.get("outcome").getAsString());
            assertTrue(result.get("reason").getAsString().contains("No pending entry orders"));
            assertEquals(0, rig.mutations.get());
            assertEquals(0, result.get("attemptedRequestCount").getAsInt());
            assertTrue(rig.logs.stream().anyMatch(line -> line.contains("planned=0; attempted=0; acknowledged=0")));
            assertFalse(rig.logs.stream().anyMatch(line -> line.contains("broker acknowledged")));
            assertEquals(1, rig.screen.size());
            assertTrue(rig.screen.get(0).contains("no requests sent"));
        }
    }
    @Test void cancelLogsHttpAcknowledgmentWithoutClaimingCancellationConfirmed() throws Exception {
        try (var rig = new Rig()) {
            rig.connect(); rig.engine.route(action("KeyC")); var result = rig.finish();
            assertEquals(2, result.get("acknowledgedRequestCount").getAsInt());
            assertTrue(rig.logs.stream().anyMatch(line -> line.contains("DELETE order 101 returned HTTP 204; broker acknowledged request; final order state not confirmed")));
            assertTrue(rig.logs.stream().anyMatch(line -> line.contains("DELETE order 102 returned HTTP 204")));
            assertTrue(rig.logs.stream().anyMatch(line -> line.contains("planned=2; attempted=2; acknowledged=2; rejected=0; unknown=0; notAttempted=0")));
            assertFalse(rig.logs.stream().anyMatch(line -> line.contains("cancellation confirmed")));
            assertEquals(1, rig.screen.size());
            assertTrue(rig.screen.get(0).contains("broker acknowledged 2 request(s); final order state unconfirmed"));
            assertFalse(rig.screen.get(0).contains("actionId="));
        }
    }
    @Test void rejectedAndUnknownBatchesCollectEveryDispatchedResponse() throws Exception {
        for (int status : new int[]{400, 202, 408, 503}) try (var rig = new Rig()) {
            rig.connect(); rig.mutationStatus = status; rig.engine.route(action("KeyC")); var result = rig.finish();
            assertEquals(status == 400 ? "rejected" : "unknown", result.get("outcome").getAsString());
            assertEquals(2, result.get("attemptedRequestCount").getAsInt());
            assertEquals(0, result.get("acknowledgedRequestCount").getAsInt());
            assertEquals(0, result.get("notAttemptedRequestCount").getAsInt());
            assertEquals(status == 400 ? 0 : 2, result.get("unknownRequestCount").getAsInt());
            assertEquals(status == 400 ? 2 : 0, result.get("rejectedRequestCount").getAsInt());
            for (String id : new String[]{"101", "102"})
                assertTrue(rig.logs.stream().anyMatch(line -> line.contains("DELETE order " + id + " returned HTTP " + status)));
            assertEquals(1, rig.screen.size());
        }
    }
    @Test void stopOnlyPolicyExplainsWhyLimitEntriesWereNotCanceled() throws Exception {
        try (var rig = new Rig()) {
            rig.state = fixture("cancel only stop entries at threshold");
            rig.state.getAsJsonArray("entries").remove(0); rig.connect(); rig.engine.route(action("KeyC"));
            var result = rig.finish(); assertEquals("no_op", result.get("outcome").getAsString());
            assertTrue(result.get("reason").getAsString().contains("stop-only cancellation rule"));
            assertEquals(0, rig.mutations.get());
        }
    }
    private static JsonObject json(String contents) { return JsonParser.parseString(contents).getAsJsonObject(); }
    private static JsonObject action(String key) {
        JsonObject json = new JsonObject(); json.addProperty("keyCode", key); json.addProperty("symbol", "AAPL"); return json;
    }
    private static JsonObject fixture(String name) {
        var reader = new java.io.InputStreamReader(NativeExecutionTest.class.getResourceAsStream("/direct-execution-fixtures.json"), StandardCharsets.UTF_8);
        for (var value : JsonParser.parseReader(reader).getAsJsonArray()) {
            var fixture = value.getAsJsonObject();
            if (fixture.get("name").getAsString().equals(name)) return fixture.getAsJsonObject("state").deepCopy();
        }
        throw new AssertionError(name);
    }
    @Test void selectedStopIsMandatorySingleUseAndExactlyReachesBrokerForBothSides() throws Exception {
        for (boolean isLong : new boolean[]{true, false}) try (var rig = new Rig()) {
            JsonObject command = rig.connectEntry();
            command.addProperty("tradebook_id", isLong ? "RangeBoundBidReversal" : "RangeBoundOfferReversal");
            command.addProperty("use_market_order", true);
            var stop = new com.bookmap.plugin.rong.miniviteapp.core.controllers.SelectedStop();
            rig.engine.requireSelectedStop(stop);
            rig.engine.route(command); assertEquals(0, rig.mutations.get());
            double level = isLong ? 9.5 : 10.5;
            stop.select("AAPL", level); rig.engine.route(command);
            assertEquals("accepted", rig.finish().get("outcome").getAsString());
            for (var bracket : rig.bodies.get(0).getAsJsonArray("childOrderStrategies")) {
                var protection = bracket.getAsJsonObject().getAsJsonArray("childOrderStrategies").get(0).getAsJsonObject();
                assertEquals(level, protection.get("stopPrice").getAsDouble());
            }
            rig.engine.route(command); assertEquals(1, rig.mutations.get());
            stop.select("AAPL", isLong ? 11 : 9); rig.engine.route(command);
            assertEquals(1, rig.mutations.get(), "Wrong-side stop cannot open exposure");
            assertEquals(isLong ? 11 : 9, stop.view().get("price").getAsDouble(), "Local rejection preserves selection and its original expiry");
        }
    }
    @Test void reloadAndSwapCannotBypassFreshStopAndExitOnlySwapStillWorks() throws Exception {
        for (String name : new String[]{"long market reload", "short market reload",
                "swap closes and reenters original long direction", "swap closes and reenters original short direction"}) try (var rig = new Rig()) {
            JsonObject command = rig.connectExtended(name);
            var stop = new com.bookmap.plugin.rong.miniviteapp.core.controllers.SelectedStop();
            rig.engine.requireSelectedStop(stop); rig.engine.route(command);
            assertEquals(0, rig.mutations.get(), name + " must block before closing or opening anything");
            assertTrue(rig.events.stream().anyMatch(e -> e.has("reason") && e.get("reason").getAsString().contains("Select stop")));
            boolean isLong = rig.state.get("netQuantity").getAsDouble() > 0;
            stop.select("AAPL", isLong ? 9.5 : 10.5);
            rig.engine.route(command);
            assertEquals("accepted", rig.finish().get("outcome").getAsString(), name);
        }
        try (var rig = new Rig()) {
            JsonObject command = rig.connectExtended("swap pending entry keeps final pair");
            rig.engine.requireSelectedStop(new com.bookmap.plugin.rong.miniviteapp.core.controllers.SelectedStop());
            rig.engine.route(command); assertEquals("accepted", rig.finish().get("outcome").getAsString());
        }
    }
    @Test void selectedStopExpiryBlocksBeforeBrokerAndExitsRemainAvailable() throws Exception {
        try (var rig = new Rig()) {
            JsonObject command = rig.connectEntry();
            var time = new java.util.concurrent.atomic.AtomicLong();
            var stop = new com.bookmap.plugin.rong.miniviteapp.core.controllers.SelectedStop(time::get);
            rig.engine.requireSelectedStop(stop); stop.select("AAPL", 9.5);
            time.set(com.bookmap.plugin.rong.miniviteapp.core.controllers.SelectedStop.LIFETIME_NS);
            rig.engine.route(command); assertEquals(0, rig.mutations.get());
        }
        try (var rig = new Rig()) {
            rig.connect(); rig.engine.requireSelectedStop(new com.bookmap.plugin.rong.miniviteapp.core.controllers.SelectedStop());
            rig.engine.route(action("KeyF"));
            assertEquals("accepted", rig.finish().get("outcome").getAsString());
            assertTrue(rig.mutations.get() > 0, "Flatten remains executable without a selected stop");
        }
    }
    @Test void flatChartDigitsAtomicallySelectHoverStopAndSubmitExactShareMarketEntry() throws Exception {
        for (boolean isLong : new boolean[]{true, false}) for (int digit : new int[]{1, 2, 3, 4, 5}) try (var rig = new Rig()) {
            rig.connectEntry();
            rig.state.getAsJsonObject("entryContext").add("fixedShares", JsonParser.parseString("[500,1000,3000,5000,7000]"));
            rig.state.addProperty("bid", 9.99); rig.state.addProperty("ask", 10.01); rig.updateState(System.currentTimeMillis());
            var selection = new com.bookmap.plugin.rong.miniviteapp.core.controllers.SelectedStop();
            rig.engine.requireSelectedStop(selection);
            selection.select("AAPL", isLong ? 8 : 12); // An unrelated older Z selection must not supply this stop.
            JsonObject command = action("Digit" + digit);
            command.addProperty("source", "bookmap_chart_hotkey"); command.addProperty("price", isLong ? 9.5 : 10.5);
            rig.engine.route(command); assertEquals("accepted", rig.finish().get("outcome").getAsString());
            JsonObject order = rig.bodies.get(0);
            assertEquals("MARKET", order.get("orderType").getAsString());
            assertEquals(new int[]{500,1000,3000,5000,7000}[digit - 1], order.getAsJsonArray("orderLegCollection").get(0).getAsJsonObject().get("quantity").getAsInt());
            assertEquals(isLong ? "BUY" : "SELL_SHORT", order.getAsJsonArray("orderLegCollection").get(0).getAsJsonObject().get("instruction").getAsString());
            for (var pair : order.getAsJsonArray("childOrderStrategies"))
                assertEquals(isLong ? 9.5 : 10.5, pair.getAsJsonObject().getAsJsonArray("childOrderStrategies").get(0).getAsJsonObject().get("stopPrice").getAsDouble());
            assertEquals(0, selection.view().get("price").getAsDouble());
        }
    }
    @Test void chartDigitsWhileHeldStillAdjustExistingExitsWithoutASelectedStop() throws Exception {
        try (var rig = new Rig()) {
            rig.connect(); rig.engine.requireSelectedStop(new com.bookmap.plugin.rong.miniviteapp.core.controllers.SelectedStop());
            JsonObject command = action("Digit1"); command.addProperty("source", "bookmap_chart_hotkey"); command.addProperty("price", 11);
            rig.engine.route(command); assertEquals("accepted", rig.finish().get("outcome").getAsString());
            assertTrue(rig.requests.stream().allMatch(request -> request.startsWith("PUT ")));
        }
    }
    @Test void flatDigitMissingButtonPendingEntryAndRetestBlockNeverReachBroker() throws Exception {
        for (String reason : new String[]{"missing", "pending", "retest", "spread", "disabled"}) try (var rig = new Rig()) {
            rig.connectEntry();
            rig.state.getAsJsonObject("entryContext").add("fixedShares", JsonParser.parseString("[500,1000]"));
            rig.state.addProperty("bid", 9.99); rig.state.addProperty("ask", 10.01);
            if (reason.equals("pending")) rig.state.add("entries", JsonParser.parseString("[{\"orderID\":\"101\",\"orderType\":\"STOP\",\"quantity\":500,\"price\":10,\"exitStopPrice\":9.5,\"isBuy\":true}]"));
            if (reason.equals("disabled")) for (var item : rig.state.getAsJsonObject("entryContext").getAsJsonArray("definitions")) item.getAsJsonObject().addProperty("enabled", false);
            rig.updateState(System.currentTimeMillis());
            JsonObject command = action(reason.equals("missing") ? "Digit3" : "Digit1");
            command.addProperty("source", "bookmap_chart_hotkey"); command.addProperty("price", reason.equals("spread") ? 10 : 9.5);
            if (reason.equals("retest")) command.addProperty("hoverLongRetestBlocked", true);
            rig.engine.route(command);
            assertEquals(0, rig.mutations.get(), reason);
            assertTrue(rig.events.stream().anyMatch(event -> event.get("type").getAsString().equals("execution_blocked")), reason);
        }
    }
    private static final class Rig implements AutoCloseable {
        final Object connection = new Object();
        final List<JsonObject> events = new CopyOnWriteArrayList<>();
        final List<Object> eventConnections = new CopyOnWriteArrayList<>();
        final List<String> requests = new CopyOnWriteArrayList<>();
        final List<String> authorizations = new CopyOnWriteArrayList<>();
        final List<JsonObject> bodies = new CopyOnWriteArrayList<>();
        final List<String> logs = new CopyOnWriteArrayList<>();
        final List<String> screen = new CopyOnWriteArrayList<>();
        final AtomicInteger mutations = new AtomicInteger();
        final HttpServer server;
        final MiniViteApp engine;
        JsonObject state = fixture("cancel only stop entries below threshold");
        volatile int mutationStatus = 204;
        volatile int rejectMutationNumber;
        volatile int readStatus = 200;
        volatile int ordersReadStatus = 200;
        volatile String readFailureBody = "", positionsBodyOverride, ordersBodyOverride, mutationBody = "";
        volatile boolean orderFilled;
        volatile boolean omitLocation, pendingSymbolOrder, closeMutationResponse;
        volatile String pendingStatus = "QUEUED";
        volatile double brokerQuantity = Double.NaN, buyingPower = 1_000_000;
        final CountDownLatch mutationEntered = new CountDownLatch(1);
        volatile CountDownLatch allowMutation;
        Rig() throws Exception {
            // Most execution-lifecycle checks need two cancellable STOP entries.
            state.getAsJsonArray("entries").get(1).getAsJsonObject().addProperty("orderType", "STOP");
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/accounts/", exchange -> {
                try {
                    authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
                    String method = exchange.getRequestMethod(), path = exchange.getRequestURI().getPath();
                    requests.add(method + " " + path);
                    if (method.equals("GET")) {
                        int status = path.equals("/accounts/hash/orders") ? ordersReadStatus : readStatus;
                        String override = status != 200 ? readFailureBody
                                : path.equals("/accounts/hash") ? positionsBodyOverride : ordersBodyOverride;
                        if (status != 200 || override != null) {
                            byte[] bytes = (override == null ? "" : override).getBytes(StandardCharsets.UTF_8);
                            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
                            if (bytes.length > 0) exchange.getResponseBody().write(bytes);
                            return;
                        }
                        JsonObject response;
                        if (path.equals("/accounts/hash")) {
                            double quantity = Double.isFinite(brokerQuantity) ? brokerQuantity : state.get("netQuantity").getAsDouble();
                            response = json("{\"securitiesAccount\":{\"positions\":[{\"instrument\":{\"symbol\":\"AAPL\"},\"longQuantity\":0,\"shortQuantity\":0}]}}");
                            var position = response.getAsJsonObject("securitiesAccount").getAsJsonArray("positions").get(0).getAsJsonObject();
                            position.addProperty("longQuantity", Math.max(0, quantity)); position.addProperty("shortQuantity", Math.max(0, -quantity));
                            var balances = new JsonObject(); balances.addProperty("buyingPower", buyingPower);
                            response.getAsJsonObject("securitiesAccount").add("currentBalances", balances);
                        } else if (path.equals("/accounts/hash/orders")) {
                            String body = pendingSymbolOrder ? "[{\"status\":\"" + pendingStatus + "\",\"orderLegCollection\":[{\"instrument\":{\"symbol\":\"AAPL\"}}]}]" : "[]";
                            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes);
                            return;
                        } else {
                            String id = path.substring(path.lastIndexOf('/') + 1);
                            JsonObject expected = findOrder(id);
                            response = new JsonObject();
                            response.addProperty("orderType", expected.get("orderType").getAsString());
                            response.addProperty("status", orderFilled ? "FILLED" : "WORKING");
                            response.addProperty("quantity", expected.get("quantity").getAsDouble());
                            response.addProperty("filledQuantity", orderFilled ? 1 : 0);
                            response.add(expected.get("orderType").getAsString().equals("STOP") ? "stopPrice" : "price", expected.get("price"));
                            boolean entry = id.equals("101") || id.equals("102");
                            boolean buy = expected.get("isBuy").getAsBoolean();
                            var leg = json("{\"instrument\":{\"assetType\":\"EQUITY\",\"symbol\":\"AAPL\"}}");
                            leg.addProperty("instruction", entry ? buy ? "BUY" : "SELL_SHORT" : buy ? "BUY_TO_COVER" : "SELL");
                            JsonArray legs = new JsonArray(); legs.add(leg); response.add("orderLegCollection", legs);
                        }
                        byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes);
                    } else {
                        int mutationNumber = mutations.incrementAndGet(); mutationEntered.countDown();
                        if (allowMutation != null) allowMutation.await(3, TimeUnit.SECONDS);
                        if (!method.equals("DELETE")) bodies.add(json(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                        if (closeMutationResponse) return;
                        if (!method.equals("DELETE") && !omitLocation) exchange.getResponseHeaders().add("Location", "/accounts/hash/orders/999");
                        byte[] bytes = mutationBody.getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(mutationNumber == rejectMutationNumber ? 400 : mutationStatus, bytes.length == 0 ? -1 : bytes.length);
                        if (bytes.length > 0) exchange.getResponseBody().write(bytes);
                    }
                } catch (Exception error) { throw new RuntimeException(error); }
                finally { exchange.close(); }
            });
            server.start();
            ExecutionLog log = new ExecutionLog() {
                public void accept(String symbol, String message) { detail(symbol, message); screen.add(symbol + ": " + message); }
                public void detail(String symbol, String message) { logs.add(symbol + ": " + message); }
                public void summary(String symbol, String message, String screenMessage) { detail(symbol, message); screen.add(symbol + ": " + screenMessage); }
            };
            engine = new MiniViteApp(new Api(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"), log::detail),
                    (client, event) -> { eventConnections.add(client); events.add(event.deepCopy()); },
                    log, com.bookmap.plugin.rong.SymbolUtils::cleanSymbol);
        }
        JsonObject findOrder(String id) {
            for (var value : state.getAsJsonArray("entries")) if (value.getAsJsonObject().get("orderID").getAsString().equals(id)) return value.getAsJsonObject();
            for (var value : state.getAsJsonArray("pairs")) for (String key : new String[]{"LIMIT", "STOP"}) {
                var pair = value.getAsJsonObject();
                if (pair.has(key) && pair.getAsJsonObject(key).get("orderID").getAsString().equals(id)) return pair.getAsJsonObject(key);
            }
            throw new AssertionError("unexpected order " + id);
        }
        void connect() {
            token(1, System.currentTimeMillis() + 120_000);
            updateState(System.currentTimeMillis()-1);
        }
        JsonObject connectEntry() {
            var stream = NativeExecutionTest.class.getResourceAsStream("/direct-entry-fixtures.json");
            var fixture = JsonParser.parseReader(new java.io.InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonArray().get(0).getAsJsonObject();
            state = fixture.getAsJsonObject("state").deepCopy();
            state.getAsJsonObject("entryContext").addProperty("observedAt", System.currentTimeMillis());
            connect();
            return fixture.getAsJsonObject("action").deepCopy();
        }
        JsonObject connectExtended(String name) {
            for (var element : ExtendedExecutionPlanTest.fixtures()) {
                var fixture = element.getAsJsonObject();
                if (!fixture.get("name").getAsString().equals(name)) continue;
                state = fixture.getAsJsonObject("state").deepCopy();
                connect(); return fixture.getAsJsonObject("action").deepCopy();
            }
            throw new AssertionError(name);
        }
        JsonObject message(String type) {
            var json = new JsonObject(); json.addProperty("type", type); return json;
        }
        void token(int generation, long expiry) {
            token(generation, expiry, "fake-access-token");
        }
        void token(int generation, long expiry, String accessToken) {
            var json = message("execution_token"); json.addProperty("generation", generation);
            json.addProperty("accessToken", accessToken); json.addProperty("accountHash", "hash"); json.addProperty("expiresAt", expiry);
            engine.receive(connection, json);
        }
        void updateState(long observedAt) {
            updateState(observedAt, System.currentTimeMillis());
        }
        void updateState(long observedAt, long quoteObservedAt) {
            state.addProperty("revision", System.nanoTime()); state.addProperty("observedAt", observedAt);
            state.addProperty("quoteObservedAt", quoteObservedAt);
            var json = message("execution_state"); json.addProperty("accountHash", "hash");
            var symbols = new JsonArray(); symbols.add(state.deepCopy()); json.add("symbols", symbols); engine.receive(connection, json);
        }
        JsonObject finish() throws Exception {
            return finish(1);
        }
        JsonObject finish(int resultCount) throws Exception {
            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < limit) {
                int count = 0;
                for (var event : events) if (event.get("type").getAsString().equals("execution_result") && ++count == resultCount) return event;
                Thread.sleep(10);
            }
            throw new AssertionError("native result timeout");
        }
        @Override public void close() { engine.close(); server.stop(0); }
    }
    @Test void nativeExecutionIsAlwaysEnabledAndMissingInputsBlockLocally() throws Exception {
        try (var rig = new Rig()) {
            assertTrue(rig.engine.status().get("enabled").getAsBoolean());
            assertTrue(rig.engine.status().get("entriesEnabled").getAsBoolean());
            assertTrue(rig.engine.status().get("exitsEnabled").getAsBoolean());
            for (var key : new String[]{"KeyC", "KeyM", "KeyF"}) {
                rig.engine.route(action(key));
                var blocked = rig.events.get(rig.events.size() - 1);
                assertEquals("execution_blocked", blocked.get("type").getAsString());
                assertTrue(blocked.get("reason").getAsString().contains("execution inputs unavailable"));
            }
            assertEquals(0, rig.mutations.get());
        }
    }
    @Test void unsupportedActionsBlockLocallyWithConfiguredInputs() throws Exception {
        try (var rig = new Rig()) {
            rig.connect(); var unsupportedButton = action("");
            unsupportedButton.addProperty("tradebook_id", "UnsupportedTradebook");
            for (var command : new JsonObject[]{action("KeyV"), unsupportedButton}) {
                rig.engine.route(command);
                var blocked = rig.events.get(rig.events.size() - 1);
                assertEquals("execution_blocked", blocked.get("type").getAsString());
                assertTrue(blocked.get("reason").getAsString().contains("unsupported native action"));
            }
            assertEquals(0, rig.mutations.get());
        }
    }
    @Test void removedTrailingActionsNeverReachBrokerWithAnOpenPosition() throws Exception {
        try (var rig = new Rig()) {
            rig.state = ExtendedExecutionPlanTest.longState(); rig.connect();
            for (String key : new String[]{"KeyJ", "KeyK", "KeyL"}) for (boolean shift : new boolean[]{false, true}) {
                JsonObject command = action(key); command.addProperty("shiftKey", shift); command.addProperty("price", 11);
                assertTrue(rig.engine.route(command));
                JsonObject blocked = rig.events.get(rig.events.size() - 1);
                assertEquals("execution_blocked", blocked.get("type").getAsString());
                assertTrue(blocked.get("reason").getAsString().contains("unsupported native action: " + key));
            }
            assertTrue(rig.requests.isEmpty());
            assertEquals(0, rig.mutations.get());
            assertTrue(rig.events.stream().noneMatch(event -> event.get("type").getAsString().equals("execution_started")));
        }
    }
    @Test void initialEntryPostsProtectedBracketWithoutWaitingForUiOrAccountReconciliation() throws Exception {
        try (var rig = new Rig()) {
            var entry = rig.connectEntry();
            rig.engine.route(entry);
            var result = rig.finish(); assertEquals("accepted", result.get("outcome").getAsString());
            assertEquals("wall_reversal_entry", result.get("action").getAsString());
            assertEquals(1, rig.mutations.get());
            assertEquals("TRIGGER", rig.bodies.get(0).get("orderStrategyType").getAsString());
            assertEquals(10, rig.bodies.get(0).getAsJsonArray("childOrderStrategies").size());
            assertEquals("RangeBoundBidReversal", result.getAsJsonObject("entry").getAsJsonObject("submitEntryResult").get("tradeBookID").getAsString());
            assertFalse(rig.engine.status().get("blocked").getAsBoolean());
        }
    }
    @Test void nativeActionsUseLocalTokens() throws Exception {
        try (var rig = new Rig()) {
            rig.connect(); assertTrue(rig.engine.status().get("enabled").getAsBoolean());
            assertTrue(rig.engine.status().get("extendedEnabled").getAsBoolean());
            assertTrue(rig.engine.route(action("KeyC")));
            assertEquals("accepted", rig.finish().get("outcome").getAsString());
            assertTrue(rig.authorizations.stream().allMatch(value -> value.equals("Bearer fake-access-token")));
        }
    }
    @Test void reloadAndSwapStayNativeWithoutAnExposurePreflight() throws Exception {
        for (String name : new String[]{"long market reload", "swap closes and reenters original long direction", "swap pending entry keeps final pair"}) {
            try (var rig = new Rig()) {
                JsonObject command = rig.connectExtended(name);
                assertTrue(rig.engine.route(command));
                assertEquals("accepted", rig.finish().get("outcome").getAsString(), name);
                assertTrue(rig.requests.stream().noneMatch(request -> request.startsWith("GET ")), name);
                assertTrue(rig.events.stream().noneMatch(event -> event.toString().contains("fake-access-token")));
            }
        }
    }
    @Test void doublePartialButtonsRouteTwoRequestsWhileHotkeysKeepOne() throws Exception {
        for (boolean reload : new boolean[]{true, false}) {
            for (boolean doubled : new boolean[]{true, false}) try (var rig = new Rig()) {
                JsonObject command;
                if (reload) command = rig.connectExtended("long market reload");
                else { rig.connect(); command = action("KeyM"); }
                if (doubled) command.addProperty("button_id", reload
                        ? "hotkey:add_2_partials" : "hotkey:market_out_2_partials");
                assertTrue(rig.engine.route(command));
                assertEquals("accepted", rig.finish().get("outcome").getAsString());
                assertEquals(doubled ? 2 : 1, rig.mutations.get());
            }
        }
    }
    @Test void blockedEntryLogsAndEmitsTheActualStartupRuleWithoutBrokerRequests() throws Exception {
        try (var rig = new Rig()) {
            var command = rig.connectEntry();
            String rule = "previous consolidation breakout on 2026-10-05: open 630.605 inside [621, 631], close 631.75";
            rig.state.getAsJsonObject("entryContext").addProperty("startupBlockReason", rule);
            rig.updateState(System.currentTimeMillis());
            assertTrue(rig.engine.route(command));
            var blocked = rig.events.stream().filter(event -> event.get("type").getAsString().equals("execution_blocked")).findFirst().orElseThrow();
            assertEquals("checkRule: startup eligibility: " + rule, blocked.get("reason").getAsString());
            assertTrue(rig.logs.stream().anyMatch(line -> line.contains(rule) && line.contains("no broker requests attempted")));
            assertEquals(0, rig.mutations.get());
        }
    }
    @Test void flatEntriesWithOtherRiskLabelsStayNative() throws Exception {
        for (String method : new String[]{"pattern 0.25R", "2 R", "unparsed method"}) try (var rig = new Rig()) {
            var command = rig.connectEntry(); command.addProperty("entry_method", method);
            assertTrue(rig.engine.route(command));
            var result = rig.finish(); assertEquals("accepted", result.get("outcome").getAsString(), method);
            assertEquals(method.equals("pattern 0.25R") ? 0.25 : method.equals("2 R") ? 2 : 1,
                    result.getAsJsonObject("entry").get("multiplier").getAsDouble(), 0.00001, method);
            assertEquals(1, rig.mutations.get());
        }
    }
    @Test void adapterCallbacksNormalizeAliasesAndReceiveWarningsAndEntryTiming() throws Exception {
        try (var rig = new Rig()) {
            var command = rig.connectEntry(); command.addProperty("symbol", "AAPL:NASDAQ:STOCKS@BMD");
            rig.state.getAsJsonObject("entryContext").addProperty("availableBuyingPower", 1);
            rig.updateState(System.currentTimeMillis());
            assertTrue(rig.engine.route(command));
            assertEquals("accepted", rig.finish().get("outcome").getAsString());
            assertTrue(rig.logs.stream().anyMatch(line -> line.contains("estimated buying power insufficient")));
            assertTrue(rig.logs.stream().anyMatch(line -> line.startsWith("AAPL: Native entry POST attempting HTTP request")));
            assertTrue(rig.logs.stream().anyMatch(line -> line.startsWith("AAPL: Native entry POST response received")));
            assertTrue(rig.logs.stream().noneMatch(line -> line.contains("fake-access-token")));
        }
    }
    @Test void sameDirectionEntriesStayNativeAndPreserveActiveTrade() throws Exception {
        for (boolean isLong : new boolean[]{true, false})
        for (String method : new String[]{"1 R", "0.25 R"}) try (var rig = new Rig()) {
            rig.connectExtended(isLong ? "long market reload" : "short market reload");
            var command = action(""); command.addProperty("tradebook_id", isLong ? "RangeBoundBidReversal" : "RangeBoundOfferReversal");
            command.addProperty("entry_method", method);
            command.addProperty("use_market_order", method.equals("1 R"));
            assertTrue(rig.engine.route(command));
            var result = rig.finish(); assertEquals("accepted", result.get("outcome").getAsString());
            assertTrue(result.getAsJsonObject("entry").get("preserveExistingTrade").getAsBoolean());
            assertEquals(1, rig.mutations.get()); assertTrue(rig.requests.stream().noneMatch(request -> request.startsWith("GET ")));
        }
    }
    @Test void pendingOrdersAndOppositeDirectionEntriesAreAlwaysNative() throws Exception {
        for (int scenario = 0; scenario < 3; scenario++) try (var rig = new Rig()) {
            rig.state = ExtendedExecutionPlanTest.longState();
            if (scenario == 0) rig.state.add("entries", json("{\"orders\":[{\"orderID\":\"101\",\"isBuy\":true,\"orderType\":\"STOP\",\"quantity\":100,\"price\":10.5}]}").getAsJsonArray("orders"));
            rig.connect();
            var command = action(""); command.addProperty("tradebook_id", scenario == 0 ? "RangeBoundBidReversal" : "RangeBoundOfferReversal");
            command.addProperty("use_market_order", scenario == 1);
            assertTrue(rig.engine.route(command));
            assertEquals("accepted", rig.finish().get("outcome").getAsString());
        }
    }
    @Test void genericBuyIsNativeWithASameDirectionPosition() throws Exception {
        try (var rig = new Rig()) {
            rig.state = ExtendedExecutionPlanTest.longState(); rig.connect();
            var command = action("KeyB");
            assertTrue(rig.engine.route(command));
            assertEquals("accepted", rig.finish().get("outcome").getAsString());
        }
    }
    @Test void acceptedProtectedEntryIsReportedEvenWhenLaterCancellationFails() throws Exception {
        try (var rig = new Rig()) {
            rig.state = ExtendedExecutionPlanTest.longState();
            rig.state.addProperty("netQuantity", 0); rig.state.add("pairs", new JsonArray());
            rig.state.add("entries", json("{\"orders\":[{\"orderID\":\"101\",\"isBuy\":true,\"orderType\":\"STOP\",\"quantity\":100,\"price\":10.5}]}").getAsJsonArray("orders"));
            rig.connect(); rig.rejectMutationNumber = 2;
            var command = action(""); command.addProperty("tradebook_id", "RangeBoundBidReversal");
            rig.engine.route(command); var result = rig.finish();
            assertEquals("partial", result.get("outcome").getAsString());
            assertTrue(result.has("entry"));
            assertEquals(1, result.get("acknowledgedRequestCount").getAsInt());
            assertEquals(1, result.get("rejectedRequestCount").getAsInt());
            assertTrue(rig.logs.stream().anyMatch(line -> line.contains("planned=2; attempted=2; acknowledged=1; rejected=1; unknown=0; notAttempted=0")));
            assertEquals(2, rig.mutations.get());
            assertTrue(rig.requests.get(0).startsWith("POST ")); assertTrue(rig.requests.get(1).startsWith("DELETE "));
        }
    }
    @Test void nativeSwapCompletesItsRequestSequence() throws Exception {
        try (var rig = new Rig()) {
            var command = rig.connectExtended("swap pending entry keeps final pair");
            rig.allowMutation = new CountDownLatch(1); assertTrue(rig.engine.route(command));
            assertTrue(rig.mutationEntered.await(3, TimeUnit.SECONDS));
            rig.allowMutation.countDown();
            assertEquals("accepted", rig.finish().get("outcome").getAsString());
            assertEquals(4, rig.mutations.get());
        }
    }
    @Test void failedAdjustmentDoesNotBlockLaterAdjustmentsOrOtherSymbols() throws Exception {
        try (var rig = new Rig()) {
            rig.connect();
            var command = action("Digit1"); command.addProperty("price", 11);
            rig.mutationStatus = 503;
            rig.engine.route(command); var failed = rig.finish();
            assertEquals("unknown", failed.get("outcome").getAsString());
            assertEquals(1, rig.mutations.get());
            assertTrue(rig.logs.stream().anyMatch(line -> line.contains("HTTP 503")));
            assertFalse(rig.engine.status().get("blocked").getAsBoolean());
            assertFalse(failed.has("requiresReview"));
            assertTrue(rig.events.stream().noneMatch(event -> event.get("type").getAsString().equals("execution_blocked")));
            rig.mutationStatus = 204;
            command.addProperty("price", 12); rig.engine.route(command);
            assertEquals("accepted", rig.finish(2).get("outcome").getAsString());
            assertEquals(2, rig.mutations.get());
            var other = rig.state.deepCopy(); other.addProperty("symbol", "MSFT");
            var update = rig.message("execution_state"); var symbols = new JsonArray(); symbols.add(other); update.add("symbols", symbols);
            rig.engine.receive(rig.connection, update);
            command.addProperty("symbol", "MSFT"); rig.engine.route(command);
            assertEquals("accepted", rig.finish(3).get("outcome").getAsString());
            assertEquals(3, rig.mutations.get());
        }
    }
    @Test void initialEntryDoesNotAddBrokerPositionOrPendingOrderRestrictions() throws Exception {
        for (int scenario = 0; scenario < 3; scenario++) try (var rig = new Rig()) {
            var entry = rig.connectEntry();
            if (scenario == 0) rig.brokerQuantity = 1;
            if (scenario == 1) rig.pendingSymbolOrder = true;
            if (scenario == 2) { rig.pendingSymbolOrder = true; rig.pendingStatus = "NEW_BROKER_STATE"; }
            rig.engine.route(entry); assertEquals("accepted", rig.finish().get("outcome").getAsString());
            assertEquals(1, rig.mutations.get());
            assertTrue(rig.requests.stream().noneMatch(request -> request.startsWith("GET ")));
        }
    }
    @Test void insufficientBuyingPowerReachesBrokerWithHalfSizedEntry() throws Exception {
        try (var rig = new Rig()) {
            var entry = rig.connectEntry(); rig.buyingPower = 1; rig.mutationStatus = 400;
            rig.state.getAsJsonObject("entryContext").addProperty("availableBuyingPower", 1);
            rig.updateState(System.currentTimeMillis()); rig.engine.route(entry);
            var result = rig.finish(); assertEquals("rejected", result.get("outcome").getAsString());
            assertTrue(result.get("reason").getAsString().contains("POST new order HTTP 400"));
            assertEquals(1, rig.mutations.get());
            assertEquals(980, rig.bodies.get(0).getAsJsonArray("orderLegCollection").get(0).getAsJsonObject().get("quantity").getAsDouble());
            assertFalse(result.has("requiresReview"));
        }
    }
    @Test void fractionalHalfSizedLegsArePassedToBrokerWithoutRounding() throws Exception {
        try (var rig = new Rig()) {
            var entry = rig.connectEntry(); rig.mutationStatus = 400;
            entry.addProperty("entry_method", "");
            rig.state.getAsJsonObject("entryContext").addProperty("fixedQuantity", 23);
            rig.state.getAsJsonObject("entryContext").addProperty("availableBuyingPower", 200);
            rig.updateState(System.currentTimeMillis()); rig.engine.route(entry);
            assertEquals("rejected", rig.finish().get("outcome").getAsString());
            assertEquals(1, rig.mutations.get());
            var body = rig.bodies.get(0);
            assertEquals(11.5, body.getAsJsonArray("orderLegCollection").get(0).getAsJsonObject().get("quantity").getAsDouble());
            assertEquals(1.0, body.getAsJsonArray("childOrderStrategies").get(0).getAsJsonObject()
                .getAsJsonArray("childOrderStrategies").get(0).getAsJsonObject()
                .getAsJsonArray("orderLegCollection").get(0).getAsJsonObject().get("quantity").getAsDouble());
            assertEquals(1.5, body.getAsJsonArray("childOrderStrategies").get(1).getAsJsonObject()
                .getAsJsonArray("childOrderStrategies").get(0).getAsJsonObject()
                .getAsJsonArray("orderLegCollection").get(0).getAsJsonObject().get("quantity").getAsDouble());
        }
    }
    @Test void missingEntryLocationLogsUnknownAndAllowsNextExplicitAction() throws Exception {
        try (var rig = new Rig()) {
            var entry = rig.connectEntry(); rig.omitLocation = true;
            rig.engine.route(entry); var result = rig.finish();
            assertEquals("unknown", result.get("outcome").getAsString());
            assertFalse(result.has("entry")); assertFalse(result.has("requiresReview"));
            assertEquals(1, rig.mutations.get());
            rig.omitLocation = false; rig.engine.route(entry);
            assertEquals("accepted", rig.finish(2).get("outcome").getAsString());
            assertEquals(2, rig.mutations.get());
        }
    }
    @Test void entryStateFailureIsLoggedWithoutBlockingFurtherExecution() throws Exception {
        try (var rig = new Rig()) {
            var entry = rig.connectEntry();
            rig.engine.route(entry); var result = rig.finish();
            var acknowledgement = rig.message("execution_entry_state"); acknowledgement.add("actionId", result.get("actionId"));
            acknowledgement.addProperty("initialized", false); acknowledgement.addProperty("reason", "state save failed");
            rig.engine.receive(rig.connection, acknowledgement);
            assertTrue(rig.logs.stream().anyMatch(line -> line.contains("entry state initialization failed: state save failed")));
            assertFalse(rig.engine.status().get("blocked").getAsBoolean());
            rig.engine.route(entry);
            assertEquals("accepted", rig.finish(2).get("outcome").getAsString());
            assertEquals(2, rig.mutations.get());
        }
    }
    @Test void directCancelHandlesEmptySuccessAndAcceptsRepeatedClicksWithoutReconciliation() throws Exception {
        try (var rig = new Rig()) {
            rig.connect(); rig.allowMutation = new CountDownLatch(1);
            rig.engine.route(action("KeyC"));
            assertTrue(rig.mutationEntered.await(3, TimeUnit.SECONDS));
            rig.engine.route(action("KeyC")); rig.allowMutation.countDown();
            assertEquals("accepted", rig.finish(2).get("outcome").getAsString());
            assertEquals(4, rig.mutations.get());
            assertTrue(rig.requests.stream().allMatch(request -> request.startsWith("DELETE ")));
            assertTrue(rig.authorizations.stream().allMatch(value -> value.equals("Bearer fake-access-token")));
            assertFalse(rig.engine.status().get("blocked").getAsBoolean());
            rig.engine.route(action("KeyC"));
            assertEquals("accepted", rig.finish(3).get("outcome").getAsString());
            assertEquals(6, rig.mutations.get());
            assertTrue(rig.events.stream().noneMatch(event -> event.toString().contains("fake-access-token")));
        }
    }
    @Test void stoppingExecutorBlocksActionsAndReportsInactiveStatus() throws Exception {
        try (var rig = new Rig()) {
            rig.connect(); rig.engine.close(); rig.engine.route(action("KeyC"));
            var blocked = rig.events.get(rig.events.size() - 1);
            assertEquals("execution_blocked", blocked.get("type").getAsString());
            assertTrue(blocked.get("reason").getAsString().contains("native executor stopped"));
            assertEquals(0, rig.mutations.get());
            assertFalse(rig.engine.status().get("enabled").getAsBoolean());
            assertFalse(rig.engine.status().get("entriesEnabled").getAsBoolean());
            assertFalse(rig.engine.status().get("exitsEnabled").getAsBoolean());
        }
    }
    @Test void nativeExitUsesClosingPutAndDoesNotBlockAnotherClickWhileRunning() throws Exception {
        try (var rig = new Rig()) {
            rig.state = fixture("market out smallest first tie"); rig.connect();
            rig.allowMutation = new CountDownLatch(1);
            rig.engine.route(action("KeyM")); assertTrue(rig.mutationEntered.await(3, TimeUnit.SECONDS));
            assertFalse(rig.engine.status().get("blocked").getAsBoolean());
            rig.engine.route(action("KeyM"));
            assertEquals(2, rig.events.stream().filter(event -> event.get("type").getAsString().equals("execution_started")).count());
            rig.allowMutation.countDown(); assertEquals("accepted", rig.finish(2).get("outcome").getAsString());
            assertEquals(2, rig.mutations.get());
            assertTrue(rig.requests.contains("PUT /accounts/hash/orders/202"));
            assertEquals("SELL", rig.bodies.get(0).getAsJsonArray("orderLegCollection").get(0).getAsJsonObject().get("instruction").getAsString());
        }
    }
    @Test void independentBatchesDispatchEveryRequestBeforeAnyResponseAndCollectFailures() throws Exception {
        for (String key : new String[]{"KeyF", "KeyG", "KeyT", "KeyC"}) for (int failureStatus : new int[]{201, 400, 503}) {
            int batchCount = key.equals("KeyG") ? 5 : 10;
            JsonObject state = fixture("flatten replaces all exit pairs");
            state.addProperty("coreRuleEnabled", false); state.addProperty("splitPartials", true);
            JsonObject template = state.getAsJsonArray("pairs").get(0).getAsJsonObject();
            JsonArray pairs = new JsonArray();
            for (int i = 0; i < 10; i++) {
                JsonObject pair = template.deepCopy();
                for (String leg : new String[]{"STOP", "LIMIT"}) {
                    pair.getAsJsonObject(leg).addProperty("orderID", "" + (100 + i * 2 + (leg.equals("STOP") ? 0 : 1)));
                    pair.getAsJsonObject(leg).addProperty("quantity", 10);
                }
                pairs.add(pair);
            }
            state.add("pairs", pairs); state.addProperty("netQuantity", 100);
            JsonArray entries = new JsonArray();
            if (key.equals("KeyC")) for (int i = 0; i < 10; i++) {
                JsonObject entry = pairs.get(i).getAsJsonObject().getAsJsonObject("STOP").deepCopy();
                entry.addProperty("orderID", "" + (500 + i)); entry.addProperty("isBuy", true); entries.add(entry);
            }
            state.add("entries", entries);
            CountDownLatch entered = new CountDownLatch(batchCount), release = new CountDownLatch(1);
            AtomicInteger sent = new AtomicInteger();
            CompletableFuture<JsonObject> finished = new CompletableFuture<>();
            int status = failureStatus;
            Api api = new Api((uri, method, headers, body) -> {
                int index = sent.incrementAndGet(); entered.countDown();
                assertTrue(release.await(3, TimeUnit.SECONDS));
                return new com.bookmap.plugin.rong.miniviteapp.ports.HttpPort.Response(
                        index == 1 && status != 201 ? status : method.equals("DELETE") ? 204 : 201,
                        "", Map.of("Location", "/orders/" + index));
            }, (symbol, message) -> { });
            try (MiniViteApp engine = new MiniViteApp(api, (client, event) -> {
                if (event.get("type").getAsString().equals("execution_result")) finished.complete(event);
            })) {
                engine.receive(this, json("{\"type\":\"execution_token\",\"accountHash\":\"fake-account\",\"accessToken\":\"fake-token\",\"expiresAt\":9999999999999}"));
                JsonObject inputs = json("{\"type\":\"execution_state\"}");
                JsonArray symbols = new JsonArray(); symbols.add(state); inputs.add("symbols", symbols); engine.receive(this, inputs);
                JsonObject command = action(key); command.addProperty("shiftKey", key.equals("KeyG"));
                command.addProperty("price", 99); engine.route(command);
                try {
                    assertTrue(entered.await(2, TimeUnit.SECONDS), key + ": all requests must start while responses are blocked");
                    assertFalse(finished.isDone(), "Refresh/result must wait for all responses");
                } finally { release.countDown(); }
                JsonObject result = finished.get(3, TimeUnit.SECONDS);
                assertEquals(batchCount, result.get("attemptedRequestCount").getAsInt());
                assertEquals(0, result.get("notAttemptedRequestCount").getAsInt());
                assertEquals(batchCount, result.getAsJsonArray("results").size());
                assertEquals(status == 201 ? "accepted" : status == 400 ? "partial" : "unknown", result.get("outcome").getAsString());
                assertEquals(status == 201 ? batchCount : batchCount - 1, result.get("acknowledgedRequestCount").getAsInt());
                assertFalse(result.has("requiresReview"));
            }
        }
    }
    @Test void swapRunsConcurrentStagesAndPreservesEntryCapture() throws Exception {
        String key = "KeyW";
        for (boolean fail : new boolean[]{false, true}) {
            JsonObject state = ExtendedExecutionPlanTest.longState();
            int firstCount = state.getAsJsonArray("pairs").size();
            CountDownLatch firstEntered = new CountDownLatch(firstCount), releaseFirst = new CountDownLatch(1);
            CountDownLatch secondEntered = new CountDownLatch(1), releaseSecond = new CountDownLatch(1);
            AtomicInteger laterRequests = new AtomicInteger();
            CompletableFuture<JsonObject> finished = new CompletableFuture<>();
            Api api = new Api((uri, method, headers, body) -> {
                if (method.equals("POST")) {
                    laterRequests.incrementAndGet(); secondEntered.countDown();
                    assertTrue(releaseSecond.await(3, TimeUnit.SECONDS));
                } else {
                    firstEntered.countDown(); assertTrue(releaseFirst.await(3, TimeUnit.SECONDS));
                    if (fail) return new com.bookmap.plugin.rong.miniviteapp.ports.HttpPort.Response(400, "rejected");
                }
                return new com.bookmap.plugin.rong.miniviteapp.ports.HttpPort.Response(method.equals("DELETE") ? 204 : 201,
                        "", Map.of("Location", "/orders/123"));
            }, (symbol, message) -> { });
            try (MiniViteApp engine = new MiniViteApp(api, (client, event) -> {
                if (event.get("type").getAsString().equals("execution_result")) finished.complete(event);
            })) {
                engine.receive(this, json("{\"type\":\"execution_token\",\"accountHash\":\"fake-account\",\"accessToken\":\"fake-token\",\"expiresAt\":9999999999999}"));
                JsonObject inputs = json("{\"type\":\"execution_state\"}");
                JsonArray symbols = new JsonArray(); symbols.add(state); inputs.add("symbols", symbols); engine.receive(this, inputs);
                engine.route(action(key));
                try {
                    assertTrue(firstEntered.await(2, TimeUnit.SECONDS), key + ": first stage must dispatch concurrently");
                    assertEquals(0, laterRequests.get(), "Dependent submissions must follow the first stage");
                    releaseFirst.countDown();
                    if (!fail) {
                        assertTrue(secondEntered.await(2, TimeUnit.SECONDS), key + ": second stage must dispatch concurrently");
                        assertFalse(finished.isDone());
                    }
                } finally { releaseFirst.countDown(); releaseSecond.countDown(); }
                JsonObject result = finished.get(3, TimeUnit.SECONDS);
                assertEquals(fail ? "rejected" : "accepted", result.get("outcome").getAsString());
                assertEquals(!fail, result.has("entry"));
                assertEquals(fail ? 0 : 1, laterRequests.get());
                assertEquals(fail ? firstCount : firstCount + laterRequests.get(), result.get("attemptedRequestCount").getAsInt());
            }
        }
    }
    @Test void flattenExecutesWithoutBookmapProviderVerification() throws Exception {
        try (var rig = new Rig()) {
            rig.state = fixture("flatten replaces all exit pairs"); rig.connect();
            rig.updateState(System.currentTimeMillis(), 0);
            rig.engine.route(action("KeyF"));
            assertEquals("accepted", rig.finish().get("outcome").getAsString());
            assertEquals(rig.state.getAsJsonArray("pairs").size(), rig.mutations.get());
            assertTrue(rig.bodies.stream().allMatch(body -> body.get("orderType").getAsString().equals("MARKET")));
        }
    }
    @Test void missingExpiredAndNearExpiryTokensAreLeftToBroker() throws Exception {
        for (int scenario = 0; scenario < 3; scenario++) try (var rig = new Rig()) {
            rig.connect(); rig.mutationStatus = 401;
            rig.token(2, System.currentTimeMillis() + (scenario == 0 ? 1000 : -1000), scenario == 2 ? "" : "fake-access-token");
            rig.engine.route(action("KeyC")); var result = rig.finish();
            assertEquals("rejected", result.get("outcome").getAsString());
            assertTrue(result.get("reason").getAsString().contains("DELETE order 101 HTTP 401"));
            assertEquals(Set.of("DELETE /accounts/hash/orders/101", "DELETE /accounts/hash/orders/102"), new HashSet<>(rig.requests));
            assertFalse(result.has("requiresReview"));
        }
    }
    @Test void tokenRefreshDoesNotInterruptRunningCancel() throws Exception {
        try (var rig = new Rig()) {
            rig.connect(); rig.allowMutation = new CountDownLatch(1); rig.engine.route(action("KeyC"));
            assertTrue(rig.mutationEntered.await(3, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (rig.logs.stream().filter(line -> line.contains(": attempting DELETE")).count() < 2 && System.nanoTime() < deadline) Thread.sleep(5);
            assertEquals(2, rig.logs.stream().filter(line -> line.contains(": attempting DELETE")).count());
            rig.token(2, System.currentTimeMillis()+120_000, "fake-refreshed-access-token");
            rig.allowMutation.countDown(); assertEquals("accepted", rig.finish().get("outcome").getAsString());
            assertEquals(2, rig.authorizations.size());
            assertTrue(rig.authorizations.stream().allMatch(value -> value.equals("Bearer fake-access-token")));
            assertEquals(2, rig.mutations.get());
        }
    }
    @Test void cancelOfFinishedOrderIsLeftToBroker() throws Exception {
        try (var rig = new Rig()) {
            rig.connect(); rig.orderFilled = true; rig.mutationStatus = 400; rig.engine.route(action("KeyC"));
            assertEquals("rejected", rig.finish().get("outcome").getAsString());
            assertEquals(Set.of("DELETE /accounts/hash/orders/101", "DELETE /accounts/hash/orders/102"), new HashSet<>(rig.requests));
        }
    }
    @Test void oldAccountQuotesAndEntryContextDoNotBlockDispatch() throws Exception {
        try (var rig = new Rig()) {
            rig.connect(); rig.updateState(System.currentTimeMillis()-60_000, 0);
            rig.engine.route(action("KeyC")); assertEquals("accepted", rig.finish().get("outcome").getAsString());
            assertEquals(2, rig.mutations.get());
        }
        try (var rig = new Rig()) {
            var entry = rig.connectEntry();
            rig.state.getAsJsonObject("entryContext").addProperty("observedAt", System.currentTimeMillis()-60_000);
            rig.updateState(System.currentTimeMillis()-60_000, 0);
            rig.engine.route(entry); assertEquals("accepted", rig.finish().get("outcome").getAsString());
            assertEquals(1, rig.mutations.get());
        }
    }
    @Test void exitsSubmitWithoutPositionProtectiveOrderOrReadPreflight() throws Exception {
        for (String key : new String[]{"KeyM", "KeyF", "Digit1", "KeyT"}) {
            for (int readStatus : new int[]{200, 503}) try (var rig = new Rig()) {
                rig.state = fixture("flatten replaces all exit pairs");
                rig.state.addProperty("coreRuleEnabled", false); rig.state.addProperty("splitPartials", true);
                rig.connect(); rig.brokerQuantity = -1; rig.orderFilled = true; rig.readStatus = readStatus;
                var command = action(key); command.addProperty("price", 99);
                rig.engine.route(command);
                assertEquals("accepted", rig.finish().get("outcome").getAsString(), key);
                assertTrue(rig.mutations.get() > 0, key);
                assertTrue(rig.requests.stream().noneMatch(request -> request.startsWith("GET ")), key);
            }
        }
    }
    @Test void streamingEntryPricesAndDayRangeOverrideLaterAccountSnapshots() throws Exception {
        try (var rig = new Rig()) {
            var entry = rig.connectEntry();
            // Streaming data may arrive before the next account snapshot.
            var market = rig.message("execution_market_data"); market.addProperty("symbol", "AAPL");
            market.addProperty("currentPrice", 10.25); market.addProperty("bid", 10.2); market.addProperty("ask", 10.3);
            market.addProperty("highOfDay", 10.2); market.addProperty("lowOfDay", 9.4);
            rig.engine.receive(rig.connection, market);
            rig.updateState(System.currentTimeMillis()); // Still has the old price/quote/day levels.
            var otherSymbol = market.deepCopy(); otherSymbol.addProperty("symbol", "MSFT");
            otherSymbol.addProperty("ask", 100); rig.engine.receive(rig.connection, otherSymbol);
            rig.engine.route(entry); var result = rig.finish();
            assertEquals("accepted", result.get("outcome").getAsString());
            assertEquals(10.3, result.getAsJsonObject("entry").get("entryPrice").getAsDouble());
            assertEquals(10.2, result.getAsJsonObject("entry").get("highOfDay").getAsDouble());
            assertEquals(9.4, result.getAsJsonObject("entry").get("lowOfDay").getAsDouble());
            assertEquals(10.31, rig.bodies.get(0).get("stopPrice").getAsDouble());
        }
        try (var rig = new Rig()) {
            var entry = rig.connectEntry(); entry.addProperty("use_market_order", true);
            var market = json("{\"type\":\"execution_market_data\",\"symbol\":\"AAPL\",\"currentPrice\":10.25,\"bid\":10.2,\"ask\":10.3,\"highOfDay\":10.3,\"lowOfDay\":9.4}");
            rig.engine.receive(rig.connection, market); rig.engine.route(entry);
            assertEquals(10.3, rig.finish().getAsJsonObject("entry").get("entryPrice").getAsDouble());
            assertEquals("MARKET", rig.bodies.get(0).get("orderType").getAsString());
        }
    }
    @Test void streamingBidClampsExitStopWithoutWaitingForAccountRefresh() throws Exception {
        try (var rig = new Rig()) {
            rig.state = fixture("flatten replaces all exit pairs"); rig.state.addProperty("coreRuleEnabled", false);
            rig.connect();
            var market = json("{\"type\":\"execution_market_data\",\"symbol\":\"AAPL\",\"currentPrice\":100,\"bid\":97,\"ask\":101,\"highOfDay\":101,\"lowOfDay\":90}");
            rig.engine.receive(rig.connection, market); rig.updateState(System.currentTimeMillis());
            var command = action("Digit1"); command.addProperty("price", 99); rig.engine.route(command);
            assertEquals("accepted", rig.finish().get("outcome").getAsString());
            assertEquals(97, rig.bodies.get(0).get("stopPrice").getAsDouble());
            assertTrue(rig.requests.stream().noneMatch(request -> request.startsWith("GET ")));
        }
    }
    @Test void initialEntriesSubmitWithoutExperimentalBrokerPreflight() throws Exception {
        try (var rig = new Rig()) {
            var entry = rig.connectEntry();
            rig.readStatus = 401; rig.ordersReadStatus = 503;
            rig.positionsBodyOverride = "{not valid JSON"; rig.ordersBodyOverride = "{not valid JSON";
            rig.engine.route(entry); var result = rig.finish();
            assertEquals("accepted", result.get("outcome").getAsString());
            assertEquals(1, rig.mutations.get());
            assertTrue(rig.requests.stream().noneMatch(request -> request.startsWith("GET ")));
        }
    }
    @Test void connectionFailureShowsTheUnderlyingCauseAndConfirmsNoEntrySent() throws Exception {
        try (var rig = new Rig()) {
            var entry = rig.connectEntry(); rig.server.stop(0); rig.engine.route(entry);
            var result = rig.finish(); String reason = result.get("reason").getAsString();
            assertEquals("unknown", result.get("outcome").getAsString());
            assertTrue(reason.contains("POST new order")); assertTrue(reason.contains("ConnectException"));
            assertTrue(reason.contains("broker outcome unknown")); assertEquals(0, rig.mutations.get());
        }
    }
    @Test void lostMutationResponseNamesTheOrderAndPreservesUnknownOutcome() throws Exception {
        try (var rig = new Rig()) {
            var entry = rig.connectEntry(); rig.closeMutationResponse = true; rig.engine.route(entry);
            var result = rig.finish(); String reason = result.get("reason").getAsString();
            assertEquals("unknown", result.get("outcome").getAsString());
            assertTrue(reason.contains("POST new order failed")); assertTrue(reason.contains("IOException"));
            assertTrue(reason.contains("broker outcome unknown")); assertFalse(result.has("requiresReview"));
            assertEquals(1, rig.mutations.get());
            assertEquals(1, result.get("unknownRequestCount").getAsInt());
            assertEquals(0, result.get("acknowledgedRequestCount").getAsInt());
            rig.closeMutationResponse = false; rig.engine.route(entry);
            assertEquals("accepted", rig.finish(2).get("outcome").getAsString());
            assertEquals(2, rig.mutations.get());
        }
    }
    @Test void brokerMutationDetailsReachLifecycleLogsWithoutBlocking() throws Exception {
        for (int status : new int[]{400, 503}) try (var rig = new Rig()) {
            rig.connect(); rig.mutationStatus = status;
            rig.mutationBody = "{\"message\":\"Cannot cancel this order\",\"refreshToken\":\"fake-refresh-token\"}";
            rig.engine.route(action("KeyC")); String reason = rig.finish().get("reason").getAsString();
            assertTrue(reason.contains("DELETE order 101 HTTP " + status));
            assertTrue(reason.contains("Cannot cancel this order")); assertFalse(reason.contains("fake-refresh-token"));
            assertTrue(rig.logs.stream().anyMatch(line -> line.contains("Cannot cancel this order")));
            assertFalse(rig.engine.status().get("blocked").getAsBoolean());
            rig.mutationStatus = 204; rig.engine.route(action("KeyC"));
            assertEquals("accepted", rig.finish(2).get("outcome").getAsString());
            assertEquals(4, rig.mutations.get());
        }
    }
    @Test void badUpdatesAndPlanErrorsExposeTheirCauseToViteApp() throws Exception {
        try (var rig = new Rig()) {
            rig.connect(); rig.engine.receive(rig.connection, json("{\"type\":\"execution_state\",\"symbols\":[\"bad state\"]}"));
            assertTrue(rig.events.stream().anyMatch(event -> event.get("type").getAsString().equals("execution_rejected")
                    && event.get("reason").getAsString().contains("IllegalStateException")));
            rig.engine.unregister("AAPL"); rig.engine.route(action("KeyC"));
            assertTrue(rig.events.stream().anyMatch(event -> event.get("type").getAsString().equals("execution_blocked")
                    && event.get("reason").getAsString().contains("execution inputs unavailable")));
            assertEquals(0, rig.mutations.get());
        }
        var error = new java.io.IOException("GET positions failed", new javax.net.ssl.SSLHandshakeException("untrusted certificate; Bearer fake-access-token"));
        String reason = ExecutionDiagnostics.describe(error);
        assertTrue(reason.contains("SSLHandshakeException: untrusted certificate")); assertFalse(reason.contains("fake-access-token"));
    }
    @Test void ambiguousBrokerFailureDoesNotBlockNextExplicitAction() throws Exception {
        try (var rig = new Rig()) {
            rig.connect(); rig.mutationStatus = 503; rig.engine.route(action("KeyC"));
            assertEquals("unknown", rig.finish().get("outcome").getAsString());
            assertEquals(2, rig.mutations.get());
            assertFalse(rig.engine.status().get("blocked").getAsBoolean());
            assertFalse(rig.engine.status().has("requiresReview"));
            rig.mutationStatus = 200; rig.engine.route(action("KeyC"));
            assertEquals("accepted", rig.finish(2).get("outcome").getAsString());
            assertEquals(4, rig.mutations.get());
        }
    }
    @Test void updatesExecuteWithoutHandshakeSessionIdOrAccountMatching() throws Exception {
        try (var rig = new Rig()) {
            rig.connect();
            var token = rig.message("execution_token"); token.addProperty("accountHash", "updated-hash");
            token.addProperty("accessToken", "fake-refreshed-access-token"); token.addProperty("expiresAt", System.currentTimeMillis()+120_000);
            rig.engine.receive(rig.connection, token);
            // A restarted app can send a lower revision; state need not carry an account or session ID.
            rig.state.addProperty("revision", 1);
            var state = rig.message("execution_state"); var symbols = new JsonArray(); symbols.add(rig.state.deepCopy());
            state.add("symbols", symbols); rig.engine.receive(rig.connection, state);
            rig.engine.route(action("KeyC")); assertEquals("accepted", rig.finish().get("outcome").getAsString());
            assertEquals(Set.of("DELETE /accounts/updated-hash/orders/101", "DELETE /accounts/updated-hash/orders/102"), new HashSet<>(rig.requests));
            assertTrue(rig.authorizations.stream().allMatch(value -> value.equals("Bearer fake-refreshed-access-token")));
            assertFalse(rig.engine.status().has("epoch"));
            assertTrue(rig.events.stream().noneMatch(event -> event.get("type").getAsString().equals("execution_session")));
        }
    }
    @Test void reconnectReceivesRunningResultWithoutSessionReview() throws Exception {
        try (var rig = new Rig()) {
            rig.connect(); rig.allowMutation = new CountDownLatch(1); rig.engine.route(action("KeyC"));
            assertTrue(rig.mutationEntered.await(3, TimeUnit.SECONDS));
            Object reconnected = new Object();
            var state = rig.message("execution_state"); var symbols = new JsonArray(); symbols.add(rig.state.deepCopy());
            state.add("symbols", symbols); rig.engine.receive(reconnected, state);
            rig.allowMutation.countDown(); var result = rig.finish();
            assertEquals("accepted", result.get("outcome").getAsString());
            assertFalse(result.has("requiresReview")); assertEquals(2, rig.mutations.get());
            assertSame(reconnected, rig.eventConnections.get(rig.eventConnections.size()-1));
            rig.state.add("entries", new JsonArray()); rig.updateState(System.currentTimeMillis()+10);
            assertFalse(rig.engine.status().get("blocked").getAsBoolean());
        }
    }
    @Test void acceptedPendingTriggerPutReportsMetadataWithoutPostingAnotherEntry() throws Exception {
        try (var rig = new Rig()) {
            rig.state = ExtendedExecutionPlanTest.longState(); rig.state.addProperty("netQuantity", 0); rig.state.add("pairs", new JsonArray());
            rig.state.add("entries", JsonParser.parseString("[{\"orderID\":\"101\",\"orderType\":\"STOP\",\"quantity\":10,\"price\":10.5,\"exitStopPrice\":9.5,\"isBuy\":true}]").getAsJsonArray());
            rig.state.getAsJsonObject("entryContext").add("longTrade", WorkflowExecutionTest.active()); rig.state.getAsJsonObject("entryContext").addProperty("lowOfDay", 9);
            rig.connect(); assertTrue(rig.engine.route(action("RefreshEntryStop"))); var result = rig.finish();
            assertEquals("accepted", result.get("outcome").getAsString()); assertTrue(result.has("entry")); assertEquals(1, rig.mutations.get());
            assertEquals(1, rig.requests.size()); assertTrue(rig.requests.get(0).startsWith("PUT ")); assertEquals("TRIGGER", rig.bodies.get(0).get("orderStrategyType").getAsString());
        }
    }
}
