package com.bookmap.plugin.rong.miniviteapp.runtime;

import com.bookmap.plugin.rong.miniviteapp.core.algorithms.PositionRisk;
import com.bookmap.plugin.rong.miniviteapp.MiniViteApp;
import com.bookmap.plugin.rong.miniviteapp.ExecutionDiagnostics;
import com.bookmap.plugin.rong.miniviteapp.ExecutionLog;
import com.bookmap.plugin.rong.miniviteapp.core.account.TradeLedger;
import com.bookmap.plugin.rong.miniviteapp.core.account.ExecutionExports;
import com.bookmap.plugin.rong.miniviteapp.core.configuration.TradingConfig;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.ExecutionInputs;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.Workflows;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.StopLossMonitor;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.SelectedStop;
import com.bookmap.plugin.rong.miniviteapp.core.marketdata.MarketClock;
import com.bookmap.plugin.rong.miniviteapp.core.marketdata.PremarketHistory;
import com.bookmap.plugin.rong.miniviteapp.core.marketdata.StartupEligibility;
import com.bookmap.plugin.rong.miniviteapp.core.state.TradeState;
import com.bookmap.plugin.rong.miniviteapp.libraries.broker.schwab.*;
import com.bookmap.plugin.rong.miniviteapp.models.Trade;
import com.bookmap.plugin.rong.miniviteapp.models.Candle;
import com.bookmap.plugin.rong.miniviteapp.ports.*;
import com.google.gson.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import static com.bookmap.plugin.rong.miniviteapp.models.DomainJson.*;

/** Single-app orchestration. State locks are short; network and executor dispatch stay outside. */
public final class TradingRuntime implements AutoCloseable {
    public interface Events extends ExecutionLog {
        void message(JsonObject message);
        void log(String symbol, String message);
        default void accept(String symbol, String message) { log(symbol, message); }
        void notify(String symbol, String message);
        default void status(String source, String status) { }
        default void minuteBarsLoaded(String symbol, String date, List<Candle> bars) { }
    }
    private final Object lock = new Object();
    private final OAuth oauth;
    private final CredentialPort credentials;
    private final ReadApi reads;
    private final PriceHistoryApi priceHistory;
    private final com.bookmap.plugin.rong.miniviteapp.libraries.firestore.Api firestore;
    private final com.bookmap.plugin.rong.miniviteapp.libraries.massive.Api massive;
    private final SocketPort sockets;
    private final SocketPort.Scheduler scheduler;
    private final Executor executor;
    private final RuntimeWork work;
    private final LatestTasks projections;
    private final CoalescingStateWriter stateWriter;
    private final LongSupplier now;
    private final IsolatedEvents events;
    private final MiniViteApp execution;
    private final PremarketTrading premarket;
    private final Set<String> targetCancellationAttempts = new HashSet<>();
    private volatile BooleanSupplier premarketEnabled = () -> false;
    private volatile java.util.function.Function<String, JsonObject> premarketQuotes = symbol -> new JsonObject();
    private boolean planStateLoaded;
    private final SelectedStop selectedStop = new SelectedStop();
    public JsonObject selectedStop() { return selectedStop.view(); }
    private final MarketLoader market;
    private final String massiveKey;
    private final List<Runnable> timers = new ArrayList<>();
    private final AtomicBoolean accountReading = new AtomicBoolean(), accountAgain = new AtomicBoolean(), accountUrgentAgain = new AtomicBoolean(), configReading = new AtomicBoolean(), tokenReading = new AtomicBoolean();
    private final Set<String> dirty = new HashSet<>();
    private final Set<String> accountSymbols = new LinkedHashSet<>();
    private final Set<String> chartSymbols = new LinkedHashSet<>();
    private final Map<String, JsonObject> quotes = new HashMap<>(), manual = new HashMap<>(), histories = new HashMap<>();
    private final Map<String, String> eligibility = new HashMap<>();
    private final StopLossMonitor stopLossMonitor = new StopLossMonitor();
    private volatile BooleanSupplier autoCloseUnprotectedPositions = () -> true;
    private final Map<String, Long> reminders = new HashMap<>();
    private JsonObject account, ledger, policy = ExecutionInputs.defaultPolicy();
    private TradingConfig.Result config;
    private TradeState state;
    private MarketStreams streams;
    private volatile boolean stopped;
    private CompletableFuture<Void> startup;
    private long revision, nextAccountRead, accountBackoffUntil, accountReadStartedAt;
    private Runnable accountRetry;
    private final Set<Long> accountFollowups = new HashSet<>();
    private String lastNativeOrdersLog, lastNativeFillsLog;
    private final Set<String> configuredSelections = new LinkedHashSet<>();
    private final Map<String, String> planProblems = new HashMap<>();
    private String startupProblem = "", configurationWarning = "";
    private final FreshRead<Void> brokerObservations = new FreshRead<>();
    public TradingRuntime(HttpPort http, CredentialPort credentials, JsonObject sections, SocketPort sockets, SocketPort.Scheduler scheduler,
            Executor executor, LongSupplier now, Events events) {
        this(http, credentials, sections, sockets, scheduler, RuntimeWork.using(executor), now, events);
    }
    public TradingRuntime(HttpPort http, CredentialPort credentials, JsonObject sections, SocketPort sockets, SocketPort.Scheduler scheduler,
            RuntimeWork work, LongSupplier now, Events events) {
        this.work = work; this.credentials = credentials; this.sockets = sockets; this.scheduler = scheduler; this.executor = work.background; this.now = now; this.events = new IsolatedEvents(events, work.display);
        projections = new LatestTasks(work.display, error -> failure("", "Deferred projection", error));
        oauth = new OAuth(http, credentials, java.net.URI.create("https://api.schwabapi.com/v1/oauth/token"), now);
        HttpPort authenticatedReads = (uri, method, headers, body) -> {
            HttpPort.Response response = http.request(uri, method, headers, body);
            if (response.status == 401 && method.equals("GET")) {
                Map<String, String> updated = new LinkedHashMap<>(headers); updated.put("Authorization", "Bearer " + oauth.accessToken(true));
                response = http.request(uri, method, updated, body);
            }
            if (response.status == 429 && method.equals("GET")) {
                long delay = 60000; try { delay = Math.max(3000, (long) (Double.parseDouble(response.header("Retry-After")) * 1000)); } catch (RuntimeException ignored) { }
                synchronized (lock) { accountBackoffUntil = Math.max(accountBackoffUntil, now.getAsLong() + delay); nextAccountRead = Math.max(nextAccountRead, accountBackoffUntil); }
            }
            return response;
        };
        reads = new ReadApi(authenticatedReads, value -> this.events.detail("", value));
        priceHistory = new PriceHistoryApi(authenticatedReads);
        JsonObject firebase = object(sections, "firebaseConfig");
        firestore = new com.bookmap.plugin.rong.miniviteapp.libraries.firestore.Api(http, string(firebase, "projectId"), () -> string(firebase, "apiKey"), () -> "", now);
        stateWriter = new CoalescingStateWriter(work.persistence, scheduler, firestore::setTradingState, error -> failure("", "State persistence; retry pending", error));
        massiveKey = string(object(sections, "massive"), "apiKey"); massive = new com.bookmap.plugin.rong.miniviteapp.libraries.massive.Api(http, () -> massiveKey);
        market = new MarketLoader(massive, executor, now);
        execution = new MiniViteApp(new Api(authenticatedReads, this.events::detail), (connection, message) -> executionEvent(message), this.events, String::trim);
        execution.requireSelectedStop(selectedStop);
        Api ordersApi = new Api(authenticatedReads, this.events::detail);
        premarket = new PremarketTrading(new PremarketTrading.Broker() {
            public JsonArray orders() throws Exception { return premarketRead(() -> reads.getOrderHistory(accountHash(), oauth.accessToken(false), MarketClock.marketTime(now.getAsLong()).date)); }
            public JsonObject order(String id) throws Exception { return premarketRead(() -> reads.getOrder(accountHash(), oauth.accessToken(false), id)); }
            public double position(String symbol) throws Exception {
                return premarketRead(() -> {
                    JsonObject raw = reads.getAccount(accountHash(), oauth.accessToken(false));
                    double net = 0;
                    for (JsonElement item : array(raw, "positions")) {
                        JsonObject position = item.getAsJsonObject();
                        if (symbol.equals(string(object(position, "instrument"), "symbol")))
                            net += number(position, "longQuantity") - number(position, "shortQuantity");
                    }
                    if (!Double.isFinite(net)) throw new IllegalArgumentException("Invalid broker position");
                    return net;
                });
            }
            public void cancel(String id) throws Exception {
                premarketRead(() -> {
                    JsonObject original = new JsonObject(); original.addProperty("orderID", id);
                    var request = new com.bookmap.plugin.rong.miniviteapp.models.Models.Request("DELETE", new com.bookmap.plugin.rong.miniviteapp.models.Models.Order(original, ""), null);
                    String hash = accountHash(), token = oauth.accessToken(false);
                    requirePremarketMutation(false);
                    requireAccepted(ordersApi.mutate(hash, token, request)); return null;
                });
            }
            public String submit(JsonObject order) throws Exception {
                return premarketRead(() -> {
                    String hash = accountHash(), token = oauth.accessToken(false);
                    requirePremarketMutation(true);
                    String instruction = com.bookmap.plugin.rong.miniviteapp.core.controllers.TargetCommitment.instruction(order);
                    String symbol = string(object(array(order, "orderLegCollection").get(0).getAsJsonObject(), "instrument"), "symbol");
                    if (Set.of("BUY", "SELL_SHORT").contains(instruction)) requireTargetEntry(symbol, instruction.equals("BUY"));
                    synchronized (lock) {
                        double net = number(object(object(account, "positions"), symbol), "netQuantity");
                        boolean opens = Set.of("BUY", "SELL_SHORT").contains(instruction);
                        boolean isLong = instruction.equals("BUY");
                        JsonObject plan = selectedPlan(symbol);
                        if (opens && (net == 0 || (net > 0) != isLong) && !array(object(plan, isLong ? "long" : "short"), "finalTargets").isEmpty())
                            throw new IllegalArgumentException("Use a regular-session bracket entry for reserved targets");
                        if (net != 0 && !Set.of("BUY", "SELL_SHORT").contains(instruction) && !bool(order, "targetSafetyClose")) {
                            JsonObject capture = state == null ? new JsonObject() : object(state.direction(symbol, net > 0), "targetCommitment");
                            if (capture.size() > 0 && !state.targetLocked(symbol, net > 0))
                                throw new IllegalArgumentException("Use Target Override before a premarket discretionary close of reserved shares");
                        }
                    }
                    order.remove("targetSafetyClose");
                    var result = ordersApi.mutate(hash, token, new com.bookmap.plugin.rong.miniviteapp.models.Models.Request("POST", null, order));
                    requireAccepted(result); return result.newOrderId;
                });
            }
        }, work.broker, scheduler, now, () -> !stopped && premarketEnabled.getAsBoolean(),
                symbol -> premarketQuotes.apply(symbol), this.events::log, this::refreshAccountWithFollowups);
        execution.enableRecovery(this::prepareExecution, now);
        execution.setOpeningGuard(this::requireTargetEntry);
    }

