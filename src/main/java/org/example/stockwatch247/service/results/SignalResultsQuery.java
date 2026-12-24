package org.example.stockwatch247.service.results;

import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.service.CandleCompletionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Reads one account's signals with how their stored trade plans ended (docs/signal-results-plan.md). Read-only: nothing
 * is recalculated, and signals in every state are returned so the report can say what it leaves out.
 */
@Service
public class SignalResultsQuery {
    /** The index results are compared with, and its name. */
    static final String MARKET = "^GSPC";
    public static final String MARKET_NAME = "S&P 500";

    private static final String OWNED = """
             from alert_events e join alert_rules r on r.id = e.alert_rule_id join stock_assets a on a.id = r.stock_asset_id
            """;

    /**
     * A candlestick or harmonic alert is one row. An Elliott count gives one row per stage plan that was entered and
     * ended, was replaced while it ran, or is the stage's latest; and one for a stage it reached without getting a
     * plan. {@code last_candle} is the last candle of the time limit, from the stock's own candles.
     */
    private static final String SIGNALS = """
            select s.*, case when s.ended is not null then (
                    select c.timestamp from candles c
                    where c.symbol = s.symbol and c.timestamp >= s.started
                      and c.time_interval = case s.interval when 'WEEKLY' then '1wk' when 'MONTHLY' then '1mo' else '1d' end
                    order by c.timestamp offset greatest(coalesce(s.horizon, 1), 1) - 1 limit 1) end last_candle
            from (
                select e.id, e.deleted_at is not null deleted, false copied, coalesce(r.pattern_family, 'CANDLESTICK') family, e.pattern,
                    0 revision, e.trade_signal side, a.id stock_id, a.ticker_symbol symbol, a.company_name company, r.interval,
                    e.trade_plan_version version, coalesce(e.trade_actionable, false) qualified,
                    case r.pattern_family when 'HARMONIC_FORMATION' then e.harmonic_stop_status else e.lifecycle_status end status,
                    e.harmonic_stop_resolution_reason reason,
                    e.trade_entry_price entry, e.stop_loss_price stop, e.profit_target_price target, e.trade_resolution_price exit,
                    coalesce(e.trade_entry_timestamp, e.signal_candle_timestamp) started,
                    case r.pattern_family when 'HARMONIC_FORMATION' then e.harmonic_stop_resolution_timestamp
                        else e.resolution_candle_timestamp end ended,
                    coalesce(e.trade_horizon_candles, e.confirmation_window_candles) horizon, cast(null as date) recorded
                """ + OWNED + """
                where r.user_id = ? and coalesce(r.pattern_family, 'CANDLESTICK') <> 'ELLIOTT_WAVE'
                union all
                select e.id, e.deleted_at is not null, e.deleted_at is not null and exists (
                        select 1 from alert_events f join alert_rules fr on fr.id = f.alert_rule_id
                        where fr.user_id = r.user_id and fr.stock_asset_id = r.stock_asset_id and fr.interval = r.interval
                          and fr.id <> r.id and f.elliott_development_key = e.elliott_development_key and f.id < e.id),
                    r.pattern_family, coalesce(p.elliott_stage, e.elliott_signal_stage,
                        case when e.pattern like '%CORRECTION' then 'CORRECTION_END' else 'WAVE_V_END' end),
                    coalesce(p.stage_revision, 0), coalesce(p.expected_move, e.trade_signal), a.id, a.ticker_symbol, a.company_name, r.interval,
                    p.plan_version, coalesce(p.actionable, false), p.status, null,
                    p.entry_price, p.stop_loss_price, p.target_trigger_price, p.resolution_fill_price,
                    coalesce(p.entry_timestamp, e.signal_candle_timestamp), p.resolution_timestamp, p.horizon_candles,
                    cast(p.created_at as date)
                """ + OWNED + """
                left join lateral (
                    select v.* from (
                        select w.*, w.stage_revision = max(w.stage_revision) over (partition by w.elliott_stage) latest
                        from elliott_stage_trade_plans w where w.alert_event_id = e.id) v
                    where v.latest or v.status in ('TARGET_REACHED', 'STOPPED', 'STRUCTURE_INVALIDATED', 'TIME_STOPPED', 'STAGE_COMPLETED')
                       or v.status = 'REVISED' and v.fill_status = 'FILLED'
                    union all
                    -- The stage the count is in now, when it got no plan: one row without prices.
                    select n.*, true from (values (1)) one(x)
                    left join elliott_stage_trade_plans n on false
                    where not exists (select 1 from elliott_stage_trade_plans w where w.alert_event_id = e.id
                        and (e.elliott_signal_stage is null or w.elliott_stage = e.elliott_signal_stage))) p on true
                where r.user_id = ? and r.pattern_family = 'ELLIOTT_WAVE') s
            """;

    private final JdbcTemplate jdbc;
    private final CandleCompletionService completion;

