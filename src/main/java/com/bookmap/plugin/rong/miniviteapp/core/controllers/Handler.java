package com.bookmap.plugin.rong.miniviteapp.core.controllers;

import com.bookmap.plugin.rong.miniviteapp.libraries.broker.Broker;
import com.bookmap.plugin.rong.miniviteapp.libraries.broker.schwab.OrderFactory;
import com.bookmap.plugin.rong.miniviteapp.models.Models;
import com.bookmap.plugin.rong.miniviteapp.models.Models.*;
import com.bookmap.plugin.rong.miniviteapp.core.utils.ExitPairSelection;
import java.util.List;

/** Mirror of controllers/handler.ts. Plans are pure; HTTP/state effects live outside this class. */
public final class Handler {
    private Handler() { }
    public static Plan cancelKeyPressed(Snapshot state) {
        Plan plan = new Plan("cancel_breakout_entries"); plan.clearPending = true;
        state.entries.stream().filter(order -> order.type.equals("STOP"))
                .forEach(order -> Broker.cancelOrders(plan, order));
        return plan;
    }
    public static Plan numberPadPressed(Snapshot state, String key) {
        requireExits(state); Models.require(state.splitPartials, "partial execution requires split protective orders");
        int index = indexForKey(state, key);
        ExitPair pair = state.pairs.get(index);
        Plan plan = new Plan("market_out_partial"); closePartial(state, plan, pair); return plan;
    }
    public static Plan keyGPressedWithShift(Snapshot state) {
        requireExits(state); Models.require(state.splitPartials, "partial execution requires split protective orders");
        Plan plan = new Plan("market_out_half");
        List<ExitPair> eligible = TargetCommitment.active(state) ? state.pairs.stream().filter(pair -> canClose(state, pair)).collect(java.util.stream.Collectors.toList()) : state.pairs;
        for (var pair : eligible.subList(0, (eligible.size() + 1) / 2)) closePartial(state, plan, pair);
        if (TargetCommitment.active(state)) plan.warnings.add("Target rule: skipped " + (state.pairs.size() - eligible.size()) + " partial(s)");
        return plan;
    }
    public static Plan marketOutPartials(Snapshot state, int count) {
        requireExits(state); Models.require(state.splitPartials, "partial execution requires split protective orders");
        Models.require(count > 0, "invalid exit partial count");
        Plan plan = new Plan("market_out_partial");
        List<ExitPair> remaining = new java.util.ArrayList<>(state.pairs);
        if (TargetCommitment.active(state)) remaining.removeIf(pair -> !canClose(state, pair));
        for (int i = 0; i < count && !remaining.isEmpty(); i++) {
            ExitPair pair = remaining.remove(ExitPairSelection.getFirstSmallestQuantityExitPairIndex(remaining));
            closePartial(state, plan, pair);
        }
        return plan;
    }
    public static Plan numberKeyPressedAtPrice(Snapshot state, String key, double price) {
        requireExits(state); boolean stop = isStopLeg(state, price);
        Models.require(state.splitPartials || stop, "target adjustment requires split protective orders");
        Plan plan = new Plan("adjust_exit");
        adjust(state, plan, List.of(state.pairs.get(indexForKey(state, key))), price, stop); return plan;
    }
    public static Plan wallOutPartials(Snapshot state, int count, com.google.gson.JsonObject snapshot) {
        requireExits(state);
        Models.require(state.splitPartials, "Wall Out requires split protective orders");
        Models.require(count == 1 || count == 2, "Invalid wall-out partial count");
        double price = WallOut.targetPrice(state.netQuantity > 0, snapshot);
        List<ExitPair> remaining = new java.util.ArrayList<>(state.pairs);
        List<ExitPair> selected = new java.util.ArrayList<>();
        while (selected.size() < count && !remaining.isEmpty()) {
            int index = ExitPairSelection.getFirstSmallestQuantityExitPairIndex(remaining);
            Models.require(index >= 0, "Missing exit quantity");
            ExitPair pair = remaining.remove(index);
            Models.require(pair.limit != null && pair.stop != null, "Both exit legs required for wall out");
            selected.add(pair);
        }
        Plan plan = new Plan("wall_out_" + count);
        // LIMIT is explicit: a nearby wall's offset must never change a protective stop.
        adjust(state, plan, selected, price, false);
        return plan;
    }
    public static Plan adjustBatchExitsAtPrice(Snapshot state, String key, double price) {
        requireExits(state); boolean stop = isStopLeg(state, price);
        Models.require(state.splitPartials || stop, "target adjustment requires split protective orders");
        Plan plan = new Plan("adjust_batch_exits");
        List<ExitPair> eligible = state.pairs;
        if (TargetCommitment.active(state)) {
            double submitted = adjustmentPrice(state, price, stop);
            var action = stop ? TargetPartials.Action.MOVE_STOP : TargetPartials.Action.MOVE_TARGET;
            eligible = state.pairs.stream().filter(pair -> pair.stop != null && pair.limit != null
                    && Models.positive(submitted) && TargetCommitment.allows(state, pair, submitted, action)).collect(java.util.stream.Collectors.toList());
            plan.warnings.add("Target rule: skipped " + (state.pairs.size() - eligible.size()) + " partial(s)");
        }
        List<ExitPair> pairs = key.equals("KeyT") ? eligible : eligible.subList(0, (eligible.size() + 1) / 2);
        adjust(state, plan, pairs, price, stop); return plan;
    }
    private static void adjust(Snapshot state, Plan plan, List<ExitPair> pairs, double inputPrice, boolean stop) {
        if (TargetCommitment.active(state)) {
            double submitted = adjustmentPrice(state, inputPrice, stop);
            var action = stop ? TargetPartials.Action.MOVE_STOP : TargetPartials.Action.MOVE_TARGET;
            for (var pair : pairs) {
                Models.require(Models.positive(submitted) && TargetCommitment.allows(state, pair, submitted, action), "Target commitment blocks this adjustment");
                Broker.replaceExitPairWithNewPrice(plan, pair, submitted, stop);
            }
            return;
        }
        double price = Math.round(inputPrice * 100) / 100.0; // Helper.roundPrice for equities
        // The TS handlers check the proposed price and OrderFlow checks the clamped price again.
        for (var pair : pairs) checkAdjustment(state, pair, price, stop);
        if (stop) price = state.netQuantity > 0 ? Math.min(price, state.bid) : Math.max(price, state.ask);
        for (var pair : pairs) {
            checkAdjustment(state, pair, price, stop);
            Broker.replaceExitPairWithNewPrice(plan, pair, price, stop);
        }
    }

