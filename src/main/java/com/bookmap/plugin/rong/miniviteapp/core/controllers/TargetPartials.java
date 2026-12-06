package com.bookmap.plugin.rong.miniviteapp.core.controllers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Mirrors targetPartials.ts. This policy only computes plans and never submits orders. */
public final class TargetPartials {
    public static final int ORIGINAL_PARTIALS = 10;
    private static final double PROFIT_PROGRESS = 0.85;
    private static final double CENT_TOLERANCE = 1e-8;

    private TargetPartials() { }

    private static double number(JsonObject value, String key) {
        JsonElement field = value.get(key);
        return field != null && field.isJsonPrimitive() && field.getAsJsonPrimitive().isNumber() ? field.getAsDouble() : Double.NaN;
    }

    private static boolean positive(double price) { return Double.isFinite(price) && price > 0; }

    public static String validationError(JsonElement value) {
        if (value == null || !value.isJsonArray()) return "finalTargets must be a list";
        double count = 0;
        JsonArray rows = value.getAsJsonArray();
        for (int index = 0; index < rows.size(); index++) {
            JsonElement row = rows.get(index);
            double partialCount = row.isJsonObject() ? number(row.getAsJsonObject(), "partialCount") : Double.NaN;
            if (!Double.isFinite(partialCount) || partialCount < 1 || partialCount != Math.floor(partialCount)) {
                return "finalTargets[" + index + "] needs a positive integer partialCount";
            }
            if (!positive(number(row.getAsJsonObject(), "level"))) return "finalTargets[" + index + "] needs a positive level";
            count += partialCount;
            if (count > ORIGINAL_PARTIALS) return "finalTargets reserve more than ten partials";
        }
        return "";
    }

    private static double favorableTick(double price, boolean isLong) {
        return (isLong ? Math.ceil(price * 100 - CENT_TOLERANCE) : Math.floor(price * 100 + CENT_TOLERANCE)) / 100;
    }

    public static double completionPrice(double entry, double target, boolean isLong) {
        return favorableTick(entry + PROFIT_PROGRESS * (target - entry), isLong);
    }

    public static JsonArray allocate(JsonArray rows, long quantity, double entry, double stop, boolean isLong, List<Double> momentumTargets) {
        String error = validationError(rows);
        if (!error.isEmpty()) throw new IllegalArgumentException(error);
        if (quantity < ORIGINAL_PARTIALS || quantity > 9007199254740991L) throw new IllegalArgumentException("Entry needs enough shares for ten partials");
        if (!positive(entry) || !positive(stop) || (isLong ? stop >= entry : stop <= entry)) {
            throw new IllegalArgumentException("Invalid original entry or protective stop");
        }
        long base = quantity / ORIGINAL_PARTIALS, remainder = quantity % ORIGINAL_PARTIALS;
        JsonArray partials = new JsonArray();
        for (int index = 0; index < rows.size(); index++) {
            JsonObject row = rows.get(index).getAsJsonObject();
            double level = number(row, "level");
            if (isLong ? level <= entry : level >= entry) throw new IllegalArgumentException("Target " + (index + 1) + " is on the wrong side of entry");
            for (int slot = 0; slot < number(row, "partialCount"); slot++) {
                JsonObject partial = partial(base, favorableTick(level, isLong), stop);
                partial.addProperty("rowIndex", index);
                partials.add(partial);
            }
        }
        int reservedCount = partials.size();
        for (int slot = reservedCount; slot < ORIGINAL_PARTIALS; slot++) {
            int index = slot - reservedCount;
            double target = index < momentumTargets.size() ? momentumTargets.get(index) : Double.NaN;
            if (!positive(target) || (isLong ? target <= entry : target >= entry)) throw new IllegalArgumentException("Missing profitable momentum target");
            partials.add(partial(base, target, stop));
        }
        for (int slot = 0; slot < remainder; slot++) partials.get((reservedCount + slot) % ORIGINAL_PARTIALS).getAsJsonObject().addProperty("quantity", base + 1);
        return partials;
    }

    private static JsonObject partial(long quantity, double target, double stop) {
        JsonObject partial = new JsonObject();
        partial.addProperty("quantity", quantity);
        partial.addProperty("target", target);
        partial.addProperty("stop", stop);
        return partial;
    }

