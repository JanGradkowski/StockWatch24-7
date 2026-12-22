package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.enums.ElliottSignalStage;
import org.example.stockwatch247.service.customalert.CustomAlertDefinition.PatternCondition;
import org.example.stockwatch247.service.customalert.CustomAlertEvaluator.PatternHit;

import java.util.List;
import java.util.Set;

/**
 * Elliott waves that have started and not ended yet (docs/custom-alert-condition-intervals-plan.md).
 *
 * <p>The detector finds wave <em>ends</em> only. Wave III runs from the end of wave II until its own end, so it is under
 * way on a candle when the end of wave II is known by then, no later wave end of the same direction has finished it, and
 * no candle since has closed beyond the point it started from (a close below wave II's low says a bullish wave III never
 * was one). Waves IV and V and the correction after wave V read the same way.</p>
 */
final class ElliottWaveUnderWay {
    /** The waves that can be watched while they run, named by the end each has not reached. Wave II's start is never detected. */
    static final Set<String> WAVES = Set.of("WAVE_III_END", "WAVE_IV_END", "WAVE_V_END", "CORRECTION_END");

    private ElliottWaveUnderWay() { }

    /** A wave under way: the end of the wave before it, and the wave itself by the end it has not reached. */
    record Wave(PatternHit start, String wave) { }

    /**
     * The wave the condition asks for that is under way on candle {@code index}, or null. It must have started (the turning
     * point itself, a few candles before it was confirmed) inside the condition's window; of several, the latest one counts.
     */
    static Wave find(PatternCondition condition, List<PatternHit> hits, List<Candle> candles, int index) {
        long from = candles.get(Math.max(0, index - condition.window().span() + 1)).getTimestamp();
        long now = candles.get(index).getTimestamp();
        Wave best = null;
        for (PatternHit hit : hits) {
            String wave = after(hit.type());
            if (wave == null || hit.anchorAt() < from || hit.availableAt() > now || hit.knownAt() > now) continue;
            if (!condition.patterns().isEmpty() && !condition.patterns().contains(wave)) continue;
            if (!"ANY".equals(condition.direction()) && hit.bullish() != "BULLISH".equals(condition.direction())) continue;
            if (condition.minScore() != null && hit.score() < condition.minScore()) continue;
            if (best != null && (hit.anchorAt() < best.start().anchorAt()
                    || hit.anchorAt() == best.start().anchorAt() && hit.score() <= best.start().score())) continue;
            if (ended(hit, wave, hits, now) || broken(hit, wave, candles, index)) continue;
            best = new Wave(hit, wave);
        }
        return best;
    }

    /** The wave that starts where {@code stage} ends; null after a correction, where a new cycle's first wave is not detected. */
    private static String after(String stage) {
        return switch (stage) {
            case "WAVE_II_END" -> "WAVE_III_END";
            case "WAVE_III_END" -> "WAVE_IV_END";
            case "WAVE_IV_END" -> "WAVE_V_END";
            case "WAVE_V_END" -> "CORRECTION_END";
            default -> null;
        };
    }

    /** A later turn of the same direction, known by {@code now}, that ends the wave or one after it. */
    private static boolean ended(PatternHit start, String wave, List<PatternHit> hits, long now) {
        int order = ElliottSignalStage.valueOf(wave).progressionOrder();
        for (PatternHit hit : hits) {
            if (hit.bullish() != start.bullish() || hit.anchorAt() <= start.anchorAt()
                    || hit.availableAt() > now || hit.knownAt() > now) continue;
            // The end of a correction belongs to the cycle before: it says nothing about waves III to V of this one.
            if ("CORRECTION_END".equals(hit.type()) ? "CORRECTION_END".equals(wave)
                    : ElliottSignalStage.valueOf(hit.type()).progressionOrder() >= order) return true;
        }
        return false;
    }

    /** Whether some candle after the turn closed beyond it, against the wave that should have started there. */
    private static boolean broken(PatternHit start, String wave, List<Candle> candles, int index) {
        if (!Double.isFinite(start.price())) return false;
        // Waves III and V move with the cycle, wave IV and the correction against it.
        boolean rising = start.bullish() == ("WAVE_III_END".equals(wave) || "WAVE_V_END".equals(wave));
        for (int at = index; at >= 0 && candles.get(at).getTimestamp() > start.anchorAt(); at--) {
            Double close = candles.get(at).getClosePrice();
            if (close != null && Double.isFinite(close) && (rising ? close < start.price() : close > start.price())) return true;
        }
        return false;
    }
}
