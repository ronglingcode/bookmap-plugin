package com.bookmap.plugin.rong.miniviteapp.core.configuration;

import com.bookmap.plugin.rong.miniviteapp.models.Models;
import com.google.gson.*;

/** Manually planned, inclusive [low, high] price intervals. */
public final class EntryAreas {
    private EntryAreas() { }

    public static String validationError(JsonElement value) {
        if (value == null || !value.isJsonArray()) return "must be an array";
        int index = 0;
        for (JsonElement item : value.getAsJsonArray()) {
            String prefix = "[" + index++ + "] ";
            if (!item.isJsonObject()) return prefix + "must be an object";
            JsonObject area = item.getAsJsonObject();
            for (String key : new String[]{"low", "high"}) {
                JsonElement bound = area.get(key);
                if (bound == null || !bound.isJsonPrimitive() || !bound.getAsJsonPrimitive().isNumber()
                        || !Double.isFinite(bound.getAsDouble()))
                    return prefix + key + " must be a finite number";
            }
            if (area.get("low").getAsDouble() > area.get("high").getAsDouble())
                return prefix + "low must be <= high";
        }
        return "";
    }

    private static double low(JsonObject area) { return area.get("low").getAsDouble(); }
    private static double high(JsonObject area) { return area.get("high").getAsDouble(); }

    /** Returns false only when no manual policy was supplied (legacy behavior). */
    public static boolean check(JsonObject owner, String key, double price, boolean isLong) {
        if (!owner.has(key)) return false;
        JsonElement areas = owner.get(key);
        String error = validationError(areas), side = isLong ? "long" : "short";
        Models.require(error.isEmpty(), "invalid " + side + " entryAreas: " + error);
        boolean allowed = false;
        for (JsonElement item : areas.getAsJsonArray()) {
            JsonObject area = item.getAsJsonObject();
            if (Models.positive(price) && price >= low(area) && price <= high(area)) allowed = true;
        }
        Models.require(allowed, side + " entry price " + price + " outside configured entryAreas " + areas);
        return true;
    }

    public static String contextKey(boolean isLong) { return isLong ? "longEntryAreas" : "shortEntryAreas"; }

    /** Keep the existing one-cent order buffer within the same permitted interval. */
    public static double orderPrice(JsonObject context, boolean isLong, double entry, double buffered) {
        String key = contextKey(isLong);
        if (!check(context, key, entry, isLong)) return buffered;
        double result = entry;
        for (JsonElement item : context.getAsJsonArray(key)) {
            JsonObject area = item.getAsJsonObject();
            if (entry >= low(area) && entry <= high(area)) {
                double candidate = Math.max(low(area), Math.min(high(area), buffered));
                result = isLong ? Math.max(result, candidate) : Math.min(result, candidate);
            }
        }
        return result;
    }
}
