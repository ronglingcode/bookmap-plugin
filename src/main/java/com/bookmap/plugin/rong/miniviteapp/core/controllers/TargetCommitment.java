package com.bookmap.plugin.rong.miniviteapp.core.controllers;

import com.bookmap.plugin.rong.miniviteapp.models.Models;
import com.bookmap.plugin.rong.miniviteapp.models.Models.ExitPair;
import com.bookmap.plugin.rong.miniviteapp.models.Models.Snapshot;
import com.bookmap.plugin.rong.miniviteapp.models.Models.Plan;
import com.bookmap.plugin.rong.miniviteapp.models.Models.Request;
import com.bookmap.plugin.rong.miniviteapp.libraries.broker.schwab.OrderFactory;
import com.google.gson.*;
import java.util.*;
import static com.bookmap.plugin.rong.miniviteapp.models.DomainJson.*;

/** Turns the captured opening bracket and confirmed broker order history into exit policy. */
public final class TargetCommitment {
    private TargetCommitment() { }

    public static String instruction(JsonObject order) {
        JsonArray legs = array(order, "orderLegCollection");
        return legs.isEmpty() ? "" : string(legs.get(0).getAsJsonObject(), "instruction");
    }

    public static void prepareOpening(Snapshot state, Plan plan) {
        for (Request request : plan.requests) {
            String side = instruction(request.body);
            if (!side.equals("BUY") && !side.equals("SELL_SHORT")) continue;
            boolean isLong = side.equals("BUY");
            requireNoLock(state, isLong);
            if (state.netQuantity != 0 && (state.netQuantity > 0) == isLong && !plan.action.equals("swap")) continue;
            JsonArray rows = array(state.entryContext, isLong ? "longTargetRows" : "shortTargetRows");
            if (rows.isEmpty()) continue;
            Models.require(plan.entry != null && string(request.body, "orderStrategyType").equals("TRIGGER"),
                    "Use a new bracket entry to reserve the planned targets");
            JsonArray children = array(request.body, "childOrderStrategies");
            Models.require(!children.isEmpty(), "Target commitment requires protective exit brackets");
            JsonArray legs = array(request.body, "orderLegCollection");
            long quantity = (long) number(legs.get(0).getAsJsonObject(), "quantity");
            double stop = number(array(children.get(0).getAsJsonObject(), "childOrderStrategies").get(0).getAsJsonObject(), "stopPrice");
            String type = string(request.body, "orderType");
            double entryPrice = type.equals("MARKET") ? (isLong ? state.ask : state.bid)
                    : number(request.body, type.equals("STOP") ? "stopPrice" : "price");
            if (!Models.positive(entryPrice)) entryPrice = number(plan.entry, "entryPrice");
            List<Double> momentum = new ArrayList<>();
            for (JsonElement child : children) for (JsonElement raw : array(child.getAsJsonObject(), "childOrderStrategies")) {
                JsonObject leg = raw.getAsJsonObject(); double price = number(leg, "price");
                if (string(leg, "orderType").equals("LIMIT") && (isLong ? price > entryPrice : price > 0 && price < entryPrice)) momentum.add(price);
            }
            double fallback = Math.round((entryPrice + (isLong ? 1 : -1) * 3 * Math.abs(entryPrice - stop)) * 100) / 100.0;
            while (momentum.size() < TargetPartials.ORIGINAL_PARTIALS) momentum.add(fallback);
            JsonArray slots = TargetPartials.allocate(rows, quantity, entryPrice, stop, isLong, momentum);
            JsonObject bracket = OrderFactory.createOneEntryWithMultipleExits(state.symbol, isLong, type, quantity, entryPrice, slots, stop);
            request.body.add("childOrderStrategies", bracket.get("childOrderStrategies"));
            JsonObject capture = new JsonObject();
            capture.add("rows", rows.deepCopy()); capture.add("slots", slots);
            capture.addProperty("isLong", isLong); capture.addProperty("initialStop", stop);
            plan.entry.add("targetCommitment", capture);
            JsonObject submission = object(plan.entry, "submitEntryResult");
            JsonArray targets = new JsonArray();
            for (JsonElement slot : slots) {
                JsonObject target = new JsonObject();
                target.add("quantity", slot.getAsJsonObject().get("quantity")); target.add("target", slot.getAsJsonObject().get("target"));
                targets.add(target);
            }
            submission.add("profitTargets", targets); submission.addProperty("totalQuantity", quantity);
            object(object(plan.entry, "basePlan"), "planConfigs").addProperty("sizingCount", slots.size());
        }
    }

