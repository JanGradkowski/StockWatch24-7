package org.example.stockwatch247.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class MarketDataProviderRequestBudget {
    private static final String TWELVE_DATA = "TWELVE_DATA";
    private static final String TWELVE_DATA_INTERACTIVE = "TWELVE_DATA_INTERACTIVE";
    private static final ThreadLocal<Boolean> BACKGROUND = ThreadLocal.withInitial(() -> false);
    private static final int DAILY_USE_RETENTION_DAYS = 30;
    private final AtomicReference<LocalDate> lastDailyCleanup = new AtomicReference<>();

    private final JdbcTemplate jdbcTemplate;
    private final int twelveDataMinuteLimit;
    private final int twelveDataDailyLimit;
    private final int interactiveMinuteLimit;
    private final int interactiveDailyLimit;
    private final Clock clock;

    @Autowired
    public MarketDataProviderRequestBudget(
            JdbcTemplate jdbcTemplate,
            @Value("${market-data.twelve-data.minute-request-limit:7}") int twelveDataMinuteLimit,
            @Value("${market-data.twelve-data.daily-request-limit:760}") int twelveDataDailyLimit,
            @Value("${market-data.twelve-data.interactive-minute-request-limit:3}") int interactiveMinuteLimit,
            @Value("${market-data.twelve-data.interactive-daily-request-limit:250}") int interactiveDailyLimit) {
        this(jdbcTemplate, twelveDataMinuteLimit, twelveDataDailyLimit, interactiveMinuteLimit,
                interactiveDailyLimit, Clock.systemUTC());
    }

    MarketDataProviderRequestBudget(
            JdbcTemplate jdbcTemplate,
            int twelveDataMinuteLimit,
            int twelveDataDailyLimit,
            Clock clock) {
        this(jdbcTemplate, twelveDataMinuteLimit, twelveDataDailyLimit,
                twelveDataMinuteLimit, twelveDataDailyLimit, clock);
    }

    MarketDataProviderRequestBudget(
            JdbcTemplate jdbcTemplate,
            int twelveDataMinuteLimit,
            int twelveDataDailyLimit,
            int interactiveMinuteLimit,
            int interactiveDailyLimit,
            Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.twelveDataMinuteLimit = Math.max(1, twelveDataMinuteLimit);
        this.twelveDataDailyLimit = Math.max(1, twelveDataDailyLimit);
        this.interactiveMinuteLimit = Math.clamp(interactiveMinuteLimit, 1, this.twelveDataMinuteLimit);
        this.interactiveDailyLimit = Math.clamp(interactiveDailyLimit, 1, this.twelveDataDailyLimit);
        this.clock = clock;
    }

    /**
     * Marks the current thread as scheduled analysis. Work started by people (page views, searches,
     * imports) uses a capped share so browsing cannot starve the alert pipeline of provider calls.
     */
    public static Scope background() {
        boolean previous = BACKGROUND.get();
        BACKGROUND.set(true);
        return () -> BACKGROUND.set(previous);
    }

    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    static boolean isBackground() {
        return BACKGROUND.get();
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void reserveTwelveDataRequest() {
        Instant now = clock.instant();
        Instant dayStart = ZonedDateTime.ofInstant(now, ZoneOffset.UTC)
                .truncatedTo(ChronoUnit.DAYS).toInstant();
        Instant minuteStart = now.truncatedTo(ChronoUnit.MINUTES);
        boolean interactive = !BACKGROUND.get();
        if (interactive) {
            consumeWindow(TWELVE_DATA_INTERACTIVE, "DAY", dayStart, interactiveDailyLimit);
            consumeWindow(TWELVE_DATA_INTERACTIVE, "MINUTE", minuteStart, interactiveMinuteLimit);
        }
        consumeWindow(TWELVE_DATA, "DAY", dayStart, twelveDataDailyLimit);
        consumeWindow(TWELVE_DATA, "MINUTE", minuteStart, twelveDataMinuteLimit);
        // Same transaction: a refused reservation rolls back and is not counted.
        LocalDate day = dayStart.atOffset(ZoneOffset.UTC).toLocalDate();
        countDailyUse(TWELVE_DATA, day);
        if (interactive) countDailyUse(TWELVE_DATA_INTERACTIVE, day);
        forgetOldDailyUse(day);
    }

    /**
     * Granted requests per UTC day, newest first, for the last {@code days} days including today. Used to measure
     * how much of the daily budget scheduled checks and interactive use need.
     */
    public List<DailyUse> dailyUse(int days) {
        LocalDate today = clock.instant().atOffset(ZoneOffset.UTC).toLocalDate();
        return jdbcTemplate.query(
                """
                select provider, usage_day, request_count from market_data_provider_daily_usage
                where usage_day > ? order by usage_day desc, provider
                """,
                (resultSet, rowNumber) -> new DailyUse(resultSet.getString("provider"),
                        resultSet.getObject("usage_day", LocalDate.class), resultSet.getInt("request_count")),
                today.minusDays(Math.max(1, days)));
    }

    public record DailyUse(String provider, LocalDate day, int requests) {
    }

    private void countDailyUse(String provider, LocalDate day) {
        jdbcTemplate.update(
                """
                insert into market_data_provider_daily_usage (provider, usage_day, request_count)
                values (?, ?, 1)
                on conflict (provider, usage_day) do update
                set request_count = market_data_provider_daily_usage.request_count + 1
                """,
                provider, day);
    }

    /** Keeps 30 days; checked at most once per UTC day and instance. */
    private void forgetOldDailyUse(LocalDate today) {
        LocalDate previous = lastDailyCleanup.get();
        if (today.equals(previous) || !lastDailyCleanup.compareAndSet(previous, today)) return;
        jdbcTemplate.update("delete from market_data_provider_daily_usage where usage_day < ?",
                today.minusDays(DAILY_USE_RETENTION_DAYS));
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void recordTwelveDataFailure(String failureMessage) {
        String message = failureMessage == null ? "" : failureMessage.toLowerCase(Locale.ROOT);
        Instant now = clock.instant();
        if (message.contains("current day") || message.contains("for the day")) {
            Instant until = ZonedDateTime.ofInstant(now, ZoneOffset.UTC)
                    .truncatedTo(ChronoUnit.DAYS).plusDays(1).toInstant();
            blockWindow(TWELVE_DATA, "DAY", until);
        } else if (message.contains("current minute") || message.contains("for the minute")) {
            blockWindow(TWELVE_DATA, "MINUTE", now.truncatedTo(ChronoUnit.MINUTES).plus(1, ChronoUnit.MINUTES));
        }
    }

    private void consumeWindow(String provider, String windowKind, Instant windowStart, int limit) {
        List<Integer> counts = jdbcTemplate.query(
                """
                insert into market_data_provider_usage
                    (provider, window_kind, window_started_at, request_count, blocked_until, updated_at)
                values (?, ?, ?, 1, null, current_timestamp)
                on conflict (provider, window_kind) do update
                set window_started_at = excluded.window_started_at,
                    request_count = case
                        when market_data_provider_usage.window_started_at < excluded.window_started_at then 1
                        else market_data_provider_usage.request_count + 1
                    end,
                    blocked_until = case
                        when market_data_provider_usage.window_started_at < excluded.window_started_at then null
                        else market_data_provider_usage.blocked_until
                    end,
                    updated_at = current_timestamp
                where (market_data_provider_usage.window_started_at < excluded.window_started_at
                       or market_data_provider_usage.request_count < ?)
                  and (market_data_provider_usage.blocked_until is null
                       or market_data_provider_usage.blocked_until <= current_timestamp)
                returning request_count
                """,
                (resultSet, rowNumber) -> resultSet.getInt("request_count"),
                provider, windowKind, windowStart.atOffset(ZoneOffset.UTC), limit);
        if (counts.isEmpty()) {
            throw new BudgetUnavailableException(
                    "The local Twelve Data " + windowKind.toLowerCase(Locale.ROOT)
                            + " request budget is exhausted; using fallback data.");
        }
    }

    private void blockWindow(String provider, String windowKind, Instant blockedUntil) {
        jdbcTemplate.update(
                """
                update market_data_provider_usage
                set blocked_until = case
                        when blocked_until is null or blocked_until < ? then ?
                        else blocked_until
                    end,
                    updated_at = current_timestamp
                where provider = ? and window_kind = ?
                """,
                blockedUntil.atOffset(ZoneOffset.UTC), blockedUntil.atOffset(ZoneOffset.UTC),
                provider, windowKind);
    }

    public static class BudgetUnavailableException extends RuntimeException {
        public BudgetUnavailableException(String message) {
            super(message);
        }
    }
}
