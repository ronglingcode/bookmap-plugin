package com.bookmap.plugin.rong;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AccountRiskDisplayTest {
    private String label(double net, double percent, String text) {
        return ActionLogWindow.formatRiskR(new AccountPositionDefinition("XP", net, 17.04, percent, text));
    }

    @Test void zeroAndMissingRiskAreExplicitForNativeAndLegacyPayloads() {
        assertEquals("0R", label(200, 0, "0R"));
        assertEquals("0R", label(200, 0, ""));
        assertEquals("n/a", label(200, Double.NaN, null));
        assertEquals("n/a", label(200, 0, "n/a"));
    }

    @Test void directionDoesNotChangeRiskMagnitudeOrLosePrecision() {
        assertEquals("0.43R", label(200, 43, null));
        assertEquals("0.43R", label(-200, -43, null));
        assertEquals("0.43R", label(-200, -43, "-0.43R"));
        assertEquals("0.43R", label(200, 43, "+0.43R"));
        assertEquals("10.43R", label(200, 1043, null));
        assertEquals("<0.01R", label(200, .01, null));
    }
}
