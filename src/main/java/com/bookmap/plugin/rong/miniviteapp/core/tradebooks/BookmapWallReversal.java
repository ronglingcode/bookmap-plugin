package com.bookmap.plugin.rong.miniviteapp.core.tradebooks;

import com.bookmap.plugin.rong.miniviteapp.models.Models;
import com.bookmap.plugin.rong.miniviteapp.core.configuration.EntryAreas;
import com.google.gson.JsonObject;
import java.util.Map;

public final class BookmapWallReversal {
    private BookmapWallReversal() { }
    private static final Map<String, Boolean> SIDES = Map.of(
        "GapGiveAndGoBookmapReversal", true, "GapDownAndGoUpBookmapReversal", true,
        "RangeBoundBidReversal", true, "RangeBoundOfferReversal", false,
        "GapAndCrapOfferStepDownReappear", false, "GapAndCrapBreakdownBidSwingLow", false,
        "GapDownAndGoDownOfferStepDownReappear", false, "GapDownAndGoDownBreakdownBidSwingLow", false);
    public static boolean supports(String id) { return SIDES.containsKey(id); }
    public static boolean side(String id) {
        Models.require(supports(id), "unsupported entry tradebook"); return SIDES.get(id);
    }
    public static void checkEntryPrice(JsonObject definition, double price, boolean isLong) {
        EntryAreas.check(definition, "entryAreas", price, isLong);
    }
}