    private void requireTargetEntry(String symbol, boolean isLong) {
        synchronized (lock) {
            if (state != null && state.targetLocked(symbol, isLong))
                throw new IllegalArgumentException("Target Override blocks new " + (isLong ? "long" : "short") + " exposure today");
        }
    }
    private void prepareExecution(JsonObject action) throws Exception {
        if (stopped) throw new IllegalStateException("Native runtime stopped");
        String symbol = string(action, "symbol").trim();
        boolean refresh;
        synchronized (lock) {
            if (account == null || state == null) throw new IllegalStateException("Broker account not ready");
            refresh = MiniViteApp.commandPriority(action) == 0 || now.getAsLong() - accountReadStartedAt > 3000;
        }
        refresh |= execution.needsReconciliation(symbol) || execution.hasUncertainOpening(symbol);
        if (refresh) {
            brokerObservations.read(System.nanoTime(), () -> { readBrokerObservation(); return null; });
            execution.accountReconciled(symbol);
        }
        publishToken();
        boolean held;
        synchronized (lock) { held = number(object(object(account, "positions"), symbol), "netQuantity") != 0
                || array(object(account, "exitPairs"), symbol).size() > 0; }
        if (MiniViteApp.commandPriority(action, held) < 2) {
            JsonObject input;
            synchronized (lock) { input = exitInputs(symbol); input.getAsJsonObject("entryContext").addProperty("bookmapAccountReadStartedAt", accountReadStartedAt); }
            JsonObject update = message("execution_state"); JsonArray symbols = new JsonArray(); symbols.add(input);
            update.add("symbols", symbols); execution.receive(this, update);
        } else publishInputs(symbol);
    }
    /** Shared by polling and command recovery; one coherent observation replaces derived state. */
    private void readBrokerObservation() throws Exception {
        synchronized (lock) {
            if (stopped) throw new IllegalStateException("Native runtime stopped");
            if (now.getAsLong() < accountBackoffUntil) throw new IllegalStateException("Broker read rate limited; recovery scheduled");
        }
        String token = oauth.accessToken(false), date = MarketClock.marketTime(now.getAsLong()).date;
        long readStartedAt = now.getAsLong();
        String hash = accountHash();
        CompletableFuture<JsonObject> accountRead = supplyBrokerRead(() -> reads.getAccount(token));
        CompletableFuture<JsonArray> ordersRead = supplyBrokerRead(() -> reads.getOrders(hash, token, date));
        CompletableFuture.allOf(accountRead, ordersRead).join();
        JsonObject raw = accountRead.join(); JsonArray orders = ordersRead.join();
        JsonObject projected = AccountProjection.projectAccount(raw, orders, date, this::price);
        synchronized (lock) {
            if (stopped) return;
            account = projected; accountReadStartedAt = readStartedAt;
            ledger = TradeLedger.projectTradeLedger(object(projected, "executions"), number(policy, "dailyMaxLoss"));
        }
        execution.observeBrokerOrders(orders);
        cancelLateTargetEntries(projected, date);
        if (MarketClock.isExtendedTradingTime(now.getAsLong())) {
            observe("Premarket order observation", () -> premarket.observeOrders(orders));
            if (premarketEnabled.getAsBoolean())
                observe("Premarket stop positions", () -> premarket.observePositions(object(projected, "positions"), orders, readStartedAt));
        }
        projections.put("diagnostics", () -> { logNativeOrders(orders, date); logNativeFills(projected, date); });
    }
    private <T> CompletableFuture<T> supplyBrokerRead(Callable<T> request) {
        return CompletableFuture.supplyAsync(() -> {
            try { return request.call(); } catch (Exception error) { throw new CompletionException(error); }
        }, work.accountRequests);
    }
    private static void requireAccepted(Api.Result result) {
        if (result.outcome.equals("rejected")) throw new PremarketTrading.RejectedOrderException("Broker rejected: " + result.reason);
        if (!result.outcome.equals("accepted")) throw new IllegalStateException("Broker " + result.outcome + ": " + result.reason);
    }
    private void requirePremarketMutation(boolean orderEntry) {
        if (stopped || !premarketEnabled.getAsBoolean() || MarketClock.isRegularOrderTime(now.getAsLong())
                || orderEntry && !MarketClock.isExtendedTradingTime(now.getAsLong()))
            throw new PremarketTrading.RejectedOrderException("Extended-hours session ended or manual trading disabled; no broker mutation sent");
    }
    private <T> T premarketRead(Callable<T> request) throws Exception {
        try { if (stopped) throw new IllegalStateException("Runtime stopped"); return request.call(); }
        catch (PremarketTrading.RejectedOrderException error) { failure("", "Premarket broker rejection", error); throw error; }
        catch (Exception error) { failure("", "Premarket broker request", error); throw new IllegalStateException("Broker request failed; check the native log and broker orders before retrying"); }
    }
    public void setPremarketTrading(BooleanSupplier enabled, java.util.function.Function<String, JsonObject> quotes) {
        premarketEnabled = Objects.requireNonNull(enabled); premarketQuotes = Objects.requireNonNull(quotes);
    }
    public void attachSymbol(String symbol) {
        boolean restart;
        synchronized (lock) { accountSymbols.add(symbol); restart = chartSymbols.add(symbol) && streams != null
                && !MarketClock.isRegularTradingTime(now.getAsLong()); }
        events.message(view(symbol, "account_ready"));
        if (restart) executor.execute(() -> { MarketStreams previous; synchronized (lock) { if (stopped) return; previous = streams; } if (previous != null) previous.close(); startStreamsAndHistory(); });
    }
    public CompletableFuture<Void> start() {
        final CompletableFuture<Void> pending;
        synchronized (lock) {
            if (stopped) return CompletableFuture.completedFuture(null);
            if (startup != null) return startup;
            startup = pending = new CompletableFuture<>();
        }
        CompletableFuture.runAsync(() -> {
            try {
                // Keep the established regular-session startup prerequisites and state restoration.
                // Broker-only startup is an extended-hours workflow, never a regular-entry fallback.
                boolean regular = MarketClock.isRegularTradingTime(now.getAsLong());
                TradingConfig.Result regularConfig = null;
                if (regular) {
                    if (massiveKey.isBlank()) throw new IllegalArgumentException("Massive API key missing from local secrets");
                    JsonObject rawConfig = firestore.fetchConfigData(); observeSelectedPlans(rawConfig);
                    regularConfig = TradingConfig.readTradingConfig(rawConfig);
                    validateProfile(regularConfig.profile);
                }
                String token = oauth.accessToken(false), date = MarketClock.marketTime(now.getAsLong()).date;
                long readStartedAt = now.getAsLong();
                JsonObject raw = reads.getAccount(token);
                JsonArray orders = reads.getOrders(accountHash(), token, date);
                if (MarketClock.isExtendedTradingTime(now.getAsLong())) premarket.observeOrders(orders);
                logNativeOrders(orders, date);
                JsonObject projected = AccountProjection.projectAccount(raw, orders, date, this::price);
                execution.observeBrokerOrders(orders);
                logNativeFills(projected, date);
                JsonObject restored = regular ? firestore.getTradingState(regularConfig.profile) : null;
                synchronized (lock) {
                    if (stopped) return; config = regular ? regularConfig : TradingConfig.emptyConfig("momentumSimple"); account = projected; accountReadStartedAt = readStartedAt; ledger = TradeLedger.projectTradeLedger(object(projected, "executions"), number(policy, "dailyMaxLoss"));
                    state = new TradeState(date, number(projected, "currentBalance"), now.getAsLong(), restored);
                    planStateLoaded = regular; startupProblem = "";
                }
                if (regular) startStreamsAndHistory();
                publishToken(); publishAccount(); checkStopLossProtection();
                repeat(30000, this::refreshToken); repeat(3000, this::refreshAccount); repeat(60000, this::refreshConfig);
                repeat(200, () -> { projections.retry(); projections.put("market", this::publishDirty); });
                repeat(20000, () -> projections.put("discipline", this::disciplineJobs));
                events.status("schwab", "account ready");
                events.log("", regular ? "Native trading runtime initialized; account, configuration and saved trade state loaded"
                        : "Native broker account initialized; loading optional trading plans independently");
                if (!regular) refreshConfig();
            } catch (Exception error) {
                events.status("schwab", "startup failed");
                events.status("massiveHistory", "startup failed");
                events.status("massiveStream", "startup failed");
                failure("", "Native startup", error);
                throw new CompletionException(error);
            }
        }, executor).whenComplete((value, error) -> {
            if (error == null) pending.complete(null);
            else {
                synchronized (lock) { if (startup == pending) startup = null; }
                pending.completeExceptionally(error);
            }
        });
        return pending;
    }
    private static void validateProfile(String profile) { if (!profile.equals("schwab") && !profile.equals("momentumSimple")) throw new IllegalArgumentException("Native equity runtime requires schwab or momentumSimple profile"); }
    private JsonObject selectedPlan(String symbol) { return config != null && config.symbols.contains(symbol) ? config.plan(symbol) : null; }
    private String accountHash() throws Exception { String account = string(credentials.loadSchwab(), "accountHashValue"); if (account.isEmpty()) throw new IllegalArgumentException("Schwab accountHashValue missing from local secrets"); return account; }
    private double price(String symbol) { var value = market.getState(symbol); double price = value == null ? 0 : number(value.metrics(), "currentPrice"); if (price > 0) return price; synchronized (lock) { JsonObject quote = quotes.get(symbol); double bid = number(quote, "bidPrice"), ask = number(quote, "askPrice"); return bid > 0 && ask > 0 ? (bid + ask) / 2 : Math.max(bid, ask); } }
    public void observeBookmapTrade(String symbol, double price, long timestampMs) {
        if (stopped) return;
        if (premarketEnabled.getAsBoolean() && MarketClock.isExtendedTradingTime(now.getAsLong())) premarket.observeTrade(symbol, price, timestampMs);
        if (market.acceptBookmapTrade(symbol, price, timestampMs)) synchronized (lock) { dirty.add(symbol); }
    }
    public List<Candle> premarketMinuteBars(String symbol, long from, long toInclusive) throws Exception {
        if (stopped) throw new IllegalStateException("Native runtime stopped");
        PremarketHistory.Result result = PremarketHistory.load(symbol, from, toInclusive,
                (ticker, start, end) -> priceHistory.getMinuteBars(ticker, start, end, oauth.accessToken(false), true),
                massive::getMinuteBars);
        List<Candle> filtered = PremarketHistory.withoutAveragePriceTrades(result.candles,
                massive.getTrades(symbol, from, Math.addExact(toInclusive, 1)));
        double filteredShares = filtered.stream().mapToDouble(candle -> candle.volume).sum();
        double excludedShares = result.schwabShares + result.massiveShares - filteredShares;
        events.detail(symbol, "Premarket history: Schwab shares=" + result.schwabShares
                + "; Massive backfill shares=" + result.massiveShares + "; backfilled minutes=" + result.backfilledMinutes
                + "; excluded average-price shares=" + excludedShares + "; filtered shares=" + filteredShares);
        return filtered;
    }
    public JsonObject sessionLevels(String symbol) {
        var state = market.getState(symbol);
        if (state == null) return null;
        JsonObject levels = state.sessionLevels();
        return string(levels, "sessionDate").equals(MarketClock.marketTime(now.getAsLong()).date) ? levels : null;
    }
    public JsonObject cairoMinuteBars(String symbol) {
        var state = market.getState(symbol);
        return state == null ? null : state.cairoMinuteBars(MarketClock.marketTime(now.getAsLong()).date);
    }
    public JsonObject targetMarket(String symbol) {
        JsonObject levels = sessionLevels(symbol);
        if (levels == null) return null;
        double atr;
        synchronized (lock) { atr = number(object(selectedPlan(symbol), "atr"), "average"); }
        JsonObject result = message("cairo_target_market");
        result.addProperty("symbol", symbol); result.addProperty("timestamp", now.getAsLong());
        result.addProperty("sessionDate", string(levels, "sessionDate"));
        result.addProperty("atr", atr); result.addProperty("lowOfDay", number(levels, "lowOfDay"));
        result.addProperty("highOfDay", number(levels, "highOfDay"));
        var loaded = market.getState(symbol);
        if (loaded != null) {
            JsonObject metrics = loaded.metrics();
            long priceTime = (long) number(metrics, "latestPriceTime");
            if (priceTime > 0 && MarketClock.marketTime(priceTime).date.equals(string(levels, "sessionDate"))) {
                result.addProperty("marketAsOf", priceTime);
                for (String field : new String[] {"vwap", "premarketHigh", "premarketLow"}) {
                    double value = number(metrics, field);
                    if (Double.isFinite(value) && value > 0) result.addProperty(field, value);
                }
            }
        }
        return result;
    }
    private void publishToken() throws Exception {
        if (stopped) return; JsonObject value = credentials.loadSchwab(), token = message("execution_token"); token.addProperty("accountHash", accountHash()); token.addProperty("accessToken", string(value, "access_token")); token.addProperty("expiresAt", number(value, "expires_at")); execution.receive(this, token);
    }
    public void refreshToken() {
        if (stopped || !tokenReading.compareAndSet(false, true)) return;
        service(work.broker, tokenReading, "Token refresh", () -> { try { oauth.accessToken(false); publishToken(); } catch (Exception error) { failure("", "Token refresh", error); } finally { tokenReading.set(false); } });
    }
    public void exchangeAuthorizationCode(String callbackUrl) {
        if (stopped) return;
        executor.execute(() -> { try { oauth.exchangeAuthorizationCode(callbackUrl); if (stopped) return; events.log("", "Schwab authorization saved locally"); boolean initialized; synchronized (lock) { initialized = config != null && state != null; } if (!initialized) { start(); return; } publishToken(); if (streams != null) streams.close(); startStreamsAndHistory(); refreshAccount(); } catch (Exception error) { failure("", "Schwab authorization", error); } });
    }
    public java.net.URI authorizationUrl() throws Exception { return oauth.authorizationUrl(); }
    private void startStreamsAndHistory() {
        List<String> symbols; synchronized (lock) { if (stopped) return; Set<String> watched = new LinkedHashSet<>(config.symbols);
            if (!MarketClock.isRegularTradingTime(now.getAsLong())) watched.addAll(chartSymbols); symbols = new ArrayList<>(watched); }
        // Register loading buffers before subscribing, so history/live overlap never loses prints.
        symbols.forEach(this::loadMarket);
        AtomicBoolean massiveReady = new AtomicBoolean(), massiveTradeReceived = new AtomicBoolean();
        MarketStreams next = new MarketStreams(sockets, scheduler, executor, symbols, () -> massiveKey,
            () -> { String token = oauth.accessToken(false); publishToken(); return new MarketStreams.Credentials(reads.getStreamerInfo(token), token); }, new MarketStreams.Events() {
                public void trade(Trade trade) {
                    if (premarketEnabled.getAsBoolean() && MarketClock.isExtendedTradingTime(now.getAsLong()) && !trade.conditions.contains(2))
                        premarket.observeTrade(trade.symbol, trade.price, trade.timestamp);
                    if (massiveTradeReceived.compareAndSet(false, true)) events.status("massiveStream", "receiving trades");
                    if (market.acceptTrade(trade)) synchronized (lock) { dirty.add(trade.symbol); }
                }
                public void quote(JsonObject quote) { String symbol = string(quote, "symbol"); synchronized (lock) { JsonObject value = quotes.computeIfAbsent(symbol, key -> new JsonObject()); quote.entrySet().forEach(entry -> value.add(entry.getKey(), entry.getValue())); dirty.add(symbol); } }
                public void activity(JsonArray values) { publishAccountActivity(values); refreshAccount(true); }
                public void ready(String source) { if (source.equals("massive")) { massiveTradeReceived.set(false); events.status("massiveStream", "connected; waiting for trades"); if (massiveReady.getAndSet(true)) symbols.forEach(TradingRuntime.this::loadMarket); } else { publishAccountActivity(new JsonArray()); refreshAccount(); } }
                public void status(String source, String status) {
                    if (!stopped) {
                        events.status(source.equals("massive") ? "massiveStream" : source, status);
                        events.transition("", source + ": " + status);
                    }
                }
            });
        synchronized (lock) { if (stopped) { next.close(); return; } streams = next; }
        next.start();
    }
    // Activity is a refresh hint, not a complete position/fill snapshot. Never export raw XML or credentials.
    private void publishAccountActivity(JsonArray values) {
        if (stopped) return;
        JsonObject value = message("cairo_account_activity");
        value.addProperty("receivedAt", now.getAsLong());
        JsonArray types = new JsonArray();
        for (JsonElement item : values) {
            if (!item.isJsonObject()) continue;
            JsonElement type = item.getAsJsonObject().get("2");
            if (type != null && type.isJsonPrimitive() && type.getAsJsonPrimitive().isString()
                    && type.getAsString().matches("[A-Za-z0-9_]{1,80}") && types.size() < 32) types.add(type.getAsString());
        }
        value.add("messageTypes", types);
        events.message(value);
    }
    private void loadMarket(String symbol) {
        if (massiveKey.isBlank()) { events.status("massiveHistory", "API key missing"); return; }
        JsonObject plan; synchronized (lock) { if (stopped || config == null) return; JsonObject selected = selectedPlan(symbol); plan = selected == null ? new JsonObject() : selected; }
        if (plan.size() == 0 && MarketClock.isRegularTradingTime(now.getAsLong())) return;
        synchronized (lock) { eligibility.put(symbol, "startup eligibility pending"); }
        events.status("massiveHistory", "loading");
        JsonObject correction = object(plan, "vwapCorrection");
        market.load(symbol, MarketClock.marketTime(now.getAsLong()).date, number(plan, "marketCapInMillions"), number(correction, "volumeSum"), number(correction, "tradingSum"))
            .whenComplete((loaded, error) -> {
                if (stopped) return; if (error != null) { events.status("massiveHistory", "failed"); failure(symbol, "Market history", error); return; }
                String reason = plan.size() == 0 ? "no valid trading plan" : StartupEligibility.evaluate(plan, array(loaded.history, "dailyBars"));
                events.detail(symbol, "Startup setup eligibility: " + (reason.isEmpty() ? "passed" : reason));
                synchronized (lock) { if ((!chartSymbols.contains(symbol) && selectedPlan(symbol) == null) || !string(loaded.state.snapshot(), "date").equals(MarketClock.marketTime(now.getAsLong()).date)) return; histories.put(symbol, loaded.history); eligibility.put(symbol, reason); dirty.add(symbol); }
                events.minuteBarsLoaded(symbol, string(loaded.state.snapshot(), "date"), loaded.todayBars);
                events.status("massiveHistory", "ready");
                if (plan.size() > 0 && !reason.isEmpty()) events.notify(symbol, "Entry blocked: " + reason);
                publishInputs(symbol); events.message(view(symbol, "market_ready"));
            });
    }
    public void refreshAccount() { refreshAccount(false); }
    public void refreshAccountWithFollowups() {
        if (stopped) return;
        refreshAccount(true);
        accountFollowup(500); accountFollowup(1000);
    }
    private void accountFollowup(long delay) {
        synchronized (lock) { if (stopped || !accountFollowups.add(delay)) return; }
        try { after(delay, () -> { synchronized (lock) { accountFollowups.remove(delay); } refreshAccount(true); }); }
        catch (RuntimeException error) { synchronized (lock) { accountFollowups.remove(delay); } throw error; }
    }
    private void refreshAccount(boolean afterMutation) {
        if (stopped) return;
        synchronized (lock) {
            long delay = (afterMutation ? accountBackoffUntil : nextAccountRead) - now.getAsLong();
            if (delay > 0) { if (accountRetry == null) accountRetry = scheduler.after(delay, () -> { synchronized (lock) { accountRetry = null; } refreshAccount(); }); return; }
        }
        if (!accountReading.compareAndSet(false, true)) { if (afterMutation) accountUrgentAgain.set(true); accountAgain.set(true); return; }
        synchronized (lock) { nextAccountRead = now.getAsLong() + 3000; }
        service(work.broker, accountReading, "Account refresh", () -> {
            long started = now.getAsLong();
            try {
                brokerObservations.read(0, () -> { readBrokerObservation(); return null; });
                publishToken(); projections.put("account", this::publishAccount);
                observe("Stop-loss protection", this::checkStopLossProtection);
                projections.put("discipline", () -> { disciplineJobs(); accountNotifications(); });
            } catch (Exception error) { failure("", "Account refresh", error); accountAgain.set(true); }
            finally {
                events.detail("", "Native account refresh: durationMs=" + Math.max(0, now.getAsLong() - started) + "; urgent=" + afterMutation);
                accountReading.set(false); boolean urgent = accountUrgentAgain.getAndSet(false); if (accountAgain.getAndSet(false) || urgent) refreshAccount(urgent);
            }
        });
    }
    private void checkStopLossProtection() {
        StopLossMonitor.Decision decision;
        boolean autoClose;
        synchronized (lock) {
            if (!MarketClock.isRegularTradingTime(now.getAsLong())) { stopLossMonitor.reset(); return; }
            if (stopped || state == null || config == null || account == null) return;
            autoClose = autoCloseUnprotectedPositions.getAsBoolean();
            decision = stopLossMonitor.observe(account, now.getAsLong(), autoClose);
        }
        String warning = autoClose
                ? " shares without stop loss; will close the full position if this persists more than 10 seconds"
                : " shares without stop loss. Automatic close is disabled.";
        decision.warnings.forEach((symbol, uncovered) -> events.notify(symbol, "ERROR: " + uncovered + warning));
        for (String symbol : decision.close) {
            if (!MarketClock.isRegularTradingTime(now.getAsLong())) return;
            if (!autoCloseUnprotectedPositions.getAsBoolean()) return;
            events.notify(symbol, "ERROR: Missing stop-loss coverage for more than 10 seconds; closing FULL position");
            JsonObject action = message("native_job"); action.addProperty("symbol", symbol); action.addProperty("keyCode", "SafetyClosePosition");
            dispatch(action);
        }
    }
    private void logNativeOrders(JsonArray orders, String date) {
        List<String> lines = NativeAccountDiagnostics.rawOrders(orders, date);
        String snapshot = String.join("\n", lines);
        if (snapshot.equals(lastNativeOrdersLog)) return;
        lastNativeOrdersLog = snapshot;
        lines.forEach(line -> events.detail("", line));
    }
    private void logNativeFills(JsonObject projected, String date) {
        List<String> lines = NativeAccountDiagnostics.projectedFills(projected, date);
        String snapshot = String.join("\n", lines);
        if (snapshot.equals(lastNativeFillsLog)) return;
        lastNativeFillsLog = snapshot;
        events.aggregate("", "account-fills:" + date, lines.get(0), "Account fills available for display: " + (lines.size() - 1) + " for " + date);
        lines.stream().skip(1).forEach(line -> events.detail("", line));
    }
    public void refreshConfig() {
        if (stopped || !configReading.compareAndSet(false, true)) return;
        service(executor, configReading, "Config refresh", () -> {
            try {
                JsonObject rawConfig = firestore.fetchConfigData(); observeSelectedPlans(rawConfig);
                TradingConfig.Result loaded = MarketClock.isRegularTradingTime(now.getAsLong())
                        ? TradingConfig.readTradingConfig(rawConfig)
                        : TradingConfig.readAvailableTradingConfig(rawConfig, reason -> events.log("", "Normal trading plan unavailable: " + reason));
                validateProfile(loaded.profile);
                String date = MarketClock.marketTime(now.getAsLong()).date; boolean rollover;
                synchronized (lock) { rollover = !string(state.snapshot(), "date").equals(TradeState.dateLabel(date)) && !string(state.snapshot(), "date").equals(date); }
                boolean first; synchronized (lock) { first = !planStateLoaded; }
                JsonObject restored = rollover || first ? firestore.getTradingState(loaded.profile) : null;
                boolean restart; MarketStreams previous; List<String> removed;
                synchronized (lock) {
                    if (stopped) return;
                    if (!first && !loaded.profile.equals(config.profile)) throw new IllegalArgumentException("Profile changed; restart native runtime to load its trade state");
                    restart = rollover || !loaded.symbols.equals(config.symbols); previous = streams; removed = new ArrayList<>(config.symbols); removed.removeAll(loaded.symbols); config = loaded;
                    if (rollover || first) { state = new TradeState(date, number(account, "currentBalance"), now.getAsLong(), restored); histories.clear(); eligibility.clear(); selectedStop.clear(); reminders.clear(); }
                    planStateLoaded = true; configurationWarning = "";
                    for (String symbol : loaded.symbols) if (histories.containsKey(symbol)) { JsonObject history = histories.get(symbol); eligibility.put(symbol, StartupEligibility.evaluate(loaded.plan(symbol), array(history, "dailyBars"))); }
                }
                if (rollover) for (String symbol : loaded.symbols) market.forget(symbol);
                removed.forEach(symbol -> { execution.unregister(symbol); synchronized (lock) { if (MarketClock.isRegularTradingTime(now.getAsLong()) || !chartSymbols.contains(symbol)) { market.forget(symbol); histories.remove(symbol); } eligibility.remove(symbol); manual.remove(symbol); } events.message(view(symbol, "account_ready")); });
                if (restart || first) { if (previous != null) previous.close(); startStreamsAndHistory(); }
                publishAccount();
            } catch (Exception error) {
                failure("", "Optional plan refresh; broker trading remains available", error);
                boolean start; synchronized (lock) { start = !stopped && streams == null && config != null; }
                if (start) startStreamsAndHistory();
            }
            finally { configReading.set(false); }
        });
    }
    private void publishAccount() { List<String> symbols; synchronized (lock) { if (stopped || config == null) return; accountSymbols.addAll(config.symbols); for (String field : new String[]{"positions", "entryOrders", "exitPairs", "executions"}) accountSymbols.addAll(object(account, field).keySet()); symbols = new ArrayList<>(accountSymbols); }
        symbols.forEach(symbol -> { observe("Execution input publication", () -> publishInputs(symbol)); observe("Account view", () -> events.message(view(symbol, "account_ready"))); }); }
    private void publishDirty() { List<String> symbols; synchronized (lock) { if (stopped) return; symbols = new ArrayList<>(dirty); dirty.clear(); } symbols.forEach(symbol -> { events.message(view(symbol, "market_update")); priceNotifications(symbol); }); }
    public JsonObject view(String symbol, String type) {
        JsonObject value = message(type); value.addProperty("symbol", symbol); value.addProperty("timestamp", now.getAsLong());
        value.addProperty("consumerFailures", events.failures());
        value.addProperty("coalescedProjections", projections.coalesced()); value.addProperty("coalescedStateWrites", stateWriter.coalesced());
        if (premarketEnabled.getAsBoolean() && MarketClock.isExtendedTradingTime(now.getAsLong())) value.add("premarketOrders", premarket.ordersForChart(symbol));
        if (type.equals("market_update")) { var loaded = market.getState(symbol); if (loaded != null) value.add("market", loaded.metrics()); return value; }
        synchronized (lock) { if (config != null) { JsonObject plan = selectedPlan(symbol); if (plan != null) value.add("plan", plan.deepCopy()); value.add("tradingSettings", config.tradingSettings.deepCopy()); value.add("policy", policy.deepCopy()); }
            if (account != null) { value.add("account", account.deepCopy()); value.addProperty("accountAsOf", accountReadStartedAt); } if (ledger != null) value.add("ledger", ledger.deepCopy()); if (state != null) value.add("state", state.snapshot()); if (histories.containsKey(symbol)) value.add("history", histories.get(symbol).deepCopy()); }
        var loaded = market.getState(symbol); if (loaded != null) value.add("market", loaded.snapshot()); return value;
    }
    public JsonObject premarketStop(String symbol) { return stopped ? new JsonObject() : premarket.stopView(symbol); }
    private void observeSelectedPlans(JsonObject raw) {
        synchronized (lock) {
            configuredSelections.clear(); planProblems.clear();
            for (JsonElement item : array(raw, "stockSelections")) {
                if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) continue;
                String symbol = item.getAsString(); configuredSelections.add(symbol);
                JsonObject plan = null;
                for (JsonElement candidate : array(raw, "plans"))
                    if (candidate.isJsonObject() && symbol.equals(string(candidate.getAsJsonObject(), "symbol"))) { plan = candidate.getAsJsonObject(); break; }
                try {
                    String error = plan == null ? symbol + " missing trading plan" : TradingConfig.validateTradingPlan(plan);
                    if (!error.isEmpty()) planProblems.put(symbol, error);
                } catch (RuntimeException error) { planProblems.put(symbol, symbol + " malformed trading plan"); }
            }
        }
    }
    public Set<String> entryReadinessSymbols() {
        synchronized (lock) {
            Set<String> symbols = new LinkedHashSet<>(configuredSelections);
            if (config != null) symbols.addAll(config.symbols);
            symbols.addAll(chartSymbols);
            return symbols;
        }
    }
    /** Same saved eligibility and account state used by entry enforcement, available before a click. */
    public JsonObject entryReadiness(String symbol) {
        // Read executor state before taking the runtime lock; command callbacks take them in that order.
        boolean capped = entrySizeCapProvider != null &&
                (com.bookmap.plugin.rong.miniviteapp.core.controllers.BookmapSizeCap.ACTIVE_MODE == com.bookmap.plugin.rong.miniviteapp.core.controllers.BookmapSizeCap.Mode.NORMAL_1R
                || MarketClock.marketTime(now.getAsLong()).minutesSinceMarketOpen < 5);
        JsonArray executionBlocks = execution.knownOpeningBlockers(symbol, capped);
        synchronized (lock) {
            JsonObject context = new JsonObject();
            context.addProperty("runtimeReady", !stopped && account != null && state != null && config != null);
            context.addProperty("runtimeProblem", startupProblem);
            context.addProperty("configurationWarning", configurationWarning);
            context.addProperty("planProblem", planProblems.getOrDefault(symbol, ""));
            context.addProperty("extendedControls", premarketEnabled.getAsBoolean() && MarketClock.isExtendedTradingTime(now.getAsLong()));
            JsonObject plan = config == null ? null : selectedPlan(symbol);
            var loaded = market.getState(symbol);
            boolean marketReady = loaded != null && string(loaded.sessionLevels(), "sessionDate").equals(MarketClock.marketTime(now.getAsLong()).date);
            context.addProperty("marketReady", marketReady);
            if (plan != null) context.addProperty("startupBlockReason", marketReady
                    ? eligibility.getOrDefault(symbol, "startup eligibility pending") : "Market history / startup eligibility pending");
            JsonObject metrics = marketReady ? loaded.metrics() : new JsonObject();
            if (marketReady) context.addProperty("liquidityScale", number(metrics, "liquidityScale"));
            for (String field : new String[]{"currentPrice", "highOfDay", "lowOfDay"}) context.addProperty(field, number(metrics, field));
            context.addProperty("bid", number(quotes.get(symbol), "bidPrice"));
            context.addProperty("ask", number(quotes.get(symbol), "askPrice"));
            context.addProperty("customEntryPrice", number(manual.get(symbol), "customEntryPrice"));
            JsonObject stop = selectedStop.view();
            context.addProperty("selectedStopReady", symbol.equals(string(stop, "symbol")) && number(stop, "remainingSeconds") > 0);
            context.addProperty("selectedStopPrice", number(stop, "price"));
            context.addProperty("chartEntryCutoff", MarketClock.marketTime(now.getAsLong()).minutesSinceMarketOpen >= 30);
            context.addProperty("realizedPnl", number(ledger, "realizedPnL"));
            context.addProperty("dailyMaxLoss", number(policy, "dailyMaxLoss"));
            context.addProperty("pendingEntryCount", array(object(account, "entryOrders"), symbol).size());
            JsonObject position = object(object(account, "positions"), symbol);
            double net = number(position, "netQuantity"); context.addProperty("netQuantity", net);
            if (net != 0) {
                double risk = PositionRisk.calculate(net, number(position, "averagePrice"), array(object(account, "exitPairs"), symbol),
                        number(metrics, "lowOfDay"), number(metrics, "highOfDay"));
                context.addProperty("positionRiskAvailable", Double.isFinite(risk));
                if (Double.isFinite(risk)) context.addProperty("positionRisk", risk);
                context.addProperty("riskDollars", number(policy, "riskDollars"));
                context.addProperty("maxRiskMultipleWithExistingPosition", number(policy, "maxRiskMultipleWithExistingPosition"));
                context.addProperty("partialGateActive", !Double.isFinite(risk) || risk >= number(policy, "allowAddIfBelow"));
                JsonObject direction = state == null ? new JsonObject() : state.direction(symbol, net > 0);
                context.addProperty("needsStopTighten", string(direction, "stopTightenPhase").equals("needs_tighten"));
                double pendingRisk = 0;
                for (JsonElement item : array(object(account, "entryOrders"), symbol)) {
                    JsonObject pending = item.getAsJsonObject();
                    pendingRisk += PositionRisk.pendingRisk(bool(pending, "isBuy"), number(pending, "price"), number(pending, "exitStopPrice"), number(pending, "quantity"));
                }
                context.addProperty("pendingRiskAvailable", Double.isFinite(pendingRisk));
                context.addProperty("swapInputsReady", state != null && state.symbol(symbol).has("activeBasePlan")
                        && number(direction, "initialQuantity") > 0 && number(policy, "riskDollars") > 0
                        && number(metrics, "highOfDay") > number(metrics, "lowOfDay") && number(metrics, "lowOfDay") > 0);
            }
            for (String side : new String[]{"long", "short"})
                context.addProperty(side + "TargetLockout", state != null && state.targetLocked(symbol, side.equals("long")));
            JsonObject result = com.bookmap.plugin.rong.miniviteapp.core.controllers.EntryReadiness.evaluate(plan, context);
            executionBlocks.forEach(result.getAsJsonArray("common")::add);
            return result;
        }
    }
    private volatile java.util.function.Function<String, JsonObject> entrySizeCapProvider;
    public void setEntrySizeCapProvider(java.util.function.Function<String, JsonObject> provider) { entrySizeCapProvider = provider; }
    public void setAutoCloseUnprotectedPositions(BooleanSupplier enabled) {
        autoCloseUnprotectedPositions = Objects.requireNonNull(enabled);
    }
    private void publishInputs(String symbol) {
        JsonObject input; var loaded = market.getState(symbol);
        synchronized (lock) {
            if (stopped || state == null || config == null || account == null) return;
            JsonObject plan = selectedPlan(symbol);
            if (plan == null || loaded == null || !string(loaded.sessionLevels(), "sessionDate")
                    .equals(MarketClock.marketTime(now.getAsLong()).date)) input = exitInputs(symbol);
            else {
            JsonArray stocks = new JsonArray(); config.symbols.forEach(stocks::add); JsonObject markets = new JsonObject(); config.symbols.forEach(stock -> { JsonObject prices = new JsonObject(); prices.addProperty("currentPrice", price(stock)); markets.add(stock, prices); });
            input = ExecutionInputs.create(symbol, plan, loaded.orderSnapshot(), quotes.getOrDefault(symbol, new JsonObject()), account, ledger, state, stocks, markets, manual.getOrDefault(symbol, new JsonObject()), now.getAsLong(), ++revision, policy);
            String reason = eligibility.getOrDefault(symbol, "startup eligibility pending");
            input.getAsJsonObject("entryContext").addProperty("startupBlockReason", reason);
            }
            input.getAsJsonObject("entryContext").addProperty("bookmapAccountReadStartedAt", accountReadStartedAt);
            addTargetInputs(symbol, plan, input);
        }
        var capProvider = entrySizeCapProvider;
        if (capProvider != null) {
            JsonObject cap = capProvider.apply(symbol).deepCopy();
            com.bookmap.plugin.rong.miniviteapp.core.controllers.BookmapSizeCap.setSessionTime(cap, now.getAsLong());
            if (!string(cap, "sessionDate").equals(MarketClock.marketTime(now.getAsLong()).date)) {
                cap.addProperty("available", false); cap.addProperty("maxRiskMultiple", 0);
            }
            input.getAsJsonObject("entryContext").add("bookmapSizeCap", cap);
        }
        JsonObject update = message("execution_state"); JsonArray symbols = new JsonArray(); symbols.add(input); update.add("symbols", symbols); execution.receive(this, update);
    }
    private void addTargetInputs(String symbol, JsonObject plan, JsonObject input) {
        JsonObject context = input.getAsJsonObject("entryContext");
        context.addProperty("longTargetLockout", state.targetLocked(symbol, true));
        context.addProperty("shortTargetLockout", state.targetLocked(symbol, false));
        if (plan != null) for (String direction : new String[]{"long", "short"})
            context.add(direction + "TargetRows", array(object(plan, direction), "finalTargets").deepCopy());
        double net = number(input, "netQuantity");
        if (net != 0 && !state.targetLocked(symbol, net > 0)) {
            JsonObject capture = object(state.direction(symbol, net > 0), "targetCommitment");
            if (capture.size() > 0) {
                JsonObject targetPolicy = com.bookmap.plugin.rong.miniviteapp.core.controllers.TargetCommitment.project(capture, array(account, "rawOrders"), array(input, "pairs"));
                if (targetPolicy.has("origins") && !targetPolicy.get("origins").equals(capture.get("origins"))) {
                    capture.add("origins", targetPolicy.get("origins").deepCopy()); capture.addProperty("originsComplete", true);
                    persistState();
                }
                context.add("targetPolicy", targetPolicy);
            }
        }
        input.addProperty("coreRuleEnabled", false);
    }
    private JsonObject exitInputs(String symbol) {
        JsonObject result = message("exit_inputs"), position = object(object(account, "positions"), symbol); boolean isLong = number(position, "netQuantity") > 0; JsonObject active = state.direction(symbol, isLong);
        result.addProperty("symbol", symbol); result.addProperty("revision", ++revision); result.addProperty("netQuantity", number(position, "netQuantity")); result.addProperty("averagePrice", number(position, "averagePrice"));
        result.addProperty("currentPrice", price(symbol)); result.addProperty("bid", number(quotes.get(symbol), "bidPrice")); result.addProperty("ask", number(quotes.get(symbol), "askPrice"));
        result.addProperty("batchCount", number(policy, "batchCount")); result.addProperty("splitPartials", !bool(object(active, "submitEntryResult"), "isSingleOrder")); result.addProperty("hasPlan", bool(active, "hasValue")); result.addProperty("entryPrice", number(active, "entryPrice"));
        result.addProperty("coreTarget", number(object(active, "plan"), "coreTarget")); result.addProperty("coreCount", number(object(active, "plan"), "coreCount")); result.addProperty("coreRuleEnabled", bool(policy, "coreTargetEnabled")); result.addProperty("rulesSupported", true);
        // Held symbols can reset exits even without an entry plan; fallback still needs live day levels.
        JsonObject context = new JsonObject(); context.add("activeTrade", active.deepCopy());
        var loaded = market.getState(symbol);
        if (loaded != null && string(loaded.sessionLevels(), "sessionDate").equals(MarketClock.marketTime(now.getAsLong()).date)) {
            JsonObject prices = loaded.metrics(); context.addProperty("lowOfDay", number(prices, "lowOfDay")); context.addProperty("highOfDay", number(prices, "highOfDay"));
        }
        result.add("entryContext", context);
        result.add("entries", array(object(account, "entryOrders"), symbol).deepCopy()); JsonArray pairs = com.bookmap.plugin.rong.miniviteapp.core.controllers.NativeViews.sortedExitPairs(array(object(account, "exitPairs"), symbol)); int index = 0; for (JsonElement item : pairs) item.getAsJsonObject().addProperty("originalPartial", Math.max(0, number(policy, "batchCount") - pairs.size()) + ++index); result.add("pairs", pairs); addTargetInputs(symbol, selectedPlan(symbol), result); return result;
    }
    public boolean dispatch(JsonObject action) {
        String overrideType = string(action, "type"), overrideKey = string(action, "keyCode");
        if (overrideType.equals("target_override") || overrideType.equals("target_override_reason") || overrideKey.equals("KeyU")) {
            String symbol = string(action, "symbol");
            try { overrideTargets(symbol, string(action, "reason"), overrideType.equals("target_override_reason"), bool(action, "isLong")); }
            catch (RuntimeException error) { failure(symbol, "Target Override", error); }
            return true;
        }
        if (premarket.dispatch(action)) return true;
        if (premarket.chartDigit(action)) return true;
        if (stopped) return false; String symbol = string(action, "symbol").trim(), type = string(action, "type"), key = string(action, "keyCode"); if (key.isEmpty()) key = string(action, "key_code");
        boolean extended = premarketEnabled.getAsBoolean() && MarketClock.isExtendedTradingTime(now.getAsLong());
        if (extended
                && !Set.of("account_refresh", "manual_inputs", "clear_selected_stop", "core_plan_update", "premarket_stop").contains(type)
                && !Set.of("KeyZ", "Space").contains(key)) {
            if (key.equals("SafetyClosePosition")) stopLossMonitor.retryClose(symbol);
            events.log(symbol, "Normal trading action blocked: use the separate premarket limit controls"); return true;
        }
        try {
            if (type.equals("premarket_stop") || extended && key.equals("KeyZ")) {
                try {
                    double net; synchronized (lock) { net = number(object(object(account, "positions"), symbol), "netQuantity"); }
                    premarket.selectStop(symbol, number(action, "price"), net);
                } catch (RuntimeException error) { events.log(symbol, "Premarket stop blocked: " + error.getMessage()); }
                return true;
            }
            if (type.equals("clear_selected_stop")) { selectedStop.clear(); return true; }
            if (type.equals("account_refresh")) {
                events.log(symbol, "Manual account refresh requested");
                refreshAccountWithFollowups(); return true;
            }
            if (type.equals("core_plan_update")) throw new IllegalArgumentException("Use finalTargets and Target Override");
            if (key.equals("KeyZ")) { selectedStop.select(symbol, number(action, "price")); return true; }
            if (type.equals("manual_inputs") || key.equals("Space")) {
                synchronized (lock) { JsonObject value = manual.computeIfAbsent(symbol, stock -> new JsonObject());
                    if (key.equals("Space")) { selectedStop.clear(); for (String field : new String[]{"customEntryPrice", "customStopLong", "customStopShort"}) value.remove(field); }
                    else for (String field : new String[]{"customEntryPrice", "customStopLong", "customStopShort", "fixedQuantity"}) if (action.has(field)) { if (!action.get(field).isJsonPrimitive() || !action.getAsJsonPrimitive(field).isNumber() || !Double.isFinite(action.get(field).getAsDouble()) || action.get(field).getAsDouble() < 0) throw new IllegalArgumentException("Invalid manual input: " + field); value.add(field, action.get(field)); }
                } persistState(); events.message(view(symbol, "command_state")); return true;
            }
            if (key.equals("KeyE") || key.equals("KeyR") || key.equals("KeyV")) { events.log(symbol, key + " native command is disabled; no broker requests attempted"); return true; }
            if (key.equals("KeyC")) {
                selectedStop.clear();
            }
            if (key.equals("KeyF")) {
                boolean changed = false;
                synchronized (lock) {
                    double net = number(object(object(account, "positions"), symbol), "netQuantity");
                    JsonObject capture = state == null ? new JsonObject() : object(state.direction(symbol, net > 0), "targetCommitment");
                    JsonObject status = com.bookmap.plugin.rong.miniviteapp.core.controllers.TargetCommitment.project(capture,
                            array(account, "rawOrders"), array(object(account, "exitPairs"), symbol));
                    if (state != null && net != 0 && !state.targetLocked(symbol, net > 0) && bool(status, "active")) {
                        state.targetOverride(symbol, net > 0, "Manual flatten", now.getAsLong()); changed = true;
                    }
                }
                if (changed) persistState();
            }
            if (!string(action, "retest_warning").isEmpty()) events.notify(symbol, string(action, "retest_warning"));
            return execution.route(action);
        } catch (RuntimeException error) { failure(symbol, "Native command", error); if (type.equals("core_plan_update")) { JsonObject view = view(symbol, "command_state"); view.addProperty("requestId", string(action, "requestId")); view.addProperty("updateStatus", "error"); view.addProperty("error", error.getMessage()); events.message(view); } return true; }
    }

    private void overrideTargets(String symbol, String reason, boolean reasonOnly, boolean reasonSide) {
        boolean isLong;
        synchronized (lock) {
            if (stopped || state == null || account == null) throw new IllegalArgumentException("Account unavailable");
            double net = number(object(object(account, "positions"), symbol), "netQuantity");
            isLong = reasonOnly ? reasonSide : net > 0;
            if (reasonOnly ? !state.targetLocked(symbol, isLong) : net == 0) throw new IllegalArgumentException("No trade to override");
            state.targetOverride(symbol, isLong, reason, now.getAsLong());
            if (!reasonOnly) for (JsonElement item : array(object(account, "entryOrders"), symbol)) {
                JsonObject order = item.getAsJsonObject();
                if (bool(order, "isBuy") == isLong) targetCancellationAttempts.add(MarketClock.marketTime(now.getAsLong()).date + ":" + string(order, "orderID"));
            }
        }
        persistState();
        if (reasonOnly) {
            events.log(symbol, "Target Override reason (" + (isLong ? "long" : "short") + "): " + reason.strip());
            return;
        }
        publishInputs(symbol);
        queueTargetCancellation(symbol, isLong);
        events.log(symbol, "Target Override: exits unlocked; new " + (isLong ? "long" : "short") + " orders blocked for the Eastern trading day" + (reason.isBlank() ? "" : " · " + reason));
    }

    private void queueTargetCancellation(String symbol, boolean isLong) {
        JsonObject cancel = message("hotkey"); cancel.addProperty("symbol", symbol);
        cancel.addProperty("keyCode", isLong ? "CancelTargetLong" : "CancelTargetShort");
        execution.route(cancel);
    }

    private void cancelLateTargetEntries(JsonObject observed, String date) {
        Map<String, Set<Boolean>> late = new HashMap<>();
        synchronized (lock) {
            if (state == null || stopped) return;
            targetCancellationAttempts.removeIf(key -> !key.startsWith(date + ":"));
            for (var entry : object(observed, "entryOrders").entrySet()) for (JsonElement item : entry.getValue().getAsJsonArray()) {
                String symbol = entry.getKey(); JsonObject order = item.getAsJsonObject(); boolean isLong = bool(order, "isBuy");
                String id = string(order, "orderID");
                if (!id.isEmpty() && state.targetLocked(symbol, isLong) && targetCancellationAttempts.add(date + ":" + id))
                    late.computeIfAbsent(symbol, ignored -> new HashSet<>()).add(isLong);
            }
        }
        late.forEach((symbol, directions) -> directions.forEach(isLong -> queueTargetCancellation(symbol, isLong)));
    }
    public JsonObject manualInputs(String symbol) { synchronized (lock) { return manual.getOrDefault(symbol, new JsonObject()).deepCopy(); } }
    /** On-demand journaling read; never replace or lock the live account cache during I/O. */
    public String exportExecutions(ExecutionExports.Format format) {
        synchronized (lock) {
            if (stopped || account == null) throw new IllegalStateException("Native account is not ready");
        }
        long timestamp = now.getAsLong(); String date = MarketClock.marketTime(timestamp).date;
        String token = "", hash = "";
        try {
            token = oauth.accessToken(false); hash = accountHash();
            JsonArray orders = reads.getOrderHistory(hash, token, date);
            if (stopped) throw new IllegalStateException("Native runtime stopped during export");
            if (!date.equals(MarketClock.marketTime(now.getAsLong()).date))
                throw new IllegalStateException("Market session changed during export; request the export again");
            JsonObject raw = new JsonObject(), balances = new JsonObject();
            balances.addProperty("liquidationValue", 0); raw.add("currentBalances", balances);
            JsonObject executions = object(AccountProjection.projectAccount(raw, orders, date, symbol -> 0), "executions");
            JsonArray fills = new JsonArray();
            for (JsonElement values : executions.asMap().values()) for (JsonElement fill : values.getAsJsonArray()) fills.add(fill);
            if (fills.isEmpty()) throw new IllegalStateException("No executions for today's market session");
            return ExecutionExports.export(fills, format, timestamp, java.time.ZoneId.systemDefault());
        } catch (Exception error) {
            throw new IllegalStateException("Execution export failed: " + ExecutionDiagnostics.describe(error, token, hash, massiveKey), error);
        }
    }
    private void executionEvent(JsonObject result) {
        String symbol = string(result, "symbol");
        if (string(result, "type").equals("execution_blocked") && string(result, "keyCode").equals("SafetyClosePosition"))
            stopLossMonitor.retryClose(symbol);
        if (string(result, "type").equals("execution_result") && string(result, "action").equals("stop_loss_safety_close")
                && number(result, "acknowledgedRequestCount") == 0 && number(result, "unknownRequestCount") == 0)
            stopLossMonitor.retryClose(symbol);
        if (result.has("entry")) {
            boolean changed; synchronized (lock) { JsonObject plan = config == null ? null : selectedPlan(symbol); changed = state != null && state.acceptEntry(symbol, object(result, "entry"), object(plan, "atr"), now.getAsLong()); }
            if (changed) persistState();
        }
        if (string(result, "type").equals("execution_result")) {
            boolean changed = false;
            synchronized (lock) {
                boolean isLong = number(object(object(account, "positions"), symbol), "netQuantity") > 0;
                JsonObject capture = state == null ? new JsonObject() : object(state.direction(symbol, isLong), "targetCommitment");
                if (capture.size() > 0) for (JsonElement item : array(result, "results")) {
                    JsonObject receipt = item.getAsJsonObject();
                    String oldId = string(receipt, "orderId"), newId = string(receipt, "newOrderId");
                    if (!oldId.isEmpty() && !newId.isEmpty() && string(receipt, "method").equals("PUT") && string(receipt, "outcome").equals("accepted")) {
                        if (!capture.has("replacements")) capture.add("replacements", new JsonObject());
                        capture.getAsJsonObject("replacements").addProperty(oldId, newId); changed = true;
                    }
                }
            }
            if (changed) persistState();
        }
        events.message(result.deepCopy());
        if (string(result, "type").equals("execution_result")) {
            observe("Execution input publication", () -> publishInputs(symbol));
            if (number(result, "attemptedRequestCount") > 0) refreshAccountWithFollowups();
            else refreshAccount();
        }
    }
    private void disciplineJobs() {
        boolean changed = false; List<String[]> notices = new ArrayList<>(); long time = now.getAsLong();
        synchronized (lock) { if (stopped || state == null || account == null) return;
            for (String symbol : object(account, "positions").keySet()) { double net = number(object(object(account, "positions"), symbol), "netQuantity"); if (net == 0) continue; var loaded = market.getState(symbol); if (loaded == null) continue; JsonObject prices = loaded.metrics(), active = state.direction(symbol, net > 0); if (!bool(active, "hasValue")) continue;
                JsonObject decision = Workflows.stopDiscipline(string(active, "stopTightenPhase"), Math.abs(net), number(active, "initialQuantity"), net > 0, array(object(account, "exitPairs"), symbol), number(prices, "lowOfDay"), number(prices, "highOfDay"));
                if (!string(active, "stopTightenPhase").equals(string(decision, "phase"))) { active.add("stopTightenPhase", decision.get("phase")); changed = true; }
                if (bool(decision, "remind") && time - reminders.getOrDefault(symbol, 0L) >= 20000) { reminders.put(symbol, time); notices.add(new String[]{symbol, "TIGHTEN STOP using Bookmap levels for " + (int) number(decision, "neededShares") + " shares"}); }
            }
        }
        if (changed) persistState(); notices.forEach(value -> events.notify(value[0], value[1]));
    }
    private void accountNotifications() {
        List<String[]> notices = new ArrayList<>();
        synchronized (lock) { if (stopped || state == null || account == null) return;
            Set<String> symbols = new HashSet<>(config.symbols); symbols.addAll(object(account, "positions").keySet());
            for (String symbol : symbols) {
                JsonObject position = object(object(account, "positions"), symbol); double net = number(position, "netQuantity"); var loaded = market.getState(symbol); JsonObject prices = loaded == null ? new JsonObject() : loaded.metrics();
                JsonArray pairs = array(object(account, "exitPairs"), symbol); double risk = com.bookmap.plugin.rong.miniviteapp.core.controllers.NativeViews.positionRisk(net, number(position, "averagePrice"), pairs, number(prices, "lowOfDay"), number(prices, "highOfDay")), pending = 0;
                for (JsonElement item : array(object(account, "entryOrders"), symbol)) { JsonObject entry = item.getAsJsonObject(); pending += PositionRisk.pendingRisk(bool(entry, "isBuy"), number(entry, "price"), number(entry, "exitStopPrice"), number(entry, "quantity")); }
                if (!Double.isFinite(risk)) notices.add(new String[]{symbol, "Position risk unavailable: average price or uncovered shares day level missing"});
                if (!Double.isFinite(pending)) notices.add(new String[]{symbol, "Pending entry risk unavailable: entry price, quantity or protective stop invalid"});
                double unitRisk = number(policy, "riskDollars");
                if (unitRisk <= 0 && (net != 0 || pending != 0)) notices.add(new String[]{symbol, "Risk in R unavailable: configured dollar value of 1R invalid"});
                if (unitRisk > 0 && Double.isFinite(risk) && risk / unitRisk > 1.2) notices.add(new String[]{symbol, "Estimated position risk from cached account exceeds 1.2 R: " + PositionRisk.formatR(risk / unitRisk)});
                if (unitRisk > 0 && Double.isFinite(pending) && pending / unitRisk > 1.2) notices.add(new String[]{symbol, "Estimated pending entry risk from cached account exceeds 1.2 R: " + PositionRisk.formatR(pending / unitRisk)});
            }
        }
        notices.forEach(value -> events.notify(value[0], value[1]));
    }
    private void priceNotifications(String symbol) {
        var loaded = market.getState(symbol); if (loaded == null) return; JsonObject prices = loaded.snapshot(); List<String> notices = new ArrayList<>(); boolean persist = false; long time = now.getAsLong();
        synchronized (lock) { if (stopped || state == null || account == null || ledger == null) return; JsonObject saved = state.symbol(symbol); double net = number(object(object(account, "positions"), symbol), "netQuantity"); JsonObject active = state.direction(symbol, net > 0), trade = null;
            for (JsonElement item : array(object(ledger, "trades"), symbol)) if (!bool(item.getAsJsonObject(), "isClosed")) trade = item.getAsJsonObject();
            if (net != 0 && trade != null && array(trade, "entries").size() > 0) {
                JsonObject first = array(trade, "entries").get(0).getAsJsonObject(); long fillTime = (long) number(first, "timestamp"); double entryVwap = 0;
                for (JsonElement item : array(prices, "vwaps")) { JsonObject v = item.getAsJsonObject(); if (number(v, "datetime") > fillTime / 60000 * 60000) break; entryVwap = number(v, "value"); }
                if (entryVwap > 0) { JsonObject position = new JsonObject(); position.addProperty("positionKey", (net > 0 ? "long:" : "short:") + fillTime + ":" + java.math.BigDecimal.valueOf(number(first, "price")).stripTrailingZeros().toPlainString() + ":" + java.math.BigDecimal.valueOf(number(first, "quantity")).stripTrailingZeros().toPlainString()); position.addProperty("entryPrice", number(active, "entryPrice") > 0 ? number(active, "entryPrice") : number(first, "price")); position.addProperty("entryVwap", entryVwap); position.addProperty("isLong", net > 0);
                    JsonObject decision = Workflows.firstVwapTouch(object(saved, "firstVwapTouch"), position, number(prices, "currentPrice"), number(prices, "vwap")); if (bool(decision, "persist")) { saved.add("firstVwapTouch", decision.get("state")); persist = true; } if (bool(decision, "notify")) notices.add("First " + (net > 0 ? "pop" : "dip") + " to VWAP after entry away from VWAP; manage this level"); }
            }
            JsonArray candles = array(prices, "candles"); List<JsonObject> regular = new ArrayList<>(); for (JsonElement item : candles) if (MarketClock.marketTime((long) number(item.getAsJsonObject(), "datetime")).isRegularSession) regular.add(item.getAsJsonObject());
            if (regular.size() >= 2 && MarketClock.marketTime(time).minutesSinceMarketOpen > 61.0 / 60) { JsonObject current = regular.get(regular.size() - 1), previous = regular.get(regular.size() - 2); long bucket = (long) number(current, "datetime"); String key = symbol + ":volume";
                if (number(current, "volume") > number(previous, "volume") && reminders.getOrDefault(key, 0L) != bucket) { reminders.put(key, bucket); if (MarketClock.marketTime(time).minutesSinceMarketOpen < 15 || trade != null && array(trade, "entries").asList().stream().anyMatch(fill -> (long) number(fill.getAsJsonObject(), "timestamp") / 60000 * 60000 == bucket)) notices.add("Volume higher than the previous minute"); }
                if (number(current, "volume") > number(previous, "volume") && reminders.getOrDefault(symbol + ":volume-direction", 0L) != bucket && net != 0) { reminders.put(symbol + ":volume-direction", bucket); double direction = number(current, "close") - number(current, "open"); if (direction != 0) notices.add((net > 0) == (direction > 0) ? "Higher volume in favor; consider holding, only tighten stop" : "Higher volume against position"); }
                if (regular.size() >= 3 && MarketClock.marketTime(time).minutesSinceMarketOpen * 60 >= 100) { long closed = (long) number(previous, "datetime"); String closedKey = symbol + ":closed-volume"; Long seen = reminders.put(closedKey, closed);
                    if (seen != null && seen != closed) { boolean entryCandle = array(object(ledger, "trades"), symbol).asList().stream().anyMatch(t -> array(t.getAsJsonObject(), "entries").asList().stream().anyMatch(fill -> (long) number(fill.getAsJsonObject(), "timestamp") / 60000 * 60000 == closed));
                        if (entryCandle) notices.add(number(previous, "volume") > number(regular.get(regular.size() - 3), "volume") ? "Higher volume on entry candle" : "Lower volume on entry candle"); }
                }
            }
        }
        if (persist) persistState(); notices.forEach(value -> events.notify(symbol, value));
    }
    public void persistState() {
        JsonObject saved; String profile;
        synchronized (lock) { if (stopped || state == null || config == null || !planStateLoaded) return; saved = state.snapshot(); profile = config.profile; }
        stateWriter.put(profile, saved);
    }
    private void after(long delay, Runnable task) {
        synchronized (lock) {
            if (stopped) return;
            final Runnable[] cancel = new Runnable[1];
            cancel[0] = scheduler.after(delay, () -> {
                synchronized (lock) { timers.remove(cancel[0]); if (stopped) return; }
                task.run();
            });
            timers.add(cancel[0]);
        }
    }
    private void repeat(long delay, Runnable task) {
        synchronized (lock) { if (stopped) return; final Runnable[] cancel = new Runnable[1]; cancel[0] = scheduler.after(delay, () -> {
            synchronized (lock) { timers.remove(cancel[0]); if (stopped) return; }
            try { task.run(); } catch (RuntimeException error) { failure("", "Periodic task", error); }
            finally { repeat(delay, task); }
        }); timers.add(cancel[0]); }
    }
    private void failure(String symbol, String operation, Throwable error) {
        if (stopped) return; String reason;
        try { JsonObject value = credentials.loadSchwab(); reason = ExecutionDiagnostics.describe(error, string(value, "access_token"), string(value, "refresh_token"), string(value, "accountHashValue"), massiveKey); }
        catch (Exception ignored) { reason = error.getClass().getSimpleName(); }
        synchronized (lock) {
            if (operation.equals("Native startup")) startupProblem = "Native startup failed: " + reason;
            if (operation.startsWith("Optional plan refresh")) configurationWarning = "Plan refresh failed; last loaded configuration remains active: " + reason;
            if (operation.equals("Market history")) eligibility.put(symbol, "Market history failed: " + reason);
        }
        events.log(symbol, operation + " failed: " + reason);
    }
    private void observe(String operation, Runnable action) {
        try { action.run(); } catch (RuntimeException error) { failure("", operation, error); }
    }
    private void service(Executor target, AtomicBoolean busy, String operation, Runnable task) {
        try { target.execute(task); }
        catch (RejectedExecutionException error) { busy.set(false); failure("", operation + "; capacity unavailable, retry on next tick", error); }
    }
    public CompletableFuture<Void> pendingPersistence() { return stateWriter.pending(); }
    public CompletableFuture<Void> pendingCommands() { return execution.pendingCommands(); }
    @Override public void close() { premarket.close(); MarketStreams previous; List<Runnable> cancel; synchronized (lock) { stopped = true; previous = streams; cancel = new ArrayList<>(timers); timers.clear(); if (accountRetry != null) { cancel.add(accountRetry); accountRetry = null; } } cancel.forEach(Runnable::run); if (previous != null) previous.close(); market.close(); execution.close(); projections.close(); stateWriter.close(); }
}