    public static JsonArray creditOriginalFills(JsonArray rows, JsonArray partials, double entry, boolean isLong, JsonArray fills) {
        JsonArray credits = new JsonArray();
        List<JsonObject> hardestFirst = new ArrayList<>();
        for (int index = 0; index < rows.size(); index++) {
            long required = 0;
            for (JsonElement item : partials) {
                JsonObject partial = item.getAsJsonObject();
                if (number(partial, "rowIndex") == index) required += partial.get("quantity").getAsLong();
            }
            JsonObject row = new JsonObject();
            row.addProperty("rowIndex", index);
            row.addProperty("threshold", completionPrice(entry, number(rows.get(index).getAsJsonObject(), "level"), isLong));
            row.addProperty("required", required);
            row.addProperty("credited", 0);
            credits.add(row);
            hardestFirst.add(row);
        }
        hardestFirst.sort(Comparator.<JsonObject>comparingDouble(row -> (isLong ? -1 : 1) * number(row, "threshold"))
                .thenComparingDouble(row -> number(row, "rowIndex")));
        Set<String> seen = new HashSet<>();
        for (JsonElement item : fills) {
            JsonObject fill = item.getAsJsonObject();
            if (!fill.has("lot") || !fill.get("lot").getAsString().equals("original") || !fill.has("executionId")) continue;
            String id = fill.get("executionId").getAsString();
            double price = number(fill, "price"), quantity = number(fill, "quantity");
            if (id.isEmpty() || !positive(price) || !positive(quantity) || quantity > 9007199254740991L
                    || quantity != Math.floor(quantity) || !seen.add(id)) continue;
            long remaining = (long) quantity;
            for (JsonObject row : hardestFirst) {
                if (isLong ? price < number(row, "threshold") : price > number(row, "threshold")) continue;
                long alreadyCredited = row.get("credited").getAsLong();
                long applied = Math.min(remaining, row.get("required").getAsLong() - alreadyCredited);
                row.addProperty("credited", alreadyCredited + applied);
                remaining -= applied;
                if (remaining == 0) break;
            }
        }
        for (JsonObject row : hardestFirst) row.addProperty("remaining", row.get("required").getAsLong() - row.get("credited").getAsLong());
        return credits;
    }

    public enum Action { MOVE_TARGET, MOVE_STOP, TAKE_PROFIT }

    public static boolean priceAllowed(double originalTarget, double currentPrice, double proposedPrice, double threshold, boolean isLong, Action action) {
        if (!positive(proposedPrice)) return false;
        int direction = isLong ? 1 : -1;
        if (action == Action.TAKE_PROFIT) return direction * (proposedPrice - threshold) >= 0;
        if (action == Action.MOVE_TARGET) return direction * (proposedPrice - currentPrice) >= 0;
        return direction * (proposedPrice - originalTarget) > 0 && direction * (proposedPrice - currentPrice) > 0;
    }

    /** Select stable pair IDs from a single broker snapshot. */
    public static JsonObject selectBatch(JsonArray candidates, boolean half) {
        JsonArray eligible = new JsonArray(), blocked = new JsonArray();
        for (JsonElement item : candidates) {
            JsonObject pair = item.getAsJsonObject();
            boolean allowed = !pair.has("reservedChange") || priceAllowed(pair.getAsJsonObject("reservedChange"));
            (allowed ? eligible : blocked).add(pair.get("pairId"));
        }
        JsonArray selected = new JsonArray();
        int count = half ? (eligible.size() + 1) / 2 : eligible.size();
        for (int index = 0; index < count; index++) selected.add(eligible.get(index));
        JsonObject selection = new JsonObject();
        selection.add("selected", selected);
        selection.add("blocked", blocked);
        return selection;
    }

    public static boolean priceAllowed(JsonObject change) {
        Action action;
        switch (change.get("action").getAsString()) {
            case "moveTarget": action = Action.MOVE_TARGET; break;
            case "moveStop": action = Action.MOVE_STOP; break;
            case "takeProfit": action = Action.TAKE_PROFIT; break;
            default: throw new IllegalArgumentException("Unknown target action");
        }
        return priceAllowed(number(change, "originalTarget"), number(change, "currentPrice"), number(change, "proposedPrice"),
                number(change, "threshold"), change.get("isLong").getAsBoolean(), action);
    }
}
