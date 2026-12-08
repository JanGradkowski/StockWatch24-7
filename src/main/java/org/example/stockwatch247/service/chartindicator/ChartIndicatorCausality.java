package org.example.stockwatch247.service.chartindicator;

import java.util.Map;
import java.util.Set;

/**
 * Which indicator configurations a candle replay may reveal bar by bar (plan §8, R1).
 *
 * <p>A configuration is causal only if its type is on {@link #PREFIX_STABLE} and it draws every value at its own bar.
 * {@code ChartIndicatorCausalityTest} proves each listed type: computed on the history up to any bar, its points,
 * markers and tones at that bar and before equal the ones computed on the whole history. Everything else is
 * non-causal until that test proves otherwise, including Williams Fractals and Pivots HL, which confirm a turn only
 * after later bars, and indicators that draw shapes or depend on the visible range.</p>
 *
 * <p>The replay recalculates a non-causal configuration as of the replay day instead (at most every 2 s), which is
 * always correct, only less frequent.</p>
 */
public final class ChartIndicatorCausality {
    /**
     * Types whose values at a bar depend only on that bar and earlier ones, as proven by the prefix test. Add a type
     * only together with a passing test run; the test reports every type that passes but is not listed.
     */
    public static final Set<String> PREFIX_STABLE = Set.of(
            "ACCELERATOR_OSCILLATOR", "ACCUMULATION_DISTRIBUTION", "ADX_DMI", "ALLIGATOR", "ALMA", "ANCHORED_VWAP", "AROON",
            "AROON_OSCILLATOR", "ATR", "AWESOME_OSCILLATOR", "BALANCE_OF_POWER", "BBTREND", "BOLLINGER", "BOLLINGER_BANDWIDTH",
            "BOLLINGER_PERCENT_B", "BULL_BEAR_POWER", "CCI", "CHAIKIN_MONEY_FLOW", "CHAIKIN_OSCILLATOR", "CHANDELIER_EXIT",
            "CHANDE_KROLL_STOP", "CHOPPINESS", "CHOP_ZONE", "CMO", "CONNORS_RSI", "COPPOCK", "CORRELATION_COEFFICIENT", "DEMA",
            "DONCHIAN", "EASE_OF_MOVEMENT", "ELDER_FORCE_INDEX", "EMA", "ENVELOPES", "FIFTY_TWO_WEEK_HIGH_LOW",
            "FISHER_TRANSFORM", "FORMULA", "FORMULA_OVERLAY", "GUPPY", "HISTORICAL_VOLATILITY", "HMA", "KAMA",
            "KDE_VOLUME_PROFILE", "KELTNER", "KLINGER_OSCILLATOR", "KST", "LINEAR_REGRESSION", "LINEAR_REGRESSION_SLOPE",
            "LSMA", "MACD", "MASS_INDEX", "MA_CHANNEL", "MA_CROSS", "MA_RIBBON", "MCGINLEY", "MEDIAN", "MFI", "MOMENTUM",
            "NEGATIVE_VOLUME_INDEX", "OBV", "PARABOLIC_SAR", "POSITIVE_VOLUME_INDEX", "PRICE_OSCILLATOR", "PRICE_VOLUME_TREND",
            "RATIO", "RCI", "RELATIVE_VOLATILITY_INDEX", "RELATIVE_VOLUME", "ROC", "RSI", "RVI", "SCHAFF_TREND_CYCLE", "SMA",
            "SMI", "SMI_ERGODIC", "SMMA", "SPREAD", "SQUEEZE_MOMENTUM", "STANDARD_DEVIATION", "STANDARD_ERROR_BANDS",
            "STOCHASTIC", "STOCHASTIC_RSI", "SUPERTREND", "SUPPORT_RESISTANCE", "TEMA", "TMA", "TREND", "TRIX", "TSI",
            "ULCER_INDEX", "ULTIMATE_OSCILLATOR", "VIDYA", "VOLATILITY_STOP", "VOLUME_MA", "VOLUME_OSCILLATOR",
            "VOLUME_PROFILE", "VORTEX", "VWAP", "VWAP_PERIODIC", "VWMA", "WILLIAMS_R", "WMA", "WOODIES_CCI", "ZLEMA",
            "Z_SCORE");

    private ChartIndicatorCausality() {
    }

    /**
     * Whether one computed configuration is causal by itself: an allowlisted type without shapes, without a
     * dependence on the visible range, and with every output drawn at its own bar ({@code shifts} all zero; a forward
     * offset is causal too, but its points beyond the newest bar cannot be revealed one bar at a time). A
     * configuration that reads another indicator is causal only if that one is as well; the caller checks that.
     */
    public static boolean causal(IndicatorDefinition definition, Map<String, Integer> shifts) {
        return definition != null && PREFIX_STABLE.contains(definition.type())
                && !definition.shapes() && !definition.visibleRangeDependent()
                && (shifts == null || shifts.values().stream().allMatch(shift -> shift == null || shift == 0));
    }
}
