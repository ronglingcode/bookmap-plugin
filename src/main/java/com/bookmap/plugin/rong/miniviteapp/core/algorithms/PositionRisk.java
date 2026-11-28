package com.bookmap.plugin.rong.miniviteapp.core.algorithms;

import com.bookmap.plugin.rong.miniviteapp.models.Models;
import com.bookmap.plugin.rong.miniviteapp.models.Models.Snapshot;
import com.google.gson.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import static com.bookmap.plugin.rong.miniviteapp.models.DomainJson.*;

/** Remaining loss relative to average entry, never crediting protected profits against other shares. */
public final class PositionRisk {
    private PositionRisk() { }

    private static final class Stop {
        final String id;
        final double price, quantity;
        Stop(String id, double price, double quantity) {
            this.id = id; this.price = price; this.quantity = quantity;
        }
    }

    public static double perShare(boolean isLong, double average, double stop) {
        return Math.max(0, isLong ? average - stop : stop - average);
    }

    /** Pending openings need a valid loss-side stop; invalid input is unknown, never free risk. */
    public static double pendingRisk(boolean isLong, double price, double stop, double quantity) {
        if (quantity == 0) return 0;
        if (!Models.positive(price) || !Models.positive(stop) || !Models.positive(quantity)) return Double.NaN;
        double perShare = perShare(isLong, price, stop);
        return perShare > 0 ? perShare * quantity : Double.NaN;
    }

    public static double calculate(double net, double average, JsonArray pairs, double low, double high) {
        List<Stop> stops = new ArrayList<>();
        for (JsonElement item : pairs) {
            JsonObject stop = object(item.getAsJsonObject(), "STOP");
            // Older snapshots omitted side; an explicitly wrong-side order offers no protection.
            if (stop.has("isBuy") && bool(stop, "isBuy") != (net < 0)) continue;
            stops.add(new Stop(string(stop, "orderID"), number(stop, "price"), number(stop, "quantity")));
        }
        return calculate(net, average, stops, low, high);
    }

    public static double calculate(Snapshot state) {
        List<Stop> stops = new ArrayList<>();
        for (var pair : state.pairs) if (pair.stop != null && (!pair.stop.hasSide || pair.stop.isBuy == (state.netQuantity < 0)))
            stops.add(new Stop(pair.stop.id, pair.stop.price, pair.stop.quantity));
        return calculate(state.netQuantity, state.averagePrice, stops,
                number(state.entryContext, "lowOfDay"), number(state.entryContext, "highOfDay"));
    }

    private static double calculate(double net, double average, List<Stop> stops, double low, double high) {
        if (!Double.isFinite(net)) return Double.NaN;
        if (net == 0) return 0;
        if (!Models.positive(average)) return Double.NaN;
        stops.removeIf(stop -> !Models.positive(stop.price) || !Models.positive(stop.quantity));
        // Excess/stale coverage must not make the result depend on target sorting.
        stops.sort(Comparator.comparingDouble((Stop stop) -> perShare(net > 0, average, stop.price)).reversed());
        Set<String> seen = new HashSet<>();
        double remaining = Math.abs(net), dollars = 0;
        for (Stop stop : stops) {
            if (!stop.id.isEmpty() && !seen.add(stop.id)) continue;
            double quantity = Math.min(remaining, stop.quantity);
            dollars += perShare(net > 0, average, stop.price) * quantity;
            remaining -= quantity;
            if (remaining == 0) return dollars;
        }
        double fallback = net > 0 ? low : high;
        // Unknown coverage risk must not silently become zero in either display or sizing.
        if (!Models.positive(fallback)) return Double.NaN;
        double fallbackRisk = perShare(net > 0, average, fallback);
        if (fallbackRisk == 0) return Double.NaN; // Uncovered shares have no profit-protecting stop.
        return dollars + fallbackRisk * remaining;
    }

    /** Risk is a nonnegative magnitude; position direction belongs in the Side column. */
    public static String formatR(double multiple) {
        if (!Double.isFinite(multiple) || multiple < 0) return "n/a";
        if (multiple > 0 && multiple < 0.005) return "<0.01R";
        return BigDecimal.valueOf(multiple).setScale(2, RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString() + "R";
    }
}
