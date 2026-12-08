package org.example.stockwatch247.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SecurityInputValidatorTest {

    @Test
    void normalizesSafeMarketInputs() {
        assertEquals("SAP.DE", SecurityInputValidator.requireMarketSymbol(" sap.de "));
        assertEquals("^GSPC", SecurityInputValidator.requireMarketSymbol("spx"));
        assertEquals("^GSPC", SecurityInputValidator.requireMarketSymbol(" ^gspc "));
        assertEquals("^GSPC", SecurityInputValidator.requireSearchQuery(" ^GSPC "));
        assertEquals("XWAR", SecurityInputValidator.requireOptionalMicCode(" xwar "));
        assertEquals("jan@example.com", SecurityInputValidator.requireEmail(" Jan@Example.com "));
        assertEquals("1wk", SecurityInputValidator.requireInterval("1wk"));
        assertEquals("#3B82F6", SecurityInputValidator.requireHexColor(" #3b82f6 "));
    }

    @Test
    void rejectsScriptSqlAndUnsupportedIntervalInputs() {
        assertThrows(IllegalArgumentException.class,
                () -> SecurityInputValidator.requireMarketSymbol("<script>alert(1)</script>"));
        assertThrows(IllegalArgumentException.class,
                () -> SecurityInputValidator.requireMarketSymbol("AAPL'; DROP TABLE users;--"));
        assertThrows(IllegalArgumentException.class,
                () -> SecurityInputValidator.requireSearchQuery("<img src=x onerror=alert(1)>"));
        assertThrows(IllegalArgumentException.class,
                () -> SecurityInputValidator.requireInterval("../../../etc/passwd"));
        assertThrows(IllegalArgumentException.class,
                () -> SecurityInputValidator.requireOptionalMicCode("XWAR<script>"));
        assertThrows(IllegalArgumentException.class,
                () -> SecurityInputValidator.requireHexColor("red; background: url(javascript:alert(1))"));
        assertThrows(IllegalArgumentException.class,
                () -> SecurityInputValidator.requireHexColor("#12345"));
    }

    @Test
    void newChartInputsAcceptOnlyDailyWeeklyAndMonthlyIntervals() {
        assertEquals("1d", SecurityInputValidator.requireChartInterval("1d"));
        assertEquals("1wk", SecurityInputValidator.requireChartInterval("1wk"));
        assertEquals("1mo", SecurityInputValidator.requireChartInterval("1mo"));
        // The data layer knows intraday intervals; the chart's new inputs do not (plan R19).
        for (String rejected : new String[]{"15min", "60min", "1min", "1D", " 1d", "", null, "1wk;drop"}) {
            assertThrows(IllegalArgumentException.class, () -> SecurityInputValidator.requireChartInterval(rejected),
                    String.valueOf(rejected));
        }
        assertEquals("Daily, weekly or monthly candles only.",
                assertThrows(IllegalArgumentException.class, () -> SecurityInputValidator.requireChartInterval("15min")).getMessage());
    }

    @Test
    void replayDatesAreStrictIsoCalendarDates() {
        assertEquals(java.time.LocalDate.of(2024, 2, 29), SecurityInputValidator.requireAsOfDate(" 2024-02-29 "));
        assertEquals(null, SecurityInputValidator.requireOptionalAsOfDate(null));
        assertEquals(null, SecurityInputValidator.requireOptionalAsOfDate(" "));
        assertEquals(java.time.LocalDate.of(2023, 12, 31), SecurityInputValidator.requireOptionalAsOfDate("2023-12-31"));
        for (String rejected : new String[]{"2023-02-29", "2024-13-01", "2024-1-5", "20240105", "2024-01-05T00:00",
                "1700000000", "+2024-01-05", "1899-12-31", "2200-01-02", "2024-01-05'--", "", null}) {
            assertThrows(IllegalArgumentException.class, () -> SecurityInputValidator.requireAsOfDate(rejected),
                    String.valueOf(rejected));
        }
        assertEquals("Invalid replay date.",
                assertThrows(IllegalArgumentException.class, () -> SecurityInputValidator.requireAsOfDate("2024-02-30")).getMessage());
    }

    @Test
    void enforcesBcryptPasswordBoundary() {
        assertThrows(IllegalArgumentException.class,
                () -> SecurityInputValidator.requirePassword("short"));
        assertThrows(IllegalArgumentException.class,
                () -> SecurityInputValidator.requirePassword("é".repeat(37)));
        assertEquals("correct horse battery staple",
                SecurityInputValidator.requirePassword("correct horse battery staple"));
    }
}
