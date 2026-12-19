package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.i18n.ServerMessages;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.service.AnalysisPreferencesService;
import org.example.stockwatch247.service.CandlePatternDetectionService;
import org.example.stockwatch247.service.CandlestickPatternPreferencesService;
import org.example.stockwatch247.service.ConflictException;
import org.example.stockwatch247.service.CrossPatternConfluenceService;
import org.example.stockwatch247.service.ElliottWaveDetectionService;
import org.example.stockwatch247.service.ElliottWavePreferencesService;
import org.example.stockwatch247.service.HarmonicPatternDetectionService;
import org.example.stockwatch247.service.HistoricalSignalCacheService;
import org.example.stockwatch247.service.TrackedInstrumentGuard;
import org.example.stockwatch247.service.UserInputException;
import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Market screen runs (docs/market-screener-plan.md §1.2, §1.8, §5, §9.4): a person asks for a rule over one of their
 * watchlists; the run reuses a current result set of the same rule, universe and data day, waits for one being
 * computed, or queues a new computation for {@link ScreenRunExecutor}. Quotas are counted here, under a per-account
 * lock, in the same transaction as the run they admit.
 */
@Service
public class ScreenRunService {
    /** Matches a run lists, in two pages; the rest are counted. */
    public static final int LISTED = 100;
    public static final int PAGE_SIZE = 50;
    public static final String DEFAULT_SORT = "change,desc";
    private static final Pattern SORT = Pattern.compile("(symbol|change|outlook|signal|conditions),(asc|desc)");
    private static final Pattern PRESET = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
    private static final Instant STARTED = Instant.now();
    /** The columns each sort reads; ties are broken by symbol, so a sort always lists the same stocks. */
    private static final Map<String, String> SORT_COLUMNS = Map.of("symbol", "symbol", "change", "change_percent",
            "outlook", "outlook_score", "signal", "latest_signal_at", "conditions", "conditions_met");

    private final JdbcTemplate jdbc;
    private final ScreenUniverses universes;
    private final ChartIndicatorCatalog catalog;
    private final ScreenPresets presets;
    private final SavedScreenService saved;
    private final TrackedInstrumentGuard tracked;
    private final ScreenRunExecutor executor;
    private final ObjectMapper json;
    private final String buildKey;
    private final boolean enabled;
    private final int computedPerDay;
    private final int runsPerDay;
    private final int maxComputedPerDay;
    private final int maxQueued;

    public ScreenRunService(JdbcTemplate jdbc, ScreenUniverses universes, ChartIndicatorCatalog catalog, ScreenPresets presets,
                            SavedScreenService saved, TrackedInstrumentGuard tracked, ScreenRunExecutor executor, ObjectMapper json,
                            ObjectProvider<BuildProperties> build,
                            @Value("${screener.enabled:false}") boolean enabled,
                            @Value("${screener.computed-runs-per-day:30}") int computedPerDay,
                            @Value("${screener.runs-per-day:200}") int runsPerDay,
                            @Value("${screener.max-computed-runs-per-day:2000}") int maxComputedPerDay,
                            @Value("${screener.max-queued-runs:50}") int maxQueued) {
        this.jdbc = jdbc;
        this.universes = universes;
        this.catalog = catalog;
        this.presets = presets;
        this.saved = saved;
        this.tracked = tracked;
        this.executor = executor;
        this.json = json;
        BuildProperties properties = build.getIfAvailable();
        // Without build information (IDE runs, some tests), the start time stands in: a restart never reuses sets.
        this.buildKey = properties != null && properties.getTime() != null ? properties.getTime().toString() : "start:" + STARTED;
        this.enabled = enabled;
        this.computedPerDay = Math.max(0, computedPerDay);
        this.runsPerDay = Math.max(0, runsPerDay);
        this.maxComputedPerDay = Math.max(0, maxComputedPerDay);
        this.maxQueued = Math.max(1, maxQueued);
    }

    public boolean enabled() {
        return enabled;
    }

