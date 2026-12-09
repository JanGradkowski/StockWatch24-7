package org.example.stockwatch247.service;

import org.example.stockwatch247.service.HistoricalSignalCacheService.JobStatus;
import org.example.stockwatch247.service.HistoricalSignalCacheService.ReplayJob;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The non-blocking replay entry point of the signal cache (docs/charting-multichart-replay-sharing-plan.md §4.1, N2,
 * N3): it never waits, never takes the live permits, keys results by the candles before the cutoff, and its rows go
 * after 7 days.
 */
@SpringBootTest(properties = "alerts.schedule.enabled=false")
@Transactional
class ReplayJobCacheIntegrationTest {
    private static final long CUTOFF = 1_710_374_400L; // 2024-03-14T00:00Z: the end of replay day 2024-03-13
    private static final Executor NOW = Runnable::run;

    @Autowired
    private HistoricalSignalCacheService cache;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void startsOnceAndThenAnswersTheStoredResult() {
        String symbol = symbol();
        candle(symbol, CUTOFF - 86_400);
        AtomicInteger runs = new AtomicInteger();
        Semaphore pool = new Semaphore(1);

        assertThat(cache.peek(job(symbol), Result.class).status()).isEqualTo(JobStatus.IDLE);
        assertThat(cache.start(job(symbol), Result.class, pool, NOW, () -> true, () -> result(runs)).status())
                .isEqualTo(JobStatus.STARTED);
        var done = cache.start(job(symbol), Result.class, pool, NOW, () -> true, () -> result(runs));

        assertThat(done.status()).isEqualTo(JobStatus.DONE);
        assertThat(done.result()).isEqualTo(new Result("run-1"));
        assertThat(runs).hasValue(1);
        assertThat(pool.availablePermits()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select detector_version from historical_signal_cache where symbol = ?",
                String.class, symbol)).isEqualTo("REPLAY_V1:asOf=" + CUTOFF + ":TEST_V1");
        assertThat(jdbc.queryForObject("select count(*) from historical_signal_cache_leases where cache_key like ?",
                Long.class, symbol + "|%")).isZero();
    }

    @Test
    void answersRunningWithoutWaitingWhileAnotherOwnerHoldsTheLease() {
        String symbol = symbol();
        candle(symbol, CUTOFF - 86_400);
        jdbc.update("insert into historical_signal_cache_leases values (?, ?, current_timestamp + interval '5 minutes')",
                leaseKey(symbol), UUID.randomUUID());
        AtomicInteger runs = new AtomicInteger();
        Semaphore pool = new Semaphore(1);

        long started = System.nanoTime();
        var state = cache.start(job(symbol), Result.class, pool, NOW, () -> true, () -> result(runs));

        assertThat(state.status()).isEqualTo(JobStatus.RUNNING);
        assertThat(System.nanoTime() - started).isLessThan(2_000_000_000L);
        assertThat(runs).hasValue(0);
        assertThat(pool.availablePermits()).isEqualTo(1);
        assertThat(cache.peek(job(symbol), Result.class).status()).isEqualTo(JobStatus.RUNNING);
    }

    @Test
    void neverTakesTheLiveCalculationPermits() throws Exception {
        String symbol = symbol();
        candle(symbol, CUTOFF - 86_400);
        var field = HistoricalSignalCacheService.class.getDeclaredField("computations");
        field.setAccessible(true);
        Semaphore live = (Semaphore) field.get(cache);
        int drained = live.drainPermits();
        try {
            AtomicInteger runs = new AtomicInteger();
            assertThat(cache.start(job(symbol), Result.class, new Semaphore(1), NOW, () -> true, () -> result(runs))
                    .status()).isEqualTo(JobStatus.STARTED);
            assertThat(runs).hasValue(1);
        } finally {
            live.release(drained);
        }
    }

    @Test
    void aBusyPoolOrARefusedStartRunsNothingAndKeepsNoLease() {
        String symbol = symbol();
        candle(symbol, CUTOFF - 86_400);
        AtomicInteger runs = new AtomicInteger();

        assertThat(cache.start(job(symbol), Result.class, new Semaphore(0), NOW, () -> true, () -> result(runs)).status())
                .isEqualTo(JobStatus.RUNNING);
        Semaphore pool = new Semaphore(1);
        assertThat(cache.start(job(symbol), Result.class, pool, NOW, () -> false, () -> result(runs)).status())
                .isEqualTo(JobStatus.RUNNING);

        assertThat(runs).hasValue(0);
        assertThat(pool.availablePermits()).isEqualTo(1);
        assertThat(cache.peek(job(symbol), Result.class).status()).isEqualTo(JobStatus.IDLE);
    }

    @Test
    void aFailedScanIsReportedInsteadOfStartingAgain() {
        String symbol = symbol();
        candle(symbol, CUTOFF - 86_400);
        Semaphore pool = new Semaphore(1);

        assertThat(cache.start(job(symbol), Result.class, pool, NOW, () -> true, () -> {
            throw new IllegalArgumentException("Not enough candles.");
        }).status()).isEqualTo(JobStatus.STARTED);
        var failed = cache.start(job(symbol), Result.class, pool, NOW, () -> true, () -> new Result("never"));

        assertThat(failed.status()).isEqualTo(JobStatus.FAILED);
        assertThat(failed.failure()).isEqualTo("Not enough candles.");
        assertThat(pool.availablePermits()).isEqualTo(1);
    }

    @Test
    void aWriteToALaterCandleKeepsTheResultButAnEarlierOneReplacesIt() {
        String symbol = symbol();
        candle(symbol, CUTOFF - 2 * 86_400);
        AtomicInteger runs = new AtomicInteger();
        cache.start(job(symbol), Result.class, new Semaphore(1), NOW, () -> true, () -> result(runs));

        candle(symbol, CUTOFF); // the next day, and today's live candle, are after the cutoff
        candle(symbol, CUTOFF + 86_400);
        assertThat(cache.peek(job(symbol), Result.class).status()).isEqualTo(JobStatus.DONE);

        candle(symbol, CUTOFF - 86_400);
        assertThat(cache.peek(job(symbol), Result.class).status()).isEqualTo(JobStatus.IDLE);
    }

    @Test
    void replayRowsArePurgedAfterSevenDaysAndLiveRowsAfterThirty() {
        String symbol = symbol();
        for (String version : List.of("REPLAY_V1:asOf=1:X", "LIVE_V1")) {
            jdbc.update("""
                insert into historical_signal_cache
                    (symbol, time_interval, signal_family, detector_version, settings_hash, candle_count,
                     candle_generation, inputs_fingerprint, payload, calculated_at, last_accessed_at)
                values (?, '1d', 'CANDLESTICK', ?, 'h', 0, -1, 'f', '{}'::jsonb,
                        current_timestamp - interval '8 days', current_timestamp - interval '8 days')
                """, symbol, version);
        }

        cache.removeStaleProfiles();

        assertThat(jdbc.queryForList("select detector_version from historical_signal_cache where symbol = ?",
                String.class, symbol)).containsExactly("LIVE_V1");
    }

    private ReplayJob job(String symbol) {
        return new ReplayJob(HistoricalSignalCacheService.Family.CANDLESTICK, symbol, "1d", CUTOFF, "TEST_V1",
                List.of("settings"), cache.candleFingerprint(symbol, "1d", Long.MIN_VALUE, CUTOFF));
    }

    private String leaseKey(String symbol) {
        String settings = cache.fingerprint(java.util.Arrays.asList(CrossPatternConfluenceService.VERSION, List.of("settings")));
        return symbol + "|1d|CANDLESTICK|REPLAY_V1:asOf=" + CUTOFF + ":TEST_V1|" + settings;
    }

    private void candle(String symbol, long timestamp) {
        jdbc.update("""
            insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price,
                                 volume, updated_at)
            values (?, '1d', ?, 10, 11, 9, 10.5, 1000, current_timestamp)
            """, symbol, timestamp);
    }

    private static String symbol() {
        return ("RJ" + UUID.randomUUID().toString().replace("-", "").substring(0, 8)).toUpperCase(Locale.ROOT);
    }

    private static Result result(AtomicInteger runs) {
        return new Result("run-" + runs.incrementAndGet());
    }

    private record Result(String name) { }
}