    /** Last plan-level backstop for workflows that replace exit orders outside the hotkey handler. */
    public static void guardExits(Snapshot state, Plan plan) {
        if (!active(state) || Set.of("flatten", "stop_loss_safety_close", "target_override_cancel").contains(plan.action)) return;
        for (Request request : plan.requests) {
            for (ExitPair pair : state.pairs) {
                if (!reserved(state, pair) || request.orderId.isEmpty()
                        || !(pair.limit != null && request.orderId.equals(pair.limit.id) || pair.stop != null && request.orderId.equals(pair.stop.id))) continue;
                String type = string(request.body, "orderType");
                boolean permitted = type.equals("STOP") && allows(state, pair, number(request.body, "stopPrice"), TargetPartials.Action.MOVE_STOP)
                        || type.equals("LIMIT") && (allows(state, pair, number(request.body, "price"), TargetPartials.Action.MOVE_TARGET)
                        || Set.of("market_out_partial", "market_out_half", "flatten_eligible").contains(plan.action) && allows(state, pair, number(request.body, "price"), TargetPartials.Action.TAKE_PROFIT));
                Models.require(permitted, "Target commitment protects this exit; use Override to release it");
            }
        }
    }

    private static String id(JsonObject order) {
        return string(order, order.has("orderId") ? "orderId" : "orderID");
    }

    private static void collect(JsonObject order, Map<String, JsonObject> orders) {
        if (!id(order).isEmpty()) orders.putIfAbsent(id(order), order);
        for (JsonElement child : array(order, "childOrderStrategies")) collect(child.getAsJsonObject(), orders);
    }

    private static void treeIds(JsonObject order, Set<String> ids) {
        if (!id(order).isEmpty()) ids.add(id(order));
        for (JsonElement child : array(order, "childOrderStrategies")) treeIds(child.getAsJsonObject(), ids);
    }

    private static JsonArray fills(JsonObject order, String lot) {
        JsonArray result = new JsonArray();
        int activityIndex = 0;
        for (JsonElement item : array(order, "orderActivityCollection")) {
            JsonObject activity = item.getAsJsonObject(); activityIndex++;
            if (!string(activity, "activityType").equals("EXECUTION") || !string(activity, "executionType").equals("FILL")) continue;
            int legIndex = 0;
            for (JsonElement raw : array(activity, "executionLegs")) {
                JsonObject leg = raw.getAsJsonObject();
                JsonObject fill = new JsonObject();
                fill.addProperty("executionId", id(order) + ":" + activityIndex + ":" + ++legIndex);
                fill.addProperty("lot", lot);
                fill.addProperty("price", number(leg, "price"));
                fill.addProperty("quantity", number(leg, "quantity"));
                result.add(fill);
            }
        }
        return result;
    }

    private static String pairLeg(JsonObject pair) {
        return id(object(pair, pair.has("LIMIT") ? "LIMIT" : "STOP"));
    }

