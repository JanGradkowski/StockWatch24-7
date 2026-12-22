package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.i18n.AppLanguage;
import org.example.stockwatch247.i18n.ServerMessages;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Messages a custom alert can show are really translated, including those matched by general patterns. */
class CustomAlertMessagesTest {
    @Test
    void validationMessagesReadInPolish() {
        for (String message : List.of(
                "Choose 1 to 20 candles.", "Choose 1 to 60 candles.", "Choose 2 to 250 candles.", "Choose 1 to 730 days.",
                "Choose 1 to 20 people.", "Enter both levels of the range.", "Enter the value to compare with.",
                "Enter the percentage change.", "Enter a minimum score from 0 to 100.", "The alert definition is incomplete.",
                "Choose the indicator line the alert watches.", "Name the alert in 1 to 80 characters.",
                "Add at least one condition.", "AAPL is not in the watchlist Tech.",
                "This alert would track 12 more instruments, but your account has room for 3. Apply it to fewer stocks or stop following others.")) {
            String polish = ServerMessages.translate(message, AppLanguage.PL.locale());
            assertThat(polish).as(message).isNotEqualTo(message);
        }
        assertThat(ServerMessages.translate("AAPL is not in the watchlist Tech.", AppLanguage.PL.locale()))
                .isEqualTo("AAPL nie należy do listy obserwowanych Tech.");
    }

    @Test
    void emailLinesReadInPolish() {
        for (String line : List.of("Custom alert: Oversold bounce", "Interval: Daily", "Rule:", "All of these:",
                "Close price is above 105", "RSI (14) crosses below 30 at least once in the last 3 candles",
                "Bullish Elliott Wave signal detected in the last 5 candles. Patterns: Wave II end. Score at least 60.",
                "Candlestick pattern detected in the last 3 candles. Patterns: Bullish Engulfing, Hammer. Confirmed patterns only.",
                "Bullish candlestick pattern confirmed in the last 5 candles. Score at least 60.",
                "Insiders bought in the last 30 days. At least 2 people. At least $250,000 in total. Roles: officers, directors.",
                "Members of Congress sold in the last 45 days. Senate only.", "Automated outlook at least moderate buy",
                "Not: Volume makes a new 20-candle high", "MACD histogram (12, 26, 9) rises for 2 candles in a row",
                "Completed candle: 14 Oct 2026", "Close: 182.4", "Conditions met: 3 of 3", "And 14 more",
                "Earlier triggers (2): 13 Oct 2026, 12 Oct 2026",
                "Informational only, not financial advice.",
                "Custom alert: Oversold bounce for AAPL", "Custom alert: Oversold bounce for 6 stocks",
                "In this order, all within 20 candles:", "In this order, all within 25 candles, completed in the last 3 candles:",
                "- Step 1: RSI (14) is below 30 for at least 5 candles in a row", "- Step 2, within 3 candles: RSI (14) is above 30",
                "- Step 3, on the next candle: Bearish harmonic pattern detected. Score at least 60.",
                "The whole sequence needs at least 6 candles.")) {
            String polish = ServerMessages.translateLines(line, AppLanguage.PL.locale());
            assertThat(polish).as(line).isNotEqualTo(line);
        }
        assertThat(ServerMessages.translateLines("- Step 1: RSI (14) is below 30 for at least 5 candles in a row", AppLanguage.PL.locale()))
                .isEqualTo("- Krok 1: RSI (14) poniżej 30 na każdej z co najmniej 5 kolejnych świec");
        assertThat(ServerMessages.translateLines("- Step 2, within 3 candles: Bullish candlestick pattern confirmed.", AppLanguage.PL.locale()))
                .isEqualTo("- Krok 2, w ciągu 3 świec: Wzrostowa formacja świecowa potwierdzona.");
    }

    @Test
    void divergenceRulesAndTriggerLinesReadInPolish() {
        var pl = AppLanguage.PL.locale();
        assertThat(ServerMessages.translateLines("- Bullish RSI (14) divergence. Kinds: regular. Lows between 5 and 60 candles apart. "
                + "First low at or below RSI 30. Confirmed by the turn within 10 candles.", pl))
                .isEqualTo("- Dywergencja wzrostowa RSI (14). Rodzaje: klasyczna. Dołki w odstępie od 5 do 60 świec. "
                        + "Pierwszy dołek przy RSI 30 lub niżej. Potwierdzona zwrotem w ciągu 10 świec.");
        assertThat(ServerMessages.translateLines("- Not: RSI (9) divergence, bullish or bearish, in the last 5 candles. "
                + "Kinds: regular, hidden, exaggerated. Lows or highs between 3 and 120 candles apart. Swings: 4 candles on each side. "
                + "First low at or below RSI 25, first high at or above RSI 75. Without confirmation.", pl))
                .isEqualTo("- Nie: Dywergencja RSI (9), wzrostowa lub spadkowa, w ostatnich 5 świecach. "
                        + "Rodzaje: klasyczna, ukryta, przesadzona. Dołki lub szczyty w odstępie od 3 do 120 świec. Punkty zwrotne wyznaczane z 4 świec po każdej stronie. "
                        + "Pierwszy dołek przy RSI 25 lub niżej, pierwszy szczyt przy RSI 75 lub wyżej. Bez potwierdzenia.");
        for (String line : List.of("- Step 1: Bearish RSI (14) divergence. Kinds: hidden. Highs between 5 and 60 candles apart. "
                        + "First high at or above RSI 70. Confirmed by a breakout within 10 candles.",
                "- Bearish RSI (14) divergence in the last 3 candles. Kinds: exaggerated. Highs between 5 and 60 candles apart. Without confirmation.",
                "- Bullish RSI (14) divergence in the last 3 candles. Kinds: regular. Lows between 5 and 60 candles apart. Without confirmation.",
                "A divergence is read from the RSI.", "Choose at least one kind of divergence.",
                "Choose regular, hidden or exaggerated divergences.", "The shortest distance between the lows must be below the longest.",
                "Choose at most 120 candles between the two lows.", "Choose at least 2 candles between the two lows.",
                "Choose a swing of 2 to 10 candles.", "Choose how the divergence is confirmed.", "Choose 1 to 30 candles for the confirmation.",
                "A divergence reads the RSI of the same candles as its lows.", "A divergence reads the RSI line itself, not its average.",
                "A divergence step can't be reversed.")) {
            String polish = ServerMessages.translateLines(line, pl);
            assertThat(polish).as(line).isNotEqualTo(line).doesNotContain("divergence").doesNotContain("candles");
        }
        assertThat(ServerMessages.translateLines("""
                Bearish hidden divergence
                Highs: 182.5 on 3 Mar 2026, then 179.25 on 2 Apr 2026
                RSI: 71.2, then 74.8
                Confirmed on 7 Apr 2026: close below 175.1""", pl)).isEqualTo("""
                Dywergencja spadkowa ukryta
                Szczyty: 182,5 (3 mar 2026), potem 179,25 (2 kwi 2026)
                RSI: 71,2, potem 74,8
                Potwierdzenie 7 kwi 2026: zamknięcie poniżej 175,1""");
    }
}
