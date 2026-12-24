package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.service.BackgroundJobDispatcher;
import org.example.stockwatch247.service.CandleCompletionService;
import org.example.stockwatch247.service.ElliottAlertInputs;
import org.example.stockwatch247.service.MarketDataProviderRequestBudget;
import org.example.stockwatch247.service.MarketDataService;
import org.example.stockwatch247.service.YahooFinanceService;
import org.example.stockwatch247.service.TechnicalOutlookService;
import org.example.stockwatch247.service.UsListings;
import org.example.stockwatch247.service.customalert.ElliottHistoryStore;
import org.example.stockwatch247.service.customalert.SharedAnalysisStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The screener's prepared days (docs/market-screener-plan.md §1.9, §2.3–§2.6, PR C1): the members of the configured US
 * indexes, kept current from Twelve Data inside the credits that checks leave, and from Yahoo Finance as fallback for
 * what those credits or Twelve Data can't cover (decision of 2026-12-20).
 * <ol>
 *     <li><b>Opening</b> (00:15 and 05:00 UTC, Tuesday to Saturday, one instance): membership from the snapshot; a probe
 *     of three Dow members finds the day D the provider has (a holiday probes no newer day and costs three credits);
 *     each member gets a PENDING row for D. The 05:00 pass also retries the night's failures. A server that was off at
 *     both times opens the missed night when it starts ({@link #catchUp()}).</li>
 *     <li><b>Slices</b> (the {@code universe-day} queue, 20 seconds, any instance): claim PENDING members with a lease.
 *     A member already on D whose window came from Twelve Data needs nothing; others get one download, except a ticker
 *     stored as another market's listing, which is skipped. A slice pauses while alert checks run, goes on from Yahoo
 *     Finance at the end of the credits checks leave ({@link ScreenRefreshBudget}; with the fallback off it stops
 *     there), and returns when the screener's minute is used or Yahoo Finance refuses requests: the next dispatch after
 *     the minute goes on. Only the Yahoo Finance pacing (2 seconds between its requests) sleeps.</li>
 *     <li><b>Closing</b>: a slice that leaves no PENDING member closes the day READY. Without the fallback, the 05:00
 *     pass skips members its credits cannot reach and ends the day PARTIAL.</li>
 * </ol>
 * Fresh members get close, previous close and volume for D and a SCREENED pattern request (CPU in the analysis store's
 * own lanes). Off unless {@code screener.refresh.enabled}.
 */
@Service
public class PreparedDayJob {
    private static final Logger log = LoggerFactory.getLogger(PreparedDayJob.class);
    static final List<String> PROBE = List.of("AAPL", "MSFT", "JPM");
    /** Rows a screen reads (§1.7, N1). */
    static final int WINDOW = 1_199;
    static final int DELTA_BARS = 30;
    static final int HOURLY_BARS = 5_000;
    /** Weekly candles a download brings: more than the 1,199-row window spans (about 240 weeks). */
    static final int WEEKLY_BARS = 260;
    /** Monthly candles a download brings: 20 years, enough for a 200-month average. */
    static final int MONTHLY_BARS = 240;
    static final int STALE_SESSIONS_BEFORE_WEEKLY = 10;
    static final int RETRY_DAYS = 30;
    /** Refusals of a stock while others are served, after which the night goes on without it. */
    static final int OWN_REFUSALS = 2;
    static final String OUT_OF_CREDITS = "Out of the night's credits";
    static final String FOREIGN_LISTING = "The ticker is stored as a listing outside the US";
    /** The outlook's market-relative vote compares with the S&P 500 (plan §1.6). */
    static final String BENCHMARK = "^GSPC";
    /** Daily rows the market comparison reads ({@code TechnicalOutlookService.MARKET_HISTORY_CANDLES}). */
    static final int BENCHMARK_ROWS = 420;
    private static final long OPEN_LOCK = 7_510_116L;
    /** A catch-up that reaches no provider (a computer still connecting) tries again this much later, this many times... */
    static final Duration CATCH_UP_RETRY = Duration.ofMinutes(10);
    static final int CATCH_UP_TRIES = 6;
    /** ...and then this much later, as it does while the providers don't have the missed day. */
    static final Duration CATCH_UP_WAIT = Duration.ofHours(1);
    /** How far back a missed opening is looked for: more than any gap between two openings. */
    private static final Duration DUE_LOOKBACK = Duration.ofDays(14);

    private final JdbcTemplate jdbc;
    private final MarketDataService market;
    private final ScreenUniverseMembers members;
    private final ScreenRefreshBudget budget;
    private final CandleCompletionService completion;
    private final MarketDataProviderRequestBudget requests;
    private final ObjectProvider<SharedAnalysisStore> store;
    private final ObjectProvider<ElliottHistoryStore> checks;
    private final boolean enabled;
    private final List<String> universes;
    private final long sliceMillis;
    private final String owner = "prepared-day-" + UUID.randomUUID();
    private BackgroundJobDispatcher dispatcher;
    private TechnicalOutlookService outlooks;
    private boolean screenedLists;
    private int screenedMax = 300;
    private int screenedPerAccount = 100;
    private boolean weekly = true;
    private boolean monthly = true;
    /** Decision of 2026-12-20: Yahoo Finance fills in what the night's Twelve Data credits can't. */
    private boolean yahooFallback = true;
    private long yahooIntervalNanos = java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
    private long lastYahooRequest;
    private final Object yahooPace = new Object();
    private final java.util.concurrent.atomic.AtomicInteger yahooCount = new java.util.concurrent.atomic.AtomicInteger();
    /** The screener's minute was used: this instance's slices wait until then. */
    private volatile Instant nextMinute = Instant.EPOCH;
    /** When Yahoo Finance last answered, and the stocks it refused since the night opened. */
    private volatile long yahooAnswered = System.nanoTime();
    private final Map<Long, Refusals> refusals = new java.util.concurrent.ConcurrentHashMap<>();
    private boolean catchUpEnabled;
    /** The two openings' schedules; null when switched off ("-"). */
    private CronExpression firstPass;
    private CronExpression finalPass;
    /** The night missed before this start is prepared, or left to the next scheduled opening. */
    private volatile boolean caughtUp;
    private volatile Instant nextCatchUp = Instant.EPOCH;
    private int catchUpTries;
    /** A day the catch-up opened from Yahoo Finance alone, which didn't have the missed one yet. */
    private volatile LocalDate yahooOnlyDay;

    /** {@code own}: refusals while other stocks were served, so they are about this stock. */
    private record Refusals(int own, long at) { }
    private volatile Instant pauseLogged = Instant.EPOCH;

    public PreparedDayJob(JdbcTemplate jdbc, MarketDataService market, ScreenUniverseMembers members, ScreenRefreshBudget budget,
                          CandleCompletionService completion, MarketDataProviderRequestBudget requests,
                          ObjectProvider<SharedAnalysisStore> store, ObjectProvider<ElliottHistoryStore> checks,
                          @Value("${screener.refresh.enabled:false}") boolean enabled,
                          @Value("${screener.refresh.universes:dow}") String universes,
                          @Value("${screener.refresh.slice-ms:20000}") long sliceMillis) {
        this.jdbc = jdbc;
        this.market = market;
        this.members = members;
        this.budget = budget;
        this.completion = completion;
        this.requests = requests;
        this.store = store;
        this.checks = checks;
        this.enabled = enabled;
        this.universes = universes(universes);
        this.sliceMillis = Math.max(1_000, sliceMillis);
    }

    @Autowired(required = false)
    void configureDispatcher(BackgroundJobDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Autowired(required = false)
    void configureOutlooks(TechnicalOutlookService outlooks) {
        this.outlooks = outlooks;
    }

    /** Decision 8 (plan §2.11): the night also refreshes the members of watchlists screened in the last week. */
    @Autowired
    void configureScreenedLists(@Value("${screener.refresh.screened-lists.enabled:false}") boolean enabled,
                                @Value("${screener.refresh.screened-lists.max-stocks:300}") int maxStocks,
                                @Value("${screener.refresh.screened-lists.max-stocks-per-account:100}") int perAccount) {
        this.screenedLists = enabled;
        this.screenedMax = Math.max(0, maxStocks);
        this.screenedPerAccount = Math.max(0, perAccount);
    }

    /**
     * Decisions of 2026-12-19 and 2026-12-20: the night also keeps its stocks' weekly candles current (index members and
     * stocks of screened watchlists alike), on any Twelve Data plan.
     */
    @Autowired
    void configureWeekly(@Value("${screener.refresh.weekly.enabled:true}") boolean enabled) {
        this.weekly = enabled;
    }

    /** Decision of 2026-12-20: and their monthly candles, once a month. */
    @Autowired
    void configureMonthly(@Value("${screener.refresh.monthly.enabled:true}") boolean enabled) {
        this.monthly = enabled;
    }

    /**
     * Decision of 2026-12-20: Yahoo Finance is the night's fallback, so the indexes are prepared without a paid Twelve
     * Data plan. Its requests are paced ({@code interval}, 2 s by default: the three indexes take about 20 minutes).
     */
    @Autowired
    void configureYahooFallback(@Value("${screener.refresh.yahoo-fallback.enabled:true}") boolean enabled,
                                @Value("${screener.refresh.yahoo-fallback.interval-ms:2000}") long intervalMillis) {
        this.yahooFallback = enabled;
        this.yahooIntervalNanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0, intervalMillis));
    }

    /**
     * Decision of 2026-12-23: a night missed while the server was off is prepared when it starts. Unless set, it follows
     * {@code alerts.schedule.enabled}: a server started without its schedules has missed nothing.
     */
    @Autowired
    void configureCatchUp(@Value("${screener.refresh.catch-up.enabled:${alerts.schedule.enabled:true}}") boolean enabled,
                          @Value("${screener.refresh.cron:0 15 0 * * TUE-SAT}") String cron,
                          @Value("${screener.refresh.retry-cron:0 0 5 * * TUE-SAT}") String retryCron) {
        this.catchUpEnabled = enabled;
        this.firstPass = schedule(cron);
        this.finalPass = schedule(retryCron);
        this.caughtUp = false;
        this.nextCatchUp = Instant.EPOCH;
        this.catchUpTries = 0;
        this.yahooOnlyDay = null;
    }

    private static CronExpression schedule(String cron) {
        return cron == null || Scheduled.CRON_DISABLED.equals(cron.strip()) ? null : CronExpression.parse(cron);
    }

    /** The universes a night prepares: the configured indexes, then the screened lists when they are on. */
    private List<String> tonightsUniverses() {
        if (!screenedLists) return universes;
        List<String> all = new ArrayList<>(universes);
        all.add(ScreenUniverseMembers.SCREENED);
        return all;
    }

    static List<String> universes(String configured) {
        List<String> result = new ArrayList<>();
        for (String part : (configured == null ? "" : configured).split(",")) {
            String id = part.strip().toLowerCase(Locale.ROOT);
            if (id.isEmpty() || result.contains(id)) continue;
            if (!ScreenUniverses.INDEXES.contains(id)) throw new IllegalStateException("Unknown screener universe: " + id);
            result.add(id);
        }
        return List.copyOf(result);
    }

    // ------------------------------------------------------------------ schedule

    @Scheduled(cron = "${screener.refresh.cron:0 15 0 * * TUE-SAT}", zone = "UTC")
    public void nightly() {
        caughtUp = true;
        open(false);
    }

    @Scheduled(cron = "${screener.refresh.retry-cron:0 0 5 * * TUE-SAT}", zone = "UTC")
    public void retry() {
        caughtUp = true;
        open(true);
    }

    /**
     * Prepares the night this server missed while it was off. It looks before the first slice (60 s), as both use the
     * {@code universe-day} queue; when a slice has the queue, it looks again a minute later. The next scheduled opening
     * ends it.
     */
    @Scheduled(fixedDelayString = "${screener.refresh.catch-up.delay-ms:60000}", initialDelayString = "${screener.refresh.catch-up.initial-delay-ms:40000}")
    public void catchUp() {
        if (!enabled || !catchUpEnabled || caughtUp || dispatcher == null || Instant.now().isBefore(nextCatchUp)) return;
        dispatcher.submit("universe-day", () -> catchUp(Instant.now()));
    }

    /** An opening that was due: its trading day (the last weekday before it) and whether it was the 05:00 pass. */
    record Due(Instant at, LocalDate day, boolean finalPass) { }

    void catchUp(Instant now) {
        if (caughtUp || now.isBefore(nextCatchUp)) return;
        Due due = lastDue(now).orElse(null);
        if (due == null || opened(due.day())) {
            // Members an interrupted night left PENDING need no opening: the slices go on with them.
            caughtUp = true;
            return;
        }
        // Set before the work, so an opening that throws waits its turn like one that reaches no provider.
        catchUpTries++;
        nextCatchUp = now.plus(catchUpTries <= CATCH_UP_TRIES ? CATCH_UP_RETRY : CATCH_UP_WAIT);
        LocalDate yahooDay = null;
        if (needsYahoo()) {
            yahooDay = yahooDay().orElse(null);
            if (yahooDay == null) {
                log.info("Screener refresh: the night of {} was missed, and Yahoo Finance can't be reached; trying again later.", due.day());
                return;
            }
        }
        if (yahooDay != null && yahooDay.isBefore(due.day())) {
            // Opened for the missed day, the stocks Twelve Data's credits don't cover would all miss it. The newest day
            // Yahoo Finance has can be prepared whole; the missed one follows when it's there (after a holiday, never).
            nextCatchUp = now.plus(CATCH_UP_WAIT);
            if (yahooDay.equals(yahooOnlyDay)) return;
            log.info("Screener refresh: the night of {} (due {}) was missed, and Yahoo Finance has no candles for it now; preparing {}"
                    + " and looking for the newer day every {} minutes.", due.day(), due.at(), yahooDay, CATCH_UP_WAIT.toMinutes());
            open(due.finalPass(), yahooDay);
            return;
        }
        log.info("Screener refresh: the night of {} (due {}) was missed; preparing it now.", due.day(), due.at());
        Outcome outcome = open(due.finalPass());
        // The next look ends the catch-up when the missed day is open. When the probe found an older one (a holiday, or
        // probe stocks refreshed minutes ago, before the provider had the day), it asks again.
        if (outcome != Outcome.PROVIDER_UNREACHABLE && outcome != Outcome.BUSY) nextCatchUp = now.plus(CATCH_UP_WAIT);
    }

    /** Whether the credits left can't cover every index stock's day, week and month, so Yahoo Finance fills in. */
    private boolean needsYahoo() {
        return yahooFallback && budget.measure().allowed() < 3L * members.snapshotSize(universes);
    }

    /** The newest completed day Yahoo Finance has for at least two probe stocks, whatever is stored. */
    private Optional<LocalDate> yahooDay() {
        long completedBefore = completion.firstIncompleteCandleTimestamp(TimeInterval.DAILY);
        List<LocalDate> newest = new ArrayList<>();
        for (String symbol : PROBE) {
            if (!paceYahoo()) return Optional.empty();
            market.newestYahooDay(symbol, completedBefore).ifPresent(timestamp -> newest.add(ScreenDataDay.dayOf(timestamp)));
        }
        return twoReach(newest);
    }

    /** The newest opening due by {@code now}; empty when neither is scheduled. */
    Optional<Due> lastDue(Instant now) {
        Instant first = lastRun(firstPass, now);
        Instant last = lastRun(finalPass, now);
        if (first == null && last == null) return Optional.empty();
        boolean isFinal = first == null || last != null && !last.isBefore(first);
        Instant at = isFinal ? last : first;
        LocalDate day = ScreenDataDay.dayOf(completion.firstIncompleteCandleTimestamp(TimeInterval.DAILY, at)).minusDays(1);
        while (day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY) day = day.minusDays(1);
        return Optional.of(new Due(at, day, isFinal));
    }

    private static Instant lastRun(CronExpression schedule, Instant now) {
        if (schedule == null) return null;
        Instant latest = null;
        ZonedDateTime next = schedule.next(now.minus(DUE_LOOKBACK).atZone(ZoneOffset.UTC));
        while (next != null && !next.toInstant().isAfter(now)) {
            latest = next.toInstant();
            next = schedule.next(next);
        }
        return latest;
    }

    /**
     * Every configured index has {@code day} or a newer one, finished or not. The code has no holiday calendar, so after
     * an exchange holiday this is false and the opening's probe finds nothing newer.
     */
    private boolean opened(LocalDate day) {
        Integer opened = jdbc.queryForObject("""
                select count(distinct universe_id) from screen_prepared_days where universe_id = any (?) and trading_day >= ?
                """, Integer.class, universes.toArray(String[]::new), day);
        return opened != null && opened == universes.size();
    }

    @Scheduled(fixedDelayString = "${screener.refresh.dispatch-delay-ms:20000}", initialDelayString = "${screener.refresh.initial-delay-ms:60000}")
    public void dispatch() {
        if (!enabled || dispatcher == null || Instant.now().isBefore(nextMinute)) return;
        Boolean pending = jdbc.queryForObject("""
                select exists (select 1 from screen_member_facts where status = 'PENDING' and (lease_until is null or lease_until < now()))
                """, Boolean.class);
        if (Boolean.TRUE.equals(pending)) dispatcher.submit("universe-day", this::work);
    }

    /**
     * §2.4: a refresh this large needs a paid plan's credits, or Yahoo Finance as fallback for what the free plan's
     * can't cover (decision of 2026-12-20).
     */
    @EventListener(ApplicationReadyEvent.class)
    public void startupCheck() {
        if (!enabled) return;
        int stocks = members.snapshotSize(universes);
        if (requests.dailyLimit() < 3_000 && stocks > 60 && yahooFallback) {
            log.info("Screener refresh on for {} ({} stocks) with a Twelve Data daily limit of {}: the stocks its credits don't cover"
                    + " come from Yahoo Finance as fallback data, one request every {} ms.", universes, stocks, requests.dailyLimit(),
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(yahooIntervalNanos));
        } else if (requests.dailyLimit() < 3_000 && stocks > 60) {
            log.error("screener.refresh.enabled is on for {} ({} stocks) with a Twelve Data daily limit of {}: that needs a paid plan."
                    + " Use screener.refresh.universes=dow and screener.refresh.reserve for a development subset.", universes, stocks,
                    requests.dailyLimit());
        } else {
            log.info("Screener refresh on for {} ({} stocks; Twelve Data daily limit {}).", universes, stocks, requests.dailyLimit());
        }
        if (weekly) {
            log.info("Screener refresh also keeps its stocks' weekly candles current: about {} more requests on each week's first"
                    + " prepared day.", stocks);
        }
        if (monthly) {
            log.info("Screener refresh also keeps its stocks' monthly candles current: about {} more requests on each month's first"
                    + " prepared day.", stocks);
        }
        if (screenedLists) {
            log.info("Screener refresh also prepares screened watchlists: up to {} stocks, {} for any one account.", screenedMax,
                    screenedPerAccount);
        }
    }

    // ------------------------------------------------------------------ opening

    public enum Outcome { OFF, BUSY, PROVIDER_UNREACHABLE, NO_DAY, NOTHING_NEW, OPENED }

    /** Opens the night's work; the 05:00 pass ({@code finalPass}) also retries members that failed. */
    public Outcome open(boolean finalPass) {
        return open(finalPass, null);
    }

    /** With {@code yahooDay}, the night of that day, from Yahoo Finance alone; otherwise the probe finds the day. */
    private Outcome open(boolean finalPass, LocalDate yahooDay) {
        if (!enabled) return Outcome.OFF;
        Outcome[] outcome = {Outcome.BUSY};
        locked(() -> outcome[0] = openLocked(finalPass, yahooDay));
        return outcome[0];
    }

    private Outcome openLocked(boolean finalPass, LocalDate yahooDay) {
        yahooOnlyDay = yahooDay;
        members.rebuild(universes);
        int screened = 0;
        if (screenedLists) {
            screened = members.rebuildScreened(universes, screenedMax, screenedPerAccount);
        } else {
            members.clearScreened();
        }
        int reached = yahooDay != null ? PROBE.size() : probeRefresh();
        if (reached < 2) {
            log.warn("Screener refresh: Twelve Data{} answered for {} of the probe stocks {}; the night is not opened and the {} pass tries again.",
                    yahooFallback ? " or Yahoo Finance" : "", reached, PROBE, finalPass ? "next night's" : "05:00");
            return Outcome.PROVIDER_UNREACHABLE;
        }
        LocalDate day = yahooDay != null ? yahooDay : probe().orElse(null);
        if (day == null) {
            log.warn("Screener refresh: the probe found no day two of {} reach.", PROBE);
            return Outcome.NO_DAY;
        }
        long timestamp = timestamp(day);
        // Whether the day is new is the indexes' question; screened lists follow whichever day they open.
        String[] indexIds = universes.toArray(String[]::new);
        List<String> tonight = tonightsUniverses();
        String[] ids = tonight.toArray(String[]::new);
        LocalDate today = requests.today();
        LocalDate prepared = jdbc.query("""
                select min(newest) from (
                    select universe_id, max(trading_day) newest from screen_prepared_days
                    where universe_id = any (?) and status in ('READY', 'PARTIAL') group by universe_id
                ) days having count(*) = ?
                """, result -> result.next() ? result.getObject(1, LocalDate.class) : null, indexIds, universes.size());
        boolean newDay = prepared == null || day.isAfter(prepared);
        int retried = 0;
        if (finalPass) {
            retried = jdbc.update("""
                    update screen_member_facts f set status = 'PENDING', lease_owner = null, lease_until = null, last_error = null
                    from screen_universe_members m
                    where m.universe_id = any (?) and f.stock_asset_id = m.stock_asset_id and f.interval = 'DAILY'
                      -- SOURCE: facts of nights before 2026-12-20, when rows not from Twelve Data kept a member out.
                      and f.candle_timestamp = ? and f.status in ('STALE', 'MISSING', 'SOURCE', 'SKIPPED')
                      and not exists (select 1 from screen_member_state s where s.stock_asset_id = f.stock_asset_id
                                      and s.next_attempt_on > ?)
                    """, ids, timestamp, today);
        }
        if (!newDay && retried == 0) {
            log.info("Screener refresh: nothing newer than {} (probe day {}) and nothing to retry; no further requests.", prepared, day);
            return Outcome.NOTHING_NEW;
        }
        if (newDay) refreshBenchmark(day);
        ScreenRefreshBudget.Allowance allowance = budget.measure();
        for (String universe : tonight) {
            if (ScreenUniverseMembers.SCREENED.equals(universe) && screened == 0) continue;
            jdbc.update("""
                    insert into screen_prepared_days (universe_id, trading_day, status, members, reserve, headroom, final_pass)
                    values (?, ?, 'PREPARING', ?, ?, ?, ?)
                    on conflict (universe_id, trading_day) do update set reserve = excluded.reserve, headroom = excluded.headroom,
                        final_pass = screen_prepared_days.final_pass or excluded.final_pass, members = excluded.members
                    """, universe, day, members.count(universe), allowance.reserve(), allowance.headroom(), finalPass);
        }
        int queued = jdbc.update("""
                insert into screen_member_facts (stock_asset_id, interval, candle_timestamp, status)
                select distinct m.stock_asset_id, 'DAILY', ?, 'PENDING' from screen_universe_members m
                where m.universe_id = any (?)
                  and not exists (select 1 from screen_member_state s where s.stock_asset_id = m.stock_asset_id and s.next_attempt_on > ?)
                on conflict (stock_asset_id, interval, candle_timestamp) do nothing
                """, timestamp, ids, today);
        int waiting = jdbc.update("""
                insert into screen_member_facts (stock_asset_id, interval, candle_timestamp, status, last_error)
                select distinct m.stock_asset_id, 'DAILY', ?, 'SKIPPED', 'Waiting until ' || s.next_attempt_on
                from screen_universe_members m join screen_member_state s on s.stock_asset_id = m.stock_asset_id
                where m.universe_id = any (?) and s.next_attempt_on > ?
                on conflict (stock_asset_id, interval, candle_timestamp) do nothing
                """, timestamp, ids, today);
        refusals.clear();
        log.info("Screener refresh for {} on {} ({} pass): {} members queued, {} stocks on screened lists, {} retried, {} waiting for"
                        + " their retry date. Daily limit {}, used today {} (screener {}), reserve {} ({}), headroom {}, allowed {}.",
                tonight, day, finalPass ? "05:00" : "first", queued, screened, retried, waiting, allowance.dailyLimit(), allowance.usedToday(),
                allowance.screenerUsedToday(), allowance.reserve(), allowance.measured() ? "measured" : "set", allowance.headroom(),
                allowance.allowed());
        return Outcome.OPENED;
    }

    /**
     * Plan §1.6, open question 1: the outlook's market-relative vote reads {@code ^GSPC}. One request a night, or a
     * second, whole one when the stored window has rows from elsewhere. Whether the plan in use serves the index is
     * logged; outlooks drop the vote when the day's row is missing. Rows from Yahoo Finance count as fallback data
     * (decision of 2026-12-20).
     */
    void refreshBenchmark(LocalDate day) {
        String outcome;
        boolean yahooOnly = day.equals(yahooOnlyDay);
        Integer stored = jdbc.queryForObject("select count(*) from candles where symbol = ? and time_interval = '1d' and source = 'TWELVE_DATA'",
                Integer.class, BENCHMARK);
        try {
            // Without a stored window the first request brings the whole one: the comparison reads 420 rows.
            int size = stored != null && stored >= BENCHMARK_ROWS ? DELTA_BARS : WINDOW + 1;
            MarketDataService.CandleSyncResult result = yahooOnly ? null : market.refreshForScreens(BENCHMARK, "1d", size, true);
            if (!yahooOnly && result.failureMessage() == null && size == DELTA_BARS && !benchmarkFromTwelveData(day)) {
                result = market.refreshForScreens(BENCHMARK, "1d", WINDOW + 1, false);
            }
            outcome = yahooOnly ? "not asked" : result.failureMessage() != null ? result.failureMessage() : String.valueOf(result.source());
        } catch (MarketDataProviderRequestBudget.BudgetUnavailableException refused) {
            outcome = "refused by the request budget: " + refused.getMessage();
        }
        if (!benchmarkUsable(day) && yahooFallback) {
            Integer any = jdbc.queryForObject("select count(*) from candles where symbol = ? and time_interval = '1d'", Integer.class, BENCHMARK);
            MarketDataService.CandleSyncResult fallback = fromYahoo(BENCHMARK, "1d",
                    any != null && any >= BENCHMARK_ROWS ? DELTA_BARS : WINDOW + 1);
            outcome += "; Yahoo Finance: " + (fallback == null ? "refusing requests"
                    : fallback.failureMessage() != null ? fallback.failureMessage() : fallback.source());
        }
        boolean usable = benchmarkUsable(day);
        // This night's members read this answer, not one an earlier pass kept for the same day.
        benchmarkByDay.put(day, usable);
        if (!usable) {
            log.warn("Screener refresh: {} has no row for {} ({}); outlooks drop the market-relative vote.", BENCHMARK, day, outcome);
        } else if (!benchmarkFromTwelveData(day)) {
            log.info("Screener refresh: {} for {} ({}); outlooks count the market-relative vote, partly from fallback rows.",
                    BENCHMARK, day, outcome);
        } else {
            log.info("Screener refresh: {} for {} ({}); outlooks count the market-relative vote.", BENCHMARK, day, outcome);
        }
    }

    /** The benchmark has {@code day}'s row, from any source (N7; Yahoo rows count as fallback data since 2026-12-20). */
    boolean benchmarkUsable(LocalDate day) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (select 1 from candles where symbol = ? and time_interval = '1d' and timestamp = ?)
                """, Boolean.class, BENCHMARK, timestamp(day)));
    }

    /** The benchmark has {@code day}'s row and its whole compared window comes from Twelve Data: no re-download needed. */
    private boolean benchmarkFromTwelveData(LocalDate day) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select coalesce(bool_or(timestamp = ?) and bool_and(source = 'TWELVE_DATA'), false) from (
                    select timestamp, source from candles where symbol = ? and time_interval = '1d' and timestamp <= ?
                    order by timestamp desc limit ?
                ) window_rows
                """, Boolean.class, timestamp(day), BENCHMARK, timestamp(day), BENCHMARK_ROWS));
    }

    /**
     * Refreshes the probe stocks and returns how many are current from Twelve Data: refreshed now, or within their
     * cooldown. Fewer than two means the provider can't be reached (no key, an outage, no credits), and stored rows
     * would only say what was downloaded before, not which day the provider has.
     */
    int probeRefresh() {
        int reached = 0;
        for (String symbol : PROBE) {
            MarketDataService.CandleSyncResult result = null;
            try {
                result = market.refreshForScreens(symbol, "1d", DELTA_BARS, true);
                if (result.failureMessage() != null) {
                    log.warn("Screener refresh: probe {} not refreshed: {}", symbol, result.failureMessage());
                } else if (result.source() != MarketDataService.CandleSource.TWELVE_DATA) {
                    log.info("Screener refresh: probe {} refreshed recently ({}), reading stored rows.", symbol, result.source());
                }
            } catch (MarketDataProviderRequestBudget.BudgetUnavailableException refused) {
                log.warn("Screener refresh: probe {} refused by the request budget: {}", symbol, refused.getMessage());
            }
            if ((result == null || result.failureMessage() != null) && yahooFallback) {
                result = fromYahoo(symbol, "1d", DELTA_BARS);
                if (result != null && result.failureMessage() != null) {
                    log.warn("Screener refresh: probe {} not refreshed from Yahoo Finance either: {}", symbol, result.failureMessage());
                }
            }
            if (result != null && result.failureMessage() == null) reached++;
        }
        return reached;
    }

    /** D: the newest completed daily date at least two probe stocks reach after their refresh (§2.3). */
    Optional<LocalDate> probe() {
        long completedBefore = completion.firstIncompleteCandleTimestamp(TimeInterval.DAILY);
        List<LocalDate> reached = new ArrayList<>();
        for (String symbol : PROBE) {
            Long newest = jdbc.query("select max(timestamp) from candles where symbol = ? and time_interval = '1d' and timestamp < ?",
                    result -> result.next() ? (Long) result.getObject(1) : null, symbol, completedBefore);
            if (newest != null) reached.add(ScreenDataDay.dayOf(newest));
        }
        return twoReach(reached);
    }

    /** The newest day at least two of the stocks reach, given each one's newest day. */
    private static Optional<LocalDate> twoReach(List<LocalDate> newest) {
        return newest.stream().sorted(Comparator.reverseOrder()).skip(1).findFirst();
    }

    // ------------------------------------------------------------------ slices

    enum Stop { NONE, DEADLINE, NEXT_MINUTE, PROVIDER_REFUSED, OUT_OF_CREDITS }

    /** One slice. Returns how many members it finished. */
    public int work() {
        if (!enabled || Instant.now().isBefore(nextMinute)) return 0;
        ElliottHistoryStore running = checks.getIfAvailable();
        if (running != null && running.checksRunning()) {
            // Checks come first. Said at most every 10 minutes: on a server whose schedules are off, old waiting
            // check jobs would otherwise hold the night silently.
            Instant now = Instant.now();
            if (now.isAfter(pauseLogged.plusSeconds(600))) {
                pauseLogged = now;
                log.info("Screener refresh paused: scheduled alert checks are running or waiting.");
            }
            return 0;
        }
        int allowed = budget.measure().allowed();
        int spent = 0;
        int handled = 0;
        Stop stop = Stop.NONE;
        java.util.Set<LocalDate> worked = new java.util.HashSet<>();
        long deadline = System.nanoTime() + sliceMillis * 1_000_000L;
        while (true) {
            if (System.nanoTime() >= deadline) {
                stop = Stop.DEADLINE;
                break;
            }
            Optional<Claimed> next = claim();
            if (next.isEmpty()) break;
            Claimed member = next.get();
            worked.add(member.day());
            Result result;
            try {
                // A day opened from Yahoo Finance alone: Twelve Data's candles would run past it.
                result = prepare(member, member.day().equals(yahooOnlyDay) ? 0 : allowed - spent);
            } catch (RuntimeException failure) {
                log.warn("Screener refresh: {} failed; the 05:00 pass retries it.", member.symbol(), failure);
                fail(member, failure);
                handled++;
                continue;
            }
            spent += result.spent();
            if (result.stop() != Stop.NONE) {
                stop = result.stop();
                if (stop != Stop.PROVIDER_REFUSED) {
                    release(member);
                } else if (!holdBack(member)) {
                    handled++;
                }
                if (stop == Stop.NEXT_MINUTE || stop == Stop.PROVIDER_REFUSED) nextMinute = Instant.now().truncatedTo(ChronoUnit.MINUTES).plusSeconds(61);
                break;
            }
            handled++;
        }
        close(spent, stop == Stop.OUT_OF_CREDITS, worked);
        return handled;
    }

    /** {@code foreign}: the ticker's stored row is another market's listing ({@link UsListings#isForeignListing}). */
    record Claimed(long assetId, String symbol, LocalDate day, boolean foreign) { }

    private Optional<Claimed> claim() {
        return jdbc.query("""
                update screen_member_facts f set lease_owner = ?, lease_until = now() + interval '5 minutes', attempts = f.attempts + 1
                from stock_assets a
                where a.id = f.stock_asset_id and (f.stock_asset_id, f.interval, f.candle_timestamp) = (
                    select stock_asset_id, interval, candle_timestamp from screen_member_facts
                    where status = 'PENDING' and (lease_until is null or lease_until < now())
                    -- Index members first: screened lists use what the night has left (decision 8).
                    order by candle_timestamp desc,
                             not exists (select 1 from screen_universe_members u where u.stock_asset_id = screen_member_facts.stock_asset_id
                                         and u.universe_id <> 'screened-lists'),
                             stock_asset_id
                    limit 1 for update skip locked)
                returning f.stock_asset_id, upper(a.ticker_symbol), f.candle_timestamp, a.currency, a.mic_code
                """, result -> result.next()
                ? Optional.of(new Claimed(result.getLong(1), result.getString(2), ScreenDataDay.dayOf(result.getLong(3)),
                        UsListings.isForeignListing(result.getString(4), result.getString(5))))
                : Optional.<Claimed>empty(), owner);
    }

    /** Back to the queue, unattempted: the slice stopped before this member's request. */
    private void release(Claimed member) {
        jdbc.update("""
                update screen_member_facts set lease_owner = null, lease_until = null, attempts = greatest(0, attempts - 1)
                where stock_asset_id = ? and interval = 'DAILY' and candle_timestamp = ? and lease_owner = ?
                """, member.assetId(), timestamp(member.day()), owner);
    }

    /**
     * Yahoo Finance refused this member's request: it waits ten minutes, so the others go first. When it keeps being
     * refused while others are served, it is given up until the 05:00 pass; a Yahoo Finance that refuses everything
     * gives up nobody. Returns whether the member is still queued.
     */
    private boolean holdBack(Claimed member) {
        Refusals before = refusals.get(member.assetId());
        int own = before == null ? 0 : before.own() + (yahooAnswered - before.at() > 0 ? 1 : 0);
        if (own >= OWN_REFUSALS) {
            refusals.remove(member.assetId());
            log.warn("Screener refresh: Yahoo Finance keeps refusing {} while it serves others; the 05:00 pass retries it.", member.symbol());
            fail(member, new IllegalStateException("Yahoo Finance refuses requests for " + member.symbol()));
            return false;
        }
        refusals.put(member.assetId(), new Refusals(own, System.nanoTime()));
        jdbc.update("""
                update screen_member_facts set lease_owner = null, lease_until = now() + interval '10 minutes', attempts = greatest(0, attempts - 1)
                where stock_asset_id = ? and interval = 'DAILY' and candle_timestamp = ? and lease_owner = ?
                """, member.assetId(), timestamp(member.day()), owner);
        return true;
    }

    private void fail(Claimed member, RuntimeException failure) {
        String error = failure.getClass().getSimpleName() + (failure.getMessage() == null ? "" : ": " + failure.getMessage());
        jdbc.update("""
                update screen_member_facts set status = 'MISSING', last_error = ?, lease_owner = null, lease_until = null
                where stock_asset_id = ? and interval = 'DAILY' and candle_timestamp = ?
                """, error.length() > 300 ? error.substring(0, 300) : error, member.assetId(), timestamp(member.day()));
    }

    record Result(int spent, Stop stop) { }

    enum Status { FRESH, STALE, MISSING }

    /**
     * One member. No request when it is already on D with a whole window from Twelve Data. Otherwise one download:
     * the newest 30 bars, or 1,200 when the window has a gap a delta cannot fill, or has rows not from Twelve Data or is
     * short and has not had a whole download this month (a short window after one is a young listing). Then its status
     * and facts. Rows not from Twelve Data don't keep it from being FRESH: screens read Yahoo rows as fallback data
     * (decision of 2026-12-20), and the monthly whole download keeps trying to replace them.
     */
    Result prepare(Claimed member, int creditsLeft) {
        if (member.foreign()) {
            skipForeign(member);
            return new Result(0, Stop.NONE);
        }
        LocalDate day = member.day();
        LocalDate today = requests.today();
        Map<String, Object> state = state(member.assetId());
        LocalDate wholeOn = (LocalDate) state.get("whole_download_on");
        boolean wholeRecently = wholeOn != null && wholeOn.isAfter(today.minusDays(RETRY_DAYS));
        Window window = window(member.symbol(), day);
        // Whole for the data's sake (none stored, or a gap a delta can't fill), or to replace rows from elsewhere or
        // lengthen a short window, at most once a month from Twelve Data. A Yahoo Finance fallback can't replace rows
        // from elsewhere, so it comes for missing data or a short window only.
        boolean wholeForData = window.newest() == null || sessionsBetween(ScreenDataDay.dayOf(window.newest()), day) > DELTA_BARS - 5;
        boolean whole = wholeForData || (!window.failing().isEmpty() || window.rows() < WINDOW) && !wholeRecently;
        int spent = 0;
        boolean fromTwelveData = false;
        if (!window.onDay() || whole) {
            Fetched fetched = fetch(member.symbol(), "1d", whole ? MarketDataService.SCREEN_REFRESH_MAX_BARS : DELTA_BARS,
                    wholeForData || window.rows() < WINDOW ? MarketDataService.SCREEN_REFRESH_MAX_BARS : DELTA_BARS, creditsLeft,
                    !window.onDay() || window.rows() < WINDOW);
            if (fetched.stop() != Stop.NONE) return new Result(fetched.spent(), fetched.stop());
            spent += fetched.spent();
            MarketDataService.CandleSyncResult result = fetched.result();
            if (result != null && result.failureMessage() != null) {
                log.info("Screener refresh: {} not refreshed: {}", member.symbol(), result.failureMessage());
            }
            fromTwelveData = result != null && result.source() == MarketDataService.CandleSource.TWELVE_DATA;
            if (fromTwelveData && whole) {
                jdbc.update("""
                        insert into screen_member_state (stock_asset_id, whole_download_on) values (?, ?)
                        on conflict (stock_asset_id) do update set whole_download_on = excluded.whole_download_on
                        """, member.assetId(), today);
            }
            window = window(member.symbol(), day);
        }
        Status status = window.newest() == null ? Status.MISSING : !window.onDay() ? Status.STALE : Status.FRESH;
        record(member, window, status);
        if (status == Status.FRESH && !window.failing().isEmpty() && fromTwelveData && whole) persistentSource(member, window);
        if (status == Status.FRESH) spent += hourly(member, window, state, creditsLeft - spent);
        if (status == Status.FRESH && weekly) spent += longer(Longer.WEEKLY, member, window, state, creditsLeft - spent);
        if (status == Status.FRESH && monthly) spent += longer(Longer.MONTHLY, member, window, state, creditsLeft - spent);
        return new Result(spent, Stop.NONE);
    }

    /**
     * The snapshot lists the US stock, but the ticker's stored row is another market's listing: both providers would answer
     * with that market's prices. Nothing is downloaded or changed, since alerts and watchlists may follow the stored one.
     */
    private void skipForeign(Claimed member) {
        log.warn("Screener refresh: {} is stored as a listing outside the US, so the index stock is not prepared.", member.symbol());
        jdbc.update("""
                update screen_member_facts set status = 'SKIPPED', last_error = ?, lease_owner = null, lease_until = null
                where stock_asset_id = ? and interval = 'DAILY' and candle_timestamp = ?
                """, FOREIGN_LISTING, member.assetId(), timestamp(member.day()));
    }

    private Map<String, Object> state(long assetId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select whole_download_on, hourly_retry_on, weekly_retry_on, monthly_retry_on from screen_member_state where stock_asset_id = ?
                """, assetId);
        if (rows.isEmpty()) return Map.of();
        Map<String, Object> state = new HashMap<>();
        rows.getFirst().forEach((key, value) -> {
            if (value instanceof java.sql.Date date) state.put(key, date.toLocalDate());
            else if (value != null) state.put(key, value);
        });
        return state;
    }

    /**
     * The window's newest row, row count, whether it is on D, where the series' 1,000 rows start, its oldest row, and
     * dates not from Twelve Data.
     */
    record Window(Long newest, int rows, boolean onDay, Long oldestSeries, Long oldest, List<String> failing) { }

    Window window(String symbol, LocalDate day) {
        long cut = cut(day);
        List<Long> timestamps = new ArrayList<>();
        List<String> failing = new ArrayList<>();
        jdbc.query("""
                select timestamp, source from candles where symbol = ? and time_interval = '1d' and timestamp < ?
                order by timestamp desc limit ?
                """, (ResultSet result) -> {
            long timestamp = result.getLong(1);
            timestamps.add(timestamp);
            if (!"TWELVE_DATA".equals(result.getString(2)) && failing.size() < 10) failing.add(ScreenDataDay.dayOf(timestamp).toString());
        }, symbol, cut, WINDOW);
        Long newest = timestamps.isEmpty() ? null : timestamps.getFirst();
        // The 1,000 newest rows are the series; Elliott's hourly rows cover the same span (decision 9).
        Long oldestSeries = timestamps.isEmpty() ? null : timestamps.get(Math.min(timestamps.size(), 1_000) - 1);
        return new Window(newest, timestamps.size(), newest != null && ScreenDataDay.dayOf(newest).equals(day), oldestSeries,
                timestamps.isEmpty() ? null : timestamps.getLast(), failing.reversed());
    }

    private long cut(LocalDate day) {
        return Math.min(ScreenDataDay.cutoff(day), completion.firstIncompleteCandleTimestamp(TimeInterval.DAILY));
    }

    /**
     * §2.5: stored hourly rows not from Twelve Data within the series' span get one hourly download (1 credit). Rows
     * still failing afterwards wait a month; until then screens read them as fallback data.
     */
    private int hourly(Claimed member, Window window, Map<String, Object> state, int creditsLeft) {
        LocalDate retryOn = (LocalDate) state.get("hourly_retry_on");
        if (retryOn != null && retryOn.isAfter(requests.today()) || creditsLeft <= 0 || window.oldestSeries() == null) return 0;
        String child = ElliottAlertInputs.childApiInterval(TimeInterval.DAILY);
        if (child == null || !hourlyFails(member.symbol(), child, window.oldestSeries(), cut(member.day()))) return 0;
        MarketDataService.CandleSyncResult result;
        try {
            result = market.refreshForScreens(member.symbol(), child, HOURLY_BARS, false);
        } catch (MarketDataProviderRequestBudget.BudgetUnavailableException refused) {
            return 0;
        }
        boolean still = hourlyFails(member.symbol(), child, window.oldestSeries(), cut(member.day()));
        if (still) log.info("Screener refresh: {} keeps hourly rows not from Twelve Data; retried in {} days.", member.symbol(), RETRY_DAYS);
        jdbc.update("""
                insert into screen_member_state (stock_asset_id, hourly_retry_on) values (?, ?)
                on conflict (stock_asset_id) do update set hourly_retry_on = excluded.hourly_retry_on
                """, member.assetId(), still ? requests.today().plusDays(RETRY_DAYS) : null);
        return result.source() == MarketDataService.CandleSource.TWELVE_DATA || result.source() == MarketDataService.CandleSource.NONE ? 1 : 0;
    }

    private boolean hourlyFails(String symbol, String interval, long from, long before) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (select 1 from candles where symbol = ? and time_interval = ? and timestamp >= ? and timestamp < ?
                               and (source is null or source <> 'TWELVE_DATA'))
                """, Boolean.class, symbol, interval, from, before));
    }

    /** The longer candles the night keeps current: their interval, how many a download brings and where a retry waits. */
    enum Longer {
        WEEKLY("1wk", WEEKLY_BARS, "weekly_retry_on"),
        MONTHLY("1mo", MONTHLY_BARS, "monthly_retry_on");

        final String interval;
        final int bars;
        final String retryColumn;

        Longer(String interval, int bars, String retryColumn) {
            this.interval = interval;
            this.bars = bars;
            this.retryColumn = retryColumn;
        }

        /** The first day of D's week (Monday) or month: a screen needs the stored candles to reach it (§1.4). */
        LocalDate periodStart(LocalDate day) {
            return this == WEEKLY ? day.with(java.time.temporal.TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)) : day.withDayOfMonth(1);
        }
    }

    /**
     * Plan §1.4: screens read a weekly (monthly) indicator only from candles that reach D's week (month) and, over the
     * window, come from Twelve Data. A member whose candles fall short, an index stock or one of a screened watchlist,
     * gets one download of the newest 260 weeks (240 months), 1 credit: so once a week (month), on its first prepared day.
     * Rows still not from Twelve Data afterwards wait a month, as hourly rows do.
     */
    private int longer(Longer kind, Claimed member, Window window, Map<String, Object> state, int creditsLeft) {
        if (window.oldest() == null) return 0;
        LocalDate retryOn = (LocalDate) state.get(kind.retryColumn);
        boolean waiting = retryOn != null && retryOn.isAfter(requests.today());
        long before = cut(member.day());
        long periodStart = timestamp(kind.periodStart(member.day()));
        Map<String, Object> stored = longerRows(kind, member.symbol(), window.oldest(), before);
        Number newest = (Number) stored.get("newest");
        boolean reaches = newest != null && newest.longValue() >= periodStart;
        boolean failing = Boolean.TRUE.equals(stored.get("failing"));
        // Missing D's week (month): any source fills it, Yahoo Finance as fallback, and straight from Yahoo Finance while
        // Twelve Data's last download left rows from elsewhere. Rows only not from Twelve Data: Twelve Data alone
        // replaces them, and a download that left them waits a month.
        if (reaches && (!failing || waiting)) return 0;
        Fetched fetched = fetch(member.symbol(), kind.interval, kind.bars, kind.bars, waiting ? 0 : creditsLeft, !reaches);
        if (fetched.twelveData() == null) return fetched.spent();
        boolean still = Boolean.TRUE.equals(longerRows(kind, member.symbol(), window.oldest(), before).get("failing"));
        if (still) {
            log.info("Screener refresh: {} keeps {} rows not from Twelve Data; retried in {} days.", member.symbol(), kind.interval,
                    RETRY_DAYS);
        }
        // The column name comes from the enum, never from input.
        jdbc.update("insert into screen_member_state (stock_asset_id, " + kind.retryColumn + ") values (?, ?)"
                + " on conflict (stock_asset_id) do update set " + kind.retryColumn + " = excluded." + kind.retryColumn,
                member.assetId(), still ? requests.today().plusDays(RETRY_DAYS) : null);
        return fetched.spent();
    }

    /**
     * A download and what it cost: {@code result} is the one whose rows were kept, null when no provider was asked;
     * {@code twelveData} is Twelve Data's, null when it wasn't asked.
     */
    record Fetched(MarketDataService.CandleSyncResult result, MarketDataService.CandleSyncResult twelveData, int spent, Stop stop) { }

    /**
     * One download for the night, from Twelve Data while the night has credits. With {@code fallback}, Yahoo Finance
     * fills in when Twelve Data can't serve it: the night's credits are used, or it has no data for the stock (decision
     * of 2026-12-20); {@code yahooBars} may ask it for less, since a whole Twelve Data download that only replaces
     * other sources' rows has no point there. A used Twelve Data minute waits for the next one: the day's credits are
     * scarcer than the night's time. A Yahoo Finance that refuses requests stops the slice for a minute, and the stock
     * it refused lets the others go first.
     */
    private Fetched fetch(String symbol, String interval, int bars, int yahooBars, int creditsLeft, boolean fallback) {
        MarketDataService.CandleSyncResult result = null;
        int spent = 0;
        boolean outOfCredits = creditsLeft <= 0;
        if (!outOfCredits) {
            try {
                result = market.refreshForScreens(symbol, interval, bars, false);
                if (result.source() == MarketDataService.CandleSource.TWELVE_DATA || result.source() == MarketDataService.CandleSource.NONE) spent = 1;
                if (result.failureMessage() == null) return new Fetched(result, result, spent, Stop.NONE);
            } catch (MarketDataProviderRequestBudget.BudgetUnavailableException refused) {
                if (refused.minuteWindow()) return new Fetched(null, null, 0, Stop.NEXT_MINUTE);
                outOfCredits = true;
            }
        }
        if (!yahooFallback) return new Fetched(result, result, spent, outOfCredits ? Stop.OUT_OF_CREDITS : Stop.NONE);
        if (!fallback) return new Fetched(result, result, spent, Stop.NONE);
        MarketDataService.CandleSyncResult fallbackResult = fromYahoo(symbol, interval, yahooBars);
        return fallbackResult == null ? new Fetched(result, result, spent, Stop.PROVIDER_REFUSED)
                : new Fetched(fallbackResult, result, spent, Stop.NONE);
    }

    /** One paced Yahoo Finance download, or null while Yahoo Finance refuses requests. */
    private MarketDataService.CandleSyncResult fromYahoo(String symbol, String interval, int bars) {
        if (!paceYahoo()) return null;
        try {
            MarketDataService.CandleSyncResult answer = market.refreshForScreensFromYahoo(symbol, interval, bars);
            yahooAnswered = System.nanoTime();
            return answer;
        } catch (YahooFinanceService.ProviderUnavailableException unavailable) {
            log.warn("Screener refresh: Yahoo Finance refuses requests ({}); the night waits a minute.", unavailable.getMessage());
            return null;
        }
    }

    /** Waits for the next Yahoo Finance request's turn; false when interrupted (the server is stopping). */
    private boolean paceYahoo() {
        synchronized (yahooPace) {
            long wait = lastYahooRequest + yahooIntervalNanos - System.nanoTime();
            if (lastYahooRequest != 0 && wait > 0) {
                try {
                    java.util.concurrent.TimeUnit.NANOSECONDS.sleep(wait);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            lastYahooRequest = System.nanoTime();
        }
        yahooCount.incrementAndGet();
        return true;
    }

    /** The newest stored candle of the kind before {@code before}, and whether any from {@code from} on is not from Twelve Data. */
    private Map<String, Object> longerRows(Longer kind, String symbol, long from, long before) {
        return jdbc.queryForMap("""
                select max(timestamp) newest,
                       coalesce(bool_or(source is null or source <> 'TWELVE_DATA') filter (where timestamp >= ?), false) failing
                from candles where symbol = ? and time_interval = ? and timestamp < ?
                """, from, symbol, kind.interval, before);
    }

    private void record(Claimed member, Window window, Status status) {
        long dayTimestamp = timestamp(member.day());
        if (status == Status.FRESH) {
            List<Map<String, Object>> bars = jdbc.queryForList("""
                    select close_price, volume from candles where symbol = ? and time_interval = '1d' and timestamp <= ?
                    order by timestamp desc limit 2
                    """, member.symbol(), window.newest());
            Object close = bars.getFirst().get("close_price");
            Object volume = bars.getFirst().get("volume");
            Object previous = bars.size() < 2 ? null : bars.get(1).get("close_price");
            TechnicalOutlookService.FactoryOutlook outlook = outlook(member, dayTimestamp);
            jdbc.update("""
                    update screen_member_facts set status = 'FRESH', close = ?, previous_close = ?, volume = ?, analysed_at = current_timestamp,
                        outlook_classification = ?, outlook_score = ?, benchmark_vote_dropped = ?,
                        lease_owner = null, lease_until = null, last_error = null
                    where stock_asset_id = ? and interval = 'DAILY' and candle_timestamp = ?
                    """, close, previous, volume, outlook == null ? null : outlook.classification(), outlook == null ? null : outlook.score(),
                    outlook != null && !outlook.marketVote(), member.assetId(), dayTimestamp);
            // A window that still has rows not from Twelve Data keeps its record of them (persistentSource).
            boolean replaced = window.failing().isEmpty();
            jdbc.update("""
                    insert into screen_member_state (stock_asset_id) values (?)
                    on conflict (stock_asset_id) do update set
                        source_persistent_since = case when ? then null else screen_member_state.source_persistent_since end,
                        source_failing_dates = case when ? then null else screen_member_state.source_failing_dates end,
                        stale_since = null, next_attempt_on = null
                    """, member.assetId(), replaced, replaced);
            SharedAnalysisStore analysis = store.getIfAvailable();
            if (analysis != null) analysis.request(member.assetId(), TimeInterval.DAILY, SharedAnalysisStore.SCREENED);
            return;
        }
        String error = switch (status) {
            case STALE -> "No candle for " + member.day() + "; newest " + ScreenDataDay.dayOf(window.newest());
            default -> "No candles.";
        };
        jdbc.update("""
                update screen_member_facts set status = ?, last_error = ?, lease_owner = null, lease_until = null
                where stock_asset_id = ? and interval = 'DAILY' and candle_timestamp = ?
                """, status.name(), error.length() > 300 ? error.substring(0, 300) : error, member.assetId(), dayTimestamp);
        if (status == Status.STALE) staleSchedule(member, ScreenDataDay.dayOf(window.newest()));
    }

    /** Benchmark checks of this instance, per day: one query a day, not one per member. */
    private final Map<LocalDate, Boolean> benchmarkByDay = new java.util.concurrent.ConcurrentHashMap<>();

    /** Time spent on outlooks, for the slice log: plan §1.9 asks whether they need the analysis pool. */
    private final java.util.concurrent.atomic.AtomicLong outlookNanos = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicInteger outlookCount = new java.util.concurrent.atomic.AtomicInteger();

    /** The member's factory outlook of its fresh day (plan §1.6), or null when it can't be computed for that day. */
    private TechnicalOutlookService.FactoryOutlook outlook(Claimed member, long dayTimestamp) {
        if (outlooks == null) return null;
        long started = System.nanoTime();
        try {
            boolean vote = benchmarkByDay.computeIfAbsent(member.day(), this::benchmarkUsable);
            if (benchmarkByDay.size() > 8) benchmarkByDay.keySet().removeIf(day -> day.isBefore(member.day().minusDays(7)));
            TechnicalOutlookService.FactoryOutlook outlook = outlooks.factoryOutlook(member.symbol(), vote);
            return outlook != null && outlook.candleTimestamp() == dayTimestamp ? outlook : null;
        } catch (RuntimeException failure) {
            log.warn("Screener refresh: outlook of {} for {} failed: {}", member.symbol(), member.day(), failure.toString());
            return null;
        } finally {
            outlookNanos.addAndGet(System.nanoTime() - started);
            outlookCount.incrementAndGet();
        }
    }

    /** §2.6, R18: a member stale for more than 10 sessions (left the index, changed ticker) is tried weekly, not nightly. */
    private void staleSchedule(Claimed member, LocalDate newest) {
        LocalDate next = sessionsBetween(newest, member.day()) > STALE_SESSIONS_BEFORE_WEEKLY ? requests.today().plusDays(7) : null;
        jdbc.update("""
                insert into screen_member_state (stock_asset_id, stale_since, next_attempt_on) values (?, ?, ?)
                on conflict (stock_asset_id) do update set stale_since = coalesce(screen_member_state.stale_since, excluded.stale_since),
                    next_attempt_on = excluded.next_attempt_on
                """, member.assetId(), newest.plusDays(1), next);
    }

    /** Weekdays after {@code newest} up to and including {@code day}. */
    static int sessionsBetween(LocalDate newest, LocalDate day) {
        int sessions = 0;
        for (LocalDate date = newest.plusDays(1); !date.isAfter(day); date = date.plusDays(1)) {
            if (date.getDayOfWeek() != DayOfWeek.SATURDAY && date.getDayOfWeek() != DayOfWeek.SUNDAY) sessions++;
        }
        return sessions;
    }

    /**
     * §2.5: a window that still has rows not from Twelve Data after a whole download is SOURCE_PERSISTENT: logged and
     * recorded with its dates. Screens read those rows as fallback data, so the member stays in the nightly queue; the
     * next whole download tries again in a month.
     */
    private void persistentSource(Claimed member, Window window) {
        String dates = String.join(", ", window.failing());
        log.info("Screener refresh: {} keeps rows not from Twelve Data after a 1,200-bar download ({}); screens read them as"
                + " fallback data; tried again in {} days.", member.symbol(), dates, RETRY_DAYS);
        jdbc.update("""
                insert into screen_member_state (stock_asset_id, source_persistent_since, source_failing_dates) values (?, ?, ?)
                on conflict (stock_asset_id) do update set
                    source_persistent_since = coalesce(screen_member_state.source_persistent_since, excluded.source_persistent_since),
                    source_failing_dates = excluded.source_failing_dates
                """, member.assetId(), requests.today(), dates.length() > 500 ? dates.substring(0, 500) : dates);
    }

    // ------------------------------------------------------------------ closing

    /**
     * Counts the PREPARING days of the configured universes and the days this slice worked on. A PREPARING day with no
     * PENDING member left is READY. When a 05:00 pass runs out of credits, its remaining members are SKIPPED and the
     * day is PARTIAL. A READY day the 05:00 pass retried stays READY and gets new counts.
     */
    private void close(int spent, boolean outOfCredits, java.util.Set<LocalDate> worked) {
        List<String> tonight = tonightsUniverses();
        String[] ids = tonight.toArray(String[]::new);
        java.util.SortedSet<LocalDate> days = new java.util.TreeSet<>(worked);
        days.addAll(jdbc.queryForList("select distinct trading_day from screen_prepared_days where universe_id = any (?) and status = 'PREPARING'",
                LocalDate.class, (Object) ids));
        for (LocalDate day : days) {
            long timestamp = timestamp(day);
            boolean finalPass = Boolean.TRUE.equals(jdbc.queryForObject(
                    "select bool_or(final_pass) from screen_prepared_days where universe_id = any (?) and trading_day = ?", Boolean.class, ids, day));
            if (outOfCredits && finalPass) {
                jdbc.update("""
                        update screen_member_facts set status = 'SKIPPED', last_error = ?, lease_owner = null, lease_until = null
                        where interval = 'DAILY' and candle_timestamp = ? and status = 'PENDING'
                        """, OUT_OF_CREDITS, timestamp);
            }
            for (String universe : tonight) {
                jdbc.update("""
                        update screen_prepared_days d set
                            fresh = counts.fresh, not_checked = d.members - counts.fresh, requests_used = d.requests_used + ?,
                            status = case when d.status <> 'PREPARING' then d.status
                                          when counts.pending = 0 and counts.skipped = 0 then 'READY'
                                          when counts.pending = 0 then 'PARTIAL' else 'PREPARING' end,
                            finished_at = case when counts.pending = 0 then coalesce(d.finished_at, current_timestamp) else d.finished_at end
                        from (select count(*) filter (where f.status = 'FRESH') fresh, count(*) filter (where f.status = 'PENDING') pending,
                                     count(*) filter (where f.status = 'SKIPPED' and f.last_error = ?) skipped
                              from screen_universe_members m join screen_member_facts f on f.stock_asset_id = m.stock_asset_id
                              where m.universe_id = ? and f.interval = 'DAILY' and f.candle_timestamp = ?) counts
                        where d.universe_id = ? and d.trading_day = ?
                        """, spent, OUT_OF_CREDITS, universe, timestamp, universe, day);
            }
            int outlooked = outlookCount.getAndSet(0);
            long outlookMillis = outlookNanos.getAndSet(0) / 1_000_000L;
            int fallbackRequests = yahooCount.getAndSet(0);
            log.info("Screener refresh on {}: requests this slice {}{}{}; outlooks {} in {} ms; {}.", day, spent, outOfCredits ? ", out of credits" : "",
                    fallbackRequests > 0 ? " (+" + fallbackRequests + " to Yahoo Finance)" : "", outlooked, outlookMillis, jdbc.queryForList("select universe_id || ' ' || status || ' ' || fresh || '/' || members from screen_prepared_days"
                            + " where universe_id = any (?) and trading_day = ?", String.class, ids, day));
        }
        forgetOld();
    }

    /** §4 retention: 30 days of prepared days; the two newest facts per stock. */
    private void forgetOld() {
        jdbc.update("delete from screen_prepared_days where trading_day < current_date - 30");
        jdbc.update("""
                delete from screen_member_facts f where f.status <> 'PENDING' and (
                    select count(*) from screen_member_facts newer where newer.stock_asset_id = f.stock_asset_id
                    and newer.interval = f.interval and newer.candle_timestamp > f.candle_timestamp) >= 2
                """);
    }

    static long timestamp(LocalDate day) {
        return day.atStartOfDay(ZoneOffset.UTC).toEpochSecond();
    }

    /** One instance opens a night at a time: a session lock on one held connection, released if the instance dies. */
    private void locked(Runnable work) {
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            boolean acquired;
            try (PreparedStatement lock = connection.prepareStatement("select pg_try_advisory_lock(?)")) {
                lock.setLong(1, OPEN_LOCK);
                try (ResultSet result = lock.executeQuery()) {
                    acquired = result.next() && result.getBoolean(1);
                }
            }
            if (!acquired) {
                log.info("Screener refresh: another instance is opening the night.");
                return null;
            }
            try {
                work.run();
            } finally {
                try (PreparedStatement unlock = connection.prepareStatement("select pg_advisory_unlock(?)")) {
                    unlock.setLong(1, OPEN_LOCK);
                    unlock.execute();
                }
            }
            return null;
        });
    }
}
