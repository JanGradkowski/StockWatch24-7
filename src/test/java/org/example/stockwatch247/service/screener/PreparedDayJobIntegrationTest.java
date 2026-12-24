package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.service.MarketDataBar;
import org.example.stockwatch247.service.MarketDataProviderRequestBudget;
import org.example.stockwatch247.service.TwelveDataService;
import org.example.stockwatch247.service.WatchlistIndexCatalog;
import org.example.stockwatch247.service.YahooFinanceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalMatchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The prepared Dow day (PR C1) on a mocked Twelve Data: the probe finds D; members get one download each (1,200 bars
 * when their window is short or not from Twelve Data) and a facts row; the day closes READY. A window Twelve Data cannot
 * replace becomes SOURCE_PERSISTENT and waits a month; a long-stale member waits a week; credits running out leave the
 * day PREPARING until the 05:00 pass ends it PARTIAL; a used minute stops the slice without waiting; the night's stocks'
 * weekly and monthly candles are kept current once a week and once a month; a night missed while the server was off is
 * prepared when it starts. Slices run in the test's thread, so
 * everything stays in the test's transaction. Weekly and monthly candles are off but in their own tests, so the other
 * tests count daily requests only.
 */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false", "custom-alerts.background-enabled=false",
        "insider-activity.schedule-enabled=false", "screener.refresh.enabled=true", "screener.refresh.universes=dow",
        "screener.refresh.cron=-", "screener.refresh.retry-cron=-", "screener.refresh.initial-delay-ms=3600000",
        "screener.refresh.catch-up.initial-delay-ms=3600000",
        "screener.refresh.weekly.enabled=false", "screener.refresh.monthly.enabled=false"})
@Transactional
class PreparedDayJobIntegrationTest {
    @Autowired private PreparedDayJob job;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private StockAssetRepository assets;
    @Autowired private WatchlistIndexCatalog catalog;
    @Autowired private ScreenUniverses universes;
    @Autowired private ScreenUniverseMembers members;
    @Autowired private org.example.stockwatch247.repository.UserRepository users;

    @MockitoBean private TwelveDataService twelveData;
    @MockitoBean private YahooFinanceService yahoo;
    @MockitoBean private ScreenRefreshBudget budget;

    /** The day the provider has: a weekday a week back, so it and the next weekday are long complete. */
    private LocalDate day;
    private final Map<String, LocalDate> ends = new HashMap<>();
    private final Map<String, Integer> history = new HashMap<>();
    private final Map<String, Integer> weeklyHistory = new HashMap<>();
    private final Map<String, Integer> monthlyHistory = new HashMap<>();
    private List<String> dow;

    @BeforeEach
    void provider() {
        day = weekday(LocalDate.now(ZoneOffset.UTC).minusDays(7));
        dow = catalog.get("dow").constituents().stream().map(WatchlistIndexCatalog.Instrument::symbol).toList();
        allow(1_000);
        when(twelveData.upsertStockAsset(anyString(), any(), any(), any(), any(InstrumentType.class))).thenAnswer(call -> {
            String symbol = call.getArgument(0);
            jdbc.update("""
                    insert into stock_assets (ticker_symbol, company_name, exchange, currency, instrument_type)
                    values (?, ?, ?, ?, 'EQUITY') on conflict (ticker_symbol) do nothing
                    """, symbol, call.getArgument(1), call.getArgument(2), call.getArgument(3));
            return assets.findByTickerSymbolIgnoreCase(symbol).orElseThrow();
        });
        when(twelveData.getTimeSeries(anyString(), anyString(), anyInt())).thenAnswer(call -> switch ((String) call.getArgument(1)) {
            case "1week" -> weeks(call.getArgument(0), call.getArgument(2));
            case "1month" -> months(call.getArgument(0), call.getArgument(2));
            default -> bars(call.getArgument(0), call.getArgument(2));
        });
    }

    @AfterEach
    void nextMinuteIsThisInstancesOwn() {
        ReflectionTestUtils.setField(job, "nextMinute", Instant.EPOCH);
        job.configureScreenedLists(false, 300, 100);
        job.configureWeekly(false);
        job.configureMonthly(false);
        job.configureYahooFallback(true, 0);
        job.configureCatchUp(false, "-", "-");
    }

    @Test
    void aNightMissedWhileTheServerWasOffIsPreparedWhenItStarts() {
        // The server starts at 10:00 the day after D: both openings, 00:15 and 05:00, went by without it.
        Instant start = day.plusDays(1).atTime(10, 0).toInstant(ZoneOffset.UTC);
        started();
        job.catchUp(start);
        assertThat(dayRow()).containsEntry("status", "PREPARING").containsEntry("final_pass", true);
        assertThat(pending()).isEqualTo(30);

        // Stopped before the night was done, and started again: its members are still queued, so nothing opens again.
        clearInvocations(twelveData);
        started();
        job.catchUp(start.plusSeconds(600));
        verify(twelveData, never()).getTimeSeries(anyString(), anyString(), anyInt());
        workUntilDone();
        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 30);

        // Started again the same day: the night is there.
        clearInvocations(twelveData);
        started();
        job.catchUp(start.plusSeconds(3_600));
        verify(twelveData, never()).getTimeSeries(anyString(), anyString(), anyInt());

