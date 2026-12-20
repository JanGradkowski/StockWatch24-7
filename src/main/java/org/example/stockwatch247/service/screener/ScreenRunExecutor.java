package org.example.stockwatch247.service.screener;

import jakarta.annotation.PreDestroy;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.service.HomeStocksService;
import org.example.stockwatch247.service.InfrastructureRecovery;
import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.example.stockwatch247.service.customalert.CustomAlertEvaluator;
import org.example.stockwatch247.service.customalert.SharedAnalysisStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Computes screen result sets on the screener's own threads (docs/market-screener-plan.md §1.9), never on the shared
 * background dispatcher that also sends alert emails. A run claims itself, then either reads a current set, waits for
 * one another run is computing, or claims the set and computes it in batches, checking between batches that it still
 * holds the set (a cancel releases it). Runs from a stopped instance are picked up again once their lease runs out.
 */
@Component
public class ScreenRunExecutor {
    private static final Logger log = LoggerFactory.getLogger(ScreenRunExecutor.class);
    static final Duration LEASE = Duration.ofMinutes(2);
    private static final int BATCH = 50;
    private static final long WAIT_MILLIS = 500;
    static final Duration WATCHLIST_REUSE = Duration.ofMinutes(15);
    /** An index set reads a prepared day, so it stays valid until the next one (its key has the day), at most 48 h. */
    static final Duration INDEX_REUSE = Duration.ofHours(48);
    static final Duration PREPARING_REUSE = Duration.ofMinutes(2);
    static final String FAILED = "The screen could not be completed.";
    static final String LIST_DELETED = "The list was deleted.";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ScreenUniverses universes;
    private final ScreenEvaluator evaluator;
    private final ChartIndicatorCatalog catalog;
    private final SharedAnalysisStore store;
    private final StockAssetRepository assets;
    private final ObjectMapper json;
    private final boolean enabled;
    private final boolean background;
    private final int threads;
    private final ExecutorService pool;
    private final Set<UUID> submitted = ConcurrentHashMap.newKeySet();
    private final String owner = "screen-run-" + UUID.randomUUID();