    /** Allocates credit from raw execution legs. Missing lineage keeps the affected pairs locked. */
    public static JsonObject project(JsonObject capture, JsonArray rawOrders, JsonArray pairs) {
        JsonObject result = new JsonObject(), rules = new JsonObject();
        result.add("rules", rules);
        if (array(capture, "rows").size() == 0) return result;
        result.addProperty("active", true);
        String rootId = string(capture, "orderId");
        Map<String, JsonObject> orders = new LinkedHashMap<>();
        for (JsonElement item : rawOrders) collect(item.getAsJsonObject(), orders);
        JsonObject root = orders.get(rootId);
        Set<String> adds = new HashSet<>();
        for (JsonElement item : rawOrders) {
            JsonObject candidate = item.getAsJsonObject();
            if (!rootId.isEmpty() && !rootId.equals(id(candidate)) && string(candidate, "orderStrategyType").equals("TRIGGER")) {
                for (JsonElement child : array(candidate, "childOrderStrategies")) treeIds(child.getAsJsonObject(), adds);
            }
        }
        JsonArray rows = array(capture, "rows"), slots = array(capture, "slots");
        boolean isLong = bool(capture, "isLong");
        Map<String, Integer> original = new LinkedHashMap<>();
        for (var origin : object(capture, "origins").entrySet()) original.put(origin.getKey(), origin.getValue().getAsInt());
        JsonArray children = root == null ? new JsonArray() : array(root, "childOrderStrategies");
        // Match each broker OCO to the captured quantity and target, with list order as a tie breaker.
        Set<Integer> matched = new HashSet<>();
        for (JsonElement child : children) {
            JsonObject oco = child.getAsJsonObject();
            if (original.containsKey(id(oco))) { matched.add(original.get(id(oco))); continue; }
            JsonObject limit = new JsonObject();
            for (JsonElement leg : array(oco, "childOrderStrategies")) if (string(leg.getAsJsonObject(), "orderType").equals("LIMIT")) limit = leg.getAsJsonObject();
            double price = number(limit, "price"), quantity = number(limit, "quantity");
            JsonArray legs = array(limit, "orderLegCollection");
            if (quantity <= 0 && !legs.isEmpty()) quantity = number(legs.get(0).getAsJsonObject(), "quantity");
            for (int i = 0; i < slots.size(); i++) {
                JsonObject slot = slots.get(i).getAsJsonObject();
                if (matched.contains(i) || number(slot, "target") != price || number(slot, "quantity") != quantity) continue;
                matched.add(i);
                Set<String> ids = new HashSet<>(); treeIds(oco, ids);
                for (String id : ids) original.put(id, i);
                break;
            }
        }
        if (matched.size() == slots.size() || bool(capture, "originsComplete")) {
            JsonObject origins = new JsonObject(); original.forEach(origins::addProperty);
            result.add("origins", origins);
        }
        // A replacement response links the old leg to its new broker ID, including standalone legs.
        for (var link : object(capture, "replacements").entrySet()) {
            if (original.containsKey(link.getKey())) original.put(link.getValue().getAsString(), original.get(link.getKey()));
            else if (adds.contains(link.getKey())) adds.add(link.getValue().getAsString());
        }
        JsonArray exits = new JsonArray();
        List<JsonObject> pairsInOriginalLot = new ArrayList<>();
        double openQuantity = 0, dollars = 0;
        if (root != null) for (JsonElement item : fills(root, "original")) {
            JsonObject fill = item.getAsJsonObject(); double qty = number(fill, "quantity");
            openQuantity += qty; dollars += qty * number(fill, "price");
        }
        double entry = openQuantity > 0 ? dollars / openQuantity : Double.NaN;
        double closedQuantity = 0;
        for (String orderId : original.keySet()) {
            JsonObject order = orders.get(orderId);
            if (order == null || !array(order, "childOrderStrategies").isEmpty()) continue;
            for (JsonElement item : fills(order, "original")) { exits.add(item); closedQuantity += number(item.getAsJsonObject(), "quantity"); }
        }
        boolean terminal = root != null && Set.of("FILLED", "CANCELED", "CANCELLED", "EXPIRED", "REPLACED", "REJECTED").contains(string(root, "status"));
        if (terminal && openQuantity > 0 && closedQuantity >= openQuantity) {
            result.addProperty("active", false);
            return result;
        }
        JsonArray credits = Double.isFinite(entry) ? TargetPartials.creditOriginalFills(rows, slots, entry, isLong, exits) : new JsonArray();
        boolean ready = terminal && Double.isFinite(entry) && (matched.size() == slots.size() || bool(capture, "originsComplete"));
        result.add("credits", credits);
        result.addProperty("ready", ready);
        for (JsonElement item : pairs) {
            JsonObject pair = item.getAsJsonObject(); String key = pairLeg(pair);
            if (key.isEmpty()) continue;
            String stopId = id(object(pair, "STOP"));
            if (original.containsKey(key) || original.containsKey(stopId)) pairsInOriginalLot.add(pair);
            else if (!adds.contains(key) && !adds.contains(stopId)) rules.add(key, blocked());
        }
        if (!ready) {
            for (JsonObject pair : pairsInOriginalLot) rules.add(pairLeg(pair), blocked());
            return result;
        }
        if (credits.asList().stream().allMatch(credit -> number(credit.getAsJsonObject(), "remaining") == 0)) {
            result.addProperty("active", false);
            return result;
        }
        int[] remaining = new int[rows.size()];
        for (int i = 0; i < remaining.length; i++) remaining[i] = (int) number(credits.get(i).getAsJsonObject(), "remaining");
        List<JsonObject> unassigned = new ArrayList<>();
        for (JsonObject pair : pairsInOriginalLot) {
            String key = pairLeg(pair);
            int slotIndex = original.getOrDefault(key, original.getOrDefault(id(object(pair, "STOP")), -1));
            JsonObject slot = slots.get(slotIndex).getAsJsonObject();
            int row = slot.has("rowIndex") ? slot.get("rowIndex").getAsInt() : -1;
            if (row < 0 || remaining[row] == 0) unassigned.add(pair);
            else {
                int shares = (int) number(object(pair, pair.has("LIMIT") ? "LIMIT" : "STOP"), "quantity");
                rules.add(key, rule(rows, credits, row, remaining[row] < shares));
                remaining[row] = Math.max(0, remaining[row] - shares);
            }
        }
        // A mixed or unidentified remaining bracket stays protected until reconciliation or Override.
        if (Arrays.stream(remaining).anyMatch(value -> value > 0)) for (JsonObject pair : unassigned) rules.add(pairLeg(pair), blocked());
        return result;
    }

