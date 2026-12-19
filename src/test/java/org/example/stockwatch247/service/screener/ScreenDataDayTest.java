package org.example.stockwatch247.service.screener;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class ScreenDataDayTest {
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 14);
    private static final LocalDate FRIDAY = LocalDate.of(2026, 12, 11);
    private static final LocalDate THURSDAY = LocalDate.of(2026, 12, 10);

    private static long start(LocalDate day) {
        return day.atStartOfDay(ZoneOffset.UTC).toEpochSecond();
    }

    @Test
    void aPatternRuleReadsTheNewestDayOfTheList() {
        // 40 % of the list is on Monday, 60 % three sessions behind.
        List<LocalDate> newest = List.of(MONDAY, MONDAY, THURSDAY, THURSDAY, THURSDAY);

        assertThat(ScreenDataDay.forWatchlist(newest, true, Optional.empty())).contains(MONDAY);
    }

    @Test
    void aValueRuleReadsTheNewestDayHalfTheListHasReached() {
        assertThat(ScreenDataDay.forWatchlist(List.of(MONDAY, MONDAY, THURSDAY, THURSDAY, THURSDAY), false, Optional.empty()))
                .contains(THURSDAY);
        assertThat(ScreenDataDay.forWatchlist(List.of(MONDAY, MONDAY, MONDAY, FRIDAY, THURSDAY), false, Optional.empty()))
                .contains(MONDAY);
        assertThat(ScreenDataDay.forWatchlist(List.of(MONDAY, MONDAY, FRIDAY, THURSDAY), false, Optional.empty()))
                .contains(MONDAY);
    }

    @Test
    void aValueRuleReadsAReadyIndexDayWhenThereIsOne() {
        assertThat(ScreenDataDay.forWatchlist(List.of(MONDAY, MONDAY), false, Optional.of(FRIDAY))).contains(FRIDAY);
        assertThat(ScreenDataDay.forWatchlist(List.of(MONDAY, MONDAY), true, Optional.of(FRIDAY))).contains(MONDAY);
    }

    @Test
    void anEmptyListHasNoDay() {
        assertThat(ScreenDataDay.forWatchlist(Collections.emptyList(), false, Optional.empty())).isEmpty();
    }

    @Test
    void freshMeansTheScreenDayItselfWithNoMissedSessionTolerated() {
        assertThat(ScreenDataDay.fresh(start(MONDAY), MONDAY)).isTrue();
        // One missed session is stale for a screen (CandleFreshness.isStale would let it pass).
        assertThat(ScreenDataDay.fresh(start(FRIDAY), MONDAY)).isFalse();
        assertThat(ScreenDataDay.fresh(null, MONDAY)).isFalse();
    }

    @Test
    void newerDataIsAfterTheScreenDay() {
        assertThat(ScreenDataDay.newer(start(MONDAY), FRIDAY)).isTrue();
        assertThat(ScreenDataDay.newer(start(FRIDAY), FRIDAY)).isFalse();
    }

    @Test
    void theCutIsWhereTheNextSessionBegins() {
        assertThat(ScreenDataDay.cutoff(FRIDAY)).isGreaterThan(start(FRIDAY));
        assertThat(ScreenDataDay.cutoff(FRIDAY)).isLessThanOrEqualTo(start(MONDAY));
    }
}
