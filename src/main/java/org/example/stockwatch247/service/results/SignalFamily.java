package org.example.stockwatch247.service.results;

import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.ElliottSignalStage;
import org.example.stockwatch247.model.enums.HarmonicPatternType;

import java.util.Locale;

/** The pattern families whose signals have a trade plan, in the order the page shows them. */
public enum SignalFamily {
    CANDLESTICK("candlestick"), ELLIOTT("elliott"), HARMONIC("harmonic");

    private final String key;

    SignalFamily(String key) { this.key = key; }

    /** The name used in addresses and message keys. */
    public String key() { return key; }

    /** True for one of the family's patterns: a candle pattern, a harmonic formation or an Elliott stage. */
    public boolean has(String pattern) {
        return switch (this) {
            case CANDLESTICK -> named(CandlePattern.values(), pattern) && !pattern.startsWith("ELLIOTT_") && !pattern.startsWith("HARMONIC_");
            case ELLIOTT -> named(ElliottSignalStage.values(), pattern);
            case HARMONIC -> named(HarmonicPatternType.values(), pattern);
        };
    }

    private static boolean named(Enum<?>[] values, String name) {
        for (Enum<?> value : values) if (value.name().equals(name)) return true;
        return false;
    }

    public static SignalFamily of(String key) {
        if (key == null) return null;
        String wanted = key.trim().toLowerCase(Locale.ROOT);
        for (SignalFamily family : values()) if (family.key.equals(wanted)) return family;
        return null;
    }
}