    /**
     * PR F: whether a screen can run an alert's rule, so its page offers "Find other stocks that match now" only then:
     * the alert checks daily closes, the rule has nothing screens can't read, and its outlook conditions have prepared
     * outlooks.
     */
    public boolean screenable(List<String> intervals, JsonNode definition) {
        if (!enabled || intervals == null || !intervals.contains("DAILY") || definition == null) return false;
        try {
            ScreenRules.ScreenRule rule = ScreenRules.parse(definition, catalog);
            return !rule.usesOutlook() || universes.outlookDay().isPresent();
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    // ------------------------------------------------------------------ requests and views

    public record UniverseRequest(String kind, Long watchlistId, String id) { }

    /** {@code savedScreenId}: the account's saved screen this run comes from, if any (PR D). */
    public record StartRequest(UniverseRequest universe, String interval, String sort, JsonNode definition, String presetId,
                               Long savedScreenId) { }

    public record Progress(int done, int total) { }

    public record UniverseView(String kind, Object id, String name, int members) { }

    public record NotChecked(int total, Map<String, Integer> byReason) { }

    /**
     * A run as the page reads it. {@code rows} is one page of the listed matches in the run's sort, each with the
     * evaluator's condition results; {@code followed} and {@code watchlistIds} are worked out for the reader.
     */
    public record RunView(UUID id, String status, boolean computed, Progress progress, Integer queueAhead, Integer pollAfterMs,
                          LocalDate dataDay, String settings, String sort, String presetId, UniverseView universe, Integer checked,
                          Integer matched, Integer listed, Integer newerData, Integer preparing, NotChecked notChecked,
                          int page, int pages, List<Map<String, Object>> rows, String error, boolean expired, JsonNode definition,
                          Long savedScreenId, Integer outlooks) {
        public boolean finished() {
            return !"QUEUED".equals(status) && !"RUNNING".equals(status);
        }
    }

    public record NotCheckedPage(int page, int pages, int total, List<Map<String, Object>> rows) { }

    public record RecentRun(UUID id, String status, OffsetDateTime createdAt, UniverseView universe, LocalDate dataDay, String presetId,
                            String sort, Integer matched, Integer checked, JsonNode definition, String savedName) { }

    public record Quota(int computedLeft, int runsLeft, OffsetDateTime resetsAt) { }

    public record Limits(int members, int listed, int pageSize, int computedPerDay, int runsPerDay) { }

    public record CatalogView(List<ScreenUniverses.IndexUniverse> indexes, List<ScreenUniverses.WatchlistUniverse> watchlists,
                              List<ScreenPresets.Preset> presets, List<String> kinds, Limits limits, Quota quota, String settings,
                              boolean screenedListsRefreshed) { }

    // ------------------------------------------------------------------ catalog

    public CatalogView catalog(User user) {
        List<String> kinds = universes.outlookDay().isPresent()
                ? List.of("VALUE", "DIVERGENCE", "PATTERN", "OUTLOOK") : List.of("VALUE", "DIVERGENCE", "PATTERN");
        // Outlook presets wait for prepared outlooks (PR C2), as outlook conditions do.
        List<ScreenPresets.Preset> offered = presets.all().stream()
                .filter(preset -> kinds.contains("OUTLOOK") || !preset.kinds().contains("OUTLOOK")).toList();
        return new CatalogView(universes.indexUniverses(), universes.watchlistUniverses(user.getId()), offered, kinds,
                new Limits(ScreenUniverses.MAX_MEMBERS, LISTED, PAGE_SIZE, computedPerDay, runsPerDay), quota(user.getId()), "FACTORY",
                universes.screenedListsRefreshed());
    }

    private Quota quota(long userId) {
        Map<String, Object> today = jdbc.queryForMap("""
                select count(*) as runs, count(*) filter (where computed and not free_rerun) as computed
                from screen_runs where user_id = ? and created_at >= ?
                """, userId, Timestamp.from(dayStart()));
        int runs = ((Number) today.get("runs")).intValue();
        int computed = ((Number) today.get("computed")).intValue();
        return new Quota(Math.max(0, computedPerDay - computed), Math.max(0, runsPerDay - runs),
                dayStart().plusSeconds(86_400).atOffset(ZoneOffset.UTC));
    }

    private static Instant dayStart() {
        return LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    // ------------------------------------------------------------------ start

    /**
     * Starts a run, or answers it at once from a current result set. Validation happens before any lock; the quota
     * checks and the insert run under the account's lock in one transaction, and a new computation is handed to the
     * executor once that transaction commits.
     */
    @Transactional
    public RunView start(User user, StartRequest request) {
        if (request == null || request.definition() == null || request.definition().isNull()) {
            throw new UserInputException("Add at least one condition.");
        }
        if (request.interval() != null && !"DAILY".equals(request.interval())) {
            throw new UserInputException("Screens run on daily candles only.");
        }
        String sort = sort(request.sort());
        ScreenRules.ScreenRule rule = ScreenRules.parse(request.definition(), catalog);
        if (rule.usesOutlook() && universes.outlookDay().isEmpty()) {
            throw new UserInputException("Outlook conditions need the nightly index data, which is off here.");
        }
        UniverseRequest universe = request.universe();
        ScreenUniverses.Watchlist list = null;
        ScreenUniverses.IndexUniverse index = null;
        LocalDate dataDay;
        String universeKey;
        if (universe != null && "INDEX".equals(universe.kind())) {
            index = universes.runnableIndex(universe.id());
            // Plan §1.7: an index reads its newest prepared day, also while a newer one is being prepared.
            dataDay = index.readyDay();
            universeKey = ScreenUniverses.indexKey(index.id());
        } else {
            if (universe == null || !"WATCHLIST".equals(universe.kind()) || universe.watchlistId() == null) {
                throw new UserInputException("Choose a watchlist to screen.");
            }
            list = universes.watchlist(user.getId(), universe.watchlistId());
            if (list.members().size() > ScreenUniverses.MAX_MEMBERS) {
                throw new UserInputException("Screens run on lists of up to " + ScreenUniverses.MAX_MEMBERS + " stocks; this one has "
                        + list.members().size() + ".");
            }
            if (list.us().isEmpty()) throw new UserInputException("This list has no US stocks to screen.");
            dataDay = universes.dataDay(list, rule.usesPatterns())
                    .orElseThrow(() -> new UserInputException("None of this list's US stocks has daily candles yet."));
            universeKey = list.key();
        }
        String presetId = request.presetId() != null && PRESET.matcher(request.presetId()).matches()
                && presets.find(request.presetId()).isPresent() ? request.presetId() : null;
        String cacheKey = cacheKey(universeKey, dataDay, rule.canonicalJson());

        lock(user.getId());
        List<UUID> active = jdbc.queryForList("select id from screen_runs where user_id = ? and status in ('QUEUED', 'RUNNING')",
                UUID.class, user.getId());
        if (!active.isEmpty()) {
            throw new ScreenRefusedException(HttpStatus.CONFLICT, "A screen is already running. Wait for it or cancel it.",
                    Map.of("activeRunId", active.getFirst()));
        }
        Map<String, Object> set = set(cacheKey).orElse(null);
        boolean reusable = set != null && "READY".equals(set.get("status")) && Boolean.TRUE.equals(set.get("reusable"));
        boolean computing = set != null && "COMPUTING".equals(set.get("status")) && Boolean.TRUE.equals(set.get("leased"));
        boolean computed = !reusable && !computing;
        if (computed && index != null && "UPDATING".equals(index.state()) && (rule.usesPatterns() || rule.usesOutlook())) {
            // Members refreshed tonight have moved past the ready day: pattern scans are stored for a stock's newest
            // window only, and tonight's outlooks are not all written yet. Stored results of the day are still served.
            throw new UserInputException("Pattern and outlook screens on this index open again when tonight's data is ready.");
        }
        // A screen that queued pattern preparations may be run again within the hour without counting as new.
        boolean freeRerun = computed && set != null && ((Number) set.get("preparing_count")).intValue() > 0
                && Boolean.TRUE.equals(jdbc.queryForObject("""
                        select exists(select 1 from screen_runs where user_id = ? and cache_key = ? and computed
                                      and created_at > current_timestamp - interval '1 hour')
                        """, Boolean.class, user.getId(), cacheKey));
        checkQuotas(user.getId(), computed && !freeRerun);
        if (!reusable) {
            Integer queued = jdbc.queryForObject("select count(*) from screen_runs where status in ('QUEUED', 'RUNNING')", Integer.class);
            if (queued != null && queued >= maxQueued) {
                throw new ScreenRefusedException(HttpStatus.SERVICE_UNAVAILABLE, "The screener is busy. Try again in a minute.", Map.of());
            }
        }

        Long savedScreenId = saved.markRun(user, request.savedScreenId());
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into screen_runs (id, user_id, saved_screen_id, universe_kind, universe_key, watchlist_id, interval, data_day,
                                         definition, preset_id, sort, cache_key, status, computed, free_rerun, finished_at)
                values (?, ?, ?, ?, ?, ?, 'DAILY', ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?)
                """, id, user.getId(), savedScreenId, index != null ? "INDEX" : "WATCHLIST", universeKey, list != null ? list.id() : null,
                dataDay, rule.canonicalJson(), presetId, sort, cacheKey,
                reusable ? "DONE" : "QUEUED", computed, freeRerun, reusable ? Timestamp.from(Instant.now()) : null);
        if (reusable) {
            keep(cacheKey);
        } else {
            afterCommit(() -> executor.submit(id));
        }
        return view(user, id, 0);
    }

    static String sort(String requested) {
        String sort = requested == null || requested.isBlank() ? DEFAULT_SORT : requested.strip();
        if (!SORT.matcher(sort).matches()) throw new UserInputException("Choose a sort the screener offers.");
        return sort;
    }

    /**
     * Plan §1.8: the build, the detector and profile versions, the interval, the universe (with its members), the day and
     * the canonical rule. The sort is not part of it: every sort of a set reads the same rows.
     */
    String cacheKey(String universeKey, LocalDate dataDay, String canonicalRule) {
        String versions = String.join(",", CandlePatternDetectionService.SETUP_SCORE_VERSION,
                CandlePatternDetectionService.TURN_CONFIRMATION_SCORE_VERSION, CrossPatternConfluenceService.VERSION,
                ElliottWaveDetectionService.SETUP_SCORE_VERSION, ElliottWaveDetectionService.DETECTION_RULE_VERSION,
                HarmonicPatternDetectionService.RULE_VERSION, CandlestickPatternPreferencesService.PROFILE_VERSION,
                ElliottWavePreferencesService.PROFILE_VERSION, AnalysisPreferencesService.PROFILE_VERSION);
        return HistoricalSignalCacheService.sha256(String.join("|", buildKey, versions, "DAILY", universeKey, dataDay.toString(),
                canonicalRule));
    }

    private void lock(long userId) {
        jdbc.queryForObject("select pg_advisory_xact_lock(hashtextextended('screen-runs:' || ?, 0))::text", String.class, userId);
    }

    /** Plan §9.4: every run counts toward the daily 200; new computations also toward the 30 and the server's cap. */
    private void checkQuotas(long userId, boolean countsAsComputed) {
        Instant dayStart = dayStart();
        Map<String, Object> retry = Map.of("retryAt", dayStart.plusSeconds(86_400).atOffset(ZoneOffset.UTC).toString());
        Quota quota = quota(userId);
        if (quota.runsLeft() <= 0) {
            throw new ScreenRefusedException(HttpStatus.TOO_MANY_REQUESTS, "You've reached today's limit of " + runsPerDay + " screens.", retry);
        }
        if (!countsAsComputed) return;
        if (quota.computedLeft() <= 0) {
            throw new ScreenRefusedException(HttpStatus.TOO_MANY_REQUESTS, "You've used today's " + computedPerDay
                    + " new screens. Recent results can still be opened and re-sorted.", retry);
        }
        Integer everyone = jdbc.queryForObject("select count(*) from screen_runs where computed and not free_rerun and created_at >= ?",
                Integer.class, Timestamp.from(dayStart));
        if (everyone != null && everyone >= maxComputedPerDay) {
            throw new ScreenRefusedException(HttpStatus.TOO_MANY_REQUESTS, "The screener has reached today's limit. Try again tomorrow.", retry);
        }
    }

    private Optional<Map<String, Object>> set(String cacheKey) {
        return jdbc.queryForList("""
                select status, reusable_until > current_timestamp as reusable, lease_until > current_timestamp as leased, preparing_count,
                       keep_until > current_timestamp as kept
                from screen_result_sets where cache_key = ?
                """, cacheKey).stream().findFirst();
    }

    /** A set read by a new run is kept a week from now (plan §1.8's {@code keep_until}). */
    private void keep(String cacheKey) {
        jdbc.update("update screen_result_sets set keep_until = greatest(keep_until, current_timestamp + interval '7 days') where cache_key = ?",
                cacheKey);
    }

    private static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    // ------------------------------------------------------------------ reading

    private record RunRow(UUID id, long userId, String status, boolean computed, int done, int total, LocalDate dataDay, String sort,
                          String presetId, String universeKind, Long watchlistId, String cacheKey, String error, Instant createdAt,
                          JsonNode definition, Long savedScreenId, String universeKey) { }

    private Optional<RunRow> run(long userId, UUID id) {
        return jdbc.query("""
                select id, user_id, status, computed, progress_done, progress_total, data_day, sort, preset_id, universe_kind,
                       watchlist_id, cache_key, error, created_at, definition::text, saved_screen_id, universe_key
                from screen_runs where id = ? and user_id = ?
                """, (row, index) -> new RunRow(row.getObject(1, UUID.class), row.getLong(2), row.getString(3), row.getBoolean(4),
                row.getInt(5), row.getInt(6), row.getObject(7, LocalDate.class), row.getString(8), row.getString(9), row.getString(10),
                (Long) row.getObject(11), row.getString(12), row.getString(13), row.getTimestamp(14).toInstant(),
                json.readTree(row.getString(15)), (Long) row.getObject(16), row.getString(17)), id, userId).stream().findFirst();
    }

    private RunRow owned(User user, UUID id) {
        return run(user.getId(), id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    public RunView get(User user, UUID id, int page) {
        owned(user, id);
        return view(user, id, page);
    }

    private RunView view(User user, UUID id, int requestedPage) {
        RunRow run = owned(user, id);
        UniverseView universe = universe(run);
        Progress progress = new Progress(run.done(), run.total());
        if (!"DONE".equals(run.status())) {
            Integer queueAhead = "QUEUED".equals(run.status()) ? jdbc.queryForObject(
                    "select count(*) from screen_runs where status = 'QUEUED' and created_at < (select created_at from screen_runs where id = ?)",
                    Integer.class, id) : null;
            boolean active = "QUEUED".equals(run.status()) || "RUNNING".equals(run.status());
            Integer poll = active ? pollAfter(run.createdAt()) : null;
            String error = run.error() == null ? null : ServerMessages.translate(run.error());
            return new RunView(id, run.status(), run.computed(), progress, queueAhead, poll, run.dataDay(), "FACTORY", run.sort(),
                    run.presetId(), universe, null, null, null, null, null, null, 0, 0, List.of(), error, false, run.definition(),
                    run.savedScreenId(), null);
        }
        Map<String, Object> set = jdbc.queryForList("""
                select member_count, checked_count, matched_count, not_checked_count, preparing_count, newer_count
                from screen_result_sets where cache_key = ?
                """, run.cacheKey()).stream().findFirst().orElse(null);
        if (set == null) {
            return new RunView(id, run.status(), run.computed(), progress, null, null, run.dataDay(), "FACTORY", run.sort(), run.presetId(),
                    universe, null, null, null, null, null, null, 0, 0, List.of(), null, true, run.definition(), run.savedScreenId(), null);
        }
        int matched = number(set, "matched_count");
        int listed = Math.min(matched, LISTED);
        int pages = (listed + PAGE_SIZE - 1) / PAGE_SIZE;
        int page = Math.max(0, Math.min(requestedPage, Math.max(0, pages - 1)));
        Map<String, Integer> byReason = new TreeMap<>();
        jdbc.query("select reason, count(*) from screen_result_rows where cache_key = ? and not matched group by reason",
                row -> { byReason.put(row.getString(1), row.getInt(2)); }, run.cacheKey());
        UniverseView sized = new UniverseView(universe.kind(), universe.id(), universe.name(), number(set, "member_count"));
        // The Outlook column shows when a listed stock has a prepared outlook (plan §6.6, N14).
        Integer outlooks = jdbc.queryForObject("select count(*) from screen_result_rows where cache_key = ? and matched and outlook_score is not null",
                Integer.class, run.cacheKey());
        return new RunView(id, run.status(), run.computed(), new Progress(run.total(), run.total()), null, null, run.dataDay(), "FACTORY",
                run.sort(), run.presetId(), sized, number(set, "checked_count"), matched, listed, number(set, "newer_count"),
                number(set, "preparing_count"), new NotChecked(number(set, "not_checked_count"), byReason), page, pages,
                listedRows(user, run.cacheKey(), run.sort(), page, listed), null, false, run.definition(), run.savedScreenId(), outlooks);
    }

    private static int number(Map<String, Object> row, String column) {
        return ((Number) row.get(column)).intValue();
    }

    /** Plan §5: every second for 10 s, then every 2 s, then every 5 s after a minute. */
    static int pollAfter(Instant createdAt) {
        long age = java.time.Duration.between(createdAt, Instant.now()).toSeconds();
        return age < 10 ? 1000 : age < 60 ? 2000 : 5000;
    }

    private UniverseView universe(RunRow run) {
        String index = ScreenUniverses.indexOf(run.universeKey());
        if (index != null) return new UniverseView("INDEX", index, universes.indexName(index), 0);
        if (run.watchlistId() == null) return new UniverseView(run.universeKind(), null, null, 0);
        String name = jdbc.queryForList("select name from watchlists where id = ?", String.class, run.watchlistId())
                .stream().findFirst().orElse(null);
        return new UniverseView(run.universeKind(), run.watchlistId(), name, 0);
    }

    /** One page of the first {@code listed} matches in the sort; ties by symbol. */
    private List<Map<String, Object>> listedRows(User user, String cacheKey, String sort, int page, int listed) {
        String[] parts = sort.split(",");
        String column = SORT_COLUMNS.get(parts[0]);
        String direction = "asc".equals(parts[1]) ? "asc" : "desc";
        int offset = page * PAGE_SIZE;
        int limit = Math.max(0, Math.min(PAGE_SIZE, listed - offset));
        if (limit == 0) return List.of();
        List<Map<String, Object>> rows = new ArrayList<>();
        List<Long> assetIds = new ArrayList<>();
        jdbc.query("select stock_asset_id, row::text from screen_result_rows where cache_key = ? and matched order by " + column + " "
                        + direction + " nulls last, symbol limit ? offset ?",
                row -> {
                    assetIds.add(row.getLong(1));
                    rows.add(readRow(row.getString(2)));
                }, cacheKey, limit, offset);
        personalize(user, rows, assetIds);
        return rows;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readRow(String text) {
        return new LinkedHashMap<>(json.readValue(text, Map.class));
    }

    /** {@code followed} and {@code watchlistIds} for this reader; never stored with the shared rows. */
    private void personalize(User user, List<Map<String, Object>> rows, List<Long> assetIds) {
        if (rows.isEmpty()) return;
        List<String> symbols = rows.stream().map(row -> String.valueOf(row.get("symbol"))).toList();
        Set<String> followed = tracked.trackedSymbols(user, symbols);
        Map<Long, List<Long>> lists = new LinkedHashMap<>();
        jdbc.query(connection -> {
            var statement = connection.prepareStatement("""
                    select m.stock_asset_id, m.watchlist_id from watchlist_members m join watchlists w on w.id = m.watchlist_id
                    where w.user_id = ? and m.stock_asset_id = any(?) order by m.watchlist_id
                    """);
            statement.setLong(1, user.getId());
            statement.setArray(2, connection.createArrayOf("bigint", assetIds.toArray()));
            return statement;
        }, (java.sql.ResultSet row) -> {
            lists.computeIfAbsent(row.getLong(1), ignored -> new ArrayList<>()).add(row.getLong(2));
        });
        for (int index = 0; index < rows.size(); index++) {
            Map<String, Object> row = rows.get(index);
            row.put("followed", followed.contains(String.valueOf(row.get("symbol"))));
            row.put("watchlistIds", lists.getOrDefault(assetIds.get(index), List.of()));
        }
    }

    /** The stocks a finished run lists: its first {@link #LISTED} matches in its own sort, ties by symbol. */
    public record ListedMatches(UUID runId, LocalDate dataDay, String presetId, Long watchlistId, int matched,
                                List<Long> assetIds, List<String> symbols) { }

    /**
     * The listed matches of one of the account's finished runs, while its results are kept: what an alert or a new
     * list made from a screen covers (plan §8). Never recomputes.
     */
    public ListedMatches listedMatches(User user, UUID id) {
        RunRow run = owned(user, id);
        if (!"DONE".equals(run.status())) throw new ConflictException("Use a screen's matches once it has finished.");
        Map<String, Object> set = set(run.cacheKey()).orElse(null);
        if (set == null || !"READY".equals(set.get("status")) || !Boolean.TRUE.equals(set.get("kept"))) {
            throw new ConflictException("These results are no longer kept. Run the screen again.");
        }
        Integer matched = jdbc.queryForObject("select matched_count from screen_result_sets where cache_key = ?", Integer.class,
                run.cacheKey());
        String[] parts = run.sort().split(",");
        String column = SORT_COLUMNS.get(parts[0]);
        String direction = "asc".equals(parts[1]) ? "asc" : "desc";
        List<Long> assetIds = new ArrayList<>();
        List<String> symbols = new ArrayList<>();
        jdbc.query("select stock_asset_id, symbol from screen_result_rows where cache_key = ? and matched order by " + column + " "
                        + direction + " nulls last, symbol limit ?",
                row -> {
                    assetIds.add(row.getLong(1));
                    symbols.add(row.getString(2));
                }, run.cacheKey(), LISTED);
        return new ListedMatches(id, run.dataDay(), run.presetId(), run.watchlistId(), matched == null ? 0 : matched,
                List.copyOf(assetIds), List.copyOf(symbols));
    }

    /** The members a run could not check, with why, by reason and symbol. */
    public NotCheckedPage notChecked(User user, UUID id, int requestedPage) {
        RunRow run = owned(user, id);
        if (!"DONE".equals(run.status())) return new NotCheckedPage(0, 0, 0, List.of());
        Integer total = jdbc.queryForObject("select count(*) from screen_result_rows where cache_key = ? and not matched", Integer.class,
                run.cacheKey());
        int count = total == null ? 0 : total;
        int pages = (count + PAGE_SIZE - 1) / PAGE_SIZE;
        int page = Math.max(0, Math.min(requestedPage, Math.max(0, pages - 1)));
        List<Map<String, Object>> rows = new ArrayList<>();
        jdbc.query("select row::text from screen_result_rows where cache_key = ? and not matched order by reason, symbol limit ? offset ?",
                row -> { rows.add(readRow(row.getString(1))); }, run.cacheKey(), PAGE_SIZE, page * PAGE_SIZE);
        return new NotCheckedPage(page, pages, count, rows);
    }

    // ------------------------------------------------------------------ re-sort, cancel, recent

    /**
     * Plan §5 (T2): the same result set in another sort, as a new run that never recomputes, whatever the set's
     * reuse window says, as long as the set is still kept. It counts toward the daily 200 only.
     */
    @Transactional
    public RunView resort(User user, UUID id, String requestedSort) {
        RunRow run = owned(user, id);
        String sort = sort(requestedSort);
        if (!"DONE".equals(run.status())) throw new ConflictException("Re-sort a screen once it has finished.");
        lock(user.getId());
        Map<String, Object> set = set(run.cacheKey()).orElse(null);
        if (set == null || !"READY".equals(set.get("status")) || !Boolean.TRUE.equals(set.get("kept"))) {
            throw new ConflictException("These results are no longer kept. Run the screen again.");
        }
        checkQuotas(user.getId(), false);
        UUID resorted = UUID.randomUUID();
        jdbc.update("""
                insert into screen_runs (id, user_id, saved_screen_id, universe_kind, universe_id, universe_key, watchlist_id, interval,
                                         data_day, definition, preset_id, sort, cache_key, status, computed, finished_at)
                select ?, user_id, saved_screen_id, universe_kind, universe_id, universe_key, watchlist_id, interval, data_day, definition,
                       preset_id,
                       ?, cache_key, 'DONE', false, current_timestamp
                from screen_runs where id = ?
                """, resorted, sort, id);
        keep(run.cacheKey());
        return view(user, resorted, 0);
    }

    /**
     * Stops a queued or running run. When no other run waits for its result set, a set still being computed is
     * released at once (plan §1.9): back to its last complete results if it has any, otherwise failed.
     */
    @Transactional
    public RunView cancel(User user, UUID id) {
        RunRow run = owned(user, id);
        int cancelled = jdbc.update("""
                update screen_runs set status = 'CANCELLED', finished_at = current_timestamp, lease_owner = null, lease_until = null
                where id = ? and status in ('QUEUED', 'RUNNING')
                """, id);
        if (cancelled > 0) {
            jdbc.update("""
                    update screen_result_sets set status = case when computed_at is null then 'FAILED' else 'READY' end,
                           reusable_until = least(reusable_until, current_timestamp), lease_owner = null, lease_until = null
                    where cache_key = ? and status = 'COMPUTING'
                      and not exists (select 1 from screen_runs where cache_key = ? and status in ('QUEUED', 'RUNNING'))
                    """, run.cacheKey(), run.cacheKey());
        }
        return view(user, id, 0);
    }

    private UniverseView recentUniverse(String kind, Object watchlistId, String watchlistName, String universeKey) {
        String index = ScreenUniverses.indexOf(universeKey);
        return index != null ? new UniverseView("INDEX", index, universes.indexName(index), 0)
                : new UniverseView(kind, watchlistId, watchlistName, 0);
    }

    /** The account's screens of the last 7 days, newest first; sorts of one result set are one entry. */
    public List<RecentRun> recent(User user) {
        return jdbc.query("""
                select * from (
                    select distinct on (r.cache_key) r.id, r.status, r.created_at, r.universe_kind, r.watchlist_id, w.name, r.data_day,
                           r.preset_id, r.sort, s.matched_count, s.checked_count, r.definition::text, ss.name saved_name, r.universe_key
                    from screen_runs r
                    left join watchlists w on w.id = r.watchlist_id
                    left join saved_screens ss on ss.id = r.saved_screen_id
                    left join screen_result_sets s on s.cache_key = r.cache_key and r.status = 'DONE'
                    where r.user_id = ? and r.created_at > current_timestamp - interval '7 days'
                    order by r.cache_key, r.created_at desc
                ) latest order by created_at desc limit 20
                """, (row, index) -> new RecentRun(row.getObject(1, UUID.class), row.getString(2),
                row.getObject(3, OffsetDateTime.class), recentUniverse(row.getString(4), row.getObject(5), row.getString(6), row.getString(14)),
                row.getObject(7, LocalDate.class), row.getString(8), row.getString(9), (Integer) row.getObject(10),
                (Integer) row.getObject(11), json.readTree(row.getString(12)), row.getString(13)), user.getId());
    }
}
