package com.bookmap.plugin.rong;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;

import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

import com.bookmap.plugin.rong.patterns.Direction;
import com.bookmap.plugin.rong.patterns.PatternType;
import com.bookmap.plugin.rong.miniviteapp.models.Candle;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.BookmapSizeCap;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.WallOut;
import com.bookmap.plugin.rong.tradebuttons.TradebookButtonGroup;
import com.bookmap.plugin.rong.tradebuttons.HotkeyRiskSelection;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

public class SignalWebSocketServer extends WebSocketServer {
    private com.bookmap.plugin.rong.pricelines.SelectedStopManager selectedStopManager;
    private com.bookmap.plugin.rong.pricelines.PremarketStopLineManager premarketStopManager;
    private final Map<String, JsonObject> premarketStops = new ConcurrentHashMap<>();
    public JsonObject premarketStop(String symbol) { return premarketStops.getOrDefault(SymbolUtils.cleanSymbol(symbol), new JsonObject()).deepCopy(); }
    public void updatePremarketStop(String symbol, JsonObject value) {
        premarketStops.put(SymbolUtils.cleanSymbol(symbol), value.deepCopy());
        if (premarketStopManager != null) premarketStopManager.update(symbol, value);
    }
    public void setSelectedStopStore(com.bookmap.plugin.rong.pricelines.PriceLineStore store) {
        selectedStopManager = new com.bookmap.plugin.rong.pricelines.SelectedStopManager(store);
        premarketStopManager = new com.bookmap.plugin.rong.pricelines.PremarketStopLineManager(store);
    }
    public void updateSelectedStop(JsonObject stop) {
        String symbol = getString(stop, "symbol");
        double price = stop.has("price") ? stop.get("price").getAsDouble() : 0;
        int remainingSeconds = stop.has("remainingSeconds") ? stop.get("remainingSeconds").getAsInt() : 0;
        if (selectedStopManager != null) selectedStopManager.update(symbol, price, remainingSeconds);
        ActionLogWindow.updateSelectedStop(symbol, price, remainingSeconds);
    }
    private final HotkeyRiskSelection hotkeyRiskSelection = new HotkeyRiskSelection();

    public HotkeyRiskSelection getHotkeyRiskSelection() {
        return hotkeyRiskSelection;
    }

    private final Map<String, JsonObject> targetMarkets = new ConcurrentHashMap<>();
    private final Map<String, Long> targetMarketBroadcastAt = new ConcurrentHashMap<>();
    public void updateTargetMarket(JsonObject value) {
        String symbol = value.get("symbol").getAsString();
        JsonObject old = targetMarkets.put(symbol, value.deepCopy());
        if (old == null || !old.get("sessionDate").equals(value.get("sessionDate"))
                || !old.get("atr").equals(value.get("atr")) || !old.get("lowOfDay").equals(value.get("lowOfDay"))
                || !old.get("highOfDay").equals(value.get("highOfDay"))
                || value.get("timestamp").getAsLong() - targetMarketBroadcastAt.getOrDefault(symbol, 0L) >= 10000) {
            targetMarketBroadcastAt.put(symbol, value.get("timestamp").getAsLong()); JsonObject publication = value.deepCopy(); publications.add(publication::toString);
        }
    }
    private final java.util.concurrent.ConcurrentLinkedQueue<Runnable> observationQueue = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final ConsumerPublicationBatch publications = new ConsumerPublicationBatch(this::broadcast);
    private final CairoLiveFeed cairoLive = new CairoLiveFeed(this::broadcast, publications);

    void publishCairoChart(String symbol, String mode) { cairoLive.chart(symbol, mode, true); }

    void publishCairoTrade(String symbol, String mode, double price, long time, int size, ReplayVwap vwap) {
        cairoLive.observeTrade(symbol, mode, price, time, size, vwap);
    }