    private static double adjustmentPrice(Snapshot state, double price, boolean stop) {
        double rounded = Math.round(price * 100) / 100.0;
        return !stop ? rounded : state.netQuantity > 0 ? Math.min(rounded, Math.floor(state.bid * 100) / 100) : Math.max(rounded, Math.ceil(state.ask * 100) / 100);
    }

    private static boolean canClose(Snapshot state, ExitPair pair) {
        double executable = state.netQuantity > 0 ? state.bid : state.ask;
        return TargetCommitment.allows(state, pair, executable, TargetPartials.Action.TAKE_PROFIT);
    }

    private static void closePartial(Snapshot state, Plan plan, ExitPair pair) {
        if (TargetCommitment.reserved(state, pair)) {
            Models.require(canClose(state, pair), "Target commitment blocks this exit");
            double threshold = TargetCommitment.rule(state, pair).get("threshold").getAsDouble();
            Broker.replaceExitPairWithNewPrice(plan, pair, threshold, false);
            return;
        }
        if (!TargetCommitment.active(state)) CoreTargetExitRules.check(state, pair, state.currentPrice, true);
        Broker.instantOutOneExitPair(plan, pair);
    }
    private static void checkAdjustment(Snapshot state, ExitPair pair, double price, boolean stop) {
        Order leg = stop ? pair.stop : pair.limit;
        Models.require(leg != null && Models.positive(leg.price), "missing exit leg price");
        boolean earlier = stop ? (state.netQuantity > 0 ? price > leg.price : price < leg.price)
                : (state.netQuantity > 0 ? price < leg.price : price > leg.price);
        CoreTargetExitRules.check(state, pair, price, earlier);
    }
    public static Plan flattenEligiblePartials(Snapshot state) {
        requireExits(state);
        Models.require(state.splitPartials, "partial execution requires split protective orders");
        Models.require(state.pairs.stream().mapToDouble(ExitPair::quantity).sum() <= Math.abs(state.netQuantity),
                "exit quantity exceeds position; reconcile first");
        Plan plan = new Plan("flatten_eligible");
        int selected = 0;
        for (var pair : state.pairs) {
            if (TargetCommitment.active(state)) {
                if (!canClose(state, pair)) continue;
            } else {
                // Legacy core protection must skip ineligible partials, too.
                try { CoreTargetExitRules.check(state, pair, state.currentPrice, true); }
                catch (IllegalArgumentException blocked) { continue; }
            }
            closePartial(state, plan, pair);
            selected++;
        }
        plan.warnings.add("Flatten Eligible: selected " + selected + " partial(s); kept "
                + (state.pairs.size() - selected) + " protected partial(s)");
        return plan;
    }
    public static Plan flattenPostionKeyPressed(Snapshot state) {
        Models.require(state.netQuantity != 0 && state.rulesSupported, "missing position or unsupported flatten rules");
        for (var pair : state.pairs) Models.require(pair.marketLeg().isBuy == (state.netQuantity < 0),
                "exit side disagrees with position");
        Plan plan = new Plan("flatten");
        double protectedQuantity = state.pairs.stream().filter(pair -> pair.stop != null)
                .mapToDouble(pair -> pair.stop.quantity).sum();
        double uncovered = Math.abs(state.netQuantity) - protectedQuantity;
        if (uncovered > 0) {
            // Preserve Handler's uncovered-shares branch: close ONLY the uncovered shares.
            plan.requests.add(new Request("POST", null, OrderFactory.createSingleOrder(
                    state.symbol, "MARKET", uncovered, 0, state.netQuantity < 0)));
            return plan;
        }
        plan.clearPending = true;
        double remaining = Math.abs(state.netQuantity);
        for (var pair : state.pairs) { Broker.instantOutOneExitPair(plan, pair); remaining -= pair.quantity(); }
        Models.require(remaining >= 0, "exit quantity exceeds position; reconcile first");
        if (remaining > 0) plan.requests.add(new Request("POST", null, OrderFactory.createSingleOrder(
                state.symbol, "MARKET", remaining, 0, state.netQuantity < 0)));
        return plan;
    }
    public static Plan closeUnprotectedPosition(Snapshot state) {
        Models.require(Double.isFinite(state.netQuantity) && state.netQuantity != 0, "missing position for safety close");
        Plan plan = new Plan("stop_loss_safety_close"); plan.clearPending = true;
        double remaining = Math.abs(state.netQuantity);
        for (ExitPair pair : state.pairs) {
            Models.require(pair.marketLeg().isBuy == (state.netQuantity < 0), "exit side disagrees with position");
            remaining -= pair.quantity();
        }
        Models.require(remaining >= 0, "exit quantity exceeds position");
        for (ExitPair pair : state.pairs) Broker.instantOutOneExitPair(plan, pair);
        if (remaining > 0) plan.requests.add(new Request("POST", null, OrderFactory.createSingleOrder(
                state.symbol, "MARKET", remaining, 0, state.netQuantity < 0)));
        return plan;
    }
    private static boolean isStopLeg(Snapshot state, double price) {
        return state.netQuantity > 0 ? price < state.currentPrice : price > state.currentPrice;
    }
    private static int indexForKey(Snapshot state, String key) {
        int number = key.equals("KeyM") ? 1 : Integer.parseInt(key.substring(key.length() - 1));
        int index = number == 0 ? 9 : number - 1;
        if (number == 1) index = ExitPairSelection.getFirstSmallestQuantityExitPairIndex(state.pairs);
        Models.require(index >= 0 && index < state.pairs.size(), "exit partial out of range"); return index;
    }
    private static void requireExits(Snapshot state) {
        Models.require(state.netQuantity != 0 && !state.pairs.isEmpty(), "no active exit pairs");
        Models.require(state.rulesSupported, "unsupported exit rules");
        Models.require(Models.positive(state.currentPrice), "missing current price");
        for (var pair : state.pairs) Models.require(pair.marketLeg().isBuy == (state.netQuantity < 0),
                "exit side disagrees with position");
    }
}
