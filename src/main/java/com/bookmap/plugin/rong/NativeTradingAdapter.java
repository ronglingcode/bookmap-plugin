package com.bookmap.plugin.rong;

import com.bookmap.plugin.rong.miniviteapp.runtime.NativeRuntime;
import com.bookmap.plugin.rong.miniviteapp.runtime.LocalCredentials;
import com.bookmap.plugin.rong.miniviteapp.runtime.TradingRuntime;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.NativeViews;
import com.bookmap.plugin.rong.miniviteapp.models.Candle;
import com.google.gson.JsonObject;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.time.Duration;
import com.bookmap.plugin.rong.orderwall.OrderWallChangeSound;
import velox.api.layer1.simplified.Api;
import velox.api.layer1.messages.Layer1ApiSoundAlertMessage;
import static com.bookmap.plugin.rong.miniviteapp.models.DomainJson.*;

/** Bookmap-only view/sound adapter. Runtime ownership follows the plugin's first/last attachment. */
public final class NativeTradingAdapter implements AutoCloseable {
    private final SignalWebSocketServer display;
    private final Map<String, Api> apis = new ConcurrentHashMap<>();
    private final byte[] sound = OrderWallChangeSound.createAlertSound();
    private final IndicatorConfig settings;
    private final NativeConnectionStatus connectionStatus;
    private volatile NativeRuntime runtime;
    private volatile boolean closed;
    private final com.bookmap.plugin.rong.tradebuttons.EntryReadinessWindow entryCheck =
            new com.bookmap.plugin.rong.tradebuttons.EntryReadinessWindow(this::entryReadinessSnapshots);
    private Map<String, JsonObject> entryReadinessSnapshots() {
        java.util.Set<String> symbols = new java.util.TreeSet<>(apis.keySet());
        NativeRuntime current = runtime;
        if (current != null && !closed) symbols.addAll(current.trading.entryReadinessSymbols());
        Map<String, JsonObject> result = new java.util.LinkedHashMap<>();
        for (String symbol : symbols) result.put(symbol, display.getEntryReadiness(symbol));
        return result;
    }
    private final java.util.Map<String, JsonObject> pendingViews = new java.util.LinkedHashMap<>();
    private final javax.swing.Timer stopDisplayTimer = new javax.swing.Timer(200, event -> flushDisplay());
    private long lastDisplayNanos;
    private void flushDisplay() {
        long now = System.nanoTime();
        if (lastDisplayNanos != 0 && now - lastDisplayNanos < 200_000_000L) return;
        lastDisplayNanos = now;
        java.util.List<JsonObject> values;
        synchronized (pendingViews) { values = new java.util.ArrayList<>(pendingViews.values()); pendingViews.clear(); }
        java.util.Map<String, JsonObject> projectedViews = new java.util.LinkedHashMap<>();
        java.util.Set<String> symbols = new java.util.LinkedHashSet<>();
        for (JsonObject value : values) {
            String type = string(value, "type"); symbols.add(string(value, "symbol"));
            if (type.equals("market_update")) {
                JsonObject levels = NativeViews.premarketLevels(value);
                projectedViews.put(string(levels, "type") + ":" + string(levels, "symbol"), levels);
            }
            NativeViews.project(value).forEach(projected -> {
                projectedViews.put(string(projected, "type") + ":" + string(projected, "symbol"), projected);
                if (type.equals("account_ready") && string(projected, "type").equals("account_state") && value.has("accountAsOf"))
                    display.publishCairoAccount(projected, value.get("accountAsOf").getAsLong());
            });
        }
        NativeRuntime current = runtime;
        for (String symbol : symbols) if (current != null && !closed) {
            JsonObject target = current.trading.targetMarket(symbol); if (target != null) display.updateTargetMarket(target);
        }
        projectedViews.values().forEach(display::acceptLocalMessage);
        publishSelectedStop();
    }
    private void publishSelectedStop() {
        NativeRuntime current = runtime;
        display.updateSelectedStop(current == null || closed ? new JsonObject() : current.trading.selectedStop());
        for (String symbol : apis.keySet()) display.updatePremarketStop(symbol,
                current == null || closed ? new JsonObject() : current.trading.premarketStop(symbol));
    }
    public NativeTradingAdapter(SignalWebSocketServer display, IndicatorConfig settings) {
        this(display, settings, new NativeConnectionStatus());
    }
    public NativeTradingAdapter(SignalWebSocketServer display, IndicatorConfig settings,
            NativeConnectionStatus connectionStatus) {
        this.display = display; this.settings = settings; this.connectionStatus = connectionStatus;
        display.setOpenEntryCheck(entryCheck::open);
        display.setEntryReadiness(symbol -> {
            NativeRuntime current = runtime;
            JsonObject result = current == null || closed ? new JsonObject() : current.trading.entryReadiness(symbol);
            if (result.has("checks") && !settings.isEnabled(IndicatorConfig.FIRE_KEYBOARD_EVENT))
                result.getAsJsonArray("checks").add("Chart hotkeys are disabled in Indicators settings; use buttons or enable keyboard events.");
            return result;
        });
        display.setPremarketMode(() -> !closed && settings.isEnabled(IndicatorConfig.PREMARKET_TRADING));
        display.setTradingDispatch(this::dispatch); display.setManualInputs(symbol -> runtime == null || closed ? new JsonObject() : runtime.trading.manualInputs(symbol)); display.setRetestNotification(this::notifyUser);
        display.setSessionLevelsProvider(symbol -> {
            NativeRuntime current = runtime;
            return current == null || closed ? null : current.trading.sessionLevels(symbol);
        });
        display.setCairoMinuteBarsProvider(symbol -> {
            NativeRuntime current = runtime;
            return current == null || closed ? null : current.trading.cairoMinuteBars(symbol);
        });
    }
    public void attach(String symbol, Api api) { apis.put(symbol, api); NativeRuntime current = runtime; if (current != null) { current.trading.attachSymbol(symbol); entryCheck.open(); } }
    public void detach(String symbol) { apis.remove(symbol); }
    public synchronized void start() {
        if (closed || runtime != null) return;
        connectionStatus.setStarting();
        try { runtime = new NativeRuntime(new TradingRuntime.Events() {
            public void message(JsonObject value) { NativeTradingAdapter.this.accept(value); }
            public void log(String symbol, String value) { PluginLog.action(symbol, value); if (value.startsWith("Premarket")) display.publishPremarketStatus(symbol, value); }
            public void detail(String symbol, String value) { PluginLog.detail(symbol, value); }
            public void summary(String symbol, String value, String screenMessage) { PluginLog.summary(symbol, value, screenMessage); }
            public void transition(String symbol, String value) { PluginLog.transition(symbol, value); }
            public void aggregate(String symbol, String group, String value, String screenMessage) { PluginLog.aggregate(symbol, group, value, screenMessage); }
            public void notify(String symbol, String value) { notifyUser(symbol, value); }
            public void status(String source, String value) { connectionStatus.update(source, value); }
            public void minuteBarsLoaded(String symbol, String date, List<Candle> bars) {
                if (!closed) display.updateRegularSessionMinuteBars(symbol, date, bars);
            }
        });
            runtime.trading.setEntrySizeCapProvider(display::entrySizeCap);
            runtime.trading.setAutoCloseUnprotectedPositions(
                    () -> settings.isEnabled(IndicatorConfig.AUTO_CLOSE_UNPROTECTED_POSITIONS));
            runtime.trading.setPremarketTrading(() -> settings.isEnabled(IndicatorConfig.PREMARKET_TRADING), display::premarketQuote);
            apis.keySet().forEach(runtime.trading::attachSymbol);
            runtime.start(); stopDisplayTimer.start(); entryCheck.open();
        }
        catch (Exception error) { connectionStatus.setUnavailable("startup failed"); PluginLog.action("", "Native startup unavailable. Check local secrets at " + LocalCredentials.defaultPath() + "; then use Restart Native Trading."); entryCheck.open(); }
    }
    public void dispatch(JsonObject action) {
        if (runtime == null || closed || !runtime.trading.dispatch(action)) {
            String reason = "Native runtime unavailable; no native action dispatched";
            PluginLog.action(string(action, "symbol"), reason); display.publishPremarketStatus(string(action, "symbol"), reason);
        }
    }
    public void observeBookmapTrade(String symbol, double price, long timestampNs) {
        NativeRuntime current = runtime;
        if (current != null && !closed) current.trading.observeBookmapTrade(symbol, price, timestampNs / 1_000_000L);
    }
    public List<Candle> premarketMinuteBars(String symbol, long from, long toInclusive) throws Exception {
        NativeRuntime current = runtime;
        if (current == null || closed) throw new IllegalStateException("Schwab runtime unavailable");
        return current.trading.premarketMinuteBars(symbol, from, toInclusive);
    }
    public void authorize(String callbackUrl) { if (runtime != null && !closed) runtime.trading.exchangeAuthorizationCode(callbackUrl); }
    public void openAuthorization() {
        if (runtime == null || closed) { PluginLog.action("", "Load local secrets and restart native trading first"); return; }
        try { java.awt.Desktop.getDesktop().browse(runtime.trading.authorizationUrl()); }
        catch (Exception error) { PluginLog.action("", "Cannot open Schwab authorization: " + error.getClass().getSimpleName()); }
    }
    public String exportExecutions(com.bookmap.plugin.rong.miniviteapp.core.account.ExecutionExports.Format format) {
        NativeRuntime current = runtime;
        if (current == null || closed) throw new IllegalStateException("Native trading is unavailable");
        return current.trading.exportExecutions(format);
    }
    private void accept(JsonObject value) {
        if (closed) return;
        String type = string(value, "type");
        if (type.equals("cairo_account_activity")) { display.broadcastAccountActivity(value); return; }
        if (type.equals("account_ready") || type.equals("market_ready") || type.equals("market_update") || type.equals("command_state")) {
            String key = type + ":" + string(value, "symbol");
            synchronized (pendingViews) { pendingViews.remove(key); pendingViews.put(key, value); }
        }
    }
    private void notifyUser(String symbol, String text) {
        if (closed) return; PluginLog.action(symbol, text); if (!settings.isEnabled(IndicatorConfig.TRADING_NOTIFICATION_SOUND)) return;
        Api api = apis.get(symbol); if (api == null) api = apis.values().stream().findFirst().orElse(null);
        if (api != null) try { api.sendUserMessage(new Layer1ApiSoundAlertMessage(sound, symbol + " " + text, 1, Duration.ZERO, null, RongPlugin.class, "native:" + symbol + ":" + System.nanoTime())); }
        catch (RuntimeException error) { PluginLog.action(symbol, "Trading sound unavailable: " + error.getClass().getSimpleName()); }
    }
    @Override public synchronized void close() { closed = true; entryCheck.close(); stopDisplayTimer.stop(); publishSelectedStop(); connectionStatus.setUnavailable("stopped"); if (runtime != null) runtime.close(); apis.clear(); }
}