    void publishCairoAccount(JsonObject account, long asOf) { cairoLive.account(account, asOf); }
    private final java.util.concurrent.ScheduledExecutorService observationWorker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "cairo-patterns"); t.setDaemon(true); return t; });
    private final Map<String, com.bookmap.plugin.rong.signal.CairoPatternFeed> patternFeeds = new ConcurrentHashMap<>();
    public void registerPatterns(String alias, com.bookmap.plugin.rong.signal.CairoPatternFeed feed) { patternFeeds.put(alias, feed); }
    private java.util.function.Consumer<JsonObject> tradingDispatch = action -> PluginLog.action(SymbolUtils.cleanSymbol(getString(action, "symbol")), "Native runtime unavailable; no action sent");
    public void setTradingDispatch(java.util.function.Consumer<JsonObject> dispatch) { tradingDispatch = dispatch; }
    private final Map<String, String> premarketShares = new ConcurrentHashMap<>();
    private java.util.function.BooleanSupplier premarketMode = () -> false;
    public void setPremarketMode(java.util.function.BooleanSupplier enabled) { premarketMode = enabled; }
    public void setPremarketShares(String symbol, String shares) { premarketShares.put(SymbolUtils.cleanSymbol(symbol), shares); }
    public void removePremarketShares(String symbol) { premarketShares.remove(SymbolUtils.cleanSymbol(symbol)); }
    private final Map<String, java.util.function.Consumer<String>> premarketStatus = new ConcurrentHashMap<>();
    public void registerPremarketStatus(String symbol, java.util.function.Consumer<String> listener) { premarketStatus.put(SymbolUtils.cleanSymbol(symbol), listener); }
    public void unregisterPremarketStatus(String symbol) { premarketStatus.remove(SymbolUtils.cleanSymbol(symbol)); }
    public void publishPremarketStatus(String symbol, String text) {
        java.util.function.Consumer<String> listener = premarketStatus.get(SymbolUtils.cleanSymbol(symbol));
        if (listener != null) listener.accept(text);
    }
    private final Map<String, PremarketSizeThreshold> sizeThresholds = new ConcurrentHashMap<>();
    private final Map<String, SessionOrderSizeTracker> sessionOrderSizes = new ConcurrentHashMap<>();
    private final Set<String> sessionHistoryLoading = ConcurrentHashMap.newKeySet();
    private final Map<String, java.util.function.BooleanSupplier> marketDataHealth = new ConcurrentHashMap<>();
    private final Map<String, JsonObject> premarketInsideQuotes = new ConcurrentHashMap<>();
    private final Map<String, java.util.function.Supplier<JsonObject>> marketDataStatus = new ConcurrentHashMap<>();
    void registerMarketDataStatus(String symbol, java.util.function.Supplier<JsonObject> status) {
        marketDataStatus.put(SymbolUtils.cleanSymbol(symbol), status);
    }
    void registerMarketDataHealth(String symbol, java.util.function.BooleanSupplier health) {
        marketDataHealth.put(SymbolUtils.cleanSymbol(symbol), health);
    }
    private boolean marketDataHealthy(String symbol) {
        java.util.function.Supplier<JsonObject> status = marketDataStatus.get(symbol);
        if (status != null) return status.get().get("healthy").getAsBoolean();
        java.util.function.BooleanSupplier health = marketDataHealth.get(symbol);
        return health == null || health.getAsBoolean();
    }
    public void beginSessionHistory(String symbol) { sessionHistoryLoading.add(SymbolUtils.cleanSymbol(symbol)); }
    public void finishSessionHistory(String symbol) {
        String clean = SymbolUtils.cleanSymbol(symbol);
        if (sessionHistoryLoading.remove(clean)) {
            JsonObject cap = entrySizeCap(clean);
            PluginLog.detail(clean, "Bookmap session fill history checked: largest=" + cap.get("largestOrderSize")
                    + " shares; required=" + cap.get("requiredOrderSize") + "; session=" + cap.get("sessionDate"));
        }
    }
    public void observeSessionHistoricalTrade(String symbol, int price, int size, Boolean buyAggressor, long timestampNs) {
        if (price <= 0 || size <= 0) return;
        String clean = SymbolUtils.cleanSymbol(symbol);
        OrderBookState book = symbolToOrderBook.get(clean); Double pips = symbolToPips.get(clean);
        if (book == null || pips == null || !Double.isFinite(pips) || pips <= 0) return;
        sessionOrderSizes.computeIfAbsent(clean, ignored -> new SessionOrderSizeTracker()).onHistoricalTrade(
                BookmapPriceNormalizer.toWirePrice(price, pips), size, buyAggressor, timestampNs, book, pips);
    }
    public void observeSessionDepth(String symbol, boolean isBid, int price, int size, long timestampNs) {
        if (price <= 0) return;
        String clean = SymbolUtils.cleanSymbol(symbol);
        OrderBookState book = symbolToOrderBook.get(clean); Double pips = symbolToPips.get(clean);
        if (book == null || pips == null || !Double.isFinite(pips) || pips <= 0) return;
        sessionOrderSizes.computeIfAbsent(clean, ignored -> new SessionOrderSizeTracker())
                .onDepth(isBid, BookmapPriceNormalizer.toWirePrice(price, pips), size, timestampNs, book, pips);
    }
    public void observeSessionTime(String symbol, long timestampNs) {
        String clean = SymbolUtils.cleanSymbol(symbol);
        if (clean.isEmpty()) return;
        symbolToRegularSessionHighLow.computeIfAbsent(clean, ignored -> new RegularSessionHighLowTracker()).onTimestamp(timestampNs);
        OrderBookState book = symbolToOrderBook.get(clean); Double pips = symbolToPips.get(clean);
        if (book == null || pips == null || !Double.isFinite(pips) || pips <= 0) return;
        sessionOrderSizes.computeIfAbsent(clean, ignored -> new SessionOrderSizeTracker()).advance(timestampNs, book, pips);
    }
    public void observeSessionTrade(String symbol, int price, int size, Boolean buyAggressor, long timestampNs, boolean ready) {
        if (price <= 0 || size <= 0) return;
        String clean = SymbolUtils.cleanSymbol(symbol);
        OrderBookState book = symbolToOrderBook.get(clean); Double pips = symbolToPips.get(clean);
        if (book == null || pips == null || !Double.isFinite(pips) || pips <= 0) return;
        sessionOrderSizes.computeIfAbsent(clean, ignored -> new SessionOrderSizeTracker()).onTrade(
                BookmapPriceNormalizer.toWirePrice(price, pips), size, buyAggressor, timestampNs, ready, book, pips);
    }
    public void observeSessionBbo(String symbol, int bid, int ask, long timestampNs) {
        String clean = SymbolUtils.cleanSymbol(symbol);
        OrderBookState book = symbolToOrderBook.get(clean); Double pips = symbolToPips.get(clean);
        if (book == null || pips == null || !Double.isFinite(pips) || pips <= 0) return;
        JsonObject inside = new JsonObject();
        inside.addProperty("bid", bid > 0 ? BookmapPriceNormalizer.toWirePrice(bid, pips) : 0);
        inside.addProperty("ask", ask > 0 ? BookmapPriceNormalizer.toWirePrice(ask, pips) : 0);
        inside.addProperty("receivedAt", System.currentTimeMillis()); premarketInsideQuotes.put(clean, inside);
        sessionOrderSizes.computeIfAbsent(clean, ignored -> new SessionOrderSizeTracker()).onBbo(
                bid > 0 ? BookmapPriceNormalizer.toWirePrice(bid, pips) : Double.NaN,
                ask > 0 ? BookmapPriceNormalizer.toWirePrice(ask, pips) : Double.NaN, timestampNs, book, pips);
    }
    public JsonObject entrySizeCap(String symbol) {
        String clean = SymbolUtils.cleanSymbol(symbol);
        SessionOrderSizeTracker tracker = sessionOrderSizes.get(clean);
        PremarketSizeThreshold policy = sizeThresholds.get(clean);
        int required = policy == null ? PremarketSizeThreshold.FALLBACK : policy.threshold();
        JsonObject cap = new JsonObject();
        // One coherent tracker snapshot serves entries, the Trade window, and Bid Breakdown.
        if (tracker == null) { fillSizeCap(cap, null, null, false, "", required); }
        else synchronized (tracker) {
            fillSizeCap(cap, tracker.largestObservation(), tracker.rollingObservation(required),
                    tracker.available(), tracker.sessionDate(), required);
        }
        boolean loading = sessionHistoryLoading.contains(clean);
        cap.addProperty("historyLoading", loading);
        if (loading) cap.addProperty("available", false);
        java.util.function.Supplier<JsonObject> statusProvider = marketDataStatus.get(clean);
        JsonObject processing = statusProvider == null ? null : statusProvider.get();
        if (processing != null) for (var field : processing.entrySet()) cap.add(field.getKey(), field.getValue());
        if (processing != null ? !processing.get("healthy").getAsBoolean() : !marketDataHealthy(clean)) {
            cap.addProperty("available", false);
            cap.addProperty("processingDelayed", true);
        }
        BookmapSizeCap.setSessionTime(cap, liquidityClock.getAsLong());
        return cap;
    }
    private static void fillSizeCap(JsonObject cap, SessionOrderSizeTracker.Observation counted,
            SessionOrderSizeTracker.RollingObservation rolling,
            boolean available, String sessionDate, int required) {
        long largest = counted == null ? 0 : counted.size;
        long rollingSize = rolling == null ? 0 : rolling.size;
        cap.addProperty("largestOrderSize", largest); cap.addProperty("requiredOrderSize", required);
        cap.addProperty("rollingOrderSize", rollingSize);
        cap.addProperty("rollingContributorMinimum", BookmapSizeCap.rollingContributorMinimum(required));
        cap.addProperty("rollingWindowMillis", SessionOrderSizeTracker.ROLLING_WINDOW_NS / 1_000_000L);
        cap.addProperty("mode", BookmapSizeCap.ACTIVE_MODE.name()); cap.addProperty("available", available);
        cap.addProperty("maxRiskMultiple", (double) Math.max(largest, rollingSize) / required);
        cap.addProperty("sessionDate", sessionDate);
        cap.addProperty("evidenceBasis", counted != null && counted.historicalPrint ? "historicalTrade" : "wallExecutions");
        if (counted != null) {
            cap.addProperty("largestOrderPrice", counted.price);
            cap.addProperty("largestOrderSide", counted.isBid ? "bid" : "offer");
            cap.addProperty("largestOrderObservedAt", counted.timestampNs / 1_000_000L);
        }
        if (rolling != null) {
            cap.addProperty("rollingOrderSide", rolling.isBid ? "bid" : "offer");
            cap.addProperty("rollingOrderObservedAt", rolling.timestampNs / 1_000_000L);
            cap.addProperty("rollingContributorCount", rolling.contributors);
        }
    }
    public void registerSizeThreshold(String symbol, PremarketSizeThreshold threshold) { sizeThresholds.put(SymbolUtils.cleanSymbol(symbol), threshold); }
    public String premarketVolumeUnavailableReason(String symbol) {
        PremarketSizeThreshold value = sizeThresholds.get(SymbolUtils.cleanSymbol(symbol));
        return value == null ? "history unavailable" : value.unavailableReason();
    }
    public double premarketShareVolume(String symbol) {
        PremarketSizeThreshold value = sizeThresholds.get(SymbolUtils.cleanSymbol(symbol));
        return value == null ? Double.NaN : value.volume();
    }
    private WallThreshold effectiveThreshold(String symbol, OrderBookState book, int floor) {
        PremarketSizeThreshold value = sizeThresholds.get(symbol);
        return value == null ? WallThreshold.from(book, floor, orderbookPercentile)
                : new WallThreshold(value.threshold(), 0, value.threshold());
    }
    private java.util.function.IntSupplier wallThresholdFloor = () -> WallThresholdConfig.DEFAULT_THRESHOLD_FLOOR;
    public void setWallThresholdFloor(java.util.function.IntSupplier supplier) { wallThresholdFloor = supplier; }
    /** All local actions go directly to the standalone runtime. */
    public void dispatchTradingAction(JsonObject action) {
        JsonObject local = action.deepCopy(); String key = getString(local, "keyCode"); if (key.isEmpty()) key = getString(local, "key_code");
        if (key.equals("KeyL")) {
            String symbol = SymbolUtils.cleanSymbol(getString(local, "symbol"));
            if (!premarketMode.getAsBoolean() || !premarketShares.containsKey(symbol)) {
                PluginLog.action(symbol, "Hover + L ignored: enable premarket trading and enter shares in this chart's panel"); return;
            }
            try {
                double price = com.bookmap.plugin.rong.miniviteapp.runtime.PremarketTrading.snapChartPrice(getWirePrice(local, "price"));
                JsonObject limit = com.bookmap.plugin.rong.tradebuttons.PremarketTradingPanel.fixedAction(symbol, "hover_limit", premarketShares.get(symbol), Double.toString(price));
                limit.add("hoverQuote", premarketQuote(symbol)); tradingDispatch.accept(limit);
            } catch (IllegalArgumentException error) { String reason = "Hover + L blocked: " + error.getMessage(); PluginLog.action(symbol, reason); publishPremarketStatus(symbol, reason); }
            return;
        }
        if (key.matches("Digit[1-9]") && premarketMode.getAsBoolean()
                && com.bookmap.plugin.rong.miniviteapp.core.marketdata.MarketClock.isExtendedTradingTime(System.currentTimeMillis())) {
            AccountStateDefinition shown = symbolToAccountState.get(SymbolUtils.cleanSymbol(getString(local, "symbol")));
            boolean hasManual = shown != null && shown.getOpenOrders().stream().anyMatch(order -> "PREMARKET".equals(order.getRole()));
            if (hasManual || com.bookmap.plugin.rong.miniviteapp.core.marketdata.MarketClock.isExtendedTradingTime(System.currentTimeMillis())) {
                String id = ""; int index = Integer.parseInt(key.substring(5));
                if (shown != null) for (AccountOrderDefinition order : shown.getOpenOrders())
                    if ("PREMARKET".equals(order.getRole()) && order.getPairIndex() == index) id = order.getOrderId();
                local.addProperty("premarketOrderId", id);
            }
        }
        boolean hoverShareDigit = key.matches("Digit[1-5]") && getString(local, "source").equals("bookmap_chart_hotkey");
        if (hoverShareDigit) {
            String symbol = getString(local, "symbol");
            Double bid = getMarketEntryEstimate(symbol, false), ask = getMarketEntryEstimate(symbol, true);
            local.addProperty("hoverEntryBid", bid == null ? 0 : bid);
            local.addProperty("hoverEntryAsk", ask == null ? 0 : ask);
            EntryRetestState retest = getEntryRetestState(symbol);
            local.addProperty("hoverLongRetestBlocked", retest.isEntryRetestBlocked(true));
            local.addProperty("hoverShortRetestBlocked", retest.isEntryRetestBlocked(false));
            appendRegularSessionHighLow(symbol, local);
        }
        if (key.equals("KeyB") || key.equals("KeyS") || key.isEmpty() && !getString(local, "tradebook_id").isEmpty()) {
            boolean isLong = key.equals("KeyB") || key.isEmpty() && getBoolean(local, "sideIsLong");
            EntryRetestState retest = getEntryRetestState(getString(local, "symbol"));
            local.addProperty("retest_blocked", retest.isEntryRetestBlocked(isLong));
            if (retest.isEntryRetestPending(isLong)) local.addProperty("retest_warning", isLong ? "wait for bid retest" : "wait for offer retest");
        }
        if (hoverShareDigit || key.equals("KeyB") || key.equals("KeyS") || key.equals("KeyW")
                || key.isEmpty() && !getString(local, "tradebook_id").isEmpty())
            local.add("orderbook", entryWallSnapshot(getString(local, "symbol")));
        if (WallOut.count(local) > 0)
            local.add("orderbook", wallOutSnapshot(getString(local, "symbol")));
        tradingDispatch.accept(local);
    }
    JsonObject entryWallSnapshot(String symbol) {
        return wallSnapshot(symbol, false);
    }
    JsonObject wallOutSnapshot(String symbol) {
        return wallSnapshot(symbol, true);
    }
    private JsonObject wallSnapshot(String symbol, boolean wallOut) {
        JsonObject result = new JsonObject();
        BookmapPriceNormalizer.addWirePriceUnit(result);
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        if (!marketDataHealthy(cleanSymbol)) return result;
        OrderBookState book = symbolToOrderBook.get(cleanSymbol);
        Double pips = symbolToPips.get(cleanSymbol);
        if (book == null || pips == null || !Double.isFinite(pips) || pips <= 0) return result;
        synchronized (book) {
            int minimum = wallOut ? WallOut.MINIMUM_SIZE
                    : effectiveThreshold(cleanSymbol, book, wallThresholdFloor.getAsInt()).effectiveMinSize;
            result.addProperty("effectiveWallThreshold", minimum);
            result.addProperty("tickSize", pips);
            for (boolean bid : new boolean[]{true, false}) {
                JsonArray levels = new JsonArray();
                for (Map.Entry<Integer, Integer> level : book.getLevelsSnapshot(bid).entrySet()) {
                    if (level.getKey() <= 0 || level.getValue() < minimum) continue;
                    JsonArray value = new JsonArray();
                    value.add(BookmapPriceNormalizer.toWirePrice(level.getKey(), pips));
                    value.add(level.getValue()); levels.add(value);
                }
                result.add(bid ? "largeBids" : "largeAsks", levels);
            }
        }
        return result;
    }
    private java.util.function.Function<String, JsonObject> manualInputs = symbol -> new JsonObject();
    public void setManualInputs(java.util.function.Function<String, JsonObject> inputs) { manualInputs = inputs; }
    public JsonObject getManualInputs(String symbol) { return manualInputs.apply(symbol); }
    private volatile java.util.function.Function<String, JsonObject> entryReadiness = symbol -> new JsonObject();
    public void setEntryReadiness(java.util.function.Function<String, JsonObject> provider) { entryReadiness = provider; }
    private volatile Runnable openEntryCheck = () -> {};
    public void setOpenEntryCheck(Runnable open) { openEntryCheck = open; }
    public void openEntryCheck() { openEntryCheck.run(); }
    public JsonObject getEntryReadiness(String symbol) {
        JsonObject result = entryReadiness.apply(symbol).deepCopy();
        if (!result.has("common")) return result;
        JsonObject cap = entrySizeCap(symbol);
        if (!com.bookmap.plugin.rong.miniviteapp.core.marketdata.MarketClock.marketTime(liquidityClock.getAsLong()).date.equals(getString(cap, "sessionDate")))
            cap.addProperty("available", false);
        if (BookmapSizeCap.mode(cap) == BookmapSizeCap.Mode.STRICT && !BookmapSizeCap.liquidityQualified(cap)) {
            String reason = !cap.get("available").getAsBoolean() ? "session evidence unavailable / loading"
                    : "qualifying executed shares " + (long) BookmapSizeCap.qualifyingSize(cap) + " < required " + cap.get("requiredOrderSize").getAsLong();
            result.getAsJsonArray("common").add("Bookmap STRICT liquidity: " + reason + "; requirement ends at 09:35 ET");
        }
        EntryRetestState retest = getEntryRetestState(symbol);
        for (boolean isLong : new boolean[]{true, false}) {
            String side = isLong ? "long" : "short";
            if (retest.isEntryRetestBlocked(isLong)) result.getAsJsonArray(side).add("Wait for " + (isLong ? "bid" : "offer") + " retest");
            else if (retest.isEntryRetestPending(isLong) && result.has("checks"))
                result.getAsJsonArray("checks").add(side + " retest warning is advisory; it does not block entry.");
        }
        return result;
    }
    private java.util.function.BiConsumer<String, String> retestNotification = PluginLog::action;
    public void setRetestNotification(java.util.function.BiConsumer<String, String> notification) { retestNotification = notification; }

    private static final int WALL_THRESHOLD_LARGEST_LEVEL_COUNT = 3;

    @FunctionalInterface
    public interface TradeButtonConfigListener {
        void onTradeButtonsChanged(List<TradebookButtonGroup> tradebooks);
    }

    @FunctionalInterface
    public interface KeyLevelConfigListener {
        void onKeyLevelsChanged(String symbol, List<KeyLevelDefinition> levels);
    }

    @FunctionalInterface
    public interface PatternMonitorConfigListener {
        void onPatternsChanged(String symbol, List<String> patterns);
    }

    private final Map<String, List<String>> symbolToPatternsToMonitor = new ConcurrentHashMap<>();
    private final List<PatternMonitorConfigListener> patternMonitorListeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    public void registerPatternMonitorConfigListener(PatternMonitorConfigListener listener) {
        patternMonitorListeners.add(listener);
        symbolToPatternsToMonitor.forEach(listener::onPatternsChanged);
    }

    public void unregisterPatternMonitorConfigListener(PatternMonitorConfigListener listener) {
        patternMonitorListeners.remove(listener);
    }

    @FunctionalInterface
    public interface KeyZoneConfigListener {
        void onKeyZonesChanged(String symbol, List<KeyZoneDefinition> zones);
    }

    @FunctionalInterface
    public interface MarketLevelConfigListener {
        void onMarketLevelsChanged(String symbol, MarketLevelDefinition marketLevels);
    }

    @FunctionalInterface
    public interface ExitOrderPairsConfigListener {
        void onExitOrderPairsChanged(String symbol, List<ExitOrderPairDefinition> pairs);
    }

    @FunctionalInterface
    public interface AccountStateListener {
        void onAccountStateChanged(AccountStateDefinition state);
    }

    @FunctionalInterface
    public interface VwapUpdateListener {
        void onVwapChanged(VwapUpdateDefinition update);
    }

    @FunctionalInterface
    public interface CorePlanConfigListener {
        void onCorePlanChanged(CorePlanConfigDefinition config);
    }

    @FunctionalInterface
    public interface EntryRetestStateListener {
        void onEntryRetestStateChanged(EntryRetestState state);
    }

    // Per-symbol state
    private final Map<String, OrderBookState> symbolToOrderBook = new ConcurrentHashMap<>();
    private final Map<String, Long> cairoDepthTimes = new ConcurrentHashMap<>();
    private final Map<String, OrderBookState> cairoReplayDepth = new ConcurrentHashMap<>();
    private final Map<String, Double> symbolToPips = new ConcurrentHashMap<>();
    private final Map<String, List<TradebookButtonGroup>> symbolToTradebooks = new ConcurrentHashMap<>();
    private final Map<String, List<KeyLevelDefinition>> symbolToKeyLevels = new ConcurrentHashMap<>();
    private final Map<String, List<KeyZoneDefinition>> symbolToKeyZones = new ConcurrentHashMap<>();
    private final Map<String, EntryRetestState> symbolToEntryRetestState = new ConcurrentHashMap<>();
    private final Map<String, MarketLevelDefinition> symbolToMarketLevels = new ConcurrentHashMap<>();
    private final Map<String, List<ExitOrderPairDefinition>> symbolToExitOrderPairs = new ConcurrentHashMap<>();
    private final Map<String, AccountStateDefinition> symbolToAccountState = new ConcurrentHashMap<>();
    private final Map<String, RegularSessionHighLowTracker> symbolToRegularSessionHighLow = new ConcurrentHashMap<>();
    private volatile java.util.function.Function<String, JsonObject> sessionLevelsProvider = symbol -> null;
    private final Map<String, VwapUpdateDefinition> symbolToVwapUpdate = new ConcurrentHashMap<>();
    private final Map<String, CorePlanConfigDefinition> symbolToCorePlan = new ConcurrentHashMap<>();
    private final Map<String, Set<TradeButtonConfigListener>> symbolToTradeButtonListeners = new ConcurrentHashMap<>();
    private final Map<String, Set<VwapUpdateListener>> symbolToVwapUpdateListeners = new ConcurrentHashMap<>();
    private final Map<String, Set<CorePlanConfigListener>> symbolToCorePlanListeners = new ConcurrentHashMap<>();
    private final Map<String, Set<EntryRetestStateListener>> symbolToEntryRetestStateListeners =
            new ConcurrentHashMap<>();
    private final Object entryRetestStateLock = new Object();
    private final Set<KeyLevelConfigListener> keyLevelConfigListeners =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<KeyZoneConfigListener> keyZoneConfigListeners =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<MarketLevelConfigListener> marketLevelConfigListeners =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<ExitOrderPairsConfigListener> exitOrderPairsConfigListeners =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<AccountStateListener> accountStateListeners =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    // Wall filtering config
    private final double orderbookPercentile;
    private final java.util.function.LongSupplier liquidityClock;

    public SignalWebSocketServer(int port, double orderbookPercentile) {
        this(port, orderbookPercentile, System::currentTimeMillis);
    }

    public SignalWebSocketServer(int port, double orderbookPercentile, java.util.function.LongSupplier liquidityClock) {
        super(new InetSocketAddress("127.0.0.1", port));
        setDaemon(true);
        setReuseAddr(true);
        this.orderbookPercentile = orderbookPercentile;
        this.liquidityClock = liquidityClock;
        observationWorker.scheduleWithFixedDelay(() -> {
            try { for (com.bookmap.plugin.rong.signal.CairoPatternFeed recorder : patternFeeds.values()) for (JsonObject batch : recorder.drain(System.currentTimeMillis())) publications.add(batch::toString);
            for (int i = 0; i < 64; i++) { Runnable next = observationQueue.poll(); if (next == null) break; next.run(); }
            flushPublications(System.nanoTime() / 1_000_000L); } catch (RuntimeException error) { PluginLog.action("", "Consumer publication failed: " + error.getClass().getSimpleName()); }
        }, 200, 200, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    void flushPublications(long monotonicMillis) { publications.flush(monotonicMillis); }

    /** Register a symbol's order book and pips multiplier. */
    public void registerSymbol(String symbol, OrderBookState orderBook, double pips) {
        symbolToOrderBook.put(symbol, orderBook);
        symbolToPips.put(symbol, pips);
        if (selectedStopManager != null) selectedStopManager.register(symbol, pips);
        if (premarketStopManager != null) premarketStopManager.register(symbol, pips);
    }

    /** Unregister a symbol when its plugin instance stops. */
    public void unregisterSymbol(String symbol) {
        marketDataHealth.remove(symbol);
        premarketInsideQuotes.remove(symbol);
        marketDataStatus.remove(symbol);
        cairoDepthTimes.remove(symbol);
        cairoReplayDepth.remove(symbol);
        cairoLive.chart(symbol, BookmapRunMode.detect("unknown").dataMode, false);
        if (selectedStopManager != null) selectedStopManager.unregister(symbol);
        if (premarketStopManager != null) premarketStopManager.unregister(symbol);
        premarketStops.remove(SymbolUtils.cleanSymbol(symbol));
        com.bookmap.plugin.rong.signal.CairoPatternFeed feed = patternFeeds.remove(symbol);
        if (feed != null) {
            feed.close(); observationWorker.execute(() -> { JsonObject terminal = feed.terminal(); if (terminal != null) broadcast(terminal.toString()); });
        }
        sizeThresholds.remove(symbol);
        sessionOrderSizes.remove(symbol);
        sessionHistoryLoading.remove(symbol);
        symbolToOrderBook.remove(symbol);
        symbolToPips.remove(symbol);
        symbolToRegularSessionHighLow.remove(symbol);
    }

    public void updateRegularSessionHighLow(String symbol, double price, long timestampNs) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        if (cleanSymbol.isEmpty()) {
            return;
        }
        symbolToRegularSessionHighLow
                .computeIfAbsent(cleanSymbol, ignored -> new RegularSessionHighLowTracker())
                .onTrade(price, timestampNs);
    }

    public void updateRegularSessionMinuteBars(String symbol, String date, List<Candle> bars) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        if (cleanSymbol.isEmpty()) return;
        symbolToRegularSessionHighLow
                .computeIfAbsent(cleanSymbol, ignored -> new RegularSessionHighLowTracker())
                .onMinuteBars(date, bars);
    }

    public void setSessionLevelsProvider(java.util.function.Function<String, JsonObject> provider) {
        sessionLevelsProvider = provider;
    }

    public boolean appendRegularSessionHighLow(String symbol, JsonObject target) {
        RegularSessionHighLowTracker.Snapshot snapshot = getRegularSessionHighLow(symbol);
        if (snapshot == null) {
            return false;
        }
        target.add("bookmapDayHighLow", snapshot.toJson());
        return true;
    }

    public String describeRegularSessionHighLow(String symbol) {
        RegularSessionHighLowTracker.Snapshot snapshot = getRegularSessionHighLow(symbol);
        if (snapshot == null) {
            return "HOD/LOD: waiting | Open: waiting";
        }
        return String.format(Locale.US, "HOD/LOD: %.2f/%.2f | Open: %s",
                snapshot.getHighOfDay(), snapshot.getLowOfDay(),
                Double.isFinite(snapshot.getOpenPrice())
                        ? String.format(Locale.US, "%.2f", snapshot.getOpenPrice()) : "waiting");
    }

    /**
     * Estimate a market fill from Bookmap's current inside market.
     * Long entries use the best ask and short entries use the best bid.
     */
    public Double getMarketEntryEstimate(String symbol, boolean isLong) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        if (cleanSymbol.isEmpty()) {
            return null;
        }

        OrderBookState orderBook = symbolToOrderBook.get(cleanSymbol);
        Double pips = symbolToPips.get(cleanSymbol);
        if (orderBook == null || pips == null || pips <= 0 || !Double.isFinite(pips)) {
            return null;
        }

        synchronized (orderBook) {
            Integer priceTick = isLong ? orderBook.getBestAsk() : orderBook.getBestBid();
            if (priceTick == null || priceTick <= 0) {
                return null;
            }
            return BookmapPriceNormalizer.toWirePrice(priceTick, pips);
        }
    }
    /** Read the chart's inside market at execution time, without any plan/history dependency. */
    public JsonObject premarketQuote(String symbol) {
        String clean = SymbolUtils.cleanSymbol(symbol); JsonObject quote = new JsonObject();
        if (!marketDataHealthy(clean)) return quote;
        JsonObject inside = premarketInsideQuotes.get(clean);
        if (inside == null || System.currentTimeMillis() - inside.get("receivedAt").getAsLong() > 10000) return quote;
        return inside.deepCopy();
    }

    RegularSessionHighLowTracker.Snapshot getRegularSessionHighLow(String symbol) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        if (cleanSymbol.isEmpty()) {
            return null;
        }
        RegularSessionHighLowTracker tracker = symbolToRegularSessionHighLow.get(cleanSymbol);
        RegularSessionHighLowTracker.Snapshot local = tracker == null ? null : tracker.snapshot();
        if (tracker != null && tracker.isChartDriven()) return local;
        RegularSessionHighLowTracker.Snapshot market =
                RegularSessionHighLowTracker.fromMarketState(sessionLevelsProvider.apply(cleanSymbol));
        return market != null && (local == null || market.getSessionDate().compareTo(local.getSessionDate()) >= 0)
                ? market : local;
    }

    public OrderbookWallThreshold getOrderbookWallThreshold(String symbol, int thresholdFloor) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        int absoluteMinSize = Math.max(0, thresholdFloor);
        if (cleanSymbol.isEmpty()) {
            return OrderbookWallThreshold.unavailable("", orderbookPercentile, absoluteMinSize);
        }

        OrderBookState orderBook = symbolToOrderBook.get(cleanSymbol);
        Double pips = symbolToPips.get(cleanSymbol);
        if (orderBook == null || pips == null || pips <= 0 || !Double.isFinite(pips)) {
            return OrderbookWallThreshold.unavailable(cleanSymbol, orderbookPercentile, absoluteMinSize);
        }

        synchronized (orderBook) {
            WallThreshold threshold = effectiveThreshold(cleanSymbol, orderBook, absoluteMinSize);
            return OrderbookWallThreshold.available(
                    cleanSymbol,
                    orderbookPercentile,
                    threshold.absoluteMinSize,
                    threshold.percentileMinSize,
                    threshold.effectiveMinSize,
                    orderBook.getLargestLevelSizes(WALL_THRESHOLD_LARGEST_LEVEL_COUNT),
                    System.currentTimeMillis());
        }
    }

    public void registerTradeButtonConfigListener(String symbol, TradeButtonConfigListener listener) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        symbolToTradeButtonListeners
                .computeIfAbsent(cleanSymbol, ignored -> Collections.newSetFromMap(new ConcurrentHashMap<>()))
                .add(listener);

        List<TradebookButtonGroup> existingTradebooks = symbolToTradebooks.get(cleanSymbol);
        if (existingTradebooks != null) {
            listener.onTradeButtonsChanged(existingTradebooks);
        }
    }

    public void unregisterTradeButtonConfigListener(String symbol, TradeButtonConfigListener listener) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        Set<TradeButtonConfigListener> listeners = symbolToTradeButtonListeners.get(cleanSymbol);
        if (listeners == null) {
            return;
        }
        listeners.remove(listener);
        if (listeners.isEmpty()) {
            symbolToTradeButtonListeners.remove(cleanSymbol, listeners);
        }
    }

    /**
     * Returns the first enabled wall-reversal tradebook for the requested side.
     * This is the local domain ordering rendered in the trade-button window.
     */
    public TradebookButtonGroup getPrimaryWallReversalTradebook(
            String symbol, boolean bidWallReversal) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        List<TradebookButtonGroup> tradebooks = symbolToTradebooks.get(cleanSymbol);
        if (tradebooks == null || tradebooks.isEmpty()) {
            return null;
        }
        PatternType patternType =
                bidWallReversal ? PatternType.BID_REAPPEAR : PatternType.OFFER_REAPPEAR;
        for (TradebookButtonGroup tradebook : tradebooks) {
            if (tradebook.getEntryMethods().isEmpty()
                    || !matchesDirection(tradebook, patternType)) {
                continue;
            }
            if (isMatchingWallReversalTradebook(tradebook, patternType)) {
                return tradebook;
            }
        }
        return null;
    }

    public EntryRetestState getEntryRetestState(String symbol) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        return symbolToEntryRetestState.getOrDefault(cleanSymbol, EntryRetestState.ready());
    }

    public void registerEntryRetestStateListener(
            String symbol, EntryRetestStateListener listener) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        symbolToEntryRetestStateListeners
                .computeIfAbsent(
                        cleanSymbol,
                        ignored -> Collections.newSetFromMap(new ConcurrentHashMap<>()))
                .add(listener);
        listener.onEntryRetestStateChanged(getEntryRetestState(cleanSymbol));
    }

    public void unregisterEntryRetestStateListener(
            String symbol, EntryRetestStateListener listener) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        Set<EntryRetestStateListener> listeners = symbolToEntryRetestStateListeners.get(cleanSymbol);
        if (listeners == null) {
            return;
        }
        listeners.remove(listener);
        if (listeners.isEmpty()) {
            symbolToEntryRetestStateListeners.remove(cleanSymbol, listeners);
        }
    }

    /** Marks the configured side ready after Bookmap sees a qualifying filled-depth decrease. */
    public void markEntryRetestSatisfied(String symbol, boolean bidRetest) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        if (cleanSymbol.isEmpty()) {
            return;
        }
        EntryRetestState updated = null;
        synchronized (entryRetestStateLock) {
            EntryRetestState previous = getEntryRetestState(cleanSymbol);
            EntryRetestState candidate = previous.withRetestSatisfied(bidRetest);
            if (candidate != previous) {
                symbolToEntryRetestState.put(cleanSymbol, candidate);
                updated = candidate;
            }
        }
        if (updated != null) {
            notifyEntryRetestStateListeners(cleanSymbol, updated);
            broadcastEntryRetestReady(cleanSymbol, bidRetest);
        }
    }

    private void broadcastEntryRetestReady(String symbol, boolean bidRetest) {
        JsonObject json = new JsonObject();
        json.addProperty("type", "entry_retest_ready");
        json.addProperty("symbol", symbol);
        json.addProperty("side", bidRetest ? "bid" : "offer");
        json.addProperty("message", bidRetest ? "bid retest done" : "offer retest done");
        json.addProperty("timestamp", System.currentTimeMillis());
        retestNotification.accept(symbol, json.get("message").getAsString());
        publications.add(json::toString);
    }

    private void updateEntryRetestConfiguration(
            String symbol, EntryRetestMode bidRetestMode, EntryRetestMode offerRetestMode) {
        EntryRetestState updated = null;
        synchronized (entryRetestStateLock) {
            EntryRetestState previous = getEntryRetestState(symbol);
            EntryRetestState candidate = previous.withConfiguration(
                    bidRetestMode == null ? previous.getBidRetestMode() : bidRetestMode,
                    offerRetestMode == null ? previous.getOfferRetestMode() : offerRetestMode);
            if (candidate != previous) {
                symbolToEntryRetestState.put(symbol, candidate);
                updated = candidate;
            }
        }
        if (updated != null) {
            notifyEntryRetestStateListeners(symbol, updated);
        }
    }

    public void registerKeyLevelConfigListener(KeyLevelConfigListener listener) {
        keyLevelConfigListeners.add(listener);
        for (Map.Entry<String, List<KeyLevelDefinition>> entry : symbolToKeyLevels.entrySet()) {
            listener.onKeyLevelsChanged(entry.getKey(), entry.getValue());
        }
    }

    public void unregisterKeyLevelConfigListener(KeyLevelConfigListener listener) {
        keyLevelConfigListeners.remove(listener);
    }

    public void registerKeyZoneConfigListener(KeyZoneConfigListener listener) {
        keyZoneConfigListeners.add(listener);
        for (Map.Entry<String, List<KeyZoneDefinition>> entry : symbolToKeyZones.entrySet()) {
            listener.onKeyZonesChanged(entry.getKey(), entry.getValue());
        }
    }

    public void registerVwapUpdateListener(String symbol, VwapUpdateListener listener) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        symbolToVwapUpdateListeners
                .computeIfAbsent(cleanSymbol, ignored -> Collections.newSetFromMap(new ConcurrentHashMap<>()))
                .add(listener);

        VwapUpdateDefinition existingUpdate = symbolToVwapUpdate.get(cleanSymbol);
        if (existingUpdate != null) {
            listener.onVwapChanged(existingUpdate);
        }
    }

    public void unregisterVwapUpdateListener(String symbol, VwapUpdateListener listener) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        Set<VwapUpdateListener> listeners = symbolToVwapUpdateListeners.get(cleanSymbol);
        if (listeners == null) {
            return;
        }
        listeners.remove(listener);
        if (listeners.isEmpty()) {
            symbolToVwapUpdateListeners.remove(cleanSymbol, listeners);
        }
    }

    public void registerCorePlanConfigListener(String symbol, CorePlanConfigListener listener) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        symbolToCorePlanListeners
                .computeIfAbsent(cleanSymbol, ignored -> Collections.newSetFromMap(new ConcurrentHashMap<>()))
                .add(listener);

        CorePlanConfigDefinition existingConfig = symbolToCorePlan.get(cleanSymbol);
        if (existingConfig != null) {
            listener.onCorePlanChanged(existingConfig);
        }
    }

    public void unregisterCorePlanConfigListener(String symbol, CorePlanConfigListener listener) {
        String cleanSymbol = SymbolUtils.cleanSymbol(symbol);
        Set<CorePlanConfigListener> listeners = symbolToCorePlanListeners.get(cleanSymbol);
        if (listeners == null) {
            return;
        }
        listeners.remove(listener);
        if (listeners.isEmpty()) {
            symbolToCorePlanListeners.remove(cleanSymbol, listeners);
        }
    }

    public void unregisterKeyZoneConfigListener(KeyZoneConfigListener listener) {
        keyZoneConfigListeners.remove(listener);
    }

    public void registerMarketLevelConfigListener(MarketLevelConfigListener listener) {
        marketLevelConfigListeners.add(listener);
        for (Map.Entry<String, MarketLevelDefinition> entry : symbolToMarketLevels.entrySet()) {
            listener.onMarketLevelsChanged(entry.getKey(), entry.getValue());
        }
    }

    public void unregisterMarketLevelConfigListener(MarketLevelConfigListener listener) {
        marketLevelConfigListeners.remove(listener);
    }

    public void registerExitOrderPairsConfigListener(ExitOrderPairsConfigListener listener) {
        exitOrderPairsConfigListeners.add(listener);
        for (Map.Entry<String, List<ExitOrderPairDefinition>> entry : symbolToExitOrderPairs.entrySet()) {
            listener.onExitOrderPairsChanged(entry.getKey(), entry.getValue());
        }
    }

    public void unregisterExitOrderPairsConfigListener(ExitOrderPairsConfigListener listener) {
        exitOrderPairsConfigListeners.remove(listener);
    }

    public void registerAccountStateListener(AccountStateListener listener) {
        accountStateListeners.add(listener);
        for (AccountStateDefinition state : symbolToAccountState.values()) {
            listener.onAccountStateChanged(state);
        }
    }

    public void unregisterAccountStateListener(AccountStateListener listener) {
        accountStateListeners.remove(listener);
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        conn.send("{\"type\":\"standalone_status\",\"native\":true}");
        cairoLive.snapshot(conn::send);
        for (JsonObject target : targetMarkets.values()) conn.send(target.toString());
        observationQueue.offer(() -> { for (com.bookmap.plugin.rong.signal.CairoPatternFeed recorder : patternFeeds.values()) for (JsonObject batch : recorder.snapshot()) if (conn.isOpen()) conn.send(batch.toString());
            });
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
    }

    @Override
    public void onMessage(WebSocket conn, String message) {
        // External clients may read current depth; execution and local views remain native.
        try {
            JsonObject request = com.google.gson.JsonParser.parseString(message).getAsJsonObject();
            if (conn != null && getString(request, "type").equals("cairo_depth_request")) {
                conn.send(cairoDepthResponse(request).toString());
                return;
            }
            if (conn != null && getString(request, "type").equals("cairo_minute_bars_request")) {
                conn.send(cairoMinuteBarsResponse(request).toString());
                return;
            }
            if (!getString(request, "type").equals("wall_out_snapshot_request") || conn == null) return;
            String symbol = SymbolUtils.cleanSymbol(getString(request, "symbol"));
            JsonObject response = new JsonObject();
            response.addProperty("type", "wall_out_snapshot");
            response.addProperty("requestId", getString(request, "requestId"));
            response.addProperty("symbol", symbol);
            response.add("orderbook", wallOutSnapshot(symbol));
            conn.send(response.toString());
        } catch (RuntimeException ignored) { }
    }

    JsonObject cairoMinuteBarsResponse(JsonObject request) {
        String symbol = SymbolUtils.cleanSymbol(getString(request, "symbol"));
        String mode = getString(request, "mode");
        JsonObject response = new JsonObject();
        response.addProperty("type", "cairo_minute_bars");
        response.addProperty("version", 1);
        response.addProperty("requestId", getString(request, "requestId"));
        response.addProperty("symbol", symbol);
        response.addProperty("mode", mode);
        JsonObject nativeBars = "live".equals(mode) ? cairoMinuteBarsProvider.apply(symbol) : null;
        if (nativeBars != null) nativeBars.entrySet().forEach(field -> response.add(field.getKey(), field.getValue()));
        else cairoLive.minuteBars(response, symbol, mode);
        return response;
    }

    private volatile java.util.function.Function<String, JsonObject> cairoMinuteBarsProvider = symbol -> null;
    void setCairoMinuteBarsProvider(java.util.function.Function<String, JsonObject> provider) { cairoMinuteBarsProvider = provider; }

    void markCairoLiveDepth(String symbol, long timestampNs) {
        if (timestampNs > 0) cairoDepthTimes.merge(symbol, timestampNs, Math::max);
    }

    void observeCairoReplayDepth(String symbol, boolean bid, int price, int size, long time) {
        OrderBookState book = cairoReplayDepth.computeIfAbsent(symbol, ignored -> new OrderBookState());
        synchronized (book) {
            book.update(bid, price, size);
            if (time > 0) cairoDepthTimes.put(symbol, time);
        }
    }

    void resetCairoReplayDepth(String symbol) {
        OrderBookState book = cairoReplayDepth.remove(symbol);
        if (book == null) cairoDepthTimes.remove(symbol);
        else synchronized (book) { cairoDepthTimes.remove(symbol); }
    }

    JsonObject cairoDepthResponse(JsonObject request) {
        String symbol = SymbolUtils.cleanSymbol(getString(request, "symbol"));
        JsonObject response = new JsonObject();
        response.addProperty("type", "cairo_depth");
        response.addProperty("version", 1);
        response.addProperty("requestId", getString(request, "requestId"));
        response.addProperty("symbol", symbol);
        boolean replay = "replay".equals(getString(request, "mode"));
        OrderBookState book = replay ? cairoReplayDepth.get(symbol) :
                cairoReplayDepth.containsKey(symbol) ? null : symbolToOrderBook.get(symbol);
        response.addProperty("mode", replay ? "replay" : "live");
        if (book != null) {
            synchronized (book) {
                Long time = cairoDepthTimes.get(symbol);
                if (time != null && (!replay || cairoReplayDepth.get(symbol) == book)) {
                    response.addProperty("asOf", Long.toString(time));
                    response.add("orderbook", cairoDepthLevels(symbol, book, getDouble(request, "price")));
                }
            }
        }
        return response;
    }

    private JsonObject cairoDepthLevels(String symbol, OrderBookState book, double requestedPrice) {
        double pips = symbolToPips.getOrDefault(symbol, 0.0);
        JsonObject result = new JsonObject();
        if (!Double.isFinite(pips) || pips <= 0) return result;
        int threshold = effectiveThreshold(symbol, book, wallThresholdFloor.getAsInt()).effectiveMinSize;
        result.addProperty("effectiveWallThreshold", threshold);
        boolean exact = Double.isFinite(requestedPrice) && requestedPrice > 0;
        for (boolean bid : new boolean[] {true, false}) {
            JsonArray levels = new JsonArray();
            book.getLevelsSnapshot(bid).entrySet().stream()
                    .filter(level -> level.getKey() > 0 && (exact
                            ? Math.abs(BookmapPriceNormalizer.toWirePrice(level.getKey(), pips) - requestedPrice) < 1e-7
                            : level.getValue() >= threshold))
                    .sorted(Map.Entry.<Integer, Integer>comparingByValue().reversed())
                    .limit(20).forEach(level -> {
                        JsonArray pair = new JsonArray();
                        pair.add(BookmapPriceNormalizer.toWirePrice(level.getKey(), pips));
                        pair.add(level.getValue());
                        levels.add(pair);
                    });
            result.add(bid ? "largeBids" : "largeAsks", levels);
        }
        return result;
    }

    /** Broker hints join the lossless 200 ms consumer batch; internal account processing is immediate. */
    public void broadcastAccountActivity(JsonObject json) {
        if ("cairo_account_activity".equals(json.get("type").getAsString())) publications.add(json::toString);
    }

    // RongPlugin's method reference crosses packages in the obfuscated release.
    public void broadcastReplayEvent(JsonObject event) {
        cairoLive.replay(event);
    }
    public void acceptLocalMessage(JsonObject json) {
        if (json != null) {
            String type = getString(json, "type");
            if (isPriceBearingMessageType(type)
                    && !BookmapPriceNormalizer.isSupportedWirePriceUnit(
                            getString(json, BookmapPriceNormalizer.WIRE_PRICE_UNIT_FIELD))) {
                return;
            }
            if ("trade_button_config".equals(type) || "trade_buttons_config".equals(type)) {
                handleTradeButtonConfig(json);
                return;
            }
            if ("key_levels_config".equals(type) || "key_level_config".equals(type)) {
                handleKeyLevelsConfig(json);
                return;
            }
            if ("premarket_levels_update".equals(type)) {
                handlePremarketLevelsUpdate(json);
                return;
            }
            if ("exit_order_pairs_config".equals(type) || "exit_order_pair_config".equals(type)) {
                handleExitOrderPairsConfig(json);
                return;
            }
            if ("action_log".equals(type)) {
                handleActionLog(json);
                return;
            }
            if ("screen_log".equals(type)) {
                handleScreenLog(json);
                return;
            }
            if ("account_state".equals(type)) {
                handleAccountState(json);
                return;
            }
            if ("vwap_update".equals(type)) {
                handleVwapUpdate(json);
                return;
            }
            if ("core_plan_config".equals(type)) {
                handleCorePlanConfig(json);
                return;
            }
        }
    }

    private void handleVwapUpdate(JsonObject json) {
        String symbol = SymbolUtils.cleanSymbol(getString(json, "symbol"));
        if (symbol.isEmpty()) {
            return;
        }

        try {
            VwapUpdateDefinition update = new VwapUpdateDefinition(
                    symbol,
                    getWirePrice(json, "vwap"),
                    getLong(json, "effectiveTimeMs"),
                    getLong(json, "sentAtMs"));
            VwapUpdateDefinition existing = symbolToVwapUpdate.get(symbol);
            if (existing != null
                    && (update.getEffectiveTimeMs() < existing.getEffectiveTimeMs()
                    || (update.getEffectiveTimeMs() == existing.getEffectiveTimeMs()
                    && (update.getSentAtMs() <= existing.getSentAtMs()
                    || update.getVwap() == existing.getVwap())))) {
                return;
            }

            symbolToVwapUpdate.put(symbol, update);
            notifyVwapUpdateListeners(symbol, update);
        } catch (IllegalArgumentException ignored) {
            // Ignore invalid messages without writing diagnostic logs.
        }
    }

    private void handleCorePlanConfig(JsonObject json) {
        String symbol = SymbolUtils.cleanSymbol(getString(json, "symbol"));
        if (symbol.isEmpty()) {
            return;
        }

        boolean activeTrade = getBoolean(json, "hasActiveTrade");
        try {
            CorePlanConfigDefinition config = new CorePlanConfigDefinition(
                    symbol,
                    activeTrade,
                    getBoolean(json, "isLong"),
                    activeTrade ? getWirePrice(json, "entryPrice") : 0,
                    activeTrade ? getWirePrice(json, "coreTarget") : 0,
                    activeTrade ? getInt(json, "coreCount") : 0,
                    getString(json, "runnerCondition"),
                    activeTrade ? getInt(json, "runnerCount") : 0,
                    getString(json, "corePlan"),
                    activeTrade ? getWirePrice(json, "bufferedTarget") : 0,
                    activeTrade ? getInt(json, "partialsTaken") : 0,
                    getString(json, "tradeId"),
                    getBoolean(json, "reminderRequested"),
                    getString(json, "requestId"),
                    getString(json, "updateStatus"),
                    getString(json, "error"),
                    getLong(json, "timestamp"));
            symbolToCorePlan.put(symbol, config);
            notifyCorePlanListeners(symbol, config);
        } catch (IllegalArgumentException ignored) {
            // Ignore invalid messages without writing diagnostic logs.
        }
    }

    private void handleTradeButtonConfig(JsonObject json) {
        String symbol = SymbolUtils.cleanSymbol(getString(json, "symbol"));
        if (symbol.isEmpty()) {
            return;
        }

        JsonArray tradebooksArray = null;
        JsonElement tradebooksElement = json.get("tradebooks");
        if (tradebooksElement != null && tradebooksElement.isJsonArray()) {
            tradebooksArray = tradebooksElement.getAsJsonArray();
        }
        if (tradebooksArray == null) {
            return;
        }

        List<TradebookButtonGroup> tradebooks = new ArrayList<>();
        for (JsonElement element : tradebooksArray) {
            if (element == null || !element.isJsonObject()) {
                continue;
            }
            JsonObject tradebookJson = element.getAsJsonObject();
            String id = getString(tradebookJson, "id");
            String tradebookId = getString(tradebookJson, "tradebookId");
            String tradebookName = getString(tradebookJson, "tradebookName");
            String label = getString(tradebookJson, "label");
            if (label.isEmpty()) {
                label = tradebookName;
            }
            if (label.isEmpty()) {
                label = tradebookId;
            }
            if (label.isEmpty()) {
                continue;
            }
            if (id.isEmpty()) {
                id = tradebookId.isEmpty() ? label : tradebookId;
            }
            List<String> entryMethods = getStringArray(tradebookJson, "entryMethods");
            if (entryMethods.isEmpty()) {
                continue;
            }
            Boolean sideIsLong = getOptionalBoolean(tradebookJson, "sideIsLong");
            if (sideIsLong == null) {
                continue;
            }
            tradebooks.add(new TradebookButtonGroup(
                    id,
                    label,
                    sideIsLong,
                    tradebookId,
                    tradebookName,
                    entryMethods));
        }

        List<TradebookButtonGroup> immutableTradebooks = Collections.unmodifiableList(tradebooks);
        symbolToTradebooks.put(symbol, immutableTradebooks);
        List<String> methods = new ArrayList<>();
        for (TradebookButtonGroup tradebook : immutableTradebooks) methods.addAll(tradebook.getEntryMethods());
        hotkeyRiskSelection.setFixedShareMethods(symbol, methods);
        notifyTradeButtonListeners(symbol, immutableTradebooks);
    }

    private void handleKeyLevelsConfig(JsonObject json) {
        String symbol = SymbolUtils.cleanSymbol(getString(json, "symbol"));
        if (symbol.isEmpty()) {
            return;
        }

        JsonElement levelsElement = json.get("levels");
        if (levelsElement == null) {
            levelsElement = json.get("keyLevels");
        }
        if (levelsElement == null || !levelsElement.isJsonArray()) {
            return;
        }

        List<KeyLevelDefinition> levels = new ArrayList<>();
        JsonArray levelsArray = levelsElement.getAsJsonArray();
        for (JsonElement element : levelsArray) {
            KeyLevelDefinition level = parseKeyLevel(symbol, element);
            if (level != null) {
                levels.add(level);
            }
        }

        List<KeyLevelDefinition> immutableLevels = Collections.unmodifiableList(levels);
        List<String> patterns = List.copyOf(getStringArray(json, "bookmapPatternsToMonitor"));
        symbolToPatternsToMonitor.put(symbol, patterns);
        for (PatternMonitorConfigListener listener : patternMonitorListeners) listener.onPatternsChanged(symbol, patterns);
        symbolToKeyLevels.put(symbol, immutableLevels);
        notifyKeyLevelConfigListeners(symbol, immutableLevels);

        EntryRetestMode bidRetestMode = getOptionalEntryRetestMode(json, "waitForBidRetest");
        EntryRetestMode offerRetestMode = getOptionalEntryRetestMode(json, "waitForOfferRetest");
        if (bidRetestMode != null || offerRetestMode != null) {
            updateEntryRetestConfiguration(symbol, bidRetestMode, offerRetestMode);
        }

        List<KeyZoneDefinition> zones = parseKeyZones(symbol, json);
        List<KeyZoneDefinition> immutableZones = Collections.unmodifiableList(zones);
        symbolToKeyZones.put(symbol, immutableZones);
        notifyKeyZoneConfigListeners(symbol, immutableZones);

        MarketLevelDefinition marketLevels = parseMarketLevels(symbol, json);
        symbolToMarketLevels.put(symbol, marketLevels);
        notifyMarketLevelConfigListeners(symbol, marketLevels);
    }

    private void handlePremarketLevelsUpdate(JsonObject json) {
        String symbol = SymbolUtils.cleanSymbol(getString(json, "symbol"));
        if (symbol.isEmpty()) return;
        JsonObject premarket = getObjectField(json, "premarket");
        double high = getPairPrice(json, premarket, "high", "premarketHigh", "pmHigh");
        double low = getPairPrice(json, premarket, "low", "premarketLow", "pmLow");
        if (!Double.isFinite(high) || high <= 0 || !Double.isFinite(low) || low <= 0) return;
        MarketLevelDefinition previous = symbolToMarketLevels.get(symbol);
        MarketLevelDefinition updated = previous == null
                ? new MarketLevelDefinition(symbol, Collections.emptyMap(), Double.NaN, Double.NaN, high, low)
                : new MarketLevelDefinition(symbol, previous.getCamPivots(),
                        previous.getPreviousDayHigh(), previous.getPreviousDayLow(), high, low);
        symbolToMarketLevels.put(symbol, updated);
        notifyMarketLevelConfigListeners(symbol, updated);
    }

    private KeyLevelDefinition parseKeyLevel(String symbol, JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return null;
        }
        try {
            if (element.isJsonPrimitive()) {
                double price = BookmapPriceNormalizer.normalizeWirePrice(element.getAsDouble());
                return price > 0 ? new KeyLevelDefinition(symbol, price, null) : null;
            }
            if (!element.isJsonObject()) {
                return null;
            }
            JsonObject levelJson = element.getAsJsonObject();
            double price = getWirePrice(levelJson, "price");
            if (price <= 0) {
                return null;
            }
            String label = getString(levelJson, "label");
            return new KeyLevelDefinition(symbol, price, label);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private List<KeyZoneDefinition> parseKeyZones(String symbol, JsonObject json) {
        JsonElement zonesElement = json.get("zones");
        if (zonesElement == null) {
            zonesElement = json.get("keyZones");
        }
        if (zonesElement == null || !zonesElement.isJsonArray()) {
            return new ArrayList<>();
        }

        List<KeyZoneDefinition> zones = new ArrayList<>();
        JsonArray zonesArray = zonesElement.getAsJsonArray();
        for (JsonElement element : zonesArray) {
            KeyZoneDefinition zone = parseKeyZone(symbol, element);
            if (zone != null) {
                zones.add(zone);
            }
        }
        return zones;
    }

    private KeyZoneDefinition parseKeyZone(String symbol, JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            return null;
        }
        try {
            JsonObject zoneJson = element.getAsJsonObject();
            // Zone bounds can include zero (e.g. an effectively open-ended short area).
            double low = getDouble(zoneJson, "low");
            double high = getDouble(zoneJson, "high");
            if (!Double.isFinite(low) || !Double.isFinite(high) || Math.max(low, high) <= 0) {
                return null;
            }
            return new KeyZoneDefinition(
                    symbol,
                    low,
                    high,
                    getString(zoneJson, "label"),
                    getString(zoneJson, "color"));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private MarketLevelDefinition parseMarketLevels(String symbol, JsonObject json) {
        JsonObject marketLevelsObject = getObjectField(json, "marketLevels");
        JsonObject camPivotsObject = getFirstObjectField(json, marketLevelsObject, "camPivots");
        JsonObject previousDayObject = getFirstObjectField(json, marketLevelsObject, "previousDay");
        if (previousDayObject == null) {
            previousDayObject = getFirstObjectField(json, marketLevelsObject, "yesterday");
        }
        JsonObject premarketObject = getFirstObjectField(json, marketLevelsObject, "premarket");

        return new MarketLevelDefinition(
                symbol,
                parseCamPivots(camPivotsObject),
                getPairPrice(json, previousDayObject, "high", "previousDayHigh", "yesterdayHigh"),
                getPairPrice(json, previousDayObject, "low", "previousDayLow", "yesterdayLow"),
                getPairPrice(json, premarketObject, "high", "premarketHigh", "pmHigh"),
                getPairPrice(json, premarketObject, "low", "premarketLow", "pmLow"));
    }

    private Map<String, Double> parseCamPivots(JsonObject pivotsObject) {
        Map<String, Double> pivots = new LinkedHashMap<>();
        if (pivotsObject == null) {
            return pivots;
        }
        String[] levels = {"R1", "R2", "R3", "R4", "R5", "R6",
                           "S1", "S2", "S3", "S4", "S5", "S6"};
        for (String level : levels) {
            double price = getWirePrice(pivotsObject, level);
            if (Double.isFinite(price) && price > 0) {
                pivots.put(level, price);
            }
        }
        return pivots;
    }

    private double getPairPrice(
            JsonObject root,
            JsonObject pairObject,
            String pairField,
            String primaryTopLevelField,
            String secondaryTopLevelField) {
        if (pairObject != null) {
            double nestedValue = getWirePrice(pairObject, pairField);
            if (Double.isFinite(nestedValue)) {
                return nestedValue;
            }
        }
        double primaryValue = getWirePrice(root, primaryTopLevelField);
        if (Double.isFinite(primaryValue)) {
            return primaryValue;
        }
        return getWirePrice(root, secondaryTopLevelField);
    }

    private JsonObject getFirstObjectField(JsonObject primary, JsonObject secondary, String field) {
        JsonObject object = getObjectField(primary, field);
        if (object != null) {
            return object;
        }
        return secondary == null ? null : getObjectField(secondary, field);
    }

    private JsonObject getObjectField(JsonObject json, String field) {
        if (json == null) {
            return null;
        }
        JsonElement element = json.get(field);
        if (element == null || element.isJsonNull() || !element.isJsonObject()) {
            return null;
        }
        return element.getAsJsonObject();
    }

    private void handleExitOrderPairsConfig(JsonObject json) {
        String symbol = SymbolUtils.cleanSymbol(getString(json, "symbol"));
        if (symbol.isEmpty()) {
            return;
        }

        JsonElement pairsElement = json.get("pairs");
        if (pairsElement == null || !pairsElement.isJsonArray()) {
            return;
        }

        List<ExitOrderPairDefinition> pairs = new ArrayList<>();
        JsonArray pairsArray = pairsElement.getAsJsonArray();
        for (JsonElement element : pairsArray) {
            ExitOrderPairDefinition pair = parseExitOrderPair(symbol, element, pairs.size() + 1);
            if (pair != null) {
                pairs.add(pair);
            }
        }

        List<ExitOrderPairDefinition> immutablePairs = Collections.unmodifiableList(pairs);
        symbolToExitOrderPairs.put(symbol, immutablePairs);
        notifyExitOrderPairsConfigListeners(symbol, immutablePairs);
    }

    private void handleActionLog(JsonObject json) {
        String message = getString(json, "message").trim();
        String symbol = SymbolUtils.cleanSymbol(getString(json, "symbol"));
        String source = getString(json, "source").trim();
        if (!message.isEmpty()) {
            PluginLog.detail(symbol, "External report" + (source.isEmpty() ? "" : " " + source), message);
        }
    }

    private void handleAccountState(JsonObject json) {
        String symbol = SymbolUtils.cleanSymbol(getString(json, "symbol"));
        if (symbol.isEmpty()) {
            return;
        }

        AccountPositionDefinition position = parseAccountPosition(symbol, json.get("position"));
        JsonElement ordersElement = json.get("openOrders");
        if (ordersElement == null) {
            ordersElement = json.get("orders");
        }
        List<AccountOrderDefinition> openOrders = parseAccountOrders(symbol, ordersElement);
        List<AccountExecutionDefinition> executions = parseAccountExecutions(symbol, json.get("executions"));

        AccountStateDefinition state = new AccountStateDefinition(
                symbol,
                position,
                openOrders,
                executions,
                getLong(json, "timestamp"));
        symbolToAccountState.put(symbol, state);
        ActionLogWindow.updateAccountState(state);
        notifyAccountStateListeners(state);
    }

    private AccountPositionDefinition parseAccountPosition(String symbol, JsonElement element) {
        if (element == null || element.isJsonNull() || !element.isJsonObject()) {
            return null;
        }
        JsonObject positionJson = element.getAsJsonObject();
        double netQuantity = getDouble(positionJson, "netQuantity");
        if (!Double.isFinite(netQuantity)) {
            netQuantity = getDouble(positionJson, "quantity");
        }
        double averagePrice = getWirePrice(positionJson, "averagePrice");
        // Local projections supply a pre-formatted riskText label; null when absent
        // so callers can fall back to the legacy riskPercent value.
        String riskText = positionJson.has("riskText") && !positionJson.get("riskText").isJsonNull()
                ? getString(positionJson, "riskText")
                : null;
        return new AccountPositionDefinition(
                symbol,
                Double.isFinite(netQuantity) ? netQuantity : 0,
                Double.isFinite(averagePrice) ? averagePrice : 0,
                getDouble(positionJson, "riskPercent"),
                riskText);
    }

    private List<AccountOrderDefinition> parseAccountOrders(String symbol, JsonElement element) {
        if (element == null || element.isJsonNull() || !element.isJsonArray()) {
            return Collections.emptyList();
        }
        List<AccountOrderDefinition> orders = new ArrayList<>();
        for (JsonElement item : element.getAsJsonArray()) {
            AccountOrderDefinition order = parseAccountOrder(symbol, item);
            if (order != null) {
                orders.add(order);
            }
        }
        return orders;
    }

    private List<AccountExecutionDefinition> parseAccountExecutions(String symbol, JsonElement element) {
        if (element == null || element.isJsonNull() || !element.isJsonArray()) {
            return Collections.emptyList();
        }
        List<AccountExecutionDefinition> executions = new ArrayList<>();
        for (JsonElement item : element.getAsJsonArray()) {
            AccountExecutionDefinition execution = parseAccountExecution(symbol, item);
            if (execution != null) {
                executions.add(execution);
            }
        }
        return executions;
    }

    private AccountExecutionDefinition parseAccountExecution(String symbol, JsonElement element) {
        if (element == null || element.isJsonNull() || !element.isJsonObject()) {
            return null;
        }
        try {
            JsonObject executionJson = element.getAsJsonObject();
            double price = getWirePrice(executionJson, "price");
            double quantity = getDouble(executionJson, "quantity");
            long timeMs = getLong(executionJson, "timeMs");
            if (price <= 0 || !Double.isFinite(price)
                    || quantity <= 0 || !Double.isFinite(quantity)
                    || timeMs <= 0) {
                return null;
            }

            return new AccountExecutionDefinition(
                    symbol,
                    price,
                    quantity,
                    parseOrderIsBuy(executionJson),
                    getBoolean(executionJson, "positionEffectIsOpen"),
                    timeMs);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private AccountOrderDefinition parseAccountOrder(String symbol, JsonElement element) {
        if (element == null || element.isJsonNull() || !element.isJsonObject()) {
            return null;
        }
        try {
            JsonObject orderJson = element.getAsJsonObject();
            String role = getString(orderJson, "role");
            if (role.isEmpty()) {
                role = getString(orderJson, "kind");
            }
            double quantity = getDouble(orderJson, "quantity");
            if (!Double.isFinite(quantity)) {
                quantity = getDouble(orderJson, "qty");
            }
            int pairIndex = getInt(orderJson, "pairIndex");
            if (pairIndex <= 0) {
                pairIndex = getInt(orderJson, "index");
            }

            return new AccountOrderDefinition(
                    symbol,
                    firstNonEmpty(getString(orderJson, "orderID"), getString(orderJson, "orderId")),
                    role,
                    getString(orderJson, "orderType"),
                    getWirePrice(orderJson, "price"),
                    Double.isFinite(quantity) ? quantity : 0,
                    parseOrderIsBuy(orderJson),
                    getString(orderJson, "source"),
                    firstNonEmpty(getString(orderJson, "parentOrderID"), getString(orderJson, "parentOrderId")),
                    pairIndex);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private boolean parseOrderIsBuy(JsonObject orderJson) {
        String side = getString(orderJson, "side").trim();
        if ("BUY".equalsIgnoreCase(side) || "LONG".equalsIgnoreCase(side)) {
            return true;
        }
        if ("SELL".equalsIgnoreCase(side) || "SHORT".equalsIgnoreCase(side)) {
            return false;
        }
        return getBoolean(orderJson, "isBuy");
    }

    private ExitOrderPairDefinition parseExitOrderPair(String symbol, JsonElement element, int fallbackIndex) {
        if (element == null || !element.isJsonObject()) {
            return null;
        }
        try {
            JsonObject pairJson = element.getAsJsonObject();
            int index = getInt(pairJson, "index");
            if (index <= 0) {
                index = fallbackIndex;
            }
            ExitOrderLegDefinition stop = parseExitOrderLeg(pairJson.get("STOP"));
            if (stop == null) {
                stop = parseExitOrderLeg(pairJson.get("stop"));
            }
            ExitOrderLegDefinition limit = parseExitOrderLeg(pairJson.get("LIMIT"));
            if (limit == null) {
                limit = parseExitOrderLeg(pairJson.get("limit"));
            }
            if (stop == null && limit == null) {
                return null;
            }
            return new ExitOrderPairDefinition(
                    symbol,
                    index,
                    getString(pairJson, "source"),
                    getString(pairJson, "parentOrderID"),
                    stop,
                    limit);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private ExitOrderLegDefinition parseExitOrderLeg(JsonElement element) {
        if (element == null || element.isJsonNull() || !element.isJsonObject()) {
            return null;
        }
        JsonObject legJson = element.getAsJsonObject();
        double price = getWirePrice(legJson, "price");
        if (price <= 0 || !Double.isFinite(price)) {
            return null;
        }
        return new ExitOrderLegDefinition(
                getString(legJson, "orderID"),
                price,
                getInt(legJson, "quantity"),
                getBoolean(legJson, "isBuy"));
    }

    private void notifyKeyLevelConfigListeners(String symbol, List<KeyLevelDefinition> levels) {
        for (KeyLevelConfigListener listener : keyLevelConfigListeners) {
            try {
                listener.onKeyLevelsChanged(symbol, levels);
            } catch (RuntimeException ignored) {
                // Continue notifying other listeners without writing diagnostic logs.
            }
        }
    }

    private void handleScreenLog(JsonObject json) {
        String message = getString(json, "message").trim();
        String symbol = SymbolUtils.cleanSymbol(getString(json, "symbol"));
        String source = getString(json, "source").trim();
        String level = getString(json, "level").trim();
        if (!message.isEmpty()) {
            String displaySource = level.isEmpty() ? source : source + " " + level.toUpperCase();
            String logSource = "External report " + displaySource.trim();
            if (level.equalsIgnoreCase("warn") || level.equalsIgnoreCase("warning")
                    || level.equalsIgnoreCase("error") || level.equalsIgnoreCase("fatal")) {
                PluginLog.action(symbol, logSource, message);
            } else {
                PluginLog.detail(symbol, logSource, message);
            }
        }
    }

    private void notifyKeyZoneConfigListeners(String symbol, List<KeyZoneDefinition> zones) {
        for (KeyZoneConfigListener listener : keyZoneConfigListeners) {
            try {
                listener.onKeyZonesChanged(symbol, zones);
            } catch (RuntimeException ignored) {
                // Continue notifying other listeners without writing diagnostic logs.
            }
        }
    }

    private void notifyMarketLevelConfigListeners(String symbol, MarketLevelDefinition marketLevels) {
        for (MarketLevelConfigListener listener : marketLevelConfigListeners) {
            try {
                listener.onMarketLevelsChanged(symbol, marketLevels);
            } catch (RuntimeException ignored) {
                // Continue notifying other listeners without writing diagnostic logs.
            }
        }
    }

    private void notifyExitOrderPairsConfigListeners(String symbol, List<ExitOrderPairDefinition> pairs) {
        for (ExitOrderPairsConfigListener listener : exitOrderPairsConfigListeners) {
            try {
                listener.onExitOrderPairsChanged(symbol, pairs);
            } catch (RuntimeException ignored) {
                // Continue notifying other listeners without writing diagnostic logs.
            }
        }
    }

    private void notifyAccountStateListeners(AccountStateDefinition state) {
        for (AccountStateListener listener : accountStateListeners) {
            try {
                listener.onAccountStateChanged(state);
            } catch (RuntimeException ignored) {
                // Continue notifying other listeners without writing diagnostic logs.
            }
        }
    }

    private void notifyVwapUpdateListeners(String symbol, VwapUpdateDefinition update) {
        Set<VwapUpdateListener> listeners = symbolToVwapUpdateListeners.get(symbol);
        if (listeners == null) {
            return;
        }
        for (VwapUpdateListener listener : listeners) {
            try {
                listener.onVwapChanged(update);
            } catch (RuntimeException ignored) {
                // Continue notifying other listeners without writing diagnostic logs.
            }
        }
    }

    private void notifyCorePlanListeners(String symbol, CorePlanConfigDefinition config) {
        Set<CorePlanConfigListener> listeners = symbolToCorePlanListeners.get(symbol);
        if (listeners == null) {
            return;
        }
        for (CorePlanConfigListener listener : listeners) {
            try {
                listener.onCorePlanChanged(config);
            } catch (RuntimeException ignored) {
                // Continue notifying other listeners without writing diagnostic logs.
            }
        }
    }

    private void notifyEntryRetestStateListeners(String symbol, EntryRetestState state) {
        Set<EntryRetestStateListener> listeners = symbolToEntryRetestStateListeners.get(symbol);
        if (listeners == null) {
            return;
        }
        for (EntryRetestStateListener listener : listeners) {
            try {
                listener.onEntryRetestStateChanged(state);
            } catch (RuntimeException ignored) {
                // Continue notifying other listeners without writing diagnostic logs.
            }
        }
    }

    private void notifyTradeButtonListeners(String symbol, List<TradebookButtonGroup> tradebooks) {
        Set<TradeButtonConfigListener> listeners = symbolToTradeButtonListeners.get(symbol);
        if (listeners == null) {
            return;
        }
        for (TradeButtonConfigListener listener : listeners) {
            try {
                listener.onTradeButtonsChanged(tradebooks);
            } catch (RuntimeException ignored) {
                // Continue notifying other listeners without writing diagnostic logs.
            }
        }
    }

    private boolean matchesDirection(TradebookButtonGroup tradebook, PatternType patternType) {
        return patternType.getDirection() == Direction.LONG
                ? tradebook.isLong()
                : !tradebook.isLong();
    }

    private boolean isMatchingWallReversalTradebook(
            TradebookButtonGroup tradebook, PatternType patternType) {
        String searchable = searchableTradebookText(tradebook);
        if (searchable.contains("bookmapreversal")
                || searchable.contains("bookmap reversal")) {
            return true;
        }
        if (patternType.isBidWallPattern()) {
            return searchable.contains("range bound bid reversal")
                    || searchable.contains("rangeboundbidreversal")
                    || searchable.contains("bidreappear")
                    || searchable.contains("bid reappear")
                    || searchable.contains("bidstepup")
                    || searchable.contains("bid step up")
                    || searchable.contains("breakdown bid")
                    || searchable.contains("breakdownbidswinglow");
        }
        return searchable.contains("range bound offer reversal")
                || searchable.contains("rangeboundofferreversal")
                || searchable.contains("offerstepdownreappear")
                || searchable.contains("offer step down")
                || searchable.contains("offer reappear")
                || searchable.contains("offerreappear");
    }

    private String searchableTradebookText(TradebookButtonGroup tradebook) {
        return (tradebook.getId() + " "
                + tradebook.getLabel() + " "
                + tradebook.getTradebookId() + " "
                + tradebook.getTradebookName()).toLowerCase(Locale.US);
    }

    private List<String> getStringArray(JsonObject json, String field) {
        JsonElement element = json.get(field);
        if (element == null || !element.isJsonArray()) {
            return Collections.emptyList();
        }
        List<String> values = new ArrayList<>();
        for (JsonElement item : element.getAsJsonArray()) {
            if (item == null || item.isJsonNull()) {
                continue;
            }
            try {
                String value = item.getAsString();
                if (!value.isEmpty()) {
                    values.add(value);
                }
            } catch (RuntimeException e) {
                // Ignore malformed entries and keep the rest of the config usable.
            }
        }
        return values;
    }

    private boolean isPriceBearingMessageType(String type) {
        return "key_levels_config".equals(type)
                || "key_level_config".equals(type)
                || "premarket_levels_update".equals(type)
                || "exit_order_pairs_config".equals(type)
                || "exit_order_pair_config".equals(type)
                || "account_state".equals(type)
                || "vwap_update".equals(type)
                || "core_plan_config".equals(type);
    }

    private String getString(JsonObject json, String field) {
        JsonElement element = json.get(field);
        if (element == null || element.isJsonNull()) {
            return "";
        }
        try {
            return element.getAsString();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private double getWirePrice(JsonObject json, String field) {
        return BookmapPriceNormalizer.normalizeWirePrice(getDouble(json, field));
    }

    private double getDouble(JsonObject json, String field) {
        JsonElement element = json.get(field);
        if (element == null || element.isJsonNull()) {
            return Double.NaN;
        }
        try {
            return element.getAsDouble();
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }

    private int getInt(JsonObject json, String field) {
        JsonElement element = json.get(field);
        if (element == null || element.isJsonNull()) {
            return 0;
        }
        try {
            return element.getAsInt();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private boolean getBoolean(JsonObject json, String field) {
        JsonElement element = json.get(field);
        if (element == null || element.isJsonNull()) {
            return false;
        }
        try {
            return element.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Boolean getOptionalBoolean(JsonObject json, String field) {
        JsonElement element = json.get(field);
        if (element == null || element.isJsonNull() || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isBoolean()) {
            return null;
        }
        return element.getAsBoolean();
    }

    private EntryRetestMode getOptionalEntryRetestMode(JsonObject json, String field) {
        JsonElement element = json.get(field);
        if (element == null || element.isJsonNull() || !element.isJsonPrimitive()) {
            return null;
        }
        try {
            if (!element.getAsJsonPrimitive().isString()) {
                return null;
            }
            return EntryRetestMode.fromWireValue(element.getAsString());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private long getLong(JsonObject json, String field) {
        JsonElement element = json.get(field);
        if (element == null || element.isJsonNull()) {
            return 0L;
        }
        try {
            return element.getAsLong();
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    private String firstNonEmpty(String first, String second) {
        return first == null || first.isEmpty() ? second : first;
    }

    public static class OrderbookWallThreshold {
        private final boolean available;
        private final String symbol;
        private final double percentile;
        private final int absoluteMinSize;
        private final int percentileMinSize;
        private final int effectiveMinSize;
        private final List<Integer> largestLevelSizes;
        private final long timestamp;

        private OrderbookWallThreshold(
                boolean available,
                String symbol,
                double percentile,
                int absoluteMinSize,
                int percentileMinSize,
                int effectiveMinSize,
                List<Integer> largestLevelSizes,
                long timestamp) {
            this.available = available;
            this.symbol = symbol == null ? "" : symbol;
            this.percentile = percentile;
            this.absoluteMinSize = absoluteMinSize;
            this.percentileMinSize = percentileMinSize;
            this.effectiveMinSize = effectiveMinSize;
            this.largestLevelSizes = Collections.unmodifiableList(new ArrayList<>(largestLevelSizes));
            this.timestamp = timestamp;
        }

        private static OrderbookWallThreshold unavailable(
                String symbol,
                double percentile,
                int absoluteMinSize) {
            return new OrderbookWallThreshold(
                    false, symbol, percentile, absoluteMinSize, 0, absoluteMinSize,
                    Collections.emptyList(), 0);
        }

        private static OrderbookWallThreshold available(
                String symbol,
                double percentile,
                int absoluteMinSize,
                int percentileMinSize,
                int effectiveMinSize,
                List<Integer> largestLevelSizes,
                long timestamp) {
            return new OrderbookWallThreshold(
                    true, symbol, percentile, absoluteMinSize, percentileMinSize, effectiveMinSize,
                    largestLevelSizes, timestamp);
        }

        public boolean isAvailable() {
            return available;
        }

        public String getSymbol() {
            return symbol;
        }

        public double getPercentile() {
            return percentile;
        }

        public int getAbsoluteMinSize() {
            return absoluteMinSize;
        }

        public int getPercentileMinSize() {
            return percentileMinSize;
        }

        public int getEffectiveMinSize() {
            return effectiveMinSize;
        }

        public List<Integer> getLargestLevelSizes() {
            return largestLevelSizes;
        }

        public long getTimestamp() {
            return timestamp;
        }
    }

    public enum EntryRetestMode {
        NO("no"),
        YES("yes"),
        WARNING("warning");

        private final String wireValue;

        EntryRetestMode(String wireValue) {
            this.wireValue = wireValue;
        }

        public String getWireValue() {
            return wireValue;
        }

        public boolean requiresRetest() {
            return this != NO;
        }

        private static EntryRetestMode fromWireValue(String value) {
            if (value == null) {
                return null;
            }
            String normalized = value.trim().toLowerCase(Locale.US);
            for (EntryRetestMode mode : values()) {
                if (mode.wireValue.equals(normalized)) {
                    return mode;
                }
            }
            return null;
        }
    }

    /** Immutable per-symbol readiness for the optional long/short entry retest rules. */
    public static final class EntryRetestState {
        private static final EntryRetestState READY =
                new EntryRetestState(EntryRetestMode.NO, EntryRetestMode.NO, true, true);

        private final EntryRetestMode bidRetestMode;
        private final EntryRetestMode offerRetestMode;
        private final boolean bidRetestSatisfied;
        private final boolean offerRetestSatisfied;

        private EntryRetestState(
                EntryRetestMode bidRetestMode,
                EntryRetestMode offerRetestMode,
                boolean bidRetestSatisfied,
                boolean offerRetestSatisfied) {
            this.bidRetestMode = bidRetestMode;
            this.offerRetestMode = offerRetestMode;
            this.bidRetestSatisfied = bidRetestSatisfied;
            this.offerRetestSatisfied = offerRetestSatisfied;
        }

        private static EntryRetestState ready() {
            return READY;
        }

        private EntryRetestState withConfiguration(
                EntryRetestMode newBidRetestMode, EntryRetestMode newOfferRetestMode) {
            boolean newBidRetestSatisfied = newBidRetestMode.requiresRetest()
                    ? bidRetestMode.requiresRetest() && bidRetestSatisfied
                    : true;
            boolean newOfferRetestSatisfied = newOfferRetestMode.requiresRetest()
                    ? offerRetestMode.requiresRetest() && offerRetestSatisfied
                    : true;
            if (bidRetestMode == newBidRetestMode
                    && offerRetestMode == newOfferRetestMode
                    && bidRetestSatisfied == newBidRetestSatisfied
                    && offerRetestSatisfied == newOfferRetestSatisfied) {
                return this;
            }
            return new EntryRetestState(
                    newBidRetestMode,
                    newOfferRetestMode,
                    newBidRetestSatisfied,
                    newOfferRetestSatisfied);
        }

        private EntryRetestState withRetestSatisfied(boolean bidRetest) {
            if (bidRetest) {
                if (!isBidRetestPending()) {
                    return this;
                }
                return new EntryRetestState(
                        bidRetestMode, offerRetestMode, true, offerRetestSatisfied);
            }
            if (!isOfferRetestPending()) {
                return this;
            }
            return new EntryRetestState(
                    bidRetestMode, offerRetestMode, bidRetestSatisfied, true);
        }

        public EntryRetestMode getBidRetestMode() {
            return bidRetestMode;
        }

        public EntryRetestMode getOfferRetestMode() {
            return offerRetestMode;
        }

        public boolean isBidRetestPending() {
            return bidRetestMode.requiresRetest() && !bidRetestSatisfied;
        }

        public boolean isOfferRetestPending() {
            return offerRetestMode.requiresRetest() && !offerRetestSatisfied;
        }

        public boolean isEntryRetestPending(boolean longEntry) {
            return longEntry ? isBidRetestPending() : isOfferRetestPending();
        }

        public boolean isEntryRetestBlocked(boolean longEntry) {
            EntryRetestMode mode = longEntry ? bidRetestMode : offerRetestMode;
            return mode == EntryRetestMode.YES && isEntryRetestPending(longEntry);
        }
    }

    private static class WallThreshold {
        private final int absoluteMinSize;
        private final int percentileMinSize;
        private final int effectiveMinSize;

        private WallThreshold(int absoluteMinSize, int percentileMinSize, int effectiveMinSize) {
            this.absoluteMinSize = absoluteMinSize;
            this.percentileMinSize = percentileMinSize;
            this.effectiveMinSize = effectiveMinSize;
        }

        private static WallThreshold from(OrderBookState orderBook, int absoluteMinSize, double percentile) {
            int normalizedAbsoluteMinSize = Math.max(0, absoluteMinSize);
            int percentileMinSize = percentile > 0
                    ? orderBook.getPercentileThreshold(percentile)
                    : 0;
            int effectiveMinSize = OrderBookState.combineSizeThresholds(
                    normalizedAbsoluteMinSize, percentileMinSize);
            return new WallThreshold(normalizedAbsoluteMinSize, percentileMinSize, effectiveMinSize);
        }
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
    }

    @Override
    public void onStart() {
    }

    public void shutdown() {
        patternFeeds.values().forEach(com.bookmap.plugin.rong.signal.CairoPatternFeed::close);
        patternFeeds.clear();
        observationWorker.shutdown(); observationQueue.clear();
        try {
            observationWorker.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS);
            publications.finish();
        } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        catch (RuntimeException error) { PluginLog.action("", "Final consumer publication failed: " + error.getClass().getSimpleName()); }
        try {
            stop(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
