# Signal results page

**Status:** planned 2026-12-23, corrected the same day after an independent review against the code and the local data
([What the review changed](#what-the-review-changed)), built 2026-12-24.

## The idea in one paragraph

Every technical signal gets a trade plan (entry, stop, target, time limit) and StockWatch already records how each plan
ended. Nothing adds those endings up. This page does: `/signals/results`, **Signal results**, is a report card of the
account's past signals by pattern: how many reached their target, how many were stopped out, how many ran out of time,
and what the average result was. It reads what is already stored. It does not re-run any rule, does not rank patterns
and does not advise.

What the user agreed to from a mock-up: the title, buttons for the pattern family (All, Candlestick, Elliott Wave,
Harmonic), four summary cards, one row per pattern with a stacked bar, a note on rows under 30 signals, patterns under 10
left out with a line saying how many, filters for interval, buy or sell and dates, a list of the signals behind each row,
the same kind of table for custom alerts, and possibly one line on a new signal.

## Whose signals

An account sees **its own signals only**. Trade plans depend on the account's own settings (stop mode, required
reward/risk) and every other page is per account.

## What one signal is

| Family | One signal is | Side | Its row in the table |
| --- | --- | --- | --- |
| Candlestick | one `alert_events` row | `trade_signal` | the candle pattern (`CandlePattern`) |
| Harmonic | one `alert_events` row | `trade_signal` | the formation, bullish and bearish together |
| Elliott Wave | one **entered plan** of one stage (`elliott_stage_trade_plans`) | the plan's `expected_move` | the stage: Wave II, III, IV, V or correction end, bullish and bearish together |

An Elliott event is one wave count that moves from stage to stage, and its plan is revised when the count changes. The
event's own `trade_signal` is only the *current* stage's direction, so it must not be used for an earlier stage. Per
(event, stage) these plan revisions are signals:

- every revision that was entered and ended by its own rules. A revision that hit its stop stays a result even when the
  count was then revised and a new plan followed;
- every revision that was entered and then replaced while running (`REVISED`); it is left out below, but disclosed;
- the latest revision, whatever its state;
- a stage the event has now reached but that got no plan (no valid target).

A revision replaced *before* its entry candle opened, when it is not the latest, was never a trade and never a signal.

## Which signals are counted

A signal is counted when all of these hold. Every signal that is not counted is in exactly one group, tested in this order.
The page shows each group's size under **What is counted**:

| # | Group | Test |
| --- | --- | --- |
| 1 | Deleted | `deleted_at` is set, except copies that migration V102 removed (a deleted Elliott event with an earlier event of the same `elliott_development_key`), which are group 5. The page also says how many deleted signals had finished and their average, so deleting bad signals cannot quietly improve the figures |
| 2 | Without a trade plan | no plan version: no valid stop and target existed, or the signal is from before plans. A pattern still waiting for its confirming candle has no plan yet and is *still open* |
| 3 | Older rules | the plan version is not one of the comparable versions below |
| 4 | Not entered | rejected before its entry; or the entry candle opened beyond the stop or target; or the Elliott count changed first |
| 5 | Same trade twice | the same stock, interval, pattern (or stage), side and entry candle as a signal received earlier. The first one received is kept, chosen **before** looking at how either ended, so an outcome never decides and a counted result never changes later |
| 6 | Count changed while running | an Elliott plan with status `REVISED`: entered, then replaced because the count was redrawn. Neither its stop, target nor time limit was reached, so it is no fair result either way. Shown with its average |
| 7 | Still open | active, followed as a projection, or waiting for its entry |
| 8 | No usable prices | entry, stop, target or exit missing, or the entry is not strictly between stop and target |
| 9 | Ended before its time limit | see below |

**Quick endings wait.** A trade with a 20-candle limit can hit its target on day 2, while the slower trades from the same
week are still open. Counting it at once makes the figures look better than they are, because quick endings arrive first.
So a signal counts once its **time limit has passed**, whether or not it ended earlier: `trade_horizon_candles`
(`confirmation_window_candles` where that is empty; Elliott `horizon_candles`) candles of the stock's own interval, the
entry candle included, are complete. Then the fate of every signal of that age is known. Those that ended earlier are
announced next to the cards with a link that includes them (`early=1`); the page then says that quick endings are
over-represented.

**Comparable versions:** `CANDLE_RR_V5`, `ELLIOTT_FIB_RR_V4`, `HARMONIC_TRADE_V3`. These share one method: the trade is
entered at the *next* candle's open, a stop is filled at the stop price or at a worse opening gap, and when it cannot be told
whether the stop or the target came first, the stop did (weekly and monthly candlestick and Elliott trades are decided on daily
candles where those are stored). Older versions entered at the signal candle's own close, a price nobody could still trade,
and their results look better for it. They are never mixed in. The set is one constant
(`SignalResultsPolicy.COMPARABLE_VERSIONS`); a unit test fails when a policy's current version is not in it, so whoever
changes a plan's rules has to decide whether old and new results can be added together.

**Projections.** A plan that breaks its risk limits (usually too little reward for its risk) is announced as *projection
only* but followed with the same rules. Qualified trades and projections behave very differently: a projection's target is
often close, so it is reached more often for a smaller gain. So:

- the page counts both by default, as the archive does, and shows **qualified trades and projections side by side** directly
  under the cards, always;
- each row says how many of its signals were qualified;
- a filter shows qualified trades only or projections only.

## The numbers

For one counted signal, with σ = +1 for a buy and −1 for a sell:

- **entry** = the plan's own entry price, the open of its entry candle (`trade_entry_price`; Elliott `entry_price`).
- **exit** = the *modelled* exit price, never the exit candle's close by mistake: `trade_resolution_price`; Elliott
  `resolution_fill_price`. For a harmonic trade sold in halves it is the average of both exits. For a trade closed by its time
  limit it is that candle's close.
- **result** = σ × (exit − entry) / entry × 100, before costs.

How it ended:

| Shown as | Candlestick (`lifecycle_status`) | Harmonic (`harmonic_stop_status`) | Elliott (`status`) |
| --- | --- | --- | --- |
| Reached target | `CONFIRMED` | `TARGET_REACHED`; `TIME_STOPPED` whose `harmonic_stop_resolution_reason` starts with "First target reached" | `TARGET_REACHED` |
| Stopped out | `INVALIDATED` | `STOPPED` | `STOPPED`, `STRUCTURE_INVALIDATED` |
| Ran out of time | `EXPIRED` | other `TIME_STOPPED` | `TIME_STOPPED`, `STAGE_COMPLETED` (the next wave ended first, so the trade was closed) |

A harmonic trade sells half at its first target. If the other half then returns to breakeven or runs to the time limit, the
trade still counts as *reached target*, with the averaged, smaller result.

For a group of counted signals:

- **Finished signals** n = target + stopped + time.
- **Reached target %**, **stopped out %** = share of n, rounded to a whole percent. The remainder ran out of time.
- **Average result** = the plain mean, one decimal; the **median** stands next to it, because one stock with large moves can
  pull the mean, and because the archive's headline is a median.
- **S&P 500, same days and direction** = the mean of σ × (index close − index open) / index open over the same signals: the
  index's *daily* open on the first trading day on or after the entry candle's date, to its *daily* close on the last trading day
  inside the exit candle (that day, week or month). Daily candles serve every interval because only those are refreshed
  every night. This keeps the market's own move from looking like a pattern's skill: a sell signal in a falling market is
  compared with selling the index. It is only approximate, since a stop can be hit in the middle of the day or week while the
  index is measured to the end, so the page says "to the end of the exit candle" and never says better or worse. Signals on
  the index itself, and signals the stored index does not reach, are left out of it, and the page says how many it covers.
  *Holding the same stock* over the same days was rejected as a comparison: for a buy it is almost the trade itself.
- **Period and stocks**: first and last entry date, number of different stocks.

Small samples:

- under 10 finished signals (after filters) the cards show counts, no percentages and no average;
- a pattern under 10 has no row; a line names those patterns with their counts, each linking to its signals. They are
  still part of the cards, and the line says so;
- a row under 30 says **Few signals, early result**;
- rows are ordered by number of signals, never by result, and there is no "best pattern". With a dozen patterns the
  best-looking one is mostly luck, and the page says so. It also says that signals on the same stock overlap in time, so
  they are not independent.

## Filters

All are GET parameters of `/signals/results`; unknown values mean the default.

| Parameter | Values | Default |
| --- | --- | --- |
| `family` | `candlestick`, `elliott`, `harmonic` | all |
| `interval` | `daily`, `weekly`, `monthly` | all |
| `side` | `buy`, `sell` | both |
| `plan` | `qualified`, `projection` | both |
| `from`, `to` | ISO dates, inclusive | open |
| `early` | `1`: also count signals that ended before their time limit passed | off |
| `pattern` | a row's key, e.g. `candlestick.BULLISH_ENGULFING`, `elliott.WAVE_III_END`, `harmonic.AB_CD` | none: the report |
| `page` | page of the signal list | 0 |

The dates filter on the **entry date** (without an entry, the signal candle's date): the day the trade began, known without
hindsight.

With `pattern`, the page shows that pattern's figures and the signals behind them, newest entry first, 50 a page: stock,
buy or sell, interval, entry and exit date, qualified or projection, how it ended, result; each links to
`/alerts/signals/{id}` with `returnTo` leading back (the signal page's `returnTo` rule has to allow `/signals/results`). The
list holds exactly the counted signals, so it always adds up to the row that was clicked.

There is no JSON endpoint: nothing on the page needs one. The page address with its parameters is the interface.

## What the page discloses

Under **What is counted**: every group above with its size for the current filters; the average of deleted finished signals and of
counts that changed while running; and how many Elliott signals were recorded only after their result was already in the stored
candles, because the app was off (`created_at` after the exit candle). Those follow the same rules and use only candles
up to the signal, but nobody could have traded them. For the other families this cannot be told afterwards.

## Custom alerts

A second table, **Your custom alerts**, below the patterns (on *All* only). The interval, side, plan and date filters apply; a
date is the trigger candle's. An alert without a plan has no side and no qualified trades, so a side or plan filter hides it.
Overlapping trades are left out before the filters, so a filter never brings one back. One row per alert with a result, most
results first:

- **With a trade plan**: the same bar, average and median (`return_percent`, before costs, like the rest of this page). The
  choice of trades follows the alert's own page: the alert's current plan and follow-up window, triggers after the alert was
  saved, not deleted, and for qualified trades one position per stock at a time. Projections are counted beside them, outside
  that rule. So the numbers of qualified trades agree with the alert's page, which shows their mean in R after costs instead.
  Replayed trades are counted and marked. A plan without a target has no target segment and says "no target".
- **Without a plan**: no target, stop or side exists, so the row says how often the price was higher and lower after the
  alert's N candles and shows the median and average change, from the same triggers as the alert's own page. No colour for
  good or bad.

Rows link to `/custom-alerts/{id}`. Trades count as soon as they end, as on the alert's page: they do not wait for their time
limit like signals do. Alerts without a result are only counted in a line below the table. Rows under 10 stay, because the alerts are the user's own, but show counts and "Too few
for an average". Deleting an alert deletes its triggers and results, so deleted alerts cannot be shown; the page says so.
Chart alerts, outlook changes, insider and Congress alerts have no measured result and are not included.

## One line on a new signal

On `/alerts/signals/{id}`, only while the signal is still open, for example (invented numbers): "Past projections of this
pattern: 24 finished, 50% reached the target, average +0.4%", linking to the pattern's page with the same filter. It compares
like with like only: a qualified signal with qualified past signals, a projection with projections. Under 10 in that group there
is **no line**; there is no fallback to all signals, because that would show projections' hit rate to somebody deciding on a real
trade. From 10 to 29 it adds "few signals". A signal received twice gets no line.

## Look and feel

Server-rendered with the archive's own parts (`ca-*`, `sa-*`): breadcrumb, header with a **How this is counted** toggle, a
segmented family filter, four `ca-kpi` cards, one table, no chart library. The stacked bar is a small
inline SVG whose `rect` widths are plain attributes, because the CSP forbids `style` attributes; the counts stand next to it
as text, and colours come from the tokens and never carry the meaning alone. No animation, blur or shadow stack, so it is cheap on weak GPUs. The filters
are a plain GET form with a button, submitted on change by a small script when scripts run. On phones the table becomes
stacked rows. Every string is in both `messages.properties` and `messages_pl.properties`. The page is reached from the
archive's header (**Signal results**) and belongs to the sidebar's *Technical signals* section. When every pattern is under 10
(likely with *Qualified only* at first), the table gives way to one sentence and the line of small patterns.

The assistant gets its own page file, `assistant/pages/signal-results.md`, which only costs characters on this page. The
shared site map gains the page only if the largest prompt stays under its 65,000 cap, by shortening an existing line.

## Code

- `service/results/SignalResult` (record): one signal in any state, with the fields above.
- `service/results/SignalResultsQuery`: one read-only SQL statement per request, scoped by account id, giving one row per
  signal in every state, plus one statement for the index's daily candles.
- `service/results/SignalResultsPolicy`: pure rules: which group a signal is in, buckets, result, duplicates.
- `service/results/SignalResultsReport`, `SignalTally`: pure adding up: cards, split, rows, left-out patterns and groups.
- `service/results/CustomAlertResults`: the custom alerts' rows. Which trades overlap is one rule, shared with the alert's own page
  (`CustomAlertTradePlans.Positions`).
- `controller/SignalResultsController`, `SignalResultsView`: filters, addresses, names and formats.

**No cache and no new table.** The account's signals number in the hundreds and one page view reads them once through
existing indexes. Gate: under 50 ms in the database for the largest account, measured before the PR; if it
ever grows past that, a nightly table is the next step, not part of this work.

**Backtester later.** `SignalResultsReport` takes a list of `SignalResult`s and does not know where they came from, so a
backtester could feed it its own. Nothing else is prepared for it.

## Known differences

- The archive shows a revised Elliott plan from its **first** entry to its **last** exit. This page uses each plan's own entry
  and exit, one consistent trade. For revised plans the two percentages can differ. Changing the archive is outside this work.
- Results are modelled on completed candles before costs, tax and dividends.

## Tests

- `SignalResultsPolicyTest`, `SignalResultsReportTest`: every group and its order, buckets, buys and sells, duplicates chosen
  before their outcome, time limits passed and not, shares that add up, mean and median, 9/10/29/30 boundaries, index
  comparison with holidays, weeks, months and a series that ends too early, qualified and projection split.
- `SignalResultsVersionTest`: the comparable versions contain the policies' current ones, and the harmonic "First target
  reached" text is the one `HarmonicStopPlanService` writes.
- `SignalResultsQueryIntegrationTest` (isolated schema, invented tickers): several entered revisions of one stage, stages with
  opposite sides, a stage without a plan, deleted signals and V102 copies, both rule versions, harmonic halves, another
  account's signals never appear, figures equal the archive's for unrevised signals.
- `CustomAlertResultsIntegrationTest`: the same trades as the alert's own page, filters, alerts without a plan, other accounts.
- `SignalResultsPageIntegrationTest`: filters, links, empty state, both languages, no message key left unresolved.
- Browser check in light, dark and phone widths, English and Polish, then a design critique.

## Pull requests

1. **Rules and numbers:** this plan, query, policy, report, tests. No visible change.
2. **The page:** controller, template, styles, both languages, link from the archive, `returnTo`, assistant page file.
3. **Custom alerts and the new-signal line.**

Each is based on the previous one and merged by the user in that order.

## What the review changed

One reviewer who had not written the plan recomputed the figures and checked eleven signals by hand (all correct).

| Finding | Change |
| --- | --- |
| "Latest revision only" dropped finished Elliott trades, mostly stopped ones, because a new plan can follow a finished one | every entered revision counts; replaced ones are disclosed as a group |
| The new-signal line fell back to all signals, showing projections' hit rate to qualified trades | no fallback, no line under 10 |
| The Elliott side was not named, and the event's own column is wrong for earlier stages | `expected_move` of the plan |
| Quick endings are over-represented, clearly so for weekly signals | a signal counts once its time limit has passed |
| The index comparison used weekly and monthly index candles that may be half-formed | daily index candles, qualified and projections compared separately, no verdict wording |
| The mean depended on one volatile stock and disagreed in sign with the archive's median | median shown next to the mean |
| "Deleted by you" included copies a migration removed; "Older rules" included signals that never had a plan | separate groups |
| Duplicates were chosen after looking at their state | chosen before |
| The custom alert table claimed to match the alert page but measured something else | wording and rules corrected |

Not taken over: keeping the time-limit figure as a second line beside an uncorrected headline. One honest headline with a
link to the wider set is easier to read.

## Out of scope

Bar replay, a public page, pricing tiers, the screener's nightly job, a backtester, and changing any trade rule or stored
result.
