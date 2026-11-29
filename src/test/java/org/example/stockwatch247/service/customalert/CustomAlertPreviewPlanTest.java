package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.service.ExitPlan;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The builder preview's trade plan: levels at the latest close and the replay in counts, never in R. */
class CustomAlertPreviewPlanTest {
    private static Candle candle(int day, double open, double high, double low, double close) {
        return new Candle("TEST", "1d", 1_700_000_000L + day * 86_400L, open, high, low, close, 1_000L);
    }

    @Test
    void countsEnteredQualifiedAndNotEnteredTriggersAndGivesTheLatestLevels() {
        List<Candle> candles = new ArrayList<>();
        for (int i = 0; i < 40; i++) candles.add(candle(i, 99, 100, 98, 100));
        // Trigger at 30, entered at 31's open; trigger at 34, the next open gaps below the stop; trigger at 39 is the latest.
        candles.set(31, candle(31, 100.5, 101, 99.5, 100));
        candles.set(35, candle(35, 90, 91, 89, 90));
        ExitPlan plan = new ExitPlan(ExitPlan.Side.LONG, new ExitPlan.AtrStop(2), new ExitPlan.TimeExit());

        var preview = CustomAlertPreview.planPreview(plan, candles, List.of(30, 34, 39), TimeInterval.DAILY, 3);

        assertThat(preview.triggers()).isEqualTo(3);
        assertThat(preview.entered()).isEqualTo(1);
        assertThat(preview.qualified()).isEqualTo(1);
        assertThat(preview.notEntered()).isEqualTo(1);
        assertThat(preview.waiting()).isEqualTo(1);
        assertThat(preview.stop()).isNotNull();
        assertThat(preview.target()).isNull();
        assertThat(preview.check()).isEqualTo("QUALIFIED");
        assertThat(preview.unavailable()).isNull();
    }

    @Test
    void noPlanMeansNoPlanPreview() {
        assertThat(CustomAlertPreview.planPreview(null, List.of(candle(0, 1, 1, 1, 1)), List.of(), TimeInterval.DAILY, 3)).isNull();
    }

    @Test
    void aStockWithoutVolatilityHistorySaysWhyThereIsNoTrade() {
        List<Candle> candles = new ArrayList<>();
        for (int i = 0; i < 5; i++) candles.add(candle(i, 99, 100, 98, 100));
        var preview = CustomAlertPreview.planPreview(new ExitPlan(ExitPlan.Side.LONG, new ExitPlan.AtrStop(2), new ExitPlan.TimeExit()),
                candles, List.of(), TimeInterval.DAILY, 3);
        assertThat(preview.unavailable()).isEqualTo("NO_ATR_HISTORY");
        assertThat(preview.stop()).isNull();
    }
}
