package org.example.stockwatch247.service;

import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.security.RequestRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "alerts.schedule.enabled=false")
@Transactional
class DistributedCoordinationIntegrationTest {
    @Autowired
    private RequestRateLimiter rateLimiter;

    @Autowired
    private PostgresMarketDataSyncCoordinator syncCoordinator;

    @Autowired
    private AlertCheckJobStore jobStore;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SharedQuoteCache quoteCache;

    // The budget counts requests per clock minute, so a real clock that reaches the next minute mid-test resets it.
    private MarketDataProviderRequestBudget budgetWithinOneMinute() {
        return new MarketDataProviderRequestBudget(jdbcTemplate, 7, 760, 3, 250,
                Clock.fixed(Instant.parse("2026-01-05T14:30:30Z"), ZoneOffset.UTC));
    }

    @Test
    void rateLimitCounterIsAtomicAndSharedThroughPostgres() {
        String key = "integration:" + UUID.randomUUID();

        assertThat(rateLimiter.tryAcquire(key, 2, Duration.ofMinutes(1))).isTrue();
        assertThat(rateLimiter.tryAcquire(key, 2, Duration.ofMinutes(1))).isTrue();
        assertThat(rateLimiter.tryAcquire(key, 2, Duration.ofMinutes(1))).isFalse();
    }

