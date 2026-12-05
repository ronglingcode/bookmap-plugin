package com.bookmap.plugin.rong.miniviteapp.core.controllers;

import com.bookmap.plugin.rong.miniviteapp.models.Models;
import com.google.gson.JsonObject;

/** Flat-position slice of controllers/entryRulesChecker.ts. */
public final class EntryRulesChecker {
    private EntryRulesChecker() { }
    public static void checkEligibility(JsonObject context) {
        String startup = Models.string(context, "startupBlockReason");
        Models.require(startup.isEmpty(), "checkRule: startup eligibility: " + startup);
        String watchlist = Models.string(context, "watchlistBlockReason");
        Models.require(watchlist.isEmpty(), "checkRule: " + watchlist);
    }
    public static double checkBasicGlobalEntryRules(JsonObject context) {
        Models.require(Models.bool(context, "attendanceAllowed"), "checkRule: attendance blocks entry");
        checkEligibility(context);
        double pnl = Models.number(context, "realizedPnl"), maxLoss = Models.number(context, "dailyMaxLoss");
        Models.require(!(pnl < 0 && -pnl >= maxLoss), "checkRule: Daily max loss exceeded; realized P&L=" + pnl + ", daily max loss=" + maxLoss);
        double initialSize = Models.number(context, "liquidityScale");
        Models.require(initialSize != 0, "checkRule: post-open liquidity blocks entry; liquidity scale=" + initialSize + "; regular-session volume/dollar thresholds not met");
        double size = initialSize;
        var volumes = context.getAsJsonArray("volumes");
        if (volumes.size() >= 3) {
            int maxIndex = 0, lastClosed = volumes.size() - 2;
            for (int i = 1; i <= lastClosed; i++) if (volumes.get(i).getAsDouble() > volumes.get(maxIndex).getAsDouble()) maxIndex = i;
            int start = maxIndex + 1 <= lastClosed ? maxIndex + 1 : maxIndex;
            double max = volumes.get(start).getAsDouble();
            for (int i = start; i < volumes.size(); i++) max = Math.max(max, volumes.get(i).getAsDouble());
            if (max < 150_000) size = initialSize * 0.5;
        }
        return size;
    }
}