    public ScreenRunExecutor(JdbcTemplate jdbc, TransactionTemplate transactions, ScreenUniverses universes, ScreenEvaluator evaluator,
                             ChartIndicatorCatalog catalog, SharedAnalysisStore store, StockAssetRepository assets, ObjectMapper json,
                             @Value("${screener.enabled:true}") boolean enabled,
                             @Value("${screener.background:true}") boolean background,
                             @Value("${screener.threads:2}") int threads) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.universes = universes;
        this.evaluator = evaluator;
        this.catalog = catalog;
        this.store = store;
        this.assets = assets;
        this.json = json;
        this.enabled = enabled;
        this.background = background;
        this.threads = Math.max(1, threads);
        this.pool = Executors.newFixedThreadPool(this.threads, Thread.ofPlatform().daemon(true).name("screen-run-", 0).factory());
    }

    @PreDestroy
    void stop() {
        pool.shutdownNow();
    }

    /** Queues a run on this instance's screener threads (tests turn the threads off and call {@link #process}). */
    public void submit(UUID id) {
        if (!enabled || !background || !submitted.add(id)) return;
        try {
            pool.submit(() -> {
                try {
                    process(id);
                } finally {
                    submitted.remove(id);
                }
            });
        } catch (RuntimeException rejected) {
            submitted.remove(id);
            log.warn("Screen run {} not queued: {}", id, rejected.toString());
        }
    }

    /** Every few seconds: runs nobody is working on (a lost hand-off, a stopped instance) are taken up here. */
    @Scheduled(fixedDelayString = "${screener.claim-delay-ms:5000}", initialDelayString = "${screener.claim-initial-delay-ms:15000}")
    public void claimOrphans() {
        if (!enabled || !background) return;
        try {
            jdbc.queryForList("""
                    select id from screen_runs where status in ('QUEUED', 'RUNNING')
                      and ((lease_until is null and created_at < current_timestamp - interval '5 seconds') or lease_until < current_timestamp)
                    order by created_at limit ?
                    """, UUID.class, threads * 2).forEach(this::submit);
        } catch (RuntimeException failure) {
            if (!InfrastructureRecovery.isDatabaseUnavailable(failure)) log.warn("Screen run claim failed", failure);
        }
    }

    /**
     * Hourly: a run stuck for half an hour fails (freeing the account's one active run), runs are kept 7 days, and a
     * result set goes once no run has read it for 7 days (plan §4, retention).
     */
    @Scheduled(cron = "${screener.cleanup-cron:0 17 * * * *}")
    public void cleanup() {
        try {
            jdbc.update("""
                    update screen_runs set status = 'FAILED', error = ?, finished_at = current_timestamp, lease_owner = null, lease_until = null
                    where status in ('QUEUED', 'RUNNING') and created_at < current_timestamp - interval '30 minutes'
                    """, FAILED);
            jdbc.update("delete from screen_runs where created_at < current_timestamp - interval '7 days'");
            jdbc.update("""
                    delete from screen_result_sets
                    where keep_until < current_timestamp and (status <> 'COMPUTING' or lease_until < current_timestamp)
                    """);
        } catch (RuntimeException failure) {
            if (!InfrastructureRecovery.isDatabaseUnavailable(failure)) log.warn("Screen cleanup failed", failure);
        }
    }

    private record Claimed(UUID id, long userId, Long watchlistId, LocalDate dataDay, JsonNode definition, String cacheKey,
                           String universeKey) { }

    private static final class Cancelled extends RuntimeException {
        Cancelled() {
            super(null, null, false, false);
        }
    }

    /** Works one run through to the end: DONE with a result set, FAILED, or left alone if cancelled or taken. */
    public void process(UUID id) {
        Claimed run = claim(id).orElse(null);
        if (run == null) return;
        try {
            while (true) {
                if (!active(run.id())) return;
                Map<String, Object> set = jdbc.queryForList("""
                        select status, reusable_until > current_timestamp as reusable, lease_until > current_timestamp as leased
                        from screen_result_sets where cache_key = ?
                        """, run.cacheKey()).stream().findFirst().orElse(null);
                if (set != null && "READY".equals(set.get("status")) && Boolean.TRUE.equals(set.get("reusable"))) {
                    finishFromSet(run);
                    return;
                }
                if (set != null && "COMPUTING".equals(set.get("status")) && Boolean.TRUE.equals(set.get("leased"))) {
                    // Another run (here or on another instance) is computing it: wait, keeping this run's lease.
                    renewRun(run.id());
                    Thread.sleep(WAIT_MILLIS);
                    continue;
                }
                if (claimSet(run)) {
                    compute(run);
                    return;
                }
                Thread.sleep(WAIT_MILLIS / 5);
            }
        } catch (Cancelled cancelled) {
            log.info("Screen run {} stopped: its result set was released", id);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            if (InfrastructureRecovery.isDatabaseUnavailable(failure)) {
                log.warn("Screen run {} paused: database unavailable", id);
                return;
            }
            boolean deleted = failure instanceof ResponseStatusException;
            if (!deleted) log.warn("Screen run {} failed", id, failure);
            fail(run, deleted ? LIST_DELETED : FAILED);
        }
    }

    /**
     * PR G: computes a set that no run asked for (the nightly preset warm-up), unless it is current or being computed. A
     * run that asks for it meanwhile waits for it, as for another run's. Returns whether this computed the set.
     */
    boolean warm(String universeKey, LocalDate dataDay, JsonNode definition, String cacheKey) {
        Claimed set = new Claimed(UUID.randomUUID(), 0, null, dataDay, definition, cacheKey, universeKey);
        if (!claimSet(set)) return false;
        try {
            compute(set);
            return true;
        } catch (Cancelled released) {
            return false;
        } catch (RuntimeException failure) {
            if (InfrastructureRecovery.isDatabaseUnavailable(failure)) throw failure;
            log.warn("Preset warm-up of {} for {} failed", universeKey, dataDay, failure);
            fail(set, FAILED);
            return false;
        }
    }

    /** Runs a task on a screener thread, never on the shared scheduler; false when this server runs no screener work. */
    boolean onScreenerThread(Runnable task) {
        if (!enabled || !background) return false;
        try {
            pool.submit(task);
            return true;
        } catch (RuntimeException rejected) {
            log.warn("Screener task not queued: {}", rejected.toString());
            return false;
        }
    }

    private Optional<Claimed> claim(UUID id) {
        return jdbc.query("""
                update screen_runs r set status = 'RUNNING', lease_owner = ?, lease_until = ?, started_at = coalesce(started_at, current_timestamp)
                where id = ? and status in ('QUEUED', 'RUNNING') and (lease_until is null or lease_until < current_timestamp)
                returning id, user_id, watchlist_id, data_day, definition::text, cache_key, universe_key
                """, (row, index) -> new Claimed(row.getObject(1, UUID.class), row.getLong(2), (Long) row.getObject(3),
                row.getObject(4, LocalDate.class), json.readTree(row.getString(5)), row.getString(6), row.getString(7)),
                owner, leaseEnd(), id).stream().findFirst();
    }

    private boolean active(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists(select 1 from screen_runs where id = ? and status in ('QUEUED', 'RUNNING'))", Boolean.class, id));
    }

    private void renewRun(UUID id) {
        jdbc.update("update screen_runs set lease_until = ? where id = ? and lease_owner = ?", leaseEnd(), id, owner);
    }

    private static Timestamp leaseEnd() {
        return Timestamp.from(Instant.now().plus(LEASE));
    }

    /** The set is current: the run is done. */
    private void finishFromSet(Claimed run) {
        jdbc.update("""
                update screen_runs set status = 'DONE', finished_at = current_timestamp, lease_owner = null, lease_until = null,
                       progress_done = progress_total
                where id = ? and status in ('QUEUED', 'RUNNING')
                """, run.id());
        jdbc.update("update screen_result_sets set keep_until = greatest(keep_until, current_timestamp + interval '7 days') where cache_key = ?",
                run.cacheKey());
    }

    /**
     * Takes the set: a new one, one whose results are no longer reusable, a failed one, or one whose computing run
     * stopped (its lease ran out).
     */
    private boolean claimSet(Claimed run) {
        return jdbc.update("""
                insert into screen_result_sets (cache_key, universe_key, interval, data_day, status, lease_owner, lease_until,
                                                reusable_until, keep_until)
                values (?, ?, 'DAILY', ?, 'COMPUTING', ?, ?, current_timestamp, current_timestamp + interval '7 days')
                on conflict (cache_key) do update set status = 'COMPUTING', lease_owner = excluded.lease_owner, lease_until = excluded.lease_until
                where (screen_result_sets.status = 'READY' and screen_result_sets.reusable_until <= current_timestamp)
                   or screen_result_sets.status = 'FAILED'
                   or (screen_result_sets.status = 'COMPUTING' and screen_result_sets.lease_until < current_timestamp)
                """, run.cacheKey(), run.universeKey(), run.dataDay(), owner, leaseEnd()) > 0;
    }

    /** Between batches: still holding the set? A cancel or a takeover ends this computation. */
    private void renewSet(Claimed run, int done, int total) {
        int held = jdbc.update("update screen_result_sets set lease_until = ? where cache_key = ? and lease_owner = ? and status = 'COMPUTING'",
                leaseEnd(), run.cacheKey(), owner);
        if (held == 0) throw new Cancelled();
        jdbc.update("""
                update screen_runs set progress_done = ?, progress_total = ?, lease_until = case when lease_owner = ? then ? else lease_until end
                where cache_key = ? and status in ('QUEUED', 'RUNNING')
                """, done, total, owner, leaseEnd(), run.cacheKey());
    }

    private record Row(long assetId, String symbol, boolean matched, String reason, Double changePercent, Long latestSignalAt,
                       Integer conditionsMet, Double outlookScore, ObjectNode row) { }

    private void compute(Claimed run) {
        String index = ScreenUniverses.indexOf(run.universeKey());
        List<ScreenUniverses.Member> members;
        if (index != null) {
            members = universes.indexMembers(index);
        } else {
            if (run.watchlistId() == null) throw new ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
            members = universes.watchlist(run.userId(), run.watchlistId()).members();
        }
        ScreenEvaluator.Universe kind = index != null ? ScreenEvaluator.Universe.INDEX : ScreenEvaluator.Universe.WATCHLIST;
        ScreenRules.ScreenRule rule = ScreenRules.parse(run.definition(), catalog);
        int total = members.size();
        renewSet(run, 0, total);

        List<Row> rows = new ArrayList<>();
        int checked = 0;
        int matched = 0;
        int preparing = 0;
        int done = 0;
        List<ScreenUniverses.Member> us = new ArrayList<>();
        for (ScreenUniverses.Member member : members) {
            if (member.listing() == ScreenUniverses.Listing.US) {
                us.add(member);
            } else {
                rows.add(notChecked(member, member.listing() == ScreenUniverses.Listing.NOT_US ? "NOT_US" : "LISTING_UNVERIFIED",
                        List.of(), null));
                done++;
            }
        }
        Map<Long, StockAsset> entities = new HashMap<>();
        assets.findAllById(us.stream().map(ScreenUniverses.Member::assetId).toList()).forEach(asset -> entities.put(asset.getId(), asset));
        // Factory outlooks of the screen's day (PR C2b): read by outlook conditions and shown in the Outlook column.
        Map<Long, CustomAlertEvaluator.OutlookFact> outlookByAsset = universes.outlooks(us.stream().map(ScreenUniverses.Member::assetId).toList(),
                run.dataDay());
        Map<String, CustomAlertEvaluator.OutlookFact> outlookBySymbol = new HashMap<>();
        us.forEach(member -> {
            CustomAlertEvaluator.OutlookFact fact = outlookByAsset.get(member.assetId());
            if (fact != null) outlookBySymbol.put(member.symbol(), fact);
        });
        for (int start = 0; start < us.size(); start += BATCH) {
            renewSet(run, done, total);
            List<ScreenUniverses.Member> batch = us.subList(start, Math.min(us.size(), start + BATCH));
            Map<String, ScreenUniverses.Member> bySymbol = new LinkedHashMap<>();
            List<StockAsset> batchAssets = new ArrayList<>();
            for (ScreenUniverses.Member member : batch) {
                StockAsset asset = entities.get(member.assetId());
                if (asset == null) continue;
                bySymbol.put(member.symbol(), member);
                batchAssets.add(asset);
            }
            ScreenEvaluator.RunResult result = evaluator.run(rule, kind, run.dataDay(), batchAssets, outlookBySymbol::get);
            for (ScreenEvaluator.MemberResult outcome : result.members()) {
                ScreenUniverses.Member member = bySymbol.get(outcome.symbol());
                if (member == null) continue;
                if (outcome.checked()) {
                    checked++;
                    if (outcome.matched()) {
                        matched++;
                        rows.add(match(member, outcome, outlookByAsset.get(member.assetId())));
                    }
                } else if (outcome.status() == ScreenEvaluator.MemberStatus.NOT_PREPARED && !outcome.details().contains("OUTLOOK")) {
                    // Fresh on the screen's day but its pattern scan is not stored: prepared in the background, no credits.
                    store.request(member.assetId(), TimeInterval.DAILY, SharedAnalysisStore.SCREENED);
                    preparing++;
                    rows.add(notChecked(member, "PREPARING", outcome.details(), outcome.lastData()));
                } else {
                    rows.add(notChecked(member, outcome.status().name(), outcome.details(), outcome.lastData()));
                }
            }
            done += batch.size();
        }
        LocalDate dataDay = run.dataDay();
        int newer = (int) universes.newestDays(us).values().stream().filter(day -> day.isAfter(dataDay)).count();
        write(run, rows, total, checked, matched, preparing, newer);
    }

    private ObjectNode base(ScreenUniverses.Member member) {
        ObjectNode row = json.createObjectNode();
        row.put("symbol", member.symbol());
        row.put("name", member.name());
        return row;
    }

    private Row notChecked(ScreenUniverses.Member member, String reason, List<String> details, LocalDate lastData) {
        ObjectNode row = base(member);
        row.put("reason", reason);
        ArrayNode list = row.putArray("details");
        details.forEach(list::add);
        if (lastData == null) row.putNull("lastData");
        else row.put("lastData", lastData.toString());
        return new Row(member.assetId(), member.symbol(), false, reason, null, null, null, null, row);
    }

    private Row match(ScreenUniverses.Member member, ScreenEvaluator.MemberResult outcome, CustomAlertEvaluator.OutlookFact outlook) {
        CustomAlertEvaluator.Result result = outcome.result();
        ObjectNode row = base(member);
        putNumber(row, "close", outcome.close());
        putNumber(row, "changePercent", outcome.changePercent());
        Double outlookScore = outlook == null || !Double.isFinite(outlook.score()) ? null : outlook.score();
        if (outlook == null) {
            row.putNull("outlook");
        } else {
            ObjectNode node = row.putObject("outlook");
            node.put("classification", outlook.classification());
            putNumber(node, "score", outlookScore);
        }
        row.put("conditionsMet", result.matchedConditions());
        row.put("totalConditions", result.totalConditions());
        row.set("conditions", finite(json.valueToTree(result.conditions())));
        Long latest = ScreenEvaluator.latestSignal(result);
        if (latest == null) row.putNull("latestSignalAt");
        else row.put("latestSignalAt", latest);
        // Plan §6.6, PR G: how many daily candles closed after the signal (0: on the latest close).
        if (outcome.signalAge() == null) row.putNull("signalAge");
        else row.put("signalAge", outcome.signalAge());
        // PR G: the last 30 closes as the watchlist draws them, coloured by the move they show.
        List<Double> closes = outcome.recentCloses();
        String sparkline = HomeStocksService.sparkline(closes);
        if (sparkline != null) {
            ObjectNode spark = row.putObject("sparkline");
            spark.put("path", sparkline);
            spark.put("rising", closes.getLast() >= closes.getFirst());
        }
        row.put("lastData", outcome.lastData() == null ? null : outcome.lastData().toString());
        // Plan §2.5: some rows it read came from Yahoo Finance, the fallback source; the row says so.
        if (outcome.fallback()) row.put("fallback", true);
        return new Row(member.assetId(), member.symbol(), true, null, outcome.changePercent(), latest, result.matchedConditions(),
                outlookScore, row);
    }

    private static void putNumber(ObjectNode row, String field, Double value) {
        if (value == null || !Double.isFinite(value)) row.putNull(field);
        else row.put(field, value);
    }

    /** JSON has no NaN or infinity, and PostgreSQL refuses them: they become null. */
    private static JsonNode finite(JsonNode node) {
        if (node instanceof ObjectNode object) {
            for (Map.Entry<String, JsonNode> property : List.copyOf(object.properties())) {
                JsonNode child = property.getValue();
                if (child.isNumber() && !Double.isFinite(child.asDouble())) object.putNull(property.getKey());
                else finite(child);
            }
        } else if (node instanceof ArrayNode array) {
            for (int index = 0; index < array.size(); index++) {
                JsonNode child = array.get(index);
                if (child.isNumber() && !Double.isFinite(child.asDouble())) array.set(index, json().nullNode());
                else finite(child);
            }
        }
        return node;
    }

    private static tools.jackson.databind.node.JsonNodeFactory json() {
        return tools.jackson.databind.node.JsonNodeFactory.instance;
    }

    /** Replaces the set's rows and marks every run waiting for it done, all in one transaction, if the set is still ours. */
    private void write(Claimed run, List<Row> rows, int total, int checked, int matched, int preparing, int newer) {
        Duration reuse = preparing > 0 ? PREPARING_REUSE
                : ScreenUniverses.indexOf(run.universeKey()) != null ? INDEX_REUSE : WATCHLIST_REUSE;
        int notChecked = (int) rows.stream().filter(row -> !row.matched()).count();
        transactions.executeWithoutResult(status -> {
            int held = jdbc.update("""
                    update screen_result_sets set status = 'READY', lease_owner = null, lease_until = null, computed_at = current_timestamp,
                           member_count = ?, checked_count = ?, matched_count = ?, not_checked_count = ?, preparing_count = ?, newer_count = ?,
                           reusable_until = ?, keep_until = greatest(keep_until, current_timestamp + interval '7 days')
                    where cache_key = ? and lease_owner = ? and status = 'COMPUTING'
                    """, total, checked, matched, notChecked, preparing, newer, Timestamp.from(Instant.now().plus(reuse)),
                    run.cacheKey(), owner);
            if (held == 0) throw new Cancelled();
            jdbc.update("delete from screen_result_rows where cache_key = ?", run.cacheKey());
            jdbc.batchUpdate("""
                    insert into screen_result_rows (cache_key, stock_asset_id, symbol, matched, reason, change_percent, outlook_score,
                                                    latest_signal_at, conditions_met, row)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                    """, rows.stream().map(row -> new Object[]{run.cacheKey(), row.assetId(), row.symbol(), row.matched(), row.reason(),
                    row.changePercent() == null || !Double.isFinite(row.changePercent()) ? null : row.changePercent(), row.outlookScore(),
                    row.latestSignalAt(),
                    row.conditionsMet(), json.writeValueAsString(row.row())}).toList());
            jdbc.update("""
                    update screen_runs set status = 'DONE', finished_at = current_timestamp, progress_done = ?, progress_total = ?,
                           lease_owner = null, lease_until = null
                    where cache_key = ? and status in ('QUEUED', 'RUNNING')
                    """, total, total, run.cacheKey());
        });
    }

    /**
     * The run and those waiting with it fail; a set this run held goes back to its last complete results, if it has
     * any, so older runs can still read them, or is marked failed so the next run computes it.
     */
    private void fail(Claimed run, String message) {
        try {
            jdbc.update("""
                    update screen_result_sets set status = case when computed_at is null then 'FAILED' else 'READY' end,
                           reusable_until = least(reusable_until, current_timestamp), lease_owner = null, lease_until = null
                    where cache_key = ? and lease_owner = ? and status = 'COMPUTING'
                    """, run.cacheKey(), owner);
            jdbc.update("""
                    update screen_runs set status = 'FAILED', error = ?, finished_at = current_timestamp, lease_owner = null, lease_until = null
                    where cache_key = ? and status in ('QUEUED', 'RUNNING')
                    """, message, run.cacheKey());
        } catch (RuntimeException failure) {
            log.warn("Screen run {} could not be marked failed: {}", run.id(), failure.toString());
        }
    }
}