    private static JsonObject blocked() { JsonObject result = new JsonObject(); result.addProperty("unresolved", true); return result; }

    private static JsonObject rule(JsonArray rows, JsonArray credits, int row, boolean mixed) {
        JsonObject result = new JsonObject();
        result.addProperty("target", number(rows.get(row).getAsJsonObject(), "level"));
        result.addProperty("threshold", number(credits.get(row).getAsJsonObject(), "threshold"));
        result.addProperty("mixed", mixed);
        return result;
    }

    public static boolean active(Snapshot state) { return bool(object(state.entryContext, "targetPolicy"), "active"); }
    public static JsonObject rule(Snapshot state, ExitPair pair) { return object(object(object(state.entryContext, "targetPolicy"), "rules"), pair.marketLeg().id); }
    public static boolean reserved(Snapshot state, ExitPair pair) { return active(state) && rule(state, pair).size() > 0; }

    public static boolean allows(Snapshot state, ExitPair pair, double price, TargetPartials.Action action) {
        if (!reserved(state, pair)) return true;
        JsonObject rule = rule(state, pair);
        if (bool(rule, "unresolved")) return false;
        boolean isLong = state.netQuantity > 0;
        if (action == TargetPartials.Action.TAKE_PROFIT && pair.limit == null) return false;
        var leg = action == TargetPartials.Action.MOVE_STOP ? pair.stop : pair.limit;
        if (leg == null) return false;
        if (action == TargetPartials.Action.MOVE_STOP && pair.limit != null && (isLong ? price >= pair.limit.price : price <= pair.limit.price)) return false;
        return TargetPartials.priceAllowed(number(rule, "target"), leg.price, price, number(rule, "threshold"), isLong, action);
    }

    public static void requireNoLock(Snapshot state, boolean isLong) {
        Models.require(!bool(state.entryContext, isLong ? "longTargetLockout" : "shortTargetLockout"), "Target Override blocks new " + (isLong ? "long" : "short") + " exposure today");
    }
}
