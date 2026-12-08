package com.bookmap.plugin.rong.miniviteapp;

import com.bookmap.plugin.rong.miniviteapp.libraries.broker.schwab.Api;
import com.bookmap.plugin.rong.miniviteapp.config.ExecutionConfig;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.KeyboardHandler;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.EntryHandler;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.ExtendedHandler;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.Handler;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.WallOut;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.BookmapSizeCap;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.SelectedStop;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.HoverShareEntry;
import com.bookmap.plugin.rong.miniviteapp.core.controllers.TargetCommitment;
import com.bookmap.plugin.rong.miniviteapp.runtime.SymbolCommandQueue;
import com.bookmap.plugin.rong.miniviteapp.runtime.OpeningReconciliation;
import com.bookmap.plugin.rong.miniviteapp.models.Models;
import com.bookmap.plugin.rong.miniviteapp.models.Models.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import java.util.function.Function;
import static com.bookmap.plugin.rong.miniviteapp.models.DomainJson.array;
import static com.bookmap.plugin.rong.miniviteapp.models.DomainJson.object;

/** Single-user executor. State transitions use this monitor; I/O runs outside it. */
public final class MiniViteApp implements AutoCloseable {
    private final Api api;
    private final BiConsumer<Object, JsonObject> sender;
    private final ExecutionLog log;
    private final java.util.concurrent.atomic.AtomicLong consumerFailures = new java.util.concurrent.atomic.AtomicLong();
    private final Function<String, String> symbolKey;
    private static ExecutorService pool(int threads, int capacity, String name) {
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(capacity), task -> {
            Thread thread = new Thread(task, name); thread.setDaemon(true); return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }
    private final ExecutorService executor = pool(4, 32, "bmtrader-native-execution");
    private final ExecutorService requests = pool(12, 128, "bmtrader-broker-mutation");
    private final Map<String, CompletableFuture<Void>> completions = new HashMap<>();
    private final Map<String, Long> mutationCompletedAt = new HashMap<>();
    private final Set<String> needsReconciliation = new HashSet<>();
    private final Set<CompletableFuture<Void>> commandNotifications = ConcurrentHashMap.newKeySet();
    private SymbolCommandQueue commands;
    @FunctionalInterface public interface Preparation { void prepare(JsonObject action) throws Exception; }
    private Preparation preparation;
    private volatile java.util.function.BiConsumer<String, Boolean> openingGuard = (symbol, isLong) -> { };
    public void setOpeningGuard(java.util.function.BiConsumer<String, Boolean> guard) { openingGuard = Objects.requireNonNull(guard); }
    private java.util.function.LongSupplier clock = System::currentTimeMillis;
    private final OpeningReconciliation openingRecovery = new OpeningReconciliation();
    private final OpeningReconciliation closingRecovery = new OpeningReconciliation();
    /** Production adapter opts in; pure/mirrored fixture callers retain their direct execution contract. */
    public synchronized void enableRecovery(Preparation preparation) {
        enableRecovery(preparation, System::currentTimeMillis);
    }
    public synchronized void enableRecovery(Preparation preparation, java.util.function.LongSupplier clock) {
        Models.require(commands == null, "Recovery already enabled");
        this.clock = clock;
        openingRecovery.setClock(clock); closingRecovery.setClock(clock);
        this.preparation = Objects.requireNonNull(preparation); commands = new SymbolCommandQueue();
    }
    public void observeBrokerOrders(JsonArray orders) { openingRecovery.observe(orders); closingRecovery.observe(orders); }
    public boolean hasUncertainOpening(String symbol) { return openingRecovery.unresolved(symbol) || closingRecovery.unresolved(symbol); }
    public synchronized JsonArray knownOpeningBlockers(String symbol, boolean capped) {
        JsonArray reasons = new JsonArray();
        if (commands != null && openingRecovery.unresolved(symbol)) reasons.add("Opening outcome still unconfirmed; reconciling broker orders");
        if (commands != null && closingRecovery.unresolved(symbol)) reasons.add("Market close still unconfirmed; reconciling broker orders");
        if (capped && cappedEntryRefreshAfter.containsKey(symbol)) reasons.add("Bookmap size cap: waiting for broker account refresh before another entry");
        return reasons;
    }
    public synchronized long mutationCompletedAt(String symbol) { return mutationCompletedAt.getOrDefault(symbol, 0L); }
    public CompletableFuture<Void> pendingCommands() {
        return CompletableFuture.allOf(commandNotifications.toArray(new CompletableFuture<?>[0]));
    }
    public synchronized boolean needsReconciliation(String symbol) { return needsReconciliation.contains(symbol); }
    public synchronized void accountReconciled(String symbol) {
        needsReconciliation.remove(symbol); cappedEntryRefreshAfter.remove(symbol);
    }
    public static int commandPriority(JsonObject action) {
        String key = Models.string(action, "keyCode"); if (key.isEmpty()) key = Models.string(action, "key_code");
        if (Set.of("KeyC", "KeyF", "FlattenEligible", "CancelTargetLong", "CancelTargetShort", "SafetyClosePosition").contains(key)) return 0;
        if (Set.of("KeyA", "KeyB", "KeyS", "KeyW").contains(key) || EntryHandler.supports(action, key)
                || action.has("hoverStopPrice") || HoverShareEntry.isChartDigit(action, key)) return 2;
        return 1;
    }
    public static int commandPriority(JsonObject action, boolean held) {
        String key = Models.string(action, "keyCode"); if (key.isEmpty()) key = Models.string(action, "key_code");
        return held && HoverShareEntry.isChartDigit(action, key) ? 1 : commandPriority(action);
    }
    private boolean closed;
    private Object connection;
    private volatile String account = "", token = "";
    private long expiresAt;
    private final Map<String, Snapshot> snapshots = new HashMap<>();
    private final Map<String, Long> cappedEntryRefreshAfter = new HashMap<>();
    private final Map<String, JsonObject> marketData = new HashMap<>();
    private SelectedStop selectedStop;
    /** Bookmap-specific execution policy, independent of the mirrored legacy core fixtures. */
    public synchronized void requireSelectedStop(SelectedStop selection) { selectedStop = Objects.requireNonNull(selection); }
    public MiniViteApp(BiConsumer<Object, JsonObject> sender) {
        this(new Api(), sender);
    }
    public MiniViteApp(BiConsumer<Object, JsonObject> sender, BiConsumer<String, String> log,
            Function<String, String> symbolKey) {
        this(new Api(ExecutionLog.from(log)::detail), sender, log, symbolKey);
    }
    public MiniViteApp(Api api, BiConsumer<Object, JsonObject> sender) {
        this(api, sender, (symbol, message) -> { }, symbol -> symbol == null ? "" : symbol.trim());
    }
    public MiniViteApp(Api api, BiConsumer<Object, JsonObject> sender, BiConsumer<String, String> log,
            Function<String, String> symbolKey) {
        this.api = api; this.log = ExecutionLog.isolated(log, error -> consumerFailures.incrementAndGet()); this.symbolKey = symbolKey;
        this.sender = (connection, message) -> {
            try { sender.accept(connection, message); }
            catch (RuntimeException error) { consumerFailures.incrementAndGet(); this.log.accept(Models.string(message, "symbol"), "Execution consumer failed: " + error.getClass().getSimpleName()); }
        };
    }
    private JsonObject message(String type) {
        JsonObject json = new JsonObject(); json.addProperty("type", type);
        json.addProperty("version", ExecutionConfig.PROTOCOL_VERSION); return json;
    }
    public synchronized JsonObject status() {
        JsonObject json = message("execution_status");
        // Preserve internal protocol 3 status fields; all operations use this executor.
        json.addProperty("enabled", !closed);
        json.addProperty("exitsEnabled", !closed); json.addProperty("entriesEnabled", !closed);
        json.addProperty("extendedEnabled", !closed);
        json.addProperty("blocked", false);
        json.addProperty("reason", "");
        json.addProperty("consumerFailures", consumerFailures.get());
        return json;
    }
    public synchronized void unregister(String symbol) {
        snapshots.remove(symbolKey.apply(symbol));
        marketData.remove(symbolKey.apply(symbol));
    }
    public synchronized boolean receive(Object connection, JsonObject json) {
        String type = Models.string(json, "type");
        if (!type.startsWith("execution_")) return false;
        this.connection = connection;
        try {
            if (type.equals("execution_token")) {
                account = Models.string(json, "accountHash"); token = Models.string(json, "accessToken");
                expiresAt = (long) Models.number(json, "expiresAt");
            } else if (type.equals("execution_state")) {
                for (var element : json.getAsJsonArray("symbols")) {
                    Snapshot state = new Snapshot(element.getAsJsonObject());
                    snapshots.put(state.symbol, state);
                    if (state.entryContext != null && Models.number(state.entryContext, "bookmapAccountReadStartedAt")
                            > cappedEntryRefreshAfter.getOrDefault(state.symbol, Long.MAX_VALUE))
                        cappedEntryRefreshAfter.remove(state.symbol);
                }
            } else if (type.equals("execution_market_data")) {
                marketData.put(symbolKey.apply(Models.string(json, "symbol")), json.deepCopy());
            } else if (type.equals("execution_entry_state")) {
                if (!Models.bool(json, "initialized")) {
                    String reason = ExecutionDiagnostics.sanitize("entry state initialization failed: " + Models.string(json, "reason"), token, account);
                    log.accept(Models.string(json, "symbol"), "Native " + reason);
                }
            }
        } catch (RuntimeException error) {
            // Describe the parsing failure, never echo the inbound payload.
            JsonObject rejected = message("execution_rejected");
            String incomingToken = json.has("accessToken") && json.get("accessToken").isJsonPrimitive()
                    ? json.get("accessToken").getAsString() : "";
            String reason = type + " update failed: " + ExecutionDiagnostics.describe(error, token, account, incomingToken);
            rejected.addProperty("reason", reason);
            sender.accept(connection, rejected);
            log.accept("", "Native update rejected: " + reason);
        }
        return true;
    }
    public boolean route(JsonObject action) {
        SymbolCommandQueue queue;
        synchronized (this) { queue = commands; }
        if (queue == null) return routeNow(action, new CompletableFuture<>());
        JsonObject command = action.deepCopy(); String symbol = symbolKey.apply(Models.string(action, "symbol"));
        command.addProperty("bookmapCommandCreatedNs", System.nanoTime());
        synchronized (this) { if (selectedStop != null) command.addProperty("bookmapStopGeneration", selectedStop.generation()); }
        CompletableFuture<Void> notification = new CompletableFuture<>(); commandNotifications.add(notification);
        int priority;
        synchronized (this) {
            Snapshot snapshot = snapshots.get(symbol);
            priority = commandPriority(command, snapshot != null && (snapshot.netQuantity != 0 || !snapshot.pairs.isEmpty()));
        }
        queue.submit(symbol, priority, () -> {
            CompletableFuture<Void> completion = new CompletableFuture<>();
            try { preparation.prepare(command); routeNow(command, completion); }
            catch (Exception error) { completion.completeExceptionally(error); }
            return completion;
        }).whenComplete((value, error) -> {
            try {
            if (error == null) return;
            JsonObject blocked = message("execution_blocked"); blocked.addProperty("symbol", symbol);
            blocked.addProperty("keyCode", Models.string(command, "keyCode"));
            String reason;
            reason = ExecutionDiagnostics.describe(error, token, account);
            blocked.addProperty("reason", "Command preparation failed; no mutation attempted: " + reason);
            sender.accept(connection, blocked); log.accept(symbol, Models.string(blocked, "reason"));
            } finally { notification.complete(null); commandNotifications.remove(notification); }
        });
        return true;
    }
    private synchronized boolean routeNow(JsonObject action, CompletableFuture<Void> completion) {
        String key = Models.string(action, "keyCode");
        if (key.isEmpty()) key = Models.string(action, "key_code");
        boolean shift = Models.bool(action, "shiftKey") || Models.bool(action, "shift_key");
        boolean entry = false;
        int wallOutCount = WallOut.count(action);
        String symbol = symbolKey.apply(Models.string(action, "symbol"));
        Snapshot state = snapshots.get(symbol);
        SelectedStop.Claim stopClaim = null;
        try {
            long now = clock.getAsLong();
            Models.require(!closed, "native executor stopped");
            Models.require(state != null, "execution inputs unavailable");
            if (marketData.containsKey(symbol)) state = new Snapshot(state, marketData.get(symbol));
            boolean hoverEntry = HoverShareEntry.isChartDigit(action, key) && state.netQuantity == 0 && state.pairs.isEmpty();
            if (hoverEntry) {
                action = HoverShareEntry.prepare(state, action, key);
                if (selectedStop == null) selectedStop = new SelectedStop();
                key = ""; shift = true;
            }
            entry = EntryHandler.supports(action, key);
            boolean sameDirection = entry && EntryHandler.matchesPositionSide(state, action);
            boolean extended = !KeyboardHandler.supports(key, shift) && !key.equals("KeyA") && !key.equals("KeyW")
                    && !(entry && state.entries.isEmpty() && (sameDirection || state.netQuantity == 0 && state.pairs.isEmpty()));
            boolean directionalEntry = (key.equals("KeyB") || key.equals("KeyS")) && !entry;
            Models.require(wallOutCount > 0 || entry || directionalEntry || key.equals("KeyA") || key.equals("KeyW") || KeyboardHandler.supports(key, shift), "unsupported native action: "
                    + (key.isEmpty() ? Models.string(action, "tradebook_id") : key));
            boolean pendingSameSide = false;
            for (Order pending : state.entries) if (pending.isBuy == (state.netQuantity > 0)) pendingSameSide = true;
            boolean openingAction = wallOutCount == 0 && (entry || directionalEntry || key.equals("KeyA")
                    || key.equals("KeyW") && !pendingSameSide);
            if (selectedStop != null && key.equals("RefreshEntryStop"))
                throw new IllegalArgumentException("Selected entry stops cannot be automatically widened");
            if (selectedStop != null && openingAction) {
                if (action.has("bookmapCommandCreatedNs")) requireCommandFresh(action);
                if (!hoverEntry && action.has("bookmapStopGeneration"))
                    Models.require(selectedStop.generation() == action.get("bookmapStopGeneration").getAsLong(),
                            "Selected stop changed while command was queued; submit again");
                if (hoverEntry) selectedStop.select(symbol, Models.number(action, "hoverStopPrice"));
                stopClaim = selectedStop.reserve(symbol);
                double stop = stopClaim.price;
                JsonObject prices = new JsonObject();
                prices.addProperty("currentPrice", state.currentPrice); prices.addProperty("bid", state.bid); prices.addProperty("ask", state.ask);
                if (state.entryContext != null) {
                    prices.add("highOfDay", state.entryContext.get("highOfDay")); prices.add("lowOfDay", state.entryContext.get("lowOfDay"));
                }
                state = new Snapshot(state, prices);
                Models.require(state.entryContext != null, "entry context unavailable");
                state.entryContext.addProperty("selectedStopRequired", true);
                state.entryContext.addProperty("customStopLong", stop);
                state.entryContext.addProperty("customStopShort", stop);
            }
            if (state.entryContext != null && action.has("bookmapDayHighLow")) {
                JsonObject day = action.getAsJsonObject("bookmapDayHighLow");
                Models.require(!day.has("priceUnit") || Models.string(day, "priceUnit").equals("real"), "unsupported day-level price unit");
                double high = Models.number(day, day.has("highOfDay") ? "highOfDay" : "high");
                double low = Models.number(day, day.has("lowOfDay") ? "lowOfDay" : "low");
                if (Models.positive(high) && Models.positive(low)) {
                    JsonObject prices = new JsonObject();
                    prices.addProperty("currentPrice", state.currentPrice); prices.addProperty("bid", state.bid); prices.addProperty("ask", state.ask);
                    prices.addProperty("highOfDay", Math.max(Models.number(state.entryContext, "highOfDay"), Math.ceil(high * 100) / 100));
                    prices.addProperty("lowOfDay", Math.min(Models.number(state.entryContext, "lowOfDay"), Math.floor(low * 100) / 100));
                    state = new Snapshot(state, prices);
                }
            }
            Plan plan = wallOutCount > 0 ? Handler.wallOutPartials(state, wallOutCount, action.has("orderbook") ? action.getAsJsonObject("orderbook") : null)
                    : entry ? EntryHandler.handleEntry(state, action, key, extended || sameDirection)
                    : directionalEntry ? EntryHandler.handleDirectionalEntry(state, action, key)
                    : key.equals("KeyA") ? ExtendedHandler.reload(state, shift, Models.number(action, "price"),
                            Models.string(action, "button_id").equals("hotkey:add_2_partials") ? 2 : 1)
                    : key.equals("KeyM") && Models.string(action, "button_id").equals("hotkey:market_out_2_partials")
                            ? Handler.marketOutPartials(state, 2)
                    : key.equals("KeyW") ? ExtendedHandler.swap(state, action)
                    : KeyboardHandler.handleKeyPressed(state, key, shift, Models.number(action, "price"));
            if (stopClaim != null) plan.selectedStopRelease = stopClaim::release;
            if (commands != null && BookmapSizeCap.hasOpening(plan))
                Models.require(!openingRecovery.unresolved(symbol), "Opening outcome still unconfirmed; reconciling broker orders; exits remain available");
            if (commands != null && plan.requests.stream().anyMatch(request -> request.method.equals("POST")))
                Models.require(!closingRecovery.unresolved(symbol), "Market close still unconfirmed; reconciling broker orders; working-order controls remain available");
            if (selectedStop != null && BookmapSizeCap.hasOpening(plan)) {
                Models.require(stopClaim != null, "Select stop: hover + Z");
                SelectedStop.Claim claim = stopClaim; JsonObject command = action;
                plan.selectedStopGuard = () -> { claim.requireFresh(); requireCommandFresh(command); };
                plan.selectedStopCommit = stopClaim::commit;
                plan.selectedStopRelease = stopClaim::release;
            }
            boolean cappedOpening = state.entryContext != null && state.entryContext.has("bookmapSizeCap") && BookmapSizeCap.hasOpening(plan)
                    && (BookmapSizeCap.mode(state.entryContext.getAsJsonObject("bookmapSizeCap")) == BookmapSizeCap.Mode.NORMAL_1R
                        || BookmapSizeCap.liquidityRequired(state.entryContext.getAsJsonObject("bookmapSizeCap")));
            if (cappedOpening) Models.require(!cappedEntryRefreshAfter.containsKey(symbol), "Bookmap size cap: wait for broker account refresh before another entry");
            BookmapSizeCap.apply(state, plan);
            TargetCommitment.prepareOpening(state, plan);
            TargetCommitment.guardExits(state, plan);
            for (String warning : plan.warnings) log.accept(symbol, warning);
            if (!key.equals("KeyC")) {
                double total = plan.requests.stream().filter(request -> request.body != null).mapToDouble(request -> closingQuantity(request.body)).sum();
                Models.require(total <= Math.abs(state.netQuantity), "closing quantity exceeds position");
            }
            Set<String> unique = new HashSet<>();
            for (var request : plan.requests) Models.require(request.orderId.isEmpty() || unique.add(request.orderId), "duplicate order in execution plan");
            String actionId = UUID.randomUUID().toString();
            plan.plannedNs = System.nanoTime();
            plan.commandCreatedNs = action.has("bookmapCommandCreatedNs") ? action.get("bookmapCommandCreatedNs").getAsLong() : plan.plannedNs;
            completions.put(actionId, completion);
            String capturedAccount = account;
            if (token.isEmpty() || expiresAt <= now)
                log.accept(symbol, "Native warning: access token missing or expired; broker will decide");
            JsonObject started = message("execution_started"); started.addProperty("actionId", actionId);
            started.addProperty("symbol", symbol); started.addProperty("action", plan.action);
            started.addProperty("buttonName", Models.string(action, "button_name"));
            if (plan.entry != null) started.addProperty("entryIsLong", Models.bool(plan.entry, "isLong"));
            if (plan.action.equals("reload_partial")) {
                started.addProperty("reloadIsLong", Models.bool(state.entryContext, "reloadIsLong"));
                started.addProperty("exitPairCount", state.pairs.size());
            }
            started.addProperty("clearPending", plan.clearPending); started.addProperty("revision", state.revision);
            started.addProperty("queueWaitMs", Math.max(0, plan.plannedNs - plan.commandCreatedNs) / 1_000_000L);
            if (cappedOpening) cappedEntryRefreshAfter.put(symbol, Long.MAX_VALUE);
            sender.accept(connection, started);
            log.detail(symbol, "Native " + plan.action + " planned " + plan.requests.size()
                    + " broker request(s); actionId=" + actionId + "; no requests attempted yet");
            Snapshot executionState = state;
            executor.execute(() -> {
                try { execute(capturedAccount, actionId, executionState, plan); }
                finally { if (plan.selectedStopRelease != null) plan.selectedStopRelease.run(); }
            });
        } catch (RuntimeException error) {
            if (stopClaim != null) stopClaim.release();
            if (completions.values().remove(completion) && cappedEntryRefreshAfter.getOrDefault(symbol, 0L) == Long.MAX_VALUE)
                cappedEntryRefreshAfter.remove(symbol);
            completion.complete(null);
            String reason = error instanceof IllegalArgumentException && error.getMessage() != null && error.getMessage().startsWith("checkRule:")
                    ? ExecutionDiagnostics.sanitize(error.getMessage(), token, account)
                    : "build " + (entry ? "wall_reversal_entry" : key) + " plan failed: " + ExecutionDiagnostics.describe(error, token, account);
            log.accept(symbol, "Native blocked: " + reason + "; no broker requests attempted for this action");
            JsonObject blocked = message("execution_blocked"); blocked.addProperty("symbol", symbol);
            blocked.addProperty("keyCode", key);
            blocked.addProperty("reason", reason); sender.accept(connection, blocked);
        }
        return true;
    }
    private synchronized String guard(Plan plan) {
        Models.require(!closed, "native executor stopped before dispatch");
        return token;
    }
    private static void requireCommandFresh(JsonObject action) {
        if (!action.has("bookmapCommandCreatedNs")) return;
        long age = System.nanoTime() - action.get("bookmapCommandCreatedNs").getAsLong();
        Models.require(age >= 0 && age < SelectedStop.LIFETIME_NS, "Queued opening expired; submit again with a fresh stop");
    }
    private static double closingQuantity(JsonObject body) {
        if (Models.string(body, "orderStrategyType").equals("OCO")) { double quantity = 0; for (var child : body.getAsJsonArray("childOrderStrategies")) quantity = Math.max(quantity, closingQuantity(child.getAsJsonObject())); return quantity; }
        if (!body.has("orderLegCollection")) return 0;
        JsonObject leg = body.getAsJsonArray("orderLegCollection").get(0).getAsJsonObject(); String instruction = Models.string(leg, "instruction"); return instruction.equals("SELL") || instruction.equals("BUY_TO_COVER") ? Models.number(leg, "quantity") : 0;
    }
    private static boolean isProtectedEntry(Request request) {
        return request.body != null && Models.string(request.body, "orderStrategyType").equals("TRIGGER");
    }
    private void execute(String accountHash, String actionId, Snapshot state, Plan plan) {
        if (plan.selectedStopGuard != null) {
            try { plan.selectedStopGuard.run(); }
            catch (RuntimeException error) {
                finishExecution(actionId, state, plan, new JsonArray(), 0, 0, 0, 0, false,
                        "rejected", error.getMessage());
                return;
            }
        }
        JsonArray results = new JsonArray();
        int attempted = 0, acknowledged = 0, rejected = 0, uncertain = 0;
        boolean entryAccepted = false, stageFailed = false;
        List<String> reasons = new ArrayList<>();
        int cursor = 0;
        while (cursor < plan.requests.size() && !stageFailed) {
            Request first = plan.requests.get(cursor);
            try {
                if (first.delayBeforeMs > 0) Thread.sleep(first.delayBeforeMs);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                reasons.add("Native execution interrupted before next batch dispatch");
                break;
            }
            int end = cursor + 1;
            // Delays and protected entries delimit dependent workflow stages. Within a stage,
            // every cancellation/replacement/submission starts before awaiting any response.
            while (end < plan.requests.size() && plan.requests.get(end).delayBeforeMs == 0
                    && !isProtectedEntry(first) && !isProtectedEntry(plan.requests.get(end))) end++;
            List<CompletableFuture<JsonObject>> pending = new ArrayList<>();
            for (int i = cursor; i < end; i++) {
                Request request = plan.requests.get(i);
                int index = i + 1;
                try {
                    pending.add(CompletableFuture.supplyAsync(
                            () -> executeRequest(accountHash, actionId, state, plan, request, index), requests));
                } catch (RejectedExecutionException error) {
                    JsonObject result = new JsonObject(); result.addProperty("attempted", false);
                    result.addProperty("outcome", "rejected"); result.addProperty("reason", "Broker request capacity unavailable; request not sent");
                    pending.add(CompletableFuture.completedFuture(result));
                }
            }
            for (int i = 0; i < pending.size(); i++) {
                JsonObject result = pending.get(i).join(); results.add(result);
                if (Models.bool(result, "attempted")) {
                    attempted++;
                    if (Models.string(result, "outcome").equals("accepted")) {
                        acknowledged++;
                        if (isProtectedEntry(plan.requests.get(cursor + i)) && plan.entry != null) entryAccepted = true;
                    } else if (Models.string(result, "outcome").equals("unknown")) uncertain++;
                    else rejected++;
                }
                if (!Models.string(result, "outcome").equals("accepted")) stageFailed = true;
                if (!Models.string(result, "reason").isEmpty()) reasons.add(Models.string(result, "reason"));
            }
            cursor = end;
        }
        boolean unknown = uncertain > 0;
        String outcome = unknown ? "unknown" : plan.requests.isEmpty() ? "no_op"
                : acknowledged == plan.requests.size() ? "accepted" : acknowledged > 0 ? "partial" : "rejected";
        String reason = String.join("; ", reasons);
        if (plan.requests.isEmpty()) reason = plan.action.equals("cancel_breakout_entries")
                ? state.entries.isEmpty() ? "No pending entry orders found in the execution snapshot"
                : "No pending entries selected by the stop-only cancellation rule"
                : "Execution plan contains no broker requests";
        if (unknown) reason += "; broker outcome unknown";
        finishExecution(actionId, state, plan, results, attempted, acknowledged, rejected, uncertain,
                entryAccepted, outcome, reason);
    }
    private JsonObject executeRequest(String accountHash, String actionId, Snapshot state, Plan plan,
            Request request, int index) {
        String accessToken = "";
        boolean dispatched = false;
        long dispatchedAt = 0;
        OpeningReconciliation.Intent intent = null;
        OpeningReconciliation recovery = isProtectedEntry(request) ? openingRecovery : closingRecovery;
        String operation = request.method + (request.orderId.isEmpty() ? " new order" : " order " + request.orderId);
        try {
            accessToken = guard(plan);
            String side = TargetCommitment.instruction(request.body);
            if (side.equals("BUY") || side.equals("SELL_SHORT")) openingGuard.accept(state.symbol, side.equals("BUY"));
            if (isProtectedEntry(request) && plan.selectedStopGuard != null) plan.selectedStopGuard.run();
            if (isProtectedEntry(request) && plan.selectedStopCommit != null) plan.selectedStopCommit.run();
            log.detail(state.symbol, "Native " + plan.action + " actionId=" + actionId + " request "
                    + index + "/" + plan.requests.size() + ": attempting " + operation);
            if (commands != null && request.method.equals("POST")) intent = recovery.begin(state.symbol, request.body);
            dispatched = true;
            dispatchedAt = System.nanoTime();
            Api.Result response = isProtectedEntry(request) && request.method.equals("POST")
                    ? api.mutateEntry(accountHash, accessToken, request, state.symbol)
                    : api.mutate(accountHash, accessToken, request);
            log.detail(state.symbol, "Native " + plan.action + " actionId=" + actionId + ": " + operation
                    + " returned HTTP " + response.status + "; "
                    + (response.outcome.equals("accepted") ? "broker acknowledged request; final order state not confirmed"
                    : response.outcome.equals("rejected") ? "broker rejected request" : "broker outcome unknown")
                    + (response.newOrderId.isEmpty() ? "" : "; newOrderId=" + response.newOrderId)
                    + (response.reason.isEmpty() ? "" : "; " + response.reason));
            if (intent != null) recovery.complete(intent, response.outcome.equals("unknown"));
            JsonObject result = response.toJson(); result.addProperty("attempted", true);
            if (isProtectedEntry(request) && object(plan.entry, "targetCommitment").size() > 0) result.addProperty("targetOpening", true);
            result.addProperty("commandToSubmitMs", Math.max(0, dispatchedAt - plan.commandCreatedNs) / 1_000_000L);
            result.addProperty("brokerRoundTripMs", Math.max(0, System.nanoTime() - dispatchedAt) / 1_000_000L);
            return result;
        } catch (Exception error) {
            if (intent != null) recovery.complete(intent, dispatched);
            JsonObject result = new JsonObject();
            result.addProperty("method", request.method); result.addProperty("orderId", request.orderId);
            result.addProperty("attempted", dispatched);
            result.addProperty("outcome", dispatched ? "unknown" : "rejected");
            if (dispatched) {
                result.addProperty("commandToSubmitMs", Math.max(0, dispatchedAt - plan.commandCreatedNs) / 1_000_000L);
                result.addProperty("brokerRoundTripMs", Math.max(0, System.nanoTime() - dispatchedAt) / 1_000_000L);
            }
            result.addProperty("reason", operation + " failed: "
                    + ExecutionDiagnostics.describe(error, accessToken, accountHash)
                    + (dispatched ? "; no classified broker result; broker outcome unknown" : "; request not attempted"));
            return result;
        }
    }
    private void finishExecution(String actionId, Snapshot state, Plan plan, JsonArray results,
            int attempted, int acknowledged, int rejected, int uncertain, boolean entryAccepted,
            String outcome, String reason) {
        synchronized (this) {
            if (attempted > 0) {
                mutationCompletedAt.put(state.symbol, clock.getAsLong()); needsReconciliation.add(state.symbol);
            }
            if (cappedEntryRefreshAfter.containsKey(state.symbol) && BookmapSizeCap.hasOpening(plan)) {
                if (acknowledged == 0 && uncertain == 0) cappedEntryRefreshAfter.remove(state.symbol);
                else cappedEntryRefreshAfter.put(state.symbol, clock.getAsLong());
            }
            JsonObject finished = message("execution_result"); finished.addProperty("actionId", actionId);
            finished.addProperty("symbol", state.symbol); finished.addProperty("action", plan.action);
            finished.addProperty("outcome", outcome); finished.addProperty("reason", reason);
            finished.addProperty("commandElapsedMs", Math.max(0, System.nanoTime() - plan.commandCreatedNs) / 1_000_000L);
            finished.add("results", results);
            finished.addProperty("plannedRequestCount", plan.requests.size());
            finished.addProperty("attemptedRequestCount", attempted);
            finished.addProperty("acknowledgedRequestCount", acknowledged);
            finished.addProperty("rejectedRequestCount", rejected);
            finished.addProperty("unknownRequestCount", uncertain);
            finished.addProperty("notAttemptedRequestCount", plan.requests.size() - attempted);
            // An accepted entry still needs its trade state if a subsequent old-entry cancellation fails.
            if (entryAccepted || uncertain > 0 && object(plan.entry, "targetCommitment").size() > 0) {
                JsonObject capture = object(plan.entry, "targetCommitment");
                if (capture.size() > 0) for (JsonElement item : results) {
                    JsonObject receipt = item.getAsJsonObject();
                    // Native entry brackets are submitted as POSTs; the cancellation stages have separate receipts.
                    if (Models.bool(receipt, "targetOpening") && Models.string(receipt, "outcome").equals("accepted")) {
                        capture.addProperty("orderId", Models.string(receipt, "newOrderId"));
                    }
                }
                finished.add("entry", plan.entry);
            }
            int exitPairCount = array(object(plan.entry, "submitEntryResult"), "profitTargets").size();
            log.summary(state.symbol, "Native " + plan.action + " actionId=" + actionId + ": "
                    + (outcome.equals("accepted") ? "broker acknowledged all requests; final order state not confirmed" : outcome)
                    + "; planned=" + plan.requests.size() + "; attempted=" + attempted
                    + "; acknowledged=" + acknowledged + "; rejected=" + rejected + "; unknown=" + uncertain
                    + "; notAttempted=" + (plan.requests.size() - attempted)
                    + "; elapsedMs=" + finished.get("commandElapsedMs").getAsLong()
                    + (exitPairCount == 0 ? "" : "; plannedExitPairs=" + exitPairCount) + (reason.isEmpty() ? "" : "; " + reason),
                    actionSummary(plan.action, outcome, attempted, acknowledged, rejected, uncertain, reason, exitPairCount));
            CompletableFuture<Void> completion = completions.remove(actionId);
            if (plan.selectedStopRelease != null) plan.selectedStopRelease.run();
            try { sender.accept(connection, finished); }
            finally { if (completion != null) completion.complete(null); }
        }
    }
    static String actionSummary(String action, String outcome, int attempted, int acknowledged, int rejected, int uncertain, String reason, int exitPairCount) {
        String label = action.replace('_', ' ');
        if (outcome.equals("accepted")) return label + ": broker acknowledged " + acknowledged
                + " request(s)" + (exitPairCount == 0 ? "" : " (" + exitPairCount + " planned exit pairs)")
                + "; final order state unconfirmed";
        if (outcome.equals("no_op")) return label + ": no requests sent; " + reason;
        String result = outcome.equals("unknown") ? "broker outcome unknown"
                : outcome.equals("partial") ? "partially acknowledged" : "rejected";
        return label + ": " + result + " (" + acknowledged + "/" + attempted + " acknowledged, "
                + rejected + " rejected, " + uncertain + " unknown)" + (reason.isEmpty() ? "" : "; " + reason);
    }

    @Override public synchronized void close() {
        if (selectedStop != null) selectedStop.clear();
        closed = true; token = ""; account = ""; snapshots.clear(); marketData.clear(); executor.shutdownNow();
        requests.shutdownNow(); if (commands != null) commands.close();
        completions.values().forEach(value -> value.complete(null)); completions.clear();
    }
}