    @Test
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void twelveDataBudgetStopsAtTheConfiguredDistributedMinuteLimit() {
        jdbcTemplate.update("delete from market_data_provider_usage where provider like 'TWELVE_DATA%'");
        MarketDataProviderRequestBudget providerRequestBudget = budgetWithinOneMinute();

        try (var ignored = MarketDataProviderRequestBudget.background()) {
            for (int request = 0; request < 7; request++) {
                providerRequestBudget.reserveTwelveDataRequest();
            }

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            providerRequestBudget::reserveTwelveDataRequest)
                    .isInstanceOf(MarketDataProviderRequestBudget.BudgetUnavailableException.class)
                    .hasMessageContaining("minute request budget");
        }
    }

    @Test
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void screenerRefreshTakesAtMostItsShareOfAMinuteAndCountsItsOwnDay() {
        jdbcTemplate.update("delete from market_data_provider_usage where provider like 'TWELVE_DATA%'");
        jdbcTemplate.update("delete from market_data_provider_daily_usage where provider like 'TWELVE_DATA%'");
        MarketDataProviderRequestBudget providerRequestBudget = budgetWithinOneMinute();

        try (var ignored = MarketDataProviderRequestBudget.screener()) {
            // 60 % of the 7-request minute.
            for (int request = 0; request < 4; request++) {
                providerRequestBudget.reserveTwelveDataRequest();
            }
            org.assertj.core.api.Assertions.assertThatThrownBy(providerRequestBudget::reserveTwelveDataRequest)
                    .isInstanceOfSatisfying(MarketDataProviderRequestBudget.BudgetUnavailableException.class,
                            refused -> org.assertj.core.api.Assertions.assertThat(refused.minuteWindow()).isTrue());
        }
        // The rest of the minute stays for scheduled checks, and the refused request was not counted.
        try (var ignored = MarketDataProviderRequestBudget.background()) {
            for (int request = 0; request < 3; request++) {
                providerRequestBudget.reserveTwelveDataRequest();
            }
        }
        org.assertj.core.api.Assertions.assertThat(providerRequestBudget.dailyUse(1)).extracting(
                        MarketDataProviderRequestBudget.DailyUse::provider, MarketDataProviderRequestBudget.DailyUse::requests)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple("TWELVE_DATA", 7),
                        org.assertj.core.groups.Tuple.tuple("TWELVE_DATA_SCREENER", 4));
    }

    @Test
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void pageRequestsCannotSpendTheMinuteBudgetThatScheduledChecksNeed() {
        jdbcTemplate.update("delete from market_data_provider_usage where provider like 'TWELVE_DATA%'");
        MarketDataProviderRequestBudget providerRequestBudget = budgetWithinOneMinute();

        for (int request = 0; request < 3; request++) {
            providerRequestBudget.reserveTwelveDataRequest();
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        providerRequestBudget::reserveTwelveDataRequest)
                .isInstanceOf(MarketDataProviderRequestBudget.BudgetUnavailableException.class);

        try (var ignored = MarketDataProviderRequestBudget.background()) {
            providerRequestBudget.reserveTwelveDataRequest();
        }
        assertThat(jdbcTemplate.queryForObject("""
                select request_count from market_data_provider_usage
                where provider = 'TWELVE_DATA' and window_kind = 'MINUTE'
                """, Integer.class)).isEqualTo(4);
    }

    @Test
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void grantedRequestsAreCountedPerDayAndRefusedOnesAreNot() {
        jdbcTemplate.update("delete from market_data_provider_usage where provider like 'TWELVE_DATA%'");
        jdbcTemplate.update("delete from market_data_provider_daily_usage where provider like 'TWELVE_DATA%'");
        // A row older than the 30 days kept is removed by the first reservation of the day.
        jdbcTemplate.update("""
                insert into market_data_provider_daily_usage (provider, usage_day, request_count)
                values ('TWELVE_DATA', date '2025-12-01', 5)
                """);
        MarketDataProviderRequestBudget providerRequestBudget = budgetWithinOneMinute();

        for (int request = 0; request < 3; request++) {
            providerRequestBudget.reserveTwelveDataRequest();
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(providerRequestBudget::reserveTwelveDataRequest)
                .isInstanceOf(MarketDataProviderRequestBudget.BudgetUnavailableException.class);
        try (var ignored = MarketDataProviderRequestBudget.background()) {
            providerRequestBudget.reserveTwelveDataRequest();
        }

        assertThat(providerRequestBudget.dailyUse(7)).containsExactly(
                new MarketDataProviderRequestBudget.DailyUse("TWELVE_DATA", java.time.LocalDate.of(2026, 1, 5), 4),
                new MarketDataProviderRequestBudget.DailyUse("TWELVE_DATA_INTERACTIVE",
                        java.time.LocalDate.of(2026, 1, 5), 3));
        assertThat(jdbcTemplate.queryForObject("""
                select count(*) from market_data_provider_daily_usage where usage_day < date '2025-12-06'
                """, Integer.class)).isZero();
        jdbcTemplate.update("delete from market_data_provider_daily_usage where provider like 'TWELVE_DATA%'");
    }

    @Test
    void marketDataLeaseIsNonBlockingAndSuccessfulSyncStartsSharedCooldown() {
        String symbol = "T" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        MarketDataSyncCoordinator.Claim first = syncCoordinator.tryClaim(symbol, "1d", 600, 60);
        MarketDataSyncCoordinator.Claim concurrent = syncCoordinator.tryClaim(symbol, "1d", 600, 60);

        assertThat(first.status()).isEqualTo(MarketDataSyncCoordinator.ClaimStatus.ACQUIRED);
        assertThat(concurrent.status()).isEqualTo(MarketDataSyncCoordinator.ClaimStatus.IN_PROGRESS);

        syncCoordinator.markSuccessful(first);
        MarketDataSyncCoordinator.Claim duringCooldown = syncCoordinator.tryClaim(symbol, "1d", 600, 60);
        assertThat(duringCooldown.status()).isEqualTo(MarketDataSyncCoordinator.ClaimStatus.RECENT_SUCCESS);
    }

    @Test
    void alertJobsSurviveInTheDatabaseAndCannotBeClaimedTwice() {
        String symbol = "T" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        Instant scheduledFor = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MICROS);

        assertThat(jobStore.enqueue(symbol, TimeInterval.DAILY, scheduledFor)).isEqualTo(1);
        assertThat(jobStore.enqueue(symbol, TimeInterval.DAILY, scheduledFor)).isZero();
        assertThat(jobStore.enqueue(symbol, TimeInterval.DAILY, scheduledFor.plusSeconds(1))).isEqualTo(1);

        AlertCheckJobStore.AlertCheckJob job = jobStore.claimNextForSymbol(Duration.ofMinutes(5), symbol).orElseThrow();
        assertThat(job.symbol()).isEqualTo(symbol);
        assertThat(job.scheduledFor()).isEqualTo(scheduledFor);
        // A second app instance must not overtake an in-flight earlier run for the same symbol.
        assertThat(jobStore.claimNextForSymbol(Duration.ofMinutes(5), symbol)).isEmpty();

        jobStore.complete(job);
        assertThat(jobStore.enqueue(symbol, TimeInterval.DAILY, scheduledFor)).isZero();
        AlertCheckJobStore.AlertCheckJob nextJob = jobStore
                .claimNextForSymbol(Duration.ofMinutes(5), symbol)
                .orElseThrow();
        assertThat(nextJob.scheduledFor()).isEqualTo(scheduledFor.plusSeconds(1));
    }

    @Test
    void scheduleCheckpointInsertionIsIdempotentEvenWithMultipleAppInstances() {
        Instant scheduledFor = Instant.parse("2099-01-01T00:00:00Z");

        jobStore.enqueueScheduledRun(TimeInterval.DAILY, scheduledFor);

        assertThat(jobStore.enqueueScheduledRun(TimeInterval.DAILY, scheduledFor)).isZero();
        assertThat(jobStore.findLatestScheduledRun(TimeInterval.DAILY)).contains(scheduledFor);
    }

    @Test
    void pendingLifecycleKeepsFutureChecksAliveAfterOriginalRuleIsDisabled() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        String symbol = "L" + suffix;
        Long userId = jdbcTemplate.queryForObject(
                """
                insert into users (email, password_hash, first_name, last_name, is_verified)
                values (?, 'test-hash', 'Lifecycle', 'Tester', true)
                returning id
                """,
                Long.class,
                "lifecycle-" + suffix.toLowerCase() + "@example.com");
        Long assetId = jdbcTemplate.queryForObject(
                """
                insert into stock_assets (ticker_symbol, company_name, exchange, currency)
                values (?, 'Lifecycle Test', 'TEST', 'USD')
                returning id
                """,
                Long.class,
                symbol);
        Long ruleId = jdbcTemplate.queryForObject(
                """
                insert into alert_rules
                    (user_id, stock_asset_id, interval, target_pattern, pattern_family,
                     trade_signal, is_active)
                values (?, ?, 'DAILY', 'HAMMER', 'CANDLESTICK', 'BUY', false)
                returning id
                """,
                Long.class,
                userId,
                assetId);
        jdbcTemplate.update(
                """
                insert into alert_events
                    (alert_rule_id, pattern, trade_signal, signal_candle_timestamp,
                     sent_at,
                     lifecycle_status, pattern_high, pattern_low,
                     confirmation_trigger_price, invalidation_price,
                     confirmation_window_candles)
                values (?, 'HAMMER', 'BUY', ?, current_timestamp,
                        'DETECTED', 105.0, 95.0, 105.0, 95.0, 3)
                """,
                ruleId,
                Instant.parse("2099-01-01T00:00:00Z").getEpochSecond());
        Instant scheduledFor = Instant.parse("2099-01-02T00:00:00Z");

        assertThat(jobStore.enqueueScheduledRun(TimeInterval.DAILY, scheduledFor)).isGreaterThanOrEqualTo(1);
        AlertCheckJobStore.AlertCheckJob job = jobStore
                .claimNextForSymbol(Duration.ofMinutes(5), symbol)
                .orElseThrow();

        assertThat(job.symbol()).isEqualTo(symbol);
        assertThat(job.interval()).isEqualTo(TimeInterval.DAILY);
        assertThat(job.scheduledFor()).isEqualTo(scheduledFor);
    }

    @Test
    void outlookOnlyDailyWeeklyAndMonthlySubscriptionsEnterTheSamePendingJobQueue() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        String symbol = "O" + suffix;
        Long userId = jdbcTemplate.queryForObject(
                """
                insert into users (email, password_hash, first_name, last_name, is_verified)
                values (?, 'test-hash', 'Outlook', 'Queue', true)
                returning id
                """, Long.class, "outlook-queue-" + suffix.toLowerCase() + "@example.com");
        Long assetId = jdbcTemplate.queryForObject(
                """
                insert into stock_assets (ticker_symbol, company_name, exchange, currency)
                values (?, 'Outlook Queue Test', 'TEST', 'USD')
                returning id
                """, Long.class, symbol);
        for (TimeInterval interval : List.of(
                TimeInterval.DAILY, TimeInterval.WEEKLY, TimeInterval.MONTHLY)) {
            jdbcTemplate.update("""
                    insert into technical_outlook_subscriptions
                        (user_id, stock_asset_id, interval, is_active)
                    values (?, ?, ?, true)
                    """, userId, assetId, interval.name());
            Instant scheduledFor = Instant.parse("2099-02-01T00:00:00Z")
                    .plusSeconds(interval.ordinal());

            assertThat(jobStore.enqueueScheduledRun(interval, scheduledFor)).isGreaterThanOrEqualTo(1);
            AlertCheckJobStore.AlertCheckJob job = jobStore
                    .claimNextForSymbol(Duration.ofMinutes(5), symbol)
                    .orElseThrow();
            assertThat(job.symbol()).isEqualTo(symbol);
            assertThat(job.interval()).isEqualTo(interval);
            assertThat(job.scheduledFor()).isEqualTo(scheduledFor);
            jobStore.complete(job);
        }
    }

    @Test
    void processingJobIsReclaimedAfterItsCrashedWorkerLeaseExpires() {
        String symbol = "T" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        Instant scheduledFor = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MICROS);
        jobStore.enqueue(symbol, TimeInterval.DAILY, scheduledFor);
        AlertCheckJobStore.AlertCheckJob abandoned = jobStore
                .claimNextForSymbol(Duration.ofMinutes(5), symbol)
                .orElseThrow();
        jdbcTemplate.update(
                "update alert_check_jobs set lease_until = current_timestamp - interval '1 second' where id = ?",
                abandoned.id());

        AlertCheckJobStore.AlertCheckJob reclaimed = jobStore
                .claimNextForSymbol(Duration.ofMinutes(5), symbol)
                .orElseThrow();

        assertThat(reclaimed.id()).isEqualTo(abandoned.id());
        assertThat(reclaimed.attempts()).isEqualTo(abandoned.attempts() + 1);
    }

    @Test
    void unfilteredWorkerClaimAcceptsItsNullSymbolParameter() {
        // The test transaction rolls back any claimed row; this exercises the exact
        // null-symbol SQL path used by the scheduled production worker.
        jobStore.claimNext(Duration.ofSeconds(1));
    }

    @Test
    void liveQuoteCacheIsSharedThroughPostgres() {
        String symbol = "T" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        quoteCache.put(symbol, Map.of("symbol", symbol, "price", 123.45));

        assertThat(quoteCache.getFresh(symbol, 60)).hasValueSatisfying(quote -> {
            assertThat(quote.get("symbol")).isEqualTo(symbol);
            assertThat(quote.get("price")).isEqualTo(123.45);
        });
    }
}
