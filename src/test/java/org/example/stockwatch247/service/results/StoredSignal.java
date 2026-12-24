package org.example.stockwatch247.service.results;

import java.time.LocalDate;

/** Builds stored signals for the tests: by default a daily candlestick buy that reached its target in two days. */
final class StoredSignal {
    static final long DAY = 86_400L;
    /** Monday, 1 January 2024. */
    static final long START = 1_704_067_200L;

    long id = 1;
    boolean deleted;
    boolean copy;
    SignalFamily family = SignalFamily.CANDLESTICK;
    String pattern = "HAMMER";
    int revision;
    boolean buy = true;
    long stock = 7;
    String symbol = "AAA";
    String interval = "DAILY";
    String version = "CANDLE_RR_V5";
    boolean qualified = true;
    String status = "CONFIRMED";
    String reason;
    Double entry = 100.0;
    Double stop = 95.0;
    Double target = 110.0;
    Double exit = 110.0;
    long start = START;
    Long end = START + 2 * DAY;
    Long limit = START + 7 * DAY;
    LocalDate recorded;

    static StoredSignal signal() { return new StoredSignal(); }

    static StoredSignal elliott(String status) {
        StoredSignal signal = new StoredSignal();
        signal.family = SignalFamily.ELLIOTT;
        signal.pattern = "WAVE_III_END";
        signal.revision = 1;
        signal.version = "ELLIOTT_FIB_RR_V4";
        signal.status = status;
        return signal;
    }

    static StoredSignal harmonic(String status) {
        StoredSignal signal = new StoredSignal();
        signal.family = SignalFamily.HARMONIC;
        signal.pattern = "BAT";
        signal.version = "HARMONIC_TRADE_V3";
        signal.status = status;
        return signal;
    }

    StoredSignal with(java.util.function.Consumer<StoredSignal> change) {
        change.accept(this);
        return this;
    }

    SignalResultsPolicy.Stored build() {
        return new SignalResultsPolicy.Stored(id, deleted, copy, family, pattern, revision, buy, stock, symbol, symbol + " Inc.", interval,
                version, qualified, status, reason, entry, stop, target, exit, start, end, limit, recorded);
    }
}
