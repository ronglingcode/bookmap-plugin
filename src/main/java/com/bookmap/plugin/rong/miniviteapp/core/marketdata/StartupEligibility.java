package com.bookmap.plugin.rong.miniviteapp.core.marketdata;

import com.bookmap.plugin.rong.miniviteapp.models.Candle;
import com.google.gson.*;
import java.util.ArrayList;
import java.util.List;
import static com.bookmap.plugin.rong.miniviteapp.models.DomainJson.*;

public final class StartupEligibility {
    private StartupEligibility() { }
    /** Stock market-cap and premarket-volume eligibility filters were retired in v1.59. */
    public static String evaluate(JsonObject plan, double price, double shares, JsonObject stats, JsonArray daily) {
        return evaluate(plan, daily);
    }
    public static String evaluate(JsonObject plan, JsonArray daily) {
        if (!plan.has("rangeBoundReversalPlan")) return "";
        List<Candle> candles = new ArrayList<>(); for (JsonElement value : daily) { JsonObject c = value.getAsJsonObject(); candles.add(new Candle(string(c, "symbol"), (long) number(c, "datetime"), number(c, "open"), number(c, "high"), number(c, "low"), number(c, "close"), number(c, "volume"), number(c, "vwap"))); }
        JsonObject range = object(plan, "rangeBoundReversalPlan"); return Eligibility.validatePreviousConsolidationArea(range.has("previousConsolidationArea") ? object(range, "previousConsolidationArea") : null, candles);
    }
}
