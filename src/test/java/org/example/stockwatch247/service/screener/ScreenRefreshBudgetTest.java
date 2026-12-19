package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.service.MarketDataProviderRequestBudget;
import org.example.stockwatch247.service.MarketDataProviderRequestBudget.DailyUse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The nightly refresh's credits (plan §2.4): a reserve for checks, measured from last week or set. */
class ScreenRefreshBudgetTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 16);
    private final MarketDataProviderRequestBudget requests = mock(MarketDataProviderRequestBudget.class);

    @BeforeEach
    void limits() {
        when(requests.today()).thenReturn(TODAY);
        when(requests.dailyLimit()).thenReturn(760);
        when(requests.screenerDailyLimit()).thenReturn(760);
        when(requests.dailyUse(8)).thenReturn(List.of(
                new DailyUse("TWELVE_DATA", TODAY, 100),
                new DailyUse("TWELVE_DATA_SCREENER", TODAY, 20),
                new DailyUse("TWELVE_DATA_INTERACTIVE", TODAY, 60),
                new DailyUse("TWELVE_DATA", TODAY.minusDays(1), 400),
                new DailyUse("TWELVE_DATA_SCREENER", TODAY.minusDays(1), 100),
                new DailyUse("TWELVE_DATA", TODAY.minusDays(2), 350)));
    }

    @Test
    void reserveIsTheBusiestDayBesidesTheScreenerPlusTenPercent() {
        ScreenRefreshBudget.Allowance allowance = new ScreenRefreshBudget(requests, "").measure();

        // Busiest other day: 350 (the day before used 400, 100 of them the screener's). Today's 100 already include
        // the screener's 20.
        assertThat(allowance.reserve()).isEqualTo(385);
        assertThat(allowance.measured()).isTrue();
        assertThat(allowance.usedToday()).isEqualTo(100);
        assertThat(allowance.screenerUsedToday()).isEqualTo(20);
        assertThat(allowance.headroom()).isEqualTo(760 - 100 - 385);
        assertThat(allowance.allowed()).isEqualTo(275);
    }

    @Test
    void aSetReserveReplacesTheMeasurementAndNothingIsAllowedBeyondTheHeadroom() {
        assertThat(new ScreenRefreshBudget(requests, " 600 ").measure()).satisfies(allowance -> {
            assertThat(allowance.measured()).isFalse();
            assertThat(allowance.reserve()).isEqualTo(600);
            assertThat(allowance.allowed()).isEqualTo(60);
        });
        assertThat(new ScreenRefreshBudget(requests, "700").measure().allowed()).isZero();
    }

    @Test
    void theScreenersOwnDailyLimitCapsTheAllowance() {
        when(requests.screenerDailyLimit()).thenReturn(50);

        assertThat(new ScreenRefreshBudget(requests, "0").measure().allowed()).isEqualTo(30);
    }
}