        // Started after an exchange holiday: the probe finds no newer day, asks at most hourly, and the ready day stays.
        jdbc.update("update market_data_sync_state set last_success_at = now() - interval '1 day'");
        Instant afterHoliday = weekdayAfter(day).plusDays(1).atTime(10, 0).toInstant(ZoneOffset.UTC);
        started();
        job.catchUp(afterHoliday);
        job.catchUp(afterHoliday.plusSeconds(1_800));
        verify(twelveData, times(3)).getTimeSeries(anyString(), anyString(), anyInt());
        assertThat(jdbc.queryForList("select trading_day from screen_prepared_days", LocalDate.class)).containsExactly(day);
        assertThat(pending()).isZero();
    }

    @Test
    void aCatchUpThatReachesNoProviderTriesAgainInTenMinutesThenHourlyUntilTheNextOpening() {
        // A computer that has just started may not be connected yet.
        when(twelveData.getTimeSeries(anyString(), anyString(), anyInt())).thenThrow(new IllegalStateException("No connection."));
        Instant start = day.plusDays(1).atTime(10, 0).toInstant(ZoneOffset.UTC);
        started();
        job.catchUp(start);
        job.catchUp(start.plusSeconds(300));
        verify(twelveData, times(3)).getTimeSeries(anyString(), anyString(), anyInt());
        job.catchUp(start.plusSeconds(600));
        verify(twelveData, times(6)).getTimeSeries(anyString(), anyString(), anyInt());
        // Six tries ten minutes apart, the seventh at 60 minutes, then at 120, 180 and 240.
        for (int minutes = 20; minutes <= 240; minutes += 10) job.catchUp(start.plusSeconds(minutes * 60L));
        verify(twelveData, times(3 * 10)).getTimeSeries(anyString(), anyString(), anyInt());
        assertThat(jdbc.queryForObject("select count(*) from screen_prepared_days", Integer.class)).isZero();
        job.nightly();
        clearInvocations(twelveData);
        job.catchUp(start.plusSeconds(36_000));
        verify(twelveData, never()).getTimeSeries(anyString(), anyString(), anyInt());

        // Connected on the second try: the night opens.
        clearInvocations(twelveData);
        started();
        job.catchUp(start);
        org.mockito.Mockito.doAnswer(call -> bars(call.getArgument(0), call.getArgument(2)))
                .when(twelveData).getTimeSeries(anyString(), anyString(), anyInt());
        job.catchUp(start.plusSeconds(600));
        assertThat(dayRow()).containsEntry("status", "PREPARING");
        assertThat(pending()).isEqualTo(30);
    }

    @Test
    void aCatchUpWhileYahooFinanceLacksTheMissedDayPreparesTheNewestDayItHasAndLooksAgainHourly() {
        // While the US market is open, Yahoo Finance can leave the previous day empty (seen on 2026-12-23). Twelve Data
        // has it, but its 5 credits don't cover the 30 stocks: opened for D, 25 of them would miss it.
        LocalDate before = minusSessions(day, 1);
        java.util.concurrent.atomic.AtomicBoolean filled = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean connected = new java.util.concurrent.atomic.AtomicBoolean();
        when(yahoo.getTimeSeries(anyString(), anyString(), anyInt())).thenAnswer(call -> {
            if (!connected.get()) throw new IllegalStateException("No connection.");
            return bars(call.getArgument(0), call.getArgument(2)).stream()
                    .filter(bar -> filled.get() || bar.timestamp() < timestamp(day)).toList();
        });
        allow(5);
        Instant start = day.plusDays(1).atTime(17, 0).toInstant(ZoneOffset.UTC);
        started();
        // Not connected yet: which day Yahoo Finance has is unknown, so nothing opens; ten minutes later it answers.
        job.catchUp(start.minusSeconds(600));
        assertThat(jdbc.queryForObject("select count(*) from screen_prepared_days", Integer.class)).isZero();
        connected.set(true);
        job.catchUp(start);
        workUntilDone();
        assertThat(jdbc.queryForMap("select * from screen_prepared_days")).containsEntry("trading_day", java.sql.Date.valueOf(before))
                .containsEntry("status", "READY").containsEntry("fresh", 30).containsEntry("requests_used", 0);
        assertThat(jdbc.queryForObject("select count(*) from screen_member_facts where outlook_classification is not null", Integer.class))
                .as("no stock has candles past the prepared day").isEqualTo(30);
        assertThat(universes.readyIndexDay()).contains(before);
        verify(twelveData, never()).getTimeSeries(anyString(), anyString(), anyInt());

        // An hour later Yahoo Finance is asked again, only which day it has.
        clearInvocations(yahoo);
        job.catchUp(start.plusSeconds(600));
        verify(yahoo, never()).getTimeSeries(anyString(), anyString(), anyInt());
        job.catchUp(start.plusSeconds(3_600));
        verify(yahoo, times(3)).getTimeSeries(anyString(), eq("1d"), anyInt());
        assertThat(pending()).isZero();

        // Two hours later it has the day: the missed night opens as usual, and the catch-up is done.
        filled.set(true);
        jdbc.update("update market_data_sync_state set last_success_at = now() - interval '1 hour'");
        job.catchUp(start.plusSeconds(7_200));
        assertThat(dayRow()).containsEntry("status", "PREPARING");
        when(budget.measure()).thenReturn(allowance(5), allowance(0));
        workUntilDone();
        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 30).containsEntry("requests_used", 5);
        clearInvocations(yahoo, twelveData);
        job.catchUp(start.plusSeconds(10_800));
        verify(yahoo, never()).getTimeSeries(anyString(), anyString(), anyInt());
        verify(twelveData, never()).getTimeSeries(anyString(), anyString(), anyInt());
    }

    @Test
    void theNightAServerMissedIsTheLastOneDueBeforeItStarted() {
        started();
        // Wednesday 23 December 2026: Tuesday's close, by the 05:00 pass; before 05:00, by the first pass.
        assertDue("2026-12-23T16:49:00Z", "2026-12-23T05:00:00Z", "2026-12-22", true);
        assertDue("2026-12-23T00:20:00Z", "2026-12-23T00:15:00Z", "2026-12-22", false);
        // Before Wednesday's first pass, the last night due is Tuesday's, for Monday's close.
        assertDue("2026-12-23T00:10:00Z", "2026-12-22T05:00:00Z", "2026-12-21", true);
        // At the weekend and on Monday: Saturday's, for Friday's close.
        assertDue("2026-12-21T12:00:00Z", "2026-12-19T05:00:00Z", "2026-12-18", true);

        // Without the 05:00 pass, and with no schedule at all.
        job.configureCatchUp(true, FIRST_PASS, "-");
        assertDue("2026-12-23T16:49:00Z", "2026-12-23T00:15:00Z", "2026-12-22", false);
        job.configureCatchUp(true, "-", "-");
        assertThat(job.lastDue(Instant.parse("2026-12-23T16:49:00Z"))).isEmpty();
        job.catchUp(Instant.parse("2026-12-23T16:49:00Z"));
        verifyNoInteractions(twelveData);
    }

    private static final String FIRST_PASS = "0 15 0 * * TUE-SAT";
    private static final String FINAL_PASS = "0 0 5 * * TUE-SAT";

    /** The job as a server that has just started has it, with the default schedule. */
    private void started() {
        job.configureCatchUp(true, FIRST_PASS, FINAL_PASS);
    }

    private void assertDue(String now, String at, String tradingDay, boolean finalPass) {
        assertThat(job.lastDue(Instant.parse(now)))
                .contains(new PreparedDayJob.Due(Instant.parse(at), LocalDate.parse(tradingDay), finalPass));
    }

    @Test
    void theNightsStocksGetTheirWeeklyCandlesOnTheFirstPreparedDayOfEachWeek() {
        job.configureWeekly(true);
        day = LocalDate.now(ZoneOffset.UTC).minusDays(14).with(java.time.temporal.TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        // Twelve Data has 50 weeks of this member; its older weekly rows, within the window, are from Yahoo.
        String persistent = member(0);
        weeklyHistory.put(persistent, 50);
        List<Object[]> yahooWeeks = new ArrayList<>();
        for (int weeksBack = 60; weeksBack <= 100; weeksBack++) {
            yahooWeeks.add(new Object[]{persistent, day.minusWeeks(weeksBack).atStartOfDay(ZoneOffset.UTC).toEpochSecond()});
        }
        jdbc.batchUpdate("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, source, updated_at)
                values (?, '1wk', ?, 10, 11, 9, 10, 5, 'YAHOO_FINANCE', current_timestamp)
                """, yahooWeeks);
        // A stock only on a screened list gets its weekly candles too (decision of 2026-12-20).
        jdbc.update("delete from screen_runs");
        screenedList(account(), 1, "SCRW");
        job.configureScreenedLists(true, 300, 100);

        // Monday: every index member, and the screened list's stock, gets its newest 260 weeks once.
        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();
        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 30);
        verify(twelveData, times(31)).getTimeSeries(not(eq(PreparedDayJob.BENCHMARK)), eq("1week"), eq(PreparedDayJob.WEEKLY_BARS));
        verify(twelveData).getTimeSeries(eq("SCRW"), eq("1week"), eq(PreparedDayJob.WEEKLY_BARS));
        verify(twelveData, never()).getTimeSeries(eq(PreparedDayJob.BENCHMARK), eq("1week"), anyInt());
        assertThat(jdbc.queryForMap("""
                select count(*) rows, max(timestamp) newest, bool_and(source = 'TWELVE_DATA') twelve_data
                from candles where symbol = 'AAPL' and time_interval = '1wk'
                """)).containsEntry("rows", 260L).containsEntry("newest", timestamp(day)).containsEntry("twelve_data", true);
        assertThat(state("AAPL").get("weekly_retry_on")).isNull();
        assertThat(state(persistent)).containsEntry("weekly_retry_on", today().plusDays(30));

        // Tuesday: the week's candle is stored, so no weekly requests.
        clearInvocations(twelveData);
        day = day.plusDays(1);
        jdbc.update("update market_data_sync_state set last_success_at = now() - interval '1 day'");
        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();
        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 30);
        verify(twelveData, never()).getTimeSeries(anyString(), eq("1week"), anyInt());

        // The next Monday: once more, but the member whose Yahoo weeks Twelve Data cannot replace waits its month.
        clearInvocations(twelveData);
        day = day.plusDays(6);
        jdbc.update("update market_data_sync_state set last_success_at = now() - interval '1 day'");
        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();
        verify(twelveData, times(30)).getTimeSeries(not(eq(PreparedDayJob.BENCHMARK)), eq("1week"), eq(PreparedDayJob.WEEKLY_BARS));
        verify(twelveData, never()).getTimeSeries(eq(persistent), eq("1week"), anyInt());
        assertThat(jdbc.queryForObject("select max(timestamp) from candles where symbol = 'AAPL' and time_interval = '1wk'", Long.class))
                .isEqualTo(timestamp(day));
    }

    @Test
    void theNightsStocksGetTheirMonthlyCandlesOnTheFirstPreparedDayOfEachMonth() {
        job.configureMonthly(true);
        // A weekday in the middle of last month, the next one, and then one in this month.
        LocalDate thisMonth = weekday(LocalDate.now(ZoneOffset.UTC).minusDays(7));
        day = weekday(thisMonth.minusMonths(1).withDayOfMonth(15));
        // Twelve Data has 30 months of this member; its older monthly rows, within the window, are from Yahoo.
        String persistent = member(0);
        monthlyHistory.put(persistent, 30);
        List<Object[]> yahooMonths = new ArrayList<>();
        for (int monthsBack = 32; monthsBack <= 50; monthsBack++) {
            yahooMonths.add(new Object[]{persistent, timestamp(day.withDayOfMonth(1).minusMonths(monthsBack))});
        }
        jdbc.batchUpdate("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, source, updated_at)
                values (?, '1mo', ?, 10, 11, 9, 10, 5, 'YAHOO_FINANCE', current_timestamp)
                """, yahooMonths);
        jdbc.update("delete from screen_runs");
        screenedList(account(), 1, "SCRM");
        job.configureScreenedLists(true, 300, 100);

        // The first prepared day of the month: each index member and the screened list's stock get 240 months once.
        // (The day can be more than 30 days back, so its day row is already pruned when the night closes.)
        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();
        verify(twelveData, times(31)).getTimeSeries(not(eq(PreparedDayJob.BENCHMARK)), eq("1month"), eq(PreparedDayJob.MONTHLY_BARS));
        verify(twelveData).getTimeSeries(eq("SCRM"), eq("1month"), eq(PreparedDayJob.MONTHLY_BARS));
        verify(twelveData, never()).getTimeSeries(anyString(), eq("1week"), anyInt());
        assertThat(jdbc.queryForMap("""
                select max(timestamp) newest, bool_and(source = 'TWELVE_DATA') twelve_data
                from candles where symbol = 'AAPL' and time_interval = '1mo'
                """)).containsEntry("newest", timestamp(day.withDayOfMonth(1))).containsEntry("twelve_data", true);
        assertThat(state("AAPL").get("monthly_retry_on")).isNull();
        assertThat(state(persistent)).containsEntry("monthly_retry_on", today().plusDays(30));

        // The next weekday, same month: the month's candle is stored, so no monthly requests.
        clearInvocations(twelveData);
        day = weekday(day.plusDays(3));
        jdbc.update("update market_data_sync_state set last_success_at = now() - interval '1 day'");
        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();
        verify(twelveData, never()).getTimeSeries(anyString(), eq("1month"), anyInt());

        // A day of the next month: once more, but the member whose Yahoo months Twelve Data cannot replace waits.
        clearInvocations(twelveData);
        day = thisMonth;
        jdbc.update("update market_data_sync_state set last_success_at = now() - interval '1 day'");
        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();
        verify(twelveData, times(30)).getTimeSeries(not(eq(PreparedDayJob.BENCHMARK)), eq("1month"), eq(PreparedDayJob.MONTHLY_BARS));
        verify(twelveData, never()).getTimeSeries(eq(persistent), eq("1month"), anyInt());
    }

    @Test
    void screenedListsTakeTheStocksMostAccountsScreenWithinTheirCaps() {
        members.rebuild(List.of("dow"));
        jdbc.update("delete from screen_runs");
        long a = account();
        long b = account();
        long c = account();
        screenedList(a, 1, "SCRA", "SCRB", "SCRC", "SCRD", "AAPL", "SCRX.L");
        screenedList(b, 2, "SCRA", "SCRB", "SCRE");
        screenedList(c, 3, "SCRA", "SCRF");
        screenedList(c, 9, "SCRG");

        // AAPL is left to the Dow, SCRX.L is outside the US, SCRG was screened more than a week ago.
        assertThat(members.rebuildScreened(List.of("dow"), 300, 100)).isEqualTo(6);
        assertThat(screened()).containsExactlyInAnyOrder("SCRA", "SCRB", "SCRC", "SCRD", "SCRE", "SCRF");

        // One stock per account: the three accounts' shared stock goes to the first, the next shared one to the
        // second, and the third account's own stock to the third; the rest of the first two accounts' stocks wait.
        assertThat(members.rebuildScreened(List.of("dow"), 300, 1)).isEqualTo(3);
        assertThat(screened()).containsExactlyInAnyOrder("SCRA", "SCRB", "SCRF");

        // Two in all: the stocks the most accounts screen.
        assertThat(members.rebuildScreened(List.of("dow"), 2, 100)).isEqualTo(2);
        assertThat(screened()).containsExactlyInAnyOrder("SCRA", "SCRB");
    }

    @Test
    void aNightAlsoPreparesTheStocksOfScreenedListsAfterTheIndex() {
        jdbc.update("delete from screen_runs");
        screenedList(account(), 1, "SCRA", "SCRB", "AAPL");
        job.configureScreenedLists(true, 300, 100);

        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        assertThat(pending()).isEqualTo(32);
        workUntilDone();

        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 30);
        assertThat(jdbc.queryForMap("select * from screen_prepared_days where universe_id = 'screened-lists' and trading_day = ?", day))
                .containsEntry("status", "READY").containsEntry("members", 2).containsEntry("fresh", 2);
        assertThat(facts("SCRA", day)).containsEntry("status", "FRESH");
        assertThat(facts("SCRA", day).get("outlook_classification")).isNotNull();
        // Index members are refreshed first; screened lists get what the night has left.
        ArgumentCaptor<String> symbols = ArgumentCaptor.forClass(String.class);
        verify(twelveData, atLeastOnce()).getTimeSeries(symbols.capture(), anyString(), eq(1_200));
        List<String> refreshed = symbols.getAllValues().stream().filter(symbol -> !symbol.equals(PreparedDayJob.BENCHMARK)).toList();
        assertThat(refreshed).hasSize(32);
        assertThat(refreshed.subList(30, 32)).containsExactly("SCRA", "SCRB");
        // The indexes' picker and days are unchanged by the screened lists.
        assertThat(universes.readyIndexDay()).contains(day);
        assertThat(universes.screenedListsRefreshed()).isFalse();

        // Switched off, the next night leaves them out.
        job.configureScreenedLists(false, 300, 100);
        members.rebuild(List.of("dow"));
        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.NOTHING_NEW);
        assertThat(screened()).isEmpty();
    }

    private long account() {
        org.example.stockwatch247.model.User user = new org.example.stockwatch247.model.User();
        user.setEmail("screened-" + java.util.UUID.randomUUID().toString().substring(0, 8) + "@example.com");
        user.setFirstName("Screened");
        user.setLastName("Tester");
        user.setPasswordHash("test-only-password-hash");
        user.setVerified(true);
        return users.saveAndFlush(user).getId();
    }

    /** A watchlist of {@code symbols} that its account screened {@code daysAgo} days ago. */
    private void screenedList(long account, int daysAgo, String... symbols) {
        long list = jdbc.queryForObject("insert into watchlists (user_id, name) values (?, ?) returning id", Long.class, account,
                "Screened " + daysAgo + " " + java.util.UUID.randomUUID().toString().substring(0, 6));
        for (String symbol : symbols) {
            boolean london = symbol.endsWith(".L");
            jdbc.update("""
                    insert into stock_assets (ticker_symbol, company_name, exchange, currency, instrument_type)
                    values (?, ?, ?, ?, 'EQUITY') on conflict (ticker_symbol) do nothing
                    """, symbol, symbol + " Inc.", london ? "LSE" : "NASDAQ", london ? "GBP" : "USD");
            jdbc.update("insert into watchlist_members (watchlist_id, stock_asset_id) select ?, id from stock_assets where ticker_symbol = ?",
                    list, symbol);
        }
        jdbc.update("""
                insert into screen_runs (id, user_id, universe_kind, universe_key, watchlist_id, interval, data_day, definition, cache_key,
                                         status, created_at)
                values (?, ?, 'WATCHLIST', ?, ?, 'DAILY', ?, '{}'::jsonb, ?, 'DONE', now() - make_interval(days => ?))
                """, java.util.UUID.randomUUID(), account, "watchlist:" + list, list, day, "k".repeat(64), daysAgo);
    }

    private List<String> screened() {
        return jdbc.queryForList("""
                select a.ticker_symbol from screen_universe_members m join stock_assets a on a.id = m.stock_asset_id
                where m.universe_id = 'screened-lists'
                """, String.class);
    }

    @Test
    void offTheJobNeitherOpensNorWorks() {
        PreparedDayJob off = new PreparedDayJob(jdbc, null, null, budget, null, null, null, null, false, "dow", 20_000);

        assertThat(off.open(false)).isEqualTo(PreparedDayJob.Outcome.OFF);
        assertThat(off.work()).isZero();
        verifyNoInteractions(twelveData);
        assertThat(PreparedDayJob.universes(" Dow, sp500 ,dow")).containsExactly("dow", "sp500");
    }

    @Test
    void aProbeNeitherProviderReachesOpensNoNight() {
        // Old stored rows say nothing about which day the providers have: with neither answering, nothing opens.
        jdbc.update("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, source, updated_at)
                values ('AAPL', '1d', ?, 10, 11, 9, 10, 5, 'TWELVE_DATA', current_timestamp), ('MSFT', '1d', ?, 10, 11, 9, 10, 5, 'TWELVE_DATA', current_timestamp)
                """, day.atStartOfDay(ZoneOffset.UTC).toEpochSecond(), day.atStartOfDay(ZoneOffset.UTC).toEpochSecond());
        when(twelveData.getTimeSeries(anyString(), anyString(), anyInt()))
                .thenThrow(new IllegalStateException("Twelve Data API key is not configured."));

        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.PROVIDER_UNREACHABLE);
        assertThat(jdbc.queryForObject("select count(*) from screen_prepared_days", Integer.class)).isZero();
        assertThat(pending()).isZero();
        assertThat(job.work()).isZero();
        assertThat(universes.readyIndexDay()).isEmpty();
    }

    @Test
    void preparesTheDowFromTwelveDataAndClosesTheDayReady() {
        assertThat(universes.readyIndexDay()).isEmpty();

        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();

        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("members", 30).containsEntry("fresh", 30)
                .containsEntry("not_checked", 0).containsEntry("requests_used", 30).containsEntry("final_pass", false);
        assertThat(universes.readyIndexDay()).contains(day);
        // The probe asked 30 bars of three members; each member then got one whole window (a new stock has no rows).
        verify(twelveData, times(3)).getTimeSeries(not(eq(PreparedDayJob.BENCHMARK)), anyString(), eq(30));
        verify(twelveData, times(30)).getTimeSeries(not(eq(PreparedDayJob.BENCHMARK)), anyString(), eq(1_200));
        // The S&P 500 for the outlook's market-relative vote: its whole window once.
        verify(twelveData).getTimeSeries(eq(PreparedDayJob.BENCHMARK), anyString(), eq(1_200));
        Map<String, Object> aapl = facts("AAPL", day);
        assertThat(aapl).containsEntry("status", "FRESH").containsEntry("volume", volume(day)).containsEntry("benchmark_vote_dropped", false);
        assertThat(aapl.get("outlook_classification")).asString().endsWith(" outlook");
        assertThat(jdbc.queryForObject("select count(*) from screen_member_facts where outlook_classification is not null", Integer.class))
                .isEqualTo(30);
        assertThat(universes.outlookDay()).contains(day);
        assertThat((BigDecimal) aapl.get("close")).isEqualByComparingTo(BigDecimal.valueOf(price("AAPL", day)));
        assertThat((BigDecimal) aapl.get("previous_close")).isEqualByComparingTo(BigDecimal.valueOf(price("AAPL", day.minusDays(day.getDayOfWeek() == DayOfWeek.MONDAY ? 3 : 1))));
        assertThat(jdbc.queryForObject("select count(*) from analysis_requests where priority = 4 and interval = 'DAILY'", Integer.class))
                .isEqualTo(30);
        assertThat(jdbc.queryForObject("select count(*) from candles where symbol = 'AAPL' and time_interval = '1d' and source = 'TWELVE_DATA'",
                Integer.class)).isEqualTo(1_200);

        // The same night again: the probe stocks are within their cooldown and nothing is newer.
        clearInvocations(twelveData);
        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.NOTHING_NEW);
        assertThat(job.open(true)).isEqualTo(PreparedDayJob.Outcome.NOTHING_NEW);
        verify(twelveData, never()).getTimeSeries(anyString(), anyString(), anyInt());

        // The next day: whole windows need only the newest 30 bars, and the probe already brought its three stocks up to date.
        LocalDate next = day.plusDays(day.getDayOfWeek() == DayOfWeek.FRIDAY ? 3 : 1);
        day = next;
        jdbc.update("update market_data_sync_state set last_success_at = now() - interval '1 day'");
        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();
        verify(twelveData, times(30)).getTimeSeries(not(eq(PreparedDayJob.BENCHMARK)), anyString(), eq(30));
        verify(twelveData).getTimeSeries(eq(PreparedDayJob.BENCHMARK), anyString(), eq(30));
        assertThat(dayRow()).containsEntry("requests_used", 27);
        verify(twelveData, never()).getTimeSeries(anyString(), anyString(), eq(1_200));
        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 30);
        assertThat(universes.readyIndexDay()).contains(next);
        assertThat(universes.outlookDay()).contains(next);
    }

    @Test
    void aMemberStoredAsAnotherMarketsListingIsNeitherDownloadedNorChanged() {
        String foreign = member(0);
        String seatAbroad = member(1);
        jdbc.update("""
                insert into stock_assets (ticker_symbol, company_name, exchange, mic_code, country, currency, instrument_type)
                values (?, 'Vienna Listing', 'VSE', 'XWBO', 'Austria', 'EUR', 'EQUITY'),
                       (?, 'Seat Abroad', 'NasdaqGS', 'XNMS', 'Switzerland', 'USD', 'EQUITY')
                """, foreign, seatAbroad);
        jdbc.update("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, source, updated_at)
                values (?, '1d', ?, 10, 11, 9, 10, 5, 'YAHOO_FINANCE', current_timestamp)
                """, foreign, timestamp(day));

        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();
        assertThat(facts(foreign, day)).containsEntry("status", "SKIPPED").containsEntry("last_error", PreparedDayJob.FOREIGN_LISTING)
                .containsEntry("close", null).containsEntry("outlook_classification", null);
        assertThat(facts(seatAbroad, day)).containsEntry("status", "FRESH");
        assertThat(dayRow()).as("the day is whole without it").containsEntry("status", "READY").containsEntry("members", 30)
                .containsEntry("fresh", 29).containsEntry("not_checked", 1);

        // The 05:00 pass looks at it again, in case its row was corrected meanwhile.
        assertThat(job.open(true)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();
        assertThat(facts(foreign, day)).containsEntry("status", "SKIPPED");
        verify(twelveData, never()).getTimeSeries(eq(foreign), anyString(), anyInt());
        verify(yahoo, never()).getTimeSeries(eq(foreign), anyString(), anyInt());

        assertThat(universes.indexMembers("dow")).hasSize(30)
                .filteredOn(member -> member.listing() != ScreenUniverses.Listing.US)
                .singleElement().satisfies(member -> {
                    assertThat(member.symbol()).isEqualTo(foreign);
                    assertThat(member.listing()).isEqualTo(ScreenUniverses.Listing.NOT_US);
                });
        assertThat(jdbc.queryForMap("select company_name, exchange, mic_code, currency from stock_assets where ticker_symbol = ?", foreign))
                .containsEntry("company_name", "Vienna Listing").containsEntry("exchange", "VSE").containsEntry("mic_code", "XWBO")
                .containsEntry("currency", "EUR");
        assertThat(jdbc.queryForObject("select count(*) from candles where symbol = ?", Integer.class, foreign)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from analysis_requests where stock_asset_id = (select id from stock_assets where ticker_symbol = ?)",
                Integer.class, foreign)).isZero();
    }

    @Test
    void outlooksDropTheMarketVoteWithoutTheBenchmarksDay() {
        // A plan that doesn't serve the index, and no rows of it stored: the vote can't be counted (plan §1.6, N7).
        when(twelveData.getTimeSeries(eq(PreparedDayJob.BENCHMARK), anyString(), anyInt())).thenThrow(new IllegalStateException("**symbol** not available"));

        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();

        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 30);
        assertThat(jdbc.queryForObject("select count(*) from screen_member_facts where benchmark_vote_dropped and outlook_classification is not null",
                Integer.class)).isEqualTo(30);
        assertThat(job.benchmarkUsable(day)).isFalse();
    }

    @Test
    void outlooksCountTheMarketVoteFromFallbackBenchmarkRows() {
        // The same plan, with the index's rows from Yahoo Finance: fallback data, so the vote counts (decision of 2026-12-20).
        when(twelveData.getTimeSeries(eq(PreparedDayJob.BENCHMARK), anyString(), anyInt())).thenThrow(new IllegalStateException("**symbol** not available"));
        yahooWindow(PreparedDayJob.BENCHMARK);

        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();

        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 30);
        assertThat(jdbc.queryForObject("select count(*) from screen_member_facts where benchmark_vote_dropped", Integer.class)).isZero();
        assertThat(job.benchmarkUsable(day)).isTrue();
    }

    @Test
    void windowsTwelveDataCannotReplaceAreReadAsFallbackAndLongStaleMembersWaitAWeek() {
        String persistent = member(0);
        String replaced = member(1);
        String longStale = member(2);
        String briefStale = member(3);
        job.open(false);
        // Yahoo rows already fill these windows; Twelve Data has only 300 bars of the first.
        yahooWindow(persistent);
        yahooWindow(replaced);
        history.put(persistent, 300);
        ends.put(longStale, minusSessions(day, 15));
        ends.put(briefStale, minusSessions(day, 2));
        workUntilDone();

        // Its Yahoo rows count as fallback data: fresh, recorded, and still in the nightly queue.
        assertThat(facts(persistent, day)).containsEntry("status", "FRESH");
        assertThat(state(persistent)).containsEntry("source_persistent_since", today()).containsEntry("whole_download_on", today());
        assertThat(state(persistent).get("next_attempt_on")).isNull();
        assertThat((String) state(persistent).get("source_failing_dates")).isNotBlank();
        assertThat(facts(replaced, day)).containsEntry("status", "FRESH");
        assertThat(jdbc.queryForObject("select count(*) from candles where symbol = ? and source = 'YAHOO_FINANCE'", Integer.class, replaced))
                .isZero();
        assertThat(facts(longStale, day)).containsEntry("status", "STALE");
        assertThat(state(longStale)).containsEntry("next_attempt_on", today().plusDays(7));
        assertThat(facts(briefStale, day)).containsEntry("status", "STALE");
        assertThat(state(briefStale).get("next_attempt_on")).isNull();
        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 28).containsEntry("not_checked", 2);

        // 05:00: the failures are retried, except those waiting for their date.
        clearInvocations(twelveData);
        ends.remove(briefStale);
        assertThat(job.open(true)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();
        verify(twelveData, times(1)).getTimeSeries(eq(briefStale), anyString(), anyInt());
        verify(twelveData, never()).getTimeSeries(eq(persistent), anyString(), anyInt());
        verify(twelveData, never()).getTimeSeries(eq(longStale), anyString(), anyInt());
        assertThat(facts(briefStale, day)).containsEntry("status", "FRESH");
        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 29).containsEntry("not_checked", 1);

        // The next weekday: the member with fallback rows gets the usual 30 bars; its next whole download is a month away.
        clearInvocations(twelveData);
        day = weekdayAfter(day);
        jdbc.update("update market_data_sync_state set last_success_at = now() - interval '1 day'");
        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();
        verify(twelveData).getTimeSeries(eq(persistent), eq("1day"), eq(PreparedDayJob.DELTA_BARS));
        verify(twelveData, never()).getTimeSeries(eq(persistent), anyString(), eq(1_200));
        assertThat(facts(persistent, day)).containsEntry("status", "FRESH");
        assertThat(state(persistent)).containsEntry("source_persistent_since", today());
    }

    @Test
    void creditsRunningOutLeaveTheDayPreparingUntilTheFiveOClockPassEndsItPartial() {
        // Without the Yahoo Finance fallback. Opening measures once, then the first slice may spend 5.
        job.configureYahooFallback(false, 0);
        when(budget.measure()).thenReturn(allowance(5), allowance(5), allowance(0));

        job.open(false);
        workUntilDone();

        assertThat(dayRow()).containsEntry("status", "PREPARING").containsEntry("fresh", 5).containsEntry("requests_used", 5);
        assertThat(pending()).isEqualTo(25);
        assertThat(universes.readyIndexDay()).isEmpty();

        assertThat(job.open(true)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();
        assertThat(dayRow()).containsEntry("status", "PARTIAL").containsEntry("fresh", 5).containsEntry("not_checked", 25)
                .containsEntry("final_pass", true);
        assertThat(pending()).isZero();
        assertThat(universes.readyIndexDay()).contains(day);
    }

    @Test
    void creditsRunningOutHandTheRestOfTheNightToYahooFinance() {
        // Decision of 2026-12-20. Opening measures once, then the first slice may spend 5.
        when(budget.measure()).thenReturn(allowance(5), allowance(5), allowance(0));
        yahooServes();
        job.configureWeekly(true);
        job.configureMonthly(false);

        job.open(false);
        workUntilDone();

        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 30).containsEntry("requests_used", 5);
        assertThat(pending()).isZero();
        assertThat(universes.readyIndexDay()).contains(day);
        assertThat(jdbc.queryForObject("""
                select count(distinct symbol) from candles where time_interval = '1d' and source = 'YAHOO_FINANCE' and symbol <> ?
                """, Integer.class, PreparedDayJob.BENCHMARK)).as("members Twelve Data's 5 credits didn't cover (2 each with the week)")
                .isEqualTo(27);
        // A member without rows got its whole window from Yahoo Finance.
        String late = jdbc.queryForObject("""
                select symbol from candles where time_interval = '1d' and source = 'YAHOO_FINANCE' and symbol <> all (?)
                group by symbol having count(*) = 1200 limit 1
                """, String.class, (Object) PreparedDayJob.PROBE.toArray(String[]::new));
        assertThat(facts(late, day)).containsEntry("status", "FRESH");
        // Weekly candles too: D's week is missing, so Yahoo Finance fills it.
        assertThat(jdbc.queryForObject("select count(*) from candles where symbol = ? and time_interval = '1wk' and source = 'YAHOO_FINANCE'",
                Integer.class, late)).isPositive();
        verify(yahoo, never()).getTimeSeries(anyString(), eq("1d"), eq(PreparedDayJob.DELTA_BARS));

        // The next day without credits: a 30-bar delta from Yahoo Finance, and the Twelve Data rows it overlaps stay.
        String early = jdbc.queryForObject("""
                select symbol from candles where time_interval = '1d' and source = 'TWELVE_DATA' and symbol <> all (?) and symbol <> ?
                group by symbol having count(*) = 1200 limit 1
                """, String.class, PreparedDayJob.PROBE.toArray(String[]::new), PreparedDayJob.BENCHMARK);
        assertThat(facts(early, day)).containsEntry("status", "FRESH");
        LocalDate previous = day;
        day = day.plusDays(day.getDayOfWeek() == DayOfWeek.FRIDAY ? 3 : 1);
        allow(0);
        jdbc.update("update market_data_sync_state set last_success_at = now() - interval '1 day'");
        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();
        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 30).containsEntry("requests_used", 0);
        verify(yahoo).getTimeSeries(eq(early), eq("1d"), eq(PreparedDayJob.DELTA_BARS));
        assertThat(jdbc.queryForObject("select source from candles where symbol = ? and time_interval = '1d' and timestamp = ?",
                String.class, early, timestamp(previous))).isEqualTo("TWELVE_DATA");
        assertThat(jdbc.queryForObject("select source from candles where symbol = ? and time_interval = '1d' and timestamp = ?",
                String.class, early, timestamp(day))).isEqualTo("YAHOO_FINANCE");
    }

    @Test
    void withoutTwelveDataTheWholeNightComesFromYahooFinance() {
        // No key: the probe, the benchmark and every member come from Yahoo Finance, as fallback data.
        when(twelveData.getTimeSeries(anyString(), anyString(), anyInt()))
                .thenThrow(new IllegalStateException("Twelve Data API key is not configured."));
        yahooServes();

        assertThat(job.open(false)).isEqualTo(PreparedDayJob.Outcome.OPENED);
        workUntilDone();

        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 30);
        assertThat(universes.readyIndexDay()).contains(day);
        assertThat(facts("AAPL", day)).containsEntry("status", "FRESH").containsEntry("benchmark_vote_dropped", false);
        assertThat(jdbc.queryForObject("select count(*) from candles where time_interval = '1d' and source is distinct from 'YAHOO_FINANCE'",
                Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from candles where symbol = ? and time_interval = '1d'", Integer.class,
                PreparedDayJob.BENCHMARK)).isGreaterThanOrEqualTo(PreparedDayJob.WINDOW);
    }

    @Test
    void aYahooFinanceThatRefusesRequestsMakesTheNightWaitAMinute() {
        job.configureWeekly(false);
        job.configureMonthly(false);
        when(budget.measure()).thenReturn(allowance(5), allowance(5), allowance(0));
        when(yahoo.getTimeSeries(anyString(), anyString(), anyInt())).thenThrow(YahooFinanceService.ProviderUnavailableException.class);

        job.open(false);
        int handled = job.work();

        assertThat(handled).isEqualTo(5);
        assertThat(job.work()).as("the next slice waits for the next minute").isZero();
        assertThat(pending()).isEqualTo(25);
        assertThat(dayRow()).containsEntry("status", "PREPARING").containsEntry("fresh", 5);
    }

    @Test
    void aStockYahooFinanceKeepsRefusingDoesNotHoldUpTheOthers() {
        allow(0);
        yahooServes();
        job.open(false);
        // The first in the queue: every slice used to start with it, be refused, and end there.
        String refused = jdbc.queryForObject("""
                select upper(a.ticker_symbol) from screen_member_facts f join stock_assets a on a.id = f.stock_asset_id
                where f.status = 'PENDING' and upper(a.ticker_symbol) <> all (?) order by f.stock_asset_id limit 1
                """, String.class, (Object) PreparedDayJob.PROBE.toArray(String[]::new));
        when(yahoo.getTimeSeries(eq(refused), anyString(), anyInt())).thenThrow(YahooFinanceService.ProviderUnavailableException.class);

        nextSlice();
        nextSlice();

        assertThat(pending()).as("everyone but the refused stock").isEqualTo(1);
        assertThat(facts(refused, day)).containsEntry("status", "PENDING").containsEntry("attempts", 0);
        assertThat(job.work()).as("it waits; nothing else is left").isZero();

        for (int refusal = 0; refusal < PreparedDayJob.OWN_REFUSALS && pending() > 0; refusal++) {
            assertThat(dayRow()).containsEntry("status", "PREPARING");
            heldBackStocksAreDue();
            // Others are served in between, here by the benchmark's download.
            ReflectionTestUtils.setField(job, "yahooAnswered", System.nanoTime());
            nextSlice();
        }

        assertThat(facts(refused, day)).containsEntry("status", "MISSING");
        assertThat(dayRow()).as("the day still closes").containsEntry("status", "READY").containsEntry("fresh", 29);
    }

    @Test
    void anUnreachableYahooFinanceGivesUpNoStock() {
        allow(0);
        yahooServes();
        job.open(false);
        when(yahoo.getTimeSeries(anyString(), anyString(), anyInt())).thenThrow(YahooFinanceService.ProviderUnavailableException.class);
        nextSlice();
        int queued = pending();

        for (int minute = 0; minute < 40; minute++) {
            heldBackStocksAreDue();
            nextSlice();
        }
        assertThat(pending()).isEqualTo(queued);

        org.mockito.Mockito.reset(yahoo);
        yahooServes();
        heldBackStocksAreDue();
        nextSlice();
        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 30);
    }

    private void nextSlice() {
        ReflectionTestUtils.setField(job, "nextMinute", Instant.EPOCH);
        job.work();
    }

    private void heldBackStocksAreDue() {
        jdbc.update("update screen_member_facts set lease_until = null where status = 'PENDING'");
    }

    @Test
    void aUsedMinuteEndsTheSliceAtOnceAndTheMemberWaitsInTheQueue() {
        String limited = member(4);
        job.open(false);
        when(twelveData.getTimeSeries(eq(limited), anyString(), anyInt()))
                .thenThrow(new MarketDataProviderRequestBudget.BudgetUnavailableException("minute", "MINUTE"))
                .thenAnswer(call -> bars(call.getArgument(0), call.getArgument(2)));

        long started = System.nanoTime();
        int first = job.work();
        assertThat(first).isLessThan(30);
        assertThat(job.work()).as("the next slice waits for the next minute without sleeping").isZero();
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(5_000);
        assertThat(facts(limited, day)).containsEntry("status", "PENDING").containsEntry("attempts", 0);
        assertThat(dayRow()).containsEntry("status", "PREPARING");

        ReflectionTestUtils.setField(job, "nextMinute", Instant.EPOCH);
        workUntilDone();
        assertThat(facts(limited, day)).containsEntry("status", "FRESH");
        assertThat(dayRow()).containsEntry("status", "READY").containsEntry("fresh", 30);
        verify(twelveData, atLeastOnce()).getTimeSeries(eq(limited), anyString(), anyInt());
    }

    // ------------------------------------------------------------------ helpers

    private void workUntilDone() {
        for (int slice = 0; slice < 10 && job.work() > 0; slice++) {
            // Each slice ends when the queue is empty or credits run out.
        }
    }

    private List<MarketDataBar> bars(String symbol, int size) {
        LocalDate end = ends.getOrDefault(symbol, day);
        int count = Math.min(size, history.getOrDefault(symbol, Integer.MAX_VALUE));
        List<MarketDataBar> bars = new ArrayList<>();
        for (LocalDate date = end; bars.size() < count; date = date.minusDays(1)) {
            if (date.getDayOfWeek() == DayOfWeek.SATURDAY || date.getDayOfWeek() == DayOfWeek.SUNDAY) continue;
            double close = price(symbol, date);
            bars.addFirst(new MarketDataBar(symbol, date.atStartOfDay(ZoneOffset.UTC).toEpochSecond(), close, close + 1, close - 1, close,
                    volume(date)));
        }
        return bars;
    }

    /** Weekly bars dated by their Monday, as Twelve Data's are stored, up to the week of the symbol's last day. */
    private List<MarketDataBar> weeks(String symbol, int size) {
        LocalDate monday = ends.getOrDefault(symbol, day).with(java.time.temporal.TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        int count = Math.min(size, weeklyHistory.getOrDefault(symbol, Integer.MAX_VALUE));
        List<MarketDataBar> bars = new ArrayList<>();
        for (LocalDate date = monday; bars.size() < count; date = date.minusWeeks(1)) {
            double close = price(symbol, date);
            bars.addFirst(new MarketDataBar(symbol, date.atStartOfDay(ZoneOffset.UTC).toEpochSecond(), close, close + 2, close - 2, close,
                    volume(date) * 5));
        }
        return bars;
    }

    /** Monthly bars dated by the month's first day, as Twelve Data's are stored, up to the month of the symbol's last day. */
    private List<MarketDataBar> months(String symbol, int size) {
        LocalDate first = ends.getOrDefault(symbol, day).withDayOfMonth(1);
        int count = Math.min(size, monthlyHistory.getOrDefault(symbol, Integer.MAX_VALUE));
        List<MarketDataBar> bars = new ArrayList<>();
        for (LocalDate date = first; bars.size() < count; date = date.minusMonths(1)) {
            double close = price(symbol, date);
            bars.addFirst(new MarketDataBar(symbol, date.atStartOfDay(ZoneOffset.UTC).toEpochSecond(), close, close + 4, close - 4, close,
                    volume(date) * 20));
        }
        return bars;
    }

    private static long timestamp(LocalDate date) {
        return date.atStartOfDay(ZoneOffset.UTC).toEpochSecond();
    }

    private static double price(String symbol, LocalDate date) {
        return 50 + Math.floorMod(symbol.hashCode(), 50) + date.toEpochDay() % 37;
    }

    private static long volume(LocalDate date) {
        return 1_000_000L + date.getDayOfYear();
    }

    /** 1,199 Yahoo rows ending on D, with prices Twelve Data does not repeat. */
    private void yahooWindow(String symbol) {
        List<Object[]> rows = new ArrayList<>();
        LocalDate date = day;
        while (rows.size() < PreparedDayJob.WINDOW) {
            if (date.getDayOfWeek() != DayOfWeek.SATURDAY && date.getDayOfWeek() != DayOfWeek.SUNDAY) {
                rows.add(new Object[]{symbol, date.atStartOfDay(ZoneOffset.UTC).toEpochSecond()});
            }
            date = date.minusDays(1);
        }
        jdbc.batchUpdate("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, source, updated_at)
                values (?, '1d', ?, 10, 11, 9, 10, 5, 'YAHOO_FINANCE', current_timestamp)
                """, rows);
    }

    private String member(int index) {
        return dow.stream().filter(symbol -> !PreparedDayJob.PROBE.contains(symbol)).toList().get(index);
    }

    /** Yahoo Finance serves what the Twelve Data stubs would, by its own interval names. */
    private void yahooServes() {
        when(yahoo.getTimeSeries(anyString(), anyString(), anyInt())).thenAnswer(call -> switch ((String) call.getArgument(1)) {
            case "1wk" -> weeks(call.getArgument(0), call.getArgument(2));
            case "1mo" -> months(call.getArgument(0), call.getArgument(2));
            default -> bars(call.getArgument(0), call.getArgument(2));
        });
    }
    private void allow(int allowed) {
        when(budget.measure()).thenReturn(allowance(allowed));
    }

    private static ScreenRefreshBudget.Allowance allowance(int allowed) {
        return new ScreenRefreshBudget.Allowance(760, 0, 0, 0, false, allowed, allowed);
    }

    private Map<String, Object> dayRow() {
        return jdbc.queryForMap("select * from screen_prepared_days where universe_id = 'dow' and trading_day = ?", day);
    }

    private Map<String, Object> facts(String symbol, LocalDate date) {
        return jdbc.queryForMap("""
                select f.* from screen_member_facts f join stock_assets a on a.id = f.stock_asset_id
                where upper(a.ticker_symbol) = ? and f.candle_timestamp = ?
                """, symbol, date.atStartOfDay(ZoneOffset.UTC).toEpochSecond());
    }

    private Map<String, Object> state(String symbol) {
        Map<String, Object> state = new HashMap<>(jdbc.queryForMap("""
                select s.* from screen_member_state s join stock_assets a on a.id = s.stock_asset_id where upper(a.ticker_symbol) = ?
                """, symbol));
        state.replaceAll((key, value) -> value instanceof java.sql.Date date ? date.toLocalDate() : value);
        return state;
    }

    private int pending() {
        return jdbc.queryForObject("select count(*) from screen_member_facts where status = 'PENDING'", Integer.class);
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    private static LocalDate weekdayAfter(LocalDate date) {
        LocalDate next = date.plusDays(1);
        while (next.getDayOfWeek() == DayOfWeek.SATURDAY || next.getDayOfWeek() == DayOfWeek.SUNDAY) next = next.plusDays(1);
        return next;
    }

    private static LocalDate weekday(LocalDate date) {
        while (date.getDayOfWeek() == DayOfWeek.SATURDAY || date.getDayOfWeek() == DayOfWeek.SUNDAY) date = date.minusDays(1);
        return date;
    }

    private static LocalDate minusSessions(LocalDate date, int sessions) {
        LocalDate result = date;
        for (int left = sessions; left > 0; ) {
            result = result.minusDays(1);
            if (result.getDayOfWeek() != DayOfWeek.SATURDAY && result.getDayOfWeek() != DayOfWeek.SUNDAY) left--;
        }
        return result;
    }
}