    public SignalResultsQuery(JdbcTemplate jdbc, CandleCompletionService completion) {
        this.jdbc = jdbc;
        this.completion = completion;
    }

    /** Every signal the account ever received, oldest first, each counted or with the reason it is not. */
    @Transactional(readOnly = true)
    public List<SignalResult> signals(long userId) {
        List<SignalResultsPolicy.Stored> stored = stored(userId);
        return judge(stored, market(stored));
    }

    /**
     * How earlier signals of the same pattern did, for a signal that is still open.
     *
     * @param key       the pattern's row on the results page
     * @param qualified the open signal is a trade within the risk limits, and so are the ones counted here
     */
    public record Past(String key, boolean qualified, SignalTally tally) {
    }

    /**
     * Qualified trades are compared with qualified trades and projections with projections: a projection reaches its
     * target more often, for a smaller gain. Null when the signal has ended or has no plan, and under
     * {@link SignalTally#MINIMUM} finished signals; there is no fallback to a wider group.
     */
    @Transactional(readOnly = true)
    public Past past(long userId, long signalId) {
        List<SignalResultsPolicy.Stored> stored = stored(userId);
        if (stored.stream().noneMatch(signal -> signal.id() == signalId && signal.version() != null)) return null;
        List<SignalResult> signals = judge(stored, new MarketCandles(new TreeMap<>()));
        // Of an Elliott count, the stage it is in now is its latest open plan.
        SignalResult open = signals.stream().filter(signal -> signal.id() == signalId && signal.group() == SignalResultGroup.OPEN)
                .max(Comparator.comparingLong(SignalResult::start)).orElse(null);
        if (open == null) return null;
        SignalTally tally = SignalTally.of(SignalResultsReport.listed(signals,
                SignalResultsFilter.NONE.withPattern(open.key()).withQualified(open.qualified())));
        return tally.enough() ? new Past(open.key(), open.qualified(), tally) : null;
    }

    private List<SignalResultsPolicy.Stored> stored(long userId) {
        // PostgreSQL would compile this query for longer (about 100 ms) than it runs (about 15 ms).
        jdbc.execute("set local jit = off");
        return jdbc.query(SIGNALS, (row, index) -> stored(row), userId, userId);
    }

    private List<SignalResult> judge(List<SignalResultsPolicy.Stored> stored, MarketCandles market) {
        return SignalResultsPolicy.judge(stored, market, MARKET,
                interval -> completion.firstIncompleteCandleTimestamp(TimeInterval.valueOf(interval)));
    }

    private static SignalResultsPolicy.Stored stored(ResultSet row) throws SQLException {
        SignalFamily family = switch (row.getString("family")) {
            case "HARMONIC_FORMATION" -> SignalFamily.HARMONIC;
            case "ELLIOTT_WAVE" -> SignalFamily.ELLIOTT;
            default -> SignalFamily.CANDLESTICK;
        };
        String pattern = row.getString("pattern");
        if (family == SignalFamily.HARMONIC) pattern = pattern.replaceFirst("^HARMONIC_", "");
        return new SignalResultsPolicy.Stored(row.getLong("id"), row.getBoolean("deleted"), row.getBoolean("copied"), family, pattern,
                row.getInt("revision"), !"SELL".equals(row.getString("side")), row.getLong("stock_id"), row.getString("symbol"),
                row.getString("company"), row.getString("interval"), row.getString("version"), row.getBoolean("qualified"),
                row.getString("status"), row.getString("reason"), price(row, "entry"), price(row, "stop"), price(row, "target"),
                price(row, "exit"), row.getLong("started"), timestamp(row, "ended"), timestamp(row, "last_candle"),
                row.getObject("recorded", LocalDate.class));
    }

    /** The index's daily candles since the first entry of a plan the report can count: one short range read. */
    private MarketCandles market(List<SignalResultsPolicy.Stored> stored) {
        NavigableMap<LocalDate, MarketCandles.Bar> days = new TreeMap<>();
        stored.stream().filter(signal -> signal.end() != null && signal.version() != null
                        && SignalResultsPolicy.COMPARABLE_VERSIONS.contains(signal.version()))
                .mapToLong(SignalResultsPolicy.Stored::start).min().ifPresent(first ->
                        // A few days earlier, so an entry on an American holiday is not taken for missing data.
                        jdbc.query("""
                                select timestamp, open_price, close_price from candles
                                where symbol = ? and time_interval = '1d' and timestamp >= ?
                                """, row -> {
                            days.put(SignalResult.date(row.getLong(1)), new MarketCandles.Bar(row.getDouble(2), row.getDouble(3)));
                        }, MARKET, first - 7 * 86_400L));
        return new MarketCandles(days);
    }

    private static Double price(ResultSet row, String column) throws SQLException {
        double value = row.getDouble(column);
        return row.wasNull() ? null : value;
    }

    private static Long timestamp(ResultSet row, String column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }
}
