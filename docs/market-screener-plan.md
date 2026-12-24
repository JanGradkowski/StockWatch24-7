# Market screener: plan

Status: built and merged (#113, #115–#128, #130, #132; 2026-12-19) and on for every signed-in account since 2026-12-20.
Index screens wait for the paid Twelve Data plan (§2.8). Planned after two full review rounds and a targeted third;
base `main` at e708dcc (2026-12-15).

A signed-in user picks a **universe** (one of their watchlists, later a US index) and a **filter** (a preset, a quick
filter, or a screenable custom alert rule). They see the stocks that match on the close of one named trading day. At
most 100 matches are listed, in the order chosen when the screen starts. From there they open a stock, make a watchlist
of the listed matches, or turn the screen into a custom alert.

---

## §A User decisions

| # | Decision |
|---|---|
| 1 | Universes: own watchlists first (no credits); then S&P 500 + Nasdaq-100 + Dow together (518 distinct stocks) in the index PR |
| 2 | Quotas: 30 freshly computed + 200 in all per account per UTC day, 10 a minute, one active screen per account; revisit after the benchmark and two weeks of logs |
| 3 | Presets = alert template gallery: one shared server-side catalog with a `screenable` flag, read by the builder and the screener |
| 4 | Twelve Data today is the **free** Basic plan (8 credits/min, 800/day; not for commercial use). Paid plan at launch, business plan if users come. The nightly index refresh ships behind its own switch, off. **Since 2026-12-20:** no paid plan is needed: Yahoo Finance is the night's fallback for what the credits can't cover, so all three indexes run on the free plan (§2.4) |
| 5 | All signed-in accounts may use the screener (same accepted risk as the rest of the app). Results only for the account that ran them; nothing public; no allowlist |
| 6 | ~~Yahoo rows are skipped~~ **Changed 2026-12-20** (private client, not a commercial launch): Yahoo rows count as fallback data. Each candle's source is still recorded; screens of indexes and watchlists read every row and check the stock, and a match with Yahoo rows among those read is tagged "Fallback data". The night still re-downloads from Twelve Data to replace them (a whole window at most monthly). Legacy rows of unknown source are read as they are |
| 7 | Match cap 100: at most 100 matches listed (two pages of 50); the rest counted ("214 more: narrow the rule") |
| 8 | Screened watchlists get a nightly refresh on the paid plan: members of lists screened in the last 7 days, within a capped share, own switch (off on the free plan), never touching the alert checks' reserve. Patterns for fresh members are prepared without credits either way. **Since 2026-12-20** the Yahoo Finance fallback covers them on the free plan too |
| 9 | Elliott hourly candles follow the Yahoo rule too. **Since 2026-12-20:** Yahoo hourly rows behind the count are fallback data like any other (the match is tagged), not "not checked" |

Engineering default (not asked): the sort is fixed when a run starts. Clicking another column re-sorts the same result
set through `POST /api/screens/runs/{id}/sort`: a new run on the same set that never recomputes (counts toward the 200,
not the 30). The 100 cap is a soft limit (§9.2).

## §B What the reviews changed

Round 1 (R1–R24):

| Id | Verdict | Now in |
|---|---|---|
| R1 fresh test, holidays | Accepted; FRESH wording completed by N8 | §1.7, §2.3, §2.6 |
| R2 store reads recompute | Accepted; key match completed by N1 | §1.3, §3.6 |
| R3 budget pushes checks onto Yahoo | Accepted; reserve from measured use (N11) | §2.4 |
| R4 shared 4-thread pool | Accepted; nightly job completed by N10 | §1.9 |
| R5 unevaluable conditions | Accepted | §1.4 |
| R6 one data day per run | Accepted | §1.7, §4 |
| R7 DB and CPU cost | Accepted; row counts per N1 | §1.3, §3 |
| R8 Yahoo rows | Accepted, in P0; gaps closed by N5–N7 | §2.5 |
| R9 PR B data sources and size | Accepted | §6.5, §7, §12 |
| R10 UTC start | Accepted | §2.3, §6.7 |
| R11 quota bypass by cancelling | Accepted | §9.4 |
| R12 screen → alert | Changed: the builder does handle `?symbol=` and `?watchlistId=` | §8 |
| R13 result size, cache key | Accepted with changes (build time; split hook); completed by N4, N13 | §1.8, §4 |
| R14 US stocks read as outside the US | Accepted | §2.6 |
| R15 multi-instance races | Accepted | §1.9 |
| R16 rate limits, preview bucket | Accepted; preview bucket in B1 | §9.3 |
| R17 release gate, licence | Changed by decision 5; email needs a licence decision | §9.8, Still open |
| R18 dead tickers | Accepted | §2.6 |
| R19 numbers | Accepted | §3.1 |
| R20 weekly candles | Accepted; source rule per N7 | §1.4, §2.5 |
| R21 `^GSPC` | Accepted; source rule per N7 | §1.6, Still open |
| R22 start where accepted | Accepted | §1.9 |
| R23 i18n | Accepted | §10 |
| R24 account export | Accepted | §7, §12 |

Round 2 (N1–N15):

| Id | Finding | Now in |
|---|---|---|
| N1 | Harmonic and Elliott keys cover 1,199 candles: load 1,199, shared key code, source rule over 1,199, 1,200-bar re-download, hit-count test | §1.3, §2.5, §3.6, §11 |
| N2 | Watchlist members are mostly stale or unprepared: measure first, SCREENED preparation, data-age line, decision 8 refresh | §2.11, §6.4, §12 |
| N3 | V112 not instant: lock timeout, CHECK `not valid` | §4 |
| N4 | Rows deleted while runs show them: `reusable_until` vs `keep_until` | §1.8, §4 |
| N5 | Yahoo fallbacks overwrite Twelve Data rows: no downgrade, interactive limits, measurement, generation trigger | §2.5, §2.8, §13 |
| N6 | Re-download loop: `SOURCE_PERSISTENT`, monthly retry | §2.5, §2.6 |
| N7 | Source rule gaps: weekly rows, benchmark rows, Elliott hourly rows (decision 9) | §1.4, §2.5 |
| N8 | FRESH against `asOfCutoff(dataDay)`; watchlist day by half of US members | §1.7 |
| N9 | Sort fixed per run; cap is a soft limit | §5, §9.2, §9.5 |
| N10 | Nightly job: no sleeping in slices, CPU off dispatcher threads, skip leased keys | §1.9, §11 |
| N11 | Reserve from measured daily use; override property | §2.4, §4 |
| N12 | Builder `from=screen` details | §8 |
| N13 | Start-time fallback for the build key; weekly splits | §1.8 |
| N14 | Hide outlook until a READY index day exists | §6.5, §6.6 |
| N15 | Cancel releases a COMPUTING set; reuse checks validity | §1.8, §1.9 |

Round 3, targeted (T1, T2 and notes):

| Id | Finding | Now in |
|---|---|---|
| T1 | Watchlist pattern screens skipped the up-to-date members and re-queued them in a loop: pattern rules pick the newest session as `dataDay`; SCREENED work is queued only for members on `dataDay`; members ahead are "Has newer data than this screen's day" | §1.7, §2.6, §2.11, §11 |
| T2 | A sort click after the reuse window recomputed the screen and used a computed run: re-sort endpoint on the same set, `screen-read` bucket, 200 only | §5, §6.6, §9.3, §9.4, §11 |
| Note | Screens build both candle lists the way checks do (series drops rows with a null close, pattern input does not), not only their fingerprints | §1.3 |
| Note | On the free plan the measured reserve comes out at about the daily limit, so the Dow subset needs `screener.refresh.reserve` | §2.7 |
| Note | Decision 8's 300-stock cap gets a per-account sub-cap (100), ranked by how many accounts screen each stock | §2.11 |

---

## 1. Architecture

### 1.1 Two layers

```
Layer A  "prepared day"  (index PR; nightly; shared; only when a refresh switch is on)
  probe 3 members -> trading day D; nothing new (holiday, late provider) -> stop, retry at 05:00 UTC
  headroom guard -> requests allowed tonight
  index members, then members of lists screened in the last 7 days (decision 8), in short slices:
    refresh daily candles, Twelve Data only (1,200-bar re-download if the window fails the source rule)
    factory pattern snapshots on the analysis pool -> existing shared analysis store
    factory outlook, close, change, volume -> screen_member_facts (day D)
  close the day: READY or PARTIAL

Layer B  "screen run"  (per request; own executor; cached)
  pick dataDay; resolve members and status
  result set for (rule, universe, dataDay, build): reusable -> reuse; COMPUTING -> wait; none -> compute:
    1,199 stored completed candles per member up to dataDay (batched JDBC)
    indicators and divergences in memory; patterns read-only from the store; outlook from facts
    CustomAlertEvaluator.evaluate(definition, facts, lastIndex); unevaluable -> not checked
    fresh but unprepared -> queue SCREENED snapshot (CPU only)
  write matched and not-checked rows; the browser polls GET /api/screens/runs/{id}
```

### 1.2 Background run with polling

A synchronous request would hold a thread for 10–30 s (estimate, §3), die on restart and show no progress. Server-sent
events would work under `connect-src 'self'` (`CspNonceFilter.java:35`) but pin a connection per tab. Runs are database
rows, so any instance answers a poll, as for watchlist imports (`watchlists.js:1018–1037`). A cached result comes back
with the POST.

### 1.3 Reuse of custom alert evaluation

| Piece | Use in screens | Change |
|---|---|---|
| `CustomAlertDefinition.parse` (`CustomAlertDefinition.java:337`), limits (36–39) | Parsing, limits | None |
| `CustomAlertEvaluator.evaluate` (`CustomAlertEvaluator.java:107`), as the preview does at the latest candle (`CustomAlertPreview.java:153–155`) | Match at the last candle up to `dataDay` | None |
| Candles | `ScreenCandleLoader`: 50 symbols per JDBC query, `requiredElliottInputCandles(1000, DAILY)` = **1,199** completed rows per member before `asOfCutoff(DAILY, dataDay)`, with `source`, as detached `Candle` objects. The newest 1,000 are `series`; all 1,199 are `patternInput` | The checks load the pattern input this way (`CustomAlertFactsLoader.java:274–284`): 1,000 + the Elliott profile's warm-up (SMA 200) − 1 (`TechnicalIndicatorEnrichmentService.java:67–76`, `TechnicalIndicatorProfile.java:122–145`). Harmonic and Elliott keys fingerprint all 1,199; candlestick keys the 1,000 (N1) |
| Store keys | A read-only screen mode of `CustomAlertFactsLoader.StockData` (built in A instead of a separate `SharedStoreKeys` class): screens go through the same `shared()` key code as checks, and read with `find` where checks call `getOrCompute` | One copy of the key code, so the two cannot drift. It builds both candle lists, not only their fingerprints: `load()` drops rows with a null or non-finite close from `series` (193–194) while `patternInput()` keeps them (274–284), so one bad row would otherwise make every key miss |
| Indicators | `ChartTechnicalIndicatorService.calculateForScan(symbol, candles, configs)` on the loaded candles | Today `calculate` reloads the whole history per call (`ChartTechnicalIndicatorService.java:389–395`), runs `ProviderPolicy.REFRESH` (88–90) and uses small shared caches (50–53). The scan path has no repository call and no cache; comparison symbols take the `STORED_ONLY` branch (245–252) |
| Patterns | Read-only `HistoricalSignalCacheService.find(...)` returning `Optional` | `getOrCompute` runs the detector on a miss and can wait 6 minutes for a lease (`HistoricalSignalCacheService.java:81–150`). Screens use `evaluatesLatestOnly(true)` and never call `coverPatterns`, `rememberScans` or `refreshLowerDegree`. A miss or failure marks the family NOT_PREPARED; misses are logged per run |
| Outlook (from PR C) | `screen_member_facts` row whose candle is `dataDay`, built at night by `TechnicalOutlookService.factoryOutlook` on `AnalysisPreferencesService.factoryPreferences()` (`AnalysisPreferencesService.java:259`) | `get(null)` throws (39–42), so the factory path is new |

### 1.4 Which rule parts a screen can use

| Rule part | Screens | Note |
|---|---|---|
| VALUE (prices, indicators, crosses, highs within 500 candles) | Yes | Stored candles only |
| All-time price | No | The preview downloads monthly candles for it (`CustomAlertPreview.java:140–147`); rejected via `usesAllTimePrice()` (`CustomAlertDefinition.java:256`) |
| Weekly-timeframe indicator | Only if the newest stored `1wk` candle covers the week of `dataDay` (monthly likewise for its month); Yahoo rows among those read tag the match as fallback data | R20, N7; the night's stocks' weekly candles refreshed since 2026-12-19, monthly since 2026-12-20 (§ "Weekly refresh as built") |
| Comparison symbol | Yes; Yahoo rows among those read tag the match as fallback data | §2.5 |
| DIVERGENCE (RSI) | Yes | — |
| PATTERN candlestick, harmonic | Yes, factory settings, from the store | — |
| PATTERN Elliott | Yes, factory settings, from the store; Yahoo hourly rows behind the key (`CustomAlertFactsLoader.java:674–677`) tag the match as fallback data (decision 9, changed 2026-12-20) | The nightly snapshot reads stored hourly rows only; without any, the count validates on the daily series (`ElliottAlertInputs.java:55–91`) |
| OUTLOOK | From a READY index day (PR C) | Factory profile (§1.6) |
| INSIDER / CONGRESS | No | Filings exist only for subscribed stocks; rejected via `usesActivity()` (261) |
| Screen interval | Daily only | — |

The server rejects unsupported parts with a 400 naming the conditions; the client greys them out first.

**Unevaluable conditions (R5).** A NaN subject gives `passed=false, applicable=true` with `unavailable`
(`CustomAlertEvaluator.java:186`); a missing outlook does the same (720–727); `negate` turns both into passes but keeps
the flag (142). `ScreenEvaluator` marks a member NOT_CHECKED, whatever the match result, when any condition has
`unavailable`, an indicator reports an error, a family is NOT_PREPARED, or the member has fewer candles than the rule's
warm-up (largest operand period, × 3 for EMA and RSI; `lookbackCandles()` counts only window spans,
`CustomAlertDefinition.java:295`).

### 1.5 What is computed when

| Work | When | Shared | Stored in |
|---|---|---|---|
| Daily candles of index members and of screened lists' members | Nightly, paid plan, own switches | All users | `candles` |
| Factory pattern snapshots | Nightly for those members; checks and the store keep them for followed and viewed stocks; SCREENED requests for fresh members of screened lists | All users | `historical_signal_cache` |
| Factory outlook, close, change, volume | Nightly; two days kept | All users | `screen_member_facts` |
| Rule evaluation | Per run, unless a reusable set exists | By content key | `screen_result_sets`, `screen_result_rows` |
| "Followed", "in my lists" flags | When a page is read | Per user, never stored | — |

### 1.6 Settings: factory

Screens use factory detection settings (as the store's background snapshots do, `CustomAlertFactsLoader.java:324`) and
a factory outlook without personal signal votes (the personal outlook uses the user's profile and own signals,
`TechnicalOutlookService.java:180–186, 227, 240–247, 889–895`). The page says "Default settings". The outlook's
market-relative vote reads `^GSPC` (`MarketBenchmarks.java:20`) from stored candles. The screen outlook drops that vote,
and says so, when Twelve Data does not serve `^GSPC` on the plan in use (one call in PR C) **or** when the benchmark's
rows fail the source rule (N7).

### 1.7 One data day per run (R1, R6, N8)

| Universe | `dataDay` |
|---|---|
| Index, READY | The prepared day D (probe, §2.3) |
| Index, PREPARING | The last READY day. VALUE and DIVERGENCE rules run at that day. Pattern and outlook rules come only from that day's cached result sets; otherwise "Pattern and outlook screens for 14 Dec open later tonight" |
| Watchlist, rule with pattern conditions | The newest completed session among the list's US members (T1). Members behind it are STALE, which the data-age line explains. While an index day is PREPARING (paid plan, at night), pattern rules on watchlists behave as index pattern rules do: "open later tonight", unless a cached set exists |
| Watchlist, value-only rule | The latest READY index day if one exists; otherwise the newest date reached by at least half of the list's US members, leaving out NOT_US and MISSING members |

The data day is chosen once, at POST, from the rule and the universe, so every run still has exactly one `dataDay`.

- **FRESH**: the newest completed candle **before `asOfCutoff(DAILY, dataDay)`** is on `dataDay`. A member with newer
  data is still FRESH for `dataDay` for value rules; the page says "12 members have newer data; results use 11 Dec."
- Pattern snapshots exist only for a stock's newest window (one row per stock, family and settings, replaced by new
  candles: `V48` unique key, `V93`), so a member that is ahead of `dataDay` is NOT_PREPARED for pattern rules, with the
  reason "Has newer data than this screen's day", and is **not** queued for preparation (T1).
- `CandleFreshness.isStale` is not used: it tolerates one missed session (`CandleFreshness.java:29–31`) and is
  package-private (16). Daily timestamps from both providers are 00:00 UTC of the exchange date
  (`TwelveDataService.java:707–717`, `YahooFinanceService.java:882–892`).
- `dataDay` is in every response and in the page header.

### 1.8 Caching and expiry (R13, N4, N13, N15)

- **Key**: SHA-256 of the build key + detector versions (as the store keys use) + outlook `PROFILE_VERSION`
  (`AnalysisPreferencesService.java:23`) + interval + universe key + `dataDay` + canonical rule JSON (keys sorted, ids
  renumbered, names dropped). The sort is **not** in the key.
- **Build key**: build time from the Spring Boot `build-info` goal (added to `pom.xml`; the Boot plugin at `pom.xml:121`
  has none today). Without a `BuildProperties` bean (IDE runs, some tests) it falls back to the application start time.
- **Universe key**: `index:sp500`, or `watchlist:<id>:<hash of sorted member ids>`.
- **`reusable_until`**: decides whether a new POST may reuse a set. Index: until the next READY day, at most 48 h.
  Watchlist: 15 minutes. A set that queued SCREENED preparations: 2 minutes. A POST reuses a set only if `status =
  'READY'` and `reusable_until > now()`.
- **`keep_until`**: decides deletion. It moves to the newest referencing run + 7 days, so "Recent screens", `GET
  /runs/{id}` and "make a list from the stored rows" keep working. Cleanup deletes only sets past `keep_until`.
- **Splits**: when `CorporateActionService.apply` adjusts a `1d` series (`CorporateActionService.java:128–149`), the
  day's index sets stop being reusable; for a `1wk` series, sets whose rule has weekly conditions too.
  `CandleDataChangedEvent` has no revision flag (`CandleDataChangedEvent.java:4`), hence the hook in `apply`.

### 1.9 Concurrency (R4, R15, R22, N10, N15)

| Topic | Rule |
|---|---|
| Screen runs | Own executor, `screener.threads` (default 2 per instance), not the dispatcher's 4 shared threads (`BackgroundJobDispatcher.java:21–25`), which also send alert emails, chats and webhooks |
| Start | The instance that accepted the POST starts the run after commit; a claim every 5 s (`for update skip locked`, lease, as `SharedAnalysisStore.java:240–250`) picks up runs from crashed instances |
| Result set claim | Insert a `COMPUTING` row (`on conflict do nothing`) with a lease; other runs for the key wait; an expired lease can be taken over |
| Cancel | Cancelling the only run of a COMPUTING set stops the computation between batches, marks the set FAILED and clears its lease at once, so waiting runs move on |
| Nightly job slices | Dispatcher queue `universe-day`, 20-second slices, re-dispatched as `analysis-store` does (`SharedAnalysisStore.java:196–221`); pauses while checks run (`ElliottHistoryStore.java:195–200`) |
| No sleeping | A slice that must wait for the next provider minute returns and is re-dispatched after it; it never sleeps on a dispatcher thread |
| CPU off dispatcher threads | The slice only claims members and submits snapshot work to `AnalysisPool.submit` (`AnalysisPool.java:52`), at most `screener.refresh.lanes` (default 2) at a time; the checks are done by then |
| Leased keys | The job's snapshot uses a non-waiting variant of `getOrCompute`: when another holder leases the key (`historical_signal_cache_leases`), the member is skipped and retried later, instead of waiting up to 6 minutes |
| Day close | Any instance ends a slice with one conditional `update … set status='READY' where status='PREPARING' and not exists (pending members)`; the 05:00 UTC pass ends a still-PREPARING day as PARTIAL |

### 1.10 Classes

New package `org.example.stockwatch247.service.screener`: `ScreenUniverses` (system universes from
`WatchlistIndexCatalog`, own watchlists, batched US check), `ScreenRules`, `ScreenCandleLoader`, `ScreenDataDay`,
`ScreenEvaluator`, `ScreenRunService`, `ScreenRunExecutor`, `PreparedDayJob`, `SavedScreenService`,
`ScreenerController`, `ScreenApiController`.

| Changed | Change | PR |
|---|---|---|
| `Candle`, `CandleBatchStore`, `MarketDataService.persistChangedCandles` | Source column; Yahoo never downgrades Twelve Data | P0 |
| `MarketDataProviderRequestBudget` | Daily usage history | P0 |
| `CustomAlertFactsLoader` | Read-only screen mode (`forScreen`, `ScreenReads`); one `ruleSeries` for checks and screens | A |
| `HistoricalSignalCacheService` | Read-only `find`; non-waiting compute variant (C) | A, C |
| `ChartTechnicalIndicatorService` | `calculateForScan` | A |
| `custom-alert-text.js`, builder, `home.html`, assistant reference | Shared example catalog | Cat |
| `SharedAnalysisStore` | SCREENED priority, trim exemption, own CPU budget | B1 |
| `RateLimitFilter` | Screen buckets, preview bucket | B1 |
| `UserViewModelAdvice.navigationSection` (79–95), `fragments/app-sidebar.html` | Nav entry | B2 |
| `custom-alert-builder.js` | Screen draft (`?from=screen`) | E |
| `AccountDataExportService` | Saved screens in the export | D |
| `TechnicalOutlookService`, `SharedAnalysisStore` (public `snapshotNow`), budget `screener()` scope, `MarketDataService` (Twelve-Data-only sync), `BackgroundJobDispatcher` (`universe-day`), `CorporateActionService` (hook) | Prepared day | C |

---

## 2. Candles

### 2.1 Source and cost

Twelve Data `/time_series`, one symbol per request (`TwelveDataService.java:111–158`), budget reserved per call (402).
One credit per symbol whatever the `outputsize` (up to 5,000 bars); batches cost the sum of their symbols, so they save
round trips, not credits.

### 2.2 Plans

| Plan (Twelve Data pricing, Dec 2026) | Limits | 518 refreshes a night |
|---|---|---|
| **Basic (free, in use)** | 8/min, 800/day; not for commercial use. Code defaults 7/min, 760/day (`application.properties:47–48`) | **Does not fit**: checks and interactive use (250/day) take most of the day. Only a development subset fits (§2.7) |
| Grow | 55/min $29, 144/min $49, 377/min $79; no daily cap | 10 min at 55/min; 16 min at a 60 % share |
| Pro | 610/min $99 | under 1 min |
| Venture (business) | 610/min $149; external display, subject to exchange licensing | under 1 min |

Individual plans are for one person's own use; derived signals shown to others need Venture or Enterprise (Twelve Data
"How you can use the data", 2026-12-08). Decision 5 accepts that risk until the business plan.

### 2.3 When (R1, R10)

| Step | Time | Detail |
|---|---|---|
| Start | **00:15 UTC**, TUE–SAT (cron in UTC) | Fresh UTC budget window (`MarketDataProviderRequestBudget.java:84–96`); waits while that night's checks run (00:00 Brussels, `application.properties:59–61`) |
| Probe | first | Refresh AAPL, MSFT, JPM (3 credits; all Dow members). D = newest daily date at least two return. If the checks synced a probe stock within 600 s, `tryClaim` returns RECENT_SUCCESS (`MarketDataService.java:360–371`) and the probe reads stored rows. That is fine for finding the date; do not "fix" it with `forceRefresh` (3 more credits) |
| Nothing new | — | D not newer than the last READY day (holiday, late provider): no more calls; retry at 05:00 UTC. A holiday costs 3 credits |
| Refresh and analyse | slices | Members already on D whose window passes the rule are not downloaded again |
| Second pass | 05:00 UTC | Retries failures; ends PREPARING as PARTIAL |
| Catch-up (since 2026-12-23) | About 40 s after a start | When the last opening due before the start was missed (an index has no day row for its trading day), opens that night in the background, as the pass that was due. When the credits can't cover every index stock, it first asks Yahoo Finance which day it has: while the US market is open, Yahoo can leave the previous day empty (seen on 2026-12-23), and most members would miss D. It then prepares the newest day Yahoo has, from Yahoo alone, and looks again hourly for the missed one. No provider reached: again every 10 minutes, 6 times, then hourly. It ends when the missed day is open or at the next scheduled opening; `screener.refresh.catch-up.enabled` (`SCREENER_REFRESH_CATCH_UP_ENABLED`) follows `alerts.schedule.enabled` |

There is no holiday calendar in the code; the probe replaces it.

### 2.4 Headroom guard (R3, N11)

When the global window runs out, checks fall back to Yahoo (`MarketDataService.java:389–397`); a provider 429 blocks the
global minute window (`MarketDataProviderRequestBudget.java:99–108`, `TwelveDataService.java:414`).

| Rule | Detail |
|---|---|
| Own switches | `screener.refresh.enabled` (index members) and `screener.refresh.screened-lists.enabled` (decision 8), both default **false**; separate from `screener.enabled`. **Since 2026-12-20 both default true** (`SCREENER_REFRESH_ENABLED`, `SCREENER_REFRESH_SCREENED_LISTS_ENABLED`), with `screener.refresh.universes` = `sp500,nasdaq100,dow` and `screener.refresh.reserve` = 600 (`SCREENER_REFRESH_RESERVE`; empty measures it); tests keep them off |
| Own windows | The `screener()` scope sets BACKGROUND (so interactive windows are skipped, `MarketDataProviderRequestBudget.java:85–96`) and also consumes `TWELVE_DATA_SCREENER` day and minute windows |
| Measured reserve | `market_data_provider_usage` keeps only the current window (V53: key `(provider, window_kind)`), so P0 adds `market_data_provider_daily_usage` (one upsert per reserved request). Reserve = highest daily global use of the last 7 days minus the screener's own use that day, + 10 % |
| Override | `screener.refresh.reserve` replaces the measured value, e.g. to run the Dow subset on a database that tracks many stocks |
| Headroom | global daily limit − used today − reserve. The job uses min(screener share, headroom), index members first, then screened-list members up to their cap. The rest stay STALE; the day is PARTIAL; the log lists every input |
| Minute rate | ≤ 60 % of the global minute limit; after a 429 the slice returns until the next minute |
| Startup check | ERROR log when a refresh switch is on, the global daily limit is under 3,000 and the prepared stocks exceed 60; INFO "development subset" otherwise. Since 2026-12-20: with the Yahoo Finance fallback on, INFO that the stocks the credits don't cover come from Yahoo Finance |
| Yahoo Finance fallback (since 2026-12-20) | `screener.refresh.yahoo-fallback.enabled` (default **true**). Twelve Data stays first while the night has credits. When they run out (or Twelve Data has no data for a stock, or no key), the same download comes from Yahoo Finance (`MarketDataService.refreshForScreensFromYahoo`): the probe, the `^GSPC` day, a member's missing days (a whole window when it has none or a short one, else 30 bars) and its missing week or month. Rows are stored as `YAHOO_FINANCE`, so screens tag them "Fallback data"; Twelve Data rows are never replaced (N5). Yahoo Finance never spends credits; its requests are paced (`screener.refresh.yahoo-fallback.interval-ms`, 2,000) and, when it refuses them (429, 5xx), the slice waits a minute. A used Twelve Data minute still waits for the next minute rather than going to Yahoo Finance. Replacing Yahoo rows stays Twelve Data's job (it can't be done from Yahoo Finance), as do hourly re-downloads. Off, the night behaves as before: it stops at the end of the credits |

**Yahoo Finance as fallback everywhere (2026-12-20).** Every Twelve Data path now has one:

| Path | Fallback |
|---|---|
| Chart and check candles (`syncCandles`), older history | Yahoo Finance (before this plan) |
| Instrument checks, listing metadata, the stock page's `/meta` | Yahoo Finance first or after Twelve Data (before this plan) |
| The screener's night (`PreparedDayJob`) | Yahoo Finance, as above |
| Latest quote (`/api/stocks/{symbol}/live`, demo trades) | Yahoo Finance's chart meta (`YahooFinanceService.getQuote`, source "Yahoo Finance"), then the stored close. The stock page shows it as the latest quote |
| Symbol search | Yahoo Finance's search (`YahooFinanceService.searchSymbols`) when Twelve Data's fails: US listings, the exchanges `MarketListingSymbols` knows, and indexes, merged after the built-in matches |

### 2.5 Candle source (P0, decisions 6 and 9, R8, N1, N3, N5–N7)

| Item | Detail |
|---|---|
| Column | `candles.source varchar(16)`, nullable: `TWELVE_DATA`, `YAHOO_FINANCE` (names of `MarketDataService.CandleSource`, 766–774) |
| Write paths | All provider bars go through `persistChangedCandles` (667–716), from `syncCandles` (413) and older-history loads (596, Yahoo when it returns more bars, 583–586). Rows go to `CandleBatchStore.upsert` (`CandleBatchStore.java:15–26`; the SQL adds `source = excluded.source`) or `saveAll` (711–712). No other code inserts, updates or deletes candle rows except split rescaling, which keeps the source (`CorporateActionService.java:139–143`) |
| Same values, new source | Today equal bars are skipped (698; exact double compare, 736–746). A different source counts as a change, so Twelve Data replaces Yahoo and NULL rows |
| **Yahoo never downgrades Twelve Data (N5)** | When the incoming source is YAHOO_FINANCE and the stored row is TWELVE_DATA with a timestamp before `completedBefore(...)` (321–331), the row is skipped. Yahoo still fills gaps and the forming candle |
| Fingerprints | Store fingerprints hash prices (`HistoricalSignalCacheService.java:194–196`), so a source-only rewrite keeps snapshots valid. It does bump `candle_revisions.generation` (`V60__batch_candle_revision_updates.sql`) and publishes `CandleDataChangedEvent` (`MarketDataService.java:427`) (§13) |
| Legacy | Rows written before V112 stay NULL; no backfill |
| Measurement (N5) | After a week of P0 in development: count of YAHOO_FINANCE rows per tracked symbol within its 1,199-row window, recorded in this plan |

**What the rule covers** (every row a screen reads):

| Rows | Covered |
|---|---|
| The member's 1,199 daily rows (N1) | Always |
| `1wk` rows a weekly condition reads | When the rule has weekly conditions |
| Comparison symbols' rows | When an indicator compares |
| Hourly rows behind the Elliott key | Elliott conditions (decision 9); failure marks only those conditions not checked |
| `^GSPC` daily rows | Outlook; failure drops the market-relative vote |

| Screen | `TWELVE_DATA` | NULL (legacy) | `YAHOO_FINANCE` |
|---|---|---|---|
| Index | Yes | Yes (since 2026-12-20; before: no) | Fallback data, tagged (since 2026-12-20; before: no) |
| Watchlist | Yes | Yes | Fallback data, tagged (since 2026-12-20; before: no) |

**Since 2026-12-20** (decision 6 changed): no row makes a stock "not checked" any more. `ScreenEvaluator` sets
`MemberResult.fallback` when any row read (the member's window, other symbols and timeframes, Elliott's hourly rows)
is from Yahoo Finance; the match row stores `"fallback": true` and the page tags it "Fallback data" ("Dane
zapasowe"), with "Some candles behind this result come from the backup data source." as its tooltip. `SOURCE` stays
in the status list for runs stored before then. The `^GSPC` vote needs only the day's row; Yahoo rows count.

**Re-download** (nightly job, paid plan): a member whose window fails the rule gets one Twelve-Data-only download of
**1,200 bars** (1 credit). The 1,000 cap in `syncCandles` (`MarketDataService.java:344`) is lifted for this path only.
Index members with stored hourly rows that fail the rule get one hourly download the same way (1 credit, up to 5,000
bars). If the window still fails afterwards (a Yahoo date Twelve Data does not return, or old Yahoo history beyond
Twelve Data's reach), the member becomes `SOURCE_PERSISTENT` with the failing dates, is retried monthly, and is logged.
Since 2026-12-20 such a member is FRESH all the same (screens read its Yahoo rows as fallback data) and stays in the
nightly queue: the monthly retry is its next whole download (`whole_download_on`), not a month out of the queue
(V119 put the members already waiting back in).
No delete path is added (Still open).

### 2.6 Member status

| Status | Test | Shown as |
|---|---|---|
| FRESH | §1.7; window passes the source rule | Checked |
| STALE | Newest candle before the cut is older than `dataDay` | "Last data: 11 Dec"; after 3 sessions "No new data since 11 Dec; it may have left the index or changed ticker" |
| SOURCE / SOURCE_PERSISTENT | Window fails the source rule. Not given since 2026-12-20 (fallback data is checked); kept for older runs | "Data source not available for screens" |
| NEEDS_HISTORY | Fewer candles than the rule's warm-up | "Needs 200 candles" |
| PREPARING | Newest completed candle on `dataDay`, pattern snapshot missing, SCREENED request queued | "Preparing patterns" |
| NOT_PREPARED | Snapshot or outlook missing for `dataDay`, not queueable; or the member is ahead of `dataDay` (pattern rules) | "Not prepared for screens yet" / "Has newer data than this screen's day" |
| UNAVAILABLE | A condition came back `unavailable` | "Could not be checked" |
| MISSING | No candles | "No data yet" |
| NOT_US / LISTING_UNVERIFIED | Watchlists: venue outside the US / not known yet. Indexes: the ticker is stored as another market's listing (since 2026-12-24) | "Outside the US" / "Listing not verified yet" |

- Not checked is never shown as "no match"; the header says "58 of 60 checked".
- System universes trust the reviewed snapshot (exchange NYSE, NASDAQ or US; USD), as imports do
  (`WatchlistImportService.java:146–151`), since imports create assets with a null MIC. Watchlists use one batched query
  instead of `UsListings.isUsListed` per symbol.
- **Since 2026-12-24** a member whose ticker is stored as another market's listing (another currency or venue code: MNST
  and RTX were Vienna listings in euros) is `NOT_US`, and the night downloads nothing for it. Candles are stored by
  ticker, so its prices are not the index stock's. The night doesn't change the stored row, since alerts may follow it.
  Migration V121 turned MNST and RTX into the US stocks and deleted their euro candles (alerts and past signals stay).
  Opening a foreign search result no longer relabels a US stock's row (`UsListings.venueToLookUp`), and Vienna results
  open under their own ticker (`MNST.VI`).
- Symbols in Twelve Data's `unavailableListings` (`TwelveDataService.java:390`, checked before the budget) are skipped;
  members STALE for more than 10 sessions are retried weekly.

### 2.7 What a developer sees on the free plan

| Setting | Result |
|---|---|
| Switches off (the default until 2026-12-20) | Watchlist screens work on stored data; SCREENED preparation prepares patterns (CPU only). Index universes appear as disabled options "Not prepared on this server" with one line: "Index screens need the nightly index data, which is off here." No run, no empty results |
| `screener.refresh.enabled=true`, `screener.refresh.universes=dow`, `screener.refresh.reserve` set | The Dow 30 is prepared inside the headroom: 3 probe + 30 a night, + 30 once for the re-download (about 16 minutes the first night at 4/min). S&P 500 and Nasdaq-100 stay "Not prepared on this server". The reserve override is **required** here: refused reservations are not counted, so on the free plan the measured reserve comes out at about the daily limit and leaves no headroom |
| Since 2026-12-20: `screener.refresh.universes=sp500,nasdaq100,dow` (Yahoo Finance fallback on) | All 518 stocks are prepared every night: Twelve Data while the headroom lasts, Yahoo Finance for the rest (2 s apart: roughly 20 to 40 minutes, more on the first night of a week or month). Their matches are tagged "Fallback data" until Twelve Data's credits reach them |

### 2.8 Launch steps (decisions 4 and 8)

| # | Step |
|---|---|
| 1 | Move to a paid plan: Grow 55 at least for the refresh; Venture when other people see results commercially. **Since 2026-12-20 optional** (a private client, no commercial launch): with the Yahoo Finance fallback the free plan runs every index; a paid plan only means fewer "Fallback data" tags |
| 2 | Set `TWELVE_DATA_MINUTE_REQUEST_LIMIT` ≤ 90 % of the plan's credits per minute (49 on Grow 55) and `TWELVE_DATA_DAILY_REQUEST_LIMIT` high (paid plans have no daily cap), e.g. 100,000 |
| 3 | Raise `market-data.twelve-data.interactive-minute-request-limit` and `interactive-daily-request-limit` (defaults 3 and 250, `MarketDataProviderRequestBudget.java:35–36`; no property line, so set `MARKET_DATA_TWELVE_DATA_INTERACTIVE_MINUTE_REQUEST_LIMIT` and `…_DAILY_…`), e.g. 20/min and 5,000/day, so chart views of index members stop falling back to Yahoo |
| 4 | `SCREENER_REFRESH_ENABLED=true`, `SCREENER_REFRESH_UNIVERSES=sp500,nasdaq100,dow` (the defaults since 2026-12-20). On a paid plan, set `SCREENER_REFRESH_RESERVE` empty so the reserve is measured |
| 5 | `SCREENER_REFRESH_SCREENED_LISTS_ENABLED=true` (the default since 2026-12-20); check `screener.refresh.screened-lists.max-stocks` (default 300) |
| 6 | Nothing else: re-downloads run automatically in the first nights (≤ 518 daily + hourly ones); the page says "Preparing" until READY |
| 7 | Read the first nights' logs: credits, reserve inputs, fresh and not-checked counts, `SOURCE_PERSISTENT` members, the `^GSPC` result |

### 2.9 Follow-only rule and caps

Prepared members are analysed without being followed. They count neither against `alerts.max-tracked-stocks-per-user`
300 nor `alerts.max-global-tracked-stocks` 500 (`application.properties:56–57`; `TrackedInstrumentGuard.java:24–50`),
because no alert comes from them; watchlist membership already works this way (`docs/named-watchlists.md:47`). Own
caps: `screener.max-universe-stocks` 600 and `screener.refresh.screened-lists.max-stocks` 300, plus the headroom guard.

### 2.10 Index membership

Snapshots dated 2026-12-20 (`market/watchlist-indexes.json`): S&P 500 503, Nasdaq-100 101, Dow 30; 518 distinct. The
first quarterly update (2026-12-20) read the three Wikipedia lists named in the file: S&P 500 +9/−9, Nasdaq-100 +MRNA
−KHC −WBD, Dow unchanged; six exchange transfers. Changes taking effect at December's rebalance (21 Dec) were not on
the pages yet: the next update picks them up. The page shows the date ("Members as of 20 Dec 2026");
`screen_universe_members` is rebuilt from the JSON at startup.

### 2.11 Watchlist data (N2, decision 8)

Stocks are refreshed and analysed only when tracked (`TrackedInstrumentGuard.java:40–50`). The store snapshots
followed stocks (`SharedAnalysisStore.java:126–131`) and opened stock pages, capped per user per hour (`lookup`, 138;
`analysis-store.lookups-per-user-hour` 30) and by an hourly CPU budget (300 s, line 74). So an imported list without
alerts is mostly stale and unprepared.

| Step | What | PR |
|---|---|---|
| Measure first | Read-only query on the UI review copy `uptodate_ui` (never `uptodate_db`): per list, share of members whose newest daily candle is the last session, and share with a factory snapshot for that window. Results recorded here; they set the expectations and texts in B2 | M0, before B1 |
| Prepare patterns without credits | A member whose newest completed candle is on `dataDay` and that has no snapshot is queued with `SharedAnalysisStore.request` (members ahead of `dataDay` are never queued, T1) at a new priority **SCREENED = 4** (below VIEWED = 3, lines 40–42). `trim()` (113–120) leaves SCREENED alone; SCREENED has its own cap (`analysis-store.max-screened-pending` 3,000, oldest dropped) and its own hourly CPU budget (`analysis-store.screened-budget-seconds-per-hour` 600, ≈ 160–250 snapshots); `claimNext` (240–250) takes SCREENED only while that budget lasts. The page says "Preparing patterns for 12 stocks; run again in a few minutes." Such a set is reusable for 2 minutes; the re-run within the hour is free toward the 30 | B1, B2 |
| Honest data age | Picker line: "38 of 60 have data for 14 Dec. Stocks with alerts, or opened recently, are kept current." with a link to turning on monitoring for the list | B2 |
| Nightly refresh of screened lists (decision 8) | Paid plan only: distinct US members of watchlists in `screen_runs` of the last 7 days, not already prepared, up to `screener.refresh.screened-lists.max-stocks` (300), at most `screener.refresh.screened-lists.max-stocks-per-account` (100) for any one account, ranked by how many accounts screened each stock, after index members, inside the headroom. Same treatment as index members (refresh, re-download, snapshots, facts) | C |

Decision 8 lives in PR C because it reuses the prepared-day job, the Twelve-Data-only path and the headroom guard.

#### M0 results (2026-12-17)

**`uptodate_ui` can't answer the question.** The review copy is mostly frozen. Of its 278 stocks with daily
candles, only 5 reach 9–11 December (those a review server opened); the rest end on 6 November or earlier. Every list
there looks stale for that reason, not because of how lists are refreshed.

The same read-only queries were therefore run on `uptodate_db` (SELECT only; the test suites already read its
public schema). Its newest daily candle is 11 December 2026, the last session before the dev app stopped, across 278
stocks. Two counts per list:
- **Current**: members whose newest daily candle is that session.
- **Prepared**: members with all three stored pattern families (Elliott latest, harmonic alerts, recent
  candlesticks) calculated after their newest candle closed. The store keys rows by input fingerprint, so
  "calculated after the close" stands in for "matches these candles".

| List | Members | Followed by its owner | Followed by anyone | Current | Prepared (some / none) |
|---|---|---|---|---|---|
| 1 | 28 | 28 | 28 | 27 | 20 (7 / 1) |
| 89 (QA) | 25 | 2 | 20 | 25 | 25 (0 / 0) |
| 85 | 14 | 0 | 10 | 14 | 9 (5 / 0) |
| 84 | 11 | 0 | 7 | 11 | 6 (5 / 0) |
| 83 | 4 | 0 | 4 | 4 | 2 (2 / 0) |
| 88 | 4 | 4 | 4 | 4 | 2 (2 / 0) |

What it means for B1/B2:
- **Value rules.** On these lists, almost every member is current, even on lists their owner doesn't follow: they share
  stocks with followed lists, and opened pages refresh the rest. A value-rule screen on such a list checks nearly
  every stock.
- **Pattern rules.** These find all three families stored for 50–100% of members; the others need SCREENED
  preparation. B2's "Preparing patterns for N stocks" state is the normal case, not an edge case.
- **Not measured.** None of these lists is an import of stocks nobody follows, the case §2.11 expects to be mostly
  stale. The data-age line and the monitoring link stay in B2 as planned. Re-measure on production data after
  launch.

---

### 2.12 C1 as built (2026-12-18)

C is built as two PRs:
- **C1** prepares the data: membership, the probe, downloads inside the headroom, member status and facts, and
  READY or PARTIAL days.
- **C2** builds screens on that data: index runs, picker states, the factory outlook with the `^GSPC` check, outlook
  presets and column, the split hook, and decision 8's screened lists.

**Queue**
- The opening (00:15 and 05:00 UTC) writes one PENDING `screen_member_facts` row per member for D.
- If Twelve Data answers for fewer than two of the three probe stocks (no key, an outage, no credits), the night is
  not opened. Stored rows would only say what was downloaded before, not which day the provider has. A development
  run without a key otherwise closed an old day "READY 0/30".
- Slices run on a new dispatcher queue, `universe-day`: one 20-second slice every 20 seconds. Each slice claims rows
  with a 5-minute lease (`for update skip locked`), so any instance can work them.
- A slice pauses while checks run. When the screener's minute is used up it returns without sleeping, and the next
  dispatch after that minute continues.

**Patterns**
- Each fresh member gets a SCREENED request in the shared analysis store. The snapshot CPU runs in the store's own
  slices and hourly budget, not in the job.
- So the job needs neither `screener.refresh.lanes` nor a non-waiting `getOrCompute`. C2 revisits this if snapshot
  waits show up.

**Downloads**
- One credit buys up to 5,000 bars. A member gets 1,200 bars when its window:
  - fails the source rule;
  - is more than 25 sessions behind;
  - or is shorter than 1,199 rows and had no 1,200-bar download this month (`whole_download_on`; after one, a short
    window means a young listing).
- Otherwise it gets the newest 30 bars.
- Hourly rows that fail the rule get one 5,000-bar download. If they still fail, they wait 30 days
  (`hourly_retry_on`).

**Credits**
- Each slice measures the allowance again and spends at most `ScreenRefreshBudget.measure().allowed()`.
- It also spends at most 60 % of the global minute limit, through the `TWELVE_DATA_SCREENER` day and minute windows.
  `TWELVE_DATA_SCREENER_MINUTE_REQUEST_LIMIT` and `TWELVE_DATA_SCREENER_DAILY_REQUEST_LIMIT` can lower that share.
- The probe's three requests come before the allowance check.

**Day states**
- READY: no PENDING member is left.
- A 00:15 pass that runs out of credits leaves the day PREPARING.
- The 05:00 pass retries STALE, MISSING and SOURCE members, except those waiting for a retry date. If credits run out,
  it marks the rest SKIPPED and ends the day PARTIAL.
- `readyIndexDay()` reads READY **and** PARTIAL days: the provider had that day either way, and a watchlist value rule
  should read it.
- Outlook conditions and presets depend on `outlookDay()`, which stays empty until C2 computes outlooks. Before this,
  they depended on `readyIndexDay()`, so a READY index day would have offered outlook screens with nothing behind them.
  Index screens still answer 400 in C1.

**Membership** is rebuilt from the JSON at each opening rather than at startup, so a deploy with a new snapshot applies
from the next night.

**Dead tickers**
- A member STALE for more than 10 sessions is retried weekly (R18).
- A member still SOURCE after a 1,200-bar download becomes `SOURCE_PERSISTENT` and is retried in 30 days. (Until 2026-12-20; since then it is FRESH with fallback rows and stays in the queue, §2.5.)

**Development subset on the free plan:** `SCREENER_REFRESH_ENABLED=true`, `SCREENER_REFRESH_UNIVERSES=dow`,
`SCREENER_REFRESH_RESERVE=600`.
- The first night costs about 33 credits: the probe plus a 1,200-bar window for each member without one.
- Later nights cost about 30: the probe, and one 30-bar delta per member the probe didn't cover.

### 2.13 C2a as built (2026-12-18)

C2 is built as three PRs: **C2a** (index screens, this section), **C2b** (the factory outlook with the `^GSPC` check,
outlook presets and column, §2.14) and **C2c** (decision 8's screened lists, §2.15).

**Picker states** (`ScreenUniverses.index`), for indexes in `screener.refresh.universes` while the refresh is on:

| State | When | Runs |
|---|---|---|
| READY | A READY or PARTIAL day, none newer being prepared | Read that day |
| UPDATING | A newer day is PREPARING | Value and divergence rules read the ready day. Pattern rules answer only from a reusable stored set; otherwise 400 "Pattern and outlook screens on this index open again when the new data is ready." The page says so beside Run before the click |
| PREPARING | No ready day yet | Option disabled; 400 "being prepared for the first time" |
| NOT_PREPARED | Refresh off, or the index isn't configured | Option disabled; 400 as in §2.7 |

**Runs**
- Universe key `index:<id>`; members from `screen_universe_members`, all treated as US listings.
- Results are shared between accounts and reusable for 48 h (the key has the day, so a new day computes anew); a
  set that queued SCREENED preparations stays at 2 minutes.

**Saved screens** keep an index (`universe_id`); a screen whose index isn't prepared on the server can be renamed or
deleted, not run.

**Split hook:** `CorporateActionService.apply` on a `1d` or `1wk` series ends reuse of the READY index sets of the
indexes that hold the stock. Watchlist sets (15 minutes) are left alone; a weekly split ends reuse of all of the
index's sets, not only those with weekly conditions, which is simpler and only costs a recompute.

**Page:** the row label is "Stocks"; the intro mentions US indexes; the note under an index says how many members the
night prepared and, while updating, which day screens use.

### 2.14 C2b as built (2026-12-18)

C2b adds the factory outlook. Decision 8's screened lists move to their own PR, **C2c**, after it.

**Nightly outlook** (`TechnicalOutlookService.factoryOutlook`): the daily outlook with the factory profile
(`AnalysisPreferencesService.factoryPreferences()`), without personal signal votes. `PreparedDayJob.record` computes
it for each FRESH member when its newest candle is day D, and stores `outlook_classification`, `outlook_score` and
`benchmark_vote_dropped` in `screen_member_facts`. A failure leaves the member FRESH without an outlook, so outlook
rules report it NOT_PREPARED. Each slice log line says how many outlooks it computed and in how many ms (§1.9: if this
grows past a few ms a member, move it to the analysis pool).

**`^GSPC` check** (open question 1): when a new day opens, `refreshBenchmark` asks Twelve Data for `^GSPC`.
- The whole window (1,200 bars) comes the first time; later nights ask for the newest 30 bars, plus one whole
  re-download if rows from elsewhere remain in the 420 rows the comparison reads.
- `benchmarkUsable(D)`: D's row exists and those 420 rows are all TWELVE_DATA. Otherwise every outlook of the night
  drops the market-relative vote and the log says so with a WARN. Whether the plan in use serves the index is read
  from that line on the first live night.

**Screens**
- `ScreenUniverses.outlookDay()`: the newest READY or PARTIAL day of the server's indexes that has an outlook.
  Outlook conditions, the "Strong buy outlook" preset and the quick filter's outlook row need one.
- Runs read each member's outlook of the screen's day from `screen_member_facts`. Members without one (watchlist
  stocks outside the indexes, failures) are not checked: "NOT_PREPARED".
- While an index is UPDATING, outlook rules wait as pattern rules do, from the same server check and the hint beside Run.
- Result rows carry `outlook {classification, score}` and fill `outlook_score`; the run says how many listed rows
  have one (`outlooks`).

**Page:** an Outlook column (sortable, strongest buy first) shows when a listed row has an outlook: the label, then the
score in points on a scale of ±100 as on the stock page, so the order within one label is visible. The data line then
adds "Outlook: default settings". On a phone the cell sits under the stock with its own label. The assistant's
screener page now covers indexes and the outlook; the Polish screener prompt is close to the 65,000-character budget.

### 2.15 C2c as built (2026-12-18)

Decision 8, behind `screener.refresh.screened-lists.enabled` (default false; it also needs `screener.refresh.enabled`).

**Members** (`ScreenUniverseMembers.rebuildScreened`, universe `screened-lists`, rebuilt when a night opens):
- the US members of watchlists their owners screened in the last 7 days (`screen_runs`, kind WATCHLIST), leaving out
  stocks the prepared indexes hold;
- ranked by how many accounts screened a list holding the stock, then by asset id;
- at most `max-stocks` (300) in all and `max-stocks-per-account` (100) for any one account. A stock several accounts
  screen counts toward the one of them that has used least, so one account's 600-stock lists can't take the night;
- switched off, the rows are removed when the next night opens.

**Night:** the screened lists open on the day the indexes open (whether a day is new is the indexes' question), get
their own `screen_prepared_days` row when they have members, and are claimed after every index member, so they use
what the night's credits leave. Their members get the same refresh, snapshots, facts and outlook as index members.
The picker, `readyIndexDay()` and `outlookDay()` read the indexes only.

**Page:** with the switch on, the note under a watchlist with US stocks adds "Once you screen this list, its stocks are
refreshed nightly for a week, as capacity allows." (catalog `screenedListsRefreshed`). The assistant's screener page doesn't mention it yet: add one
sentence when the switch goes on (launch step 5), measuring the Polish prompt budget first.

## 3. Cost of one scan

### 3.1 Measured numbers

| Id | Measurement | Source |
|---|---|---|
| M1 | Market run, 271 stocks, six built-in rules: 43.0 checks/min on 1 lane (≈ 1.4 s per stock); 84.2/min on 4 lanes at 58 % CPU | `docs/five-second-checks-plan.md:182–185` |
| M2 | Factory snapshot per stock: 2.4 s (load test), 3.7 s live, ≈ 1.5 s on a simulated 2-core box | `docs/shared-analysis-store-plan.md:329–369` |
| M3 | Candlestick scan 0.3–0.7 s, later 317 ms; from the store 10–20 ms | same, :364 |
| M4 | Custom alert daily check with 25 alerts: 2.05 s per stock, 0.63 s without Elliott | `docs/custom-alerts-plan.md:757` |
| M5 | RSI divergence 1–2 ms typical, 18 ms max | `docs/custom-alert-rsi-divergence-plan.md:227–257` |
| M6 | Outlook 154–190 ms warm, 468–540 ms cold | `docs/pattern-detection-remediation.md:109, 276` |

Production has 20 cores (`docs/five-second-checks-plan.md:194`); the laptop drifts about 30 % with heat and power.

### 3.2 One scan over 500 stocks

| Filter kind | Per stock | 500 stocks, 1 thread | Where |
|---|---|---|---|
| All pattern families | 1.4 s (M1) – 3.7 s (M2) | 12–31 min; ~6 min on 4 lanes | Nightly / SCREENED |
| Outlook | 0.15–0.54 s (M6) | 1.3–4.5 min | Nightly |
| Pattern read from the store | 10–20 ms per family (M3) | 5–10 s per family | Per run |
| RSI divergence | 1–6 ms (M5) | 0.5–3 s | Per run |
| Candle load | 1,199 rows, batched JDBC (0.6 M rows per run) | **estimate 4–10 s** | Per run |
| Indicators in memory | **estimate 5–20 ms** | **estimate 2.5–10 s** | Per run |
| Indicator rule, whole run | — | **estimate 10–30 s** with the PR A paths; 30–90 s on today's paths (round 1 review) | Per run |

Estimates are marked; PR A measures them.

### 3.3 Credits per day

| Item | Free plan (dev subset) | Paid plan |
|---|---|---|
| Probe | 3 | 3 |
| Index refresh | ≤ 30 | ≤ 518, minus members the checks refreshed from Twelve Data |
| Screened lists (decision 8) | 0 | ≤ 300 |
| One-time re-downloads (daily, hourly) | ≤ 30 | ≤ 518 daily + ≤ hourly count of Elliott-followed members |
| `^GSPC` | 1 (if served) | 1 |
| Screen runs, SCREENED preparation | 0 | 0 |
| Month | ≈ 700 | ≈ 11,000 + up to 6,500 for screened lists |

### 3.4 Database load

| Work | Load |
|---|---|
| Nightly job | Per member: ≤ 10 upserts, 1,199-row read, 3 store reads/writes, 1 facts upsert ≈ 5,000 statements and 0.6 M rows for 518 |
| Uncached run | 10 candle queries (0.6 M plain rows), ≤ 1,500 store reads, 1 facts query, ≤ 600 row inserts |
| Cached run / page read | 1 lookup + 1 insert / 1 sorted query over ≤ 600 rows |

Hikari has 30 connections (`application.properties:13`); a run uses at most 2.

### 3.5 Too expensive on demand

Pattern detection, outlook, provider calls and activity conditions are done at night or by SCREENED preparation,
forbidden in screen mode, or not offered. One result set serves every run with the same key; quotas bound the rest.

### 3.6 How to measure

`ScreenCostBenchmarkTest` (opt-in `-DscreenBenchmark=true`) on the frozen `market_snapshot` schema of
`ScheduledCheckBenchmarkTest` (271 stocks), copied rows marked `TWELVE_DATA`. Providers mocked; any provider call fails
the test. After a warm-up that fills the store, the test asserts **store hits = members × families used, with no
misses**, and, as a second assertion, zero detector calls (spies on the candlestick, Elliott and harmonic services). It
reports ms per stock (p50, p95, max), rows read and the total scaled to 518 for: RSI < 30, golden cross, divergence,
each family from the store, each screenable example. One warm-up and three measured runs, mains power, compared within
one run. In production each run logs members, computed, ms, rows, misses, SCREENED requests; the nightly job logs
credits, reserve inputs, fresh and not-checked counts.

---

## 4. Data model and Flyway

Six migrations in PR order (renumber at rebase if others land first).

### V112 `candle_source.sql` (P0)

```sql
-- Where each candle row came from. Screens read Twelve Data rows only (Yahoo's terms forbid building databases
-- or feeds from its data). Null for rows written before this migration. The column is instant; the CHECK is added
-- NOT VALID so it applies to new writes without scanning the table (every existing row is null).
set local lock_timeout = '5s';
alter table candles add column source varchar(16);
alter table candles add constraint candles_source_check
    check (source in ('TWELVE_DATA', 'YAHOO_FINANCE')) not valid;
```

If a long query holds `candles`, the migration fails after 5 s instead of blocking every reader; run it again
(production migrations are a separate command, `docs/security-deployment.md:15–24`).

### V113 `provider_daily_usage.sql` (P0)

```sql
-- Requests per provider and UTC day, kept 30 days: the screener's reserve is measured from it.
create table market_data_provider_daily_usage (
    provider varchar(32) not null,
    usage_day date not null,
    request_count integer not null default 0,
    primary key (provider, usage_day)
);
```

### V114 `screen_runs.sql` (B1)

As built in B1. Besides the first draft: `member_count`, `newer_count` and `computed_at` on sets (the header's counts,
and whether a set ever completed, so a cancelled recomputation falls back to its last results); `universe_key` and
`free_rerun` on runs (the set's universe, and a re-run within the hour of one that queued preparations, which does not
count toward the 30).

```sql
create table screen_result_sets (
    cache_key char(64) primary key,
    universe_key varchar(120) not null,
    interval varchar(16) not null check (interval in ('DAILY')),
    data_day date not null,
    status varchar(16) not null check (status in ('COMPUTING', 'READY', 'FAILED')),
    lease_owner varchar(64),
    lease_until timestamptz,
    member_count integer not null default 0,
    checked_count integer not null default 0,
    matched_count integer not null default 0,
    not_checked_count integer not null default 0,
    preparing_count integer not null default 0,
    newer_count integer not null default 0,
    created_at timestamptz not null default current_timestamp,
    computed_at timestamptz,
    reusable_until timestamptz not null,
    keep_until timestamptz not null
);
create index screen_result_sets_keep on screen_result_sets (keep_until);

-- Matched and not-checked members of one set (at most 600); non-matches are only counted.
create table screen_result_rows (
    cache_key char(64) not null references screen_result_sets (cache_key) on delete cascade,
    stock_asset_id bigint not null references stock_assets (id) on delete cascade,
    symbol varchar(32) not null,
    matched boolean not null,
    reason varchar(32),
    change_percent double precision,
    outlook_score double precision,
    latest_signal_at bigint,
    conditions_met smallint,
    row jsonb not null,
    primary key (cache_key, stock_asset_id)
);

create table screen_runs (
    id uuid primary key,
    user_id bigint not null references users (id) on delete cascade,
    saved_screen_id bigint,
    universe_kind varchar(16) not null check (universe_kind in ('INDEX', 'WATCHLIST')),
    universe_id varchar(40),
    universe_key varchar(120) not null,
    watchlist_id bigint references watchlists (id) on delete set null,
    interval varchar(16) not null check (interval in ('DAILY')),
    data_day date not null,
    definition jsonb not null,
    preset_id varchar(40),
    sort varchar(24) not null default 'change,desc',
    cache_key char(64) not null,
    status varchar(16) not null check (status in ('QUEUED', 'RUNNING', 'DONE', 'FAILED', 'CANCELLED')),
    computed boolean not null default false,
    free_rerun boolean not null default false,
    progress_done integer not null default 0,
    progress_total integer not null default 0,
    error varchar(300),
    lease_owner varchar(64),
    lease_until timestamptz,
    created_at timestamptz not null default current_timestamp,
    started_at timestamptz,
    finished_at timestamptz
);
create index screen_runs_owner on screen_runs (user_id, created_at desc);
create index screen_runs_queue on screen_runs (created_at) where status in ('QUEUED', 'RUNNING');
create index screen_runs_watchlist on screen_runs (watchlist_id, created_at) where watchlist_id is not null;
create index screen_runs_key on screen_runs (cache_key);
-- The daily cap on computed runs across all accounts counts these.
create index screen_runs_computed on screen_runs (created_at) where computed;
create unique index screen_runs_one_active on screen_runs (user_id) where status in ('QUEUED', 'RUNNING');
```

A set has at most 600 rows, so sorting needs no per-column index.

### V115 `saved_screens.sql` (D)

`saved_screens (id, user_id → users on delete cascade, name varchar(100), universe_kind, universe_id, watchlist_id →
watchlists on delete set null, interval 'DAILY', definition jsonb, preset_id, sort, pinned, created_at, updated_at,
last_run_at)` with the check `(universe_kind = 'INDEX') = (universe_id is not null)`, index
`(user_id, pinned desc, updated_at desc)`, and the foreign key from `screen_runs.saved_screen_id` (on delete set null).

### V116 `prepared_members.sql` (C)

```sql
create table screen_universe_members (
    universe_id varchar(40) not null,
    stock_asset_id bigint not null references stock_assets (id) on delete cascade,
    primary key (universe_id, stock_asset_id)
);

-- What a screen needs besides candles, for the two newest trading days.
create table screen_member_facts (
    stock_asset_id bigint not null references stock_assets (id) on delete cascade,
    interval varchar(16) not null check (interval in ('DAILY')),
    candle_timestamp bigint not null,
    status varchar(16) not null,
    close numeric(19, 6),
    previous_close numeric(19, 6),
    volume bigint,
    outlook_classification varchar(24),
    outlook_score double precision,
    benchmark_vote_dropped boolean not null default false,
    patterns_ready boolean not null default false,
    analysed_at timestamptz,
    lease_owner varchar(64),
    lease_until timestamptz,
    attempts integer not null default 0,
    last_error varchar(300),
    primary key (stock_asset_id, interval, candle_timestamp)
);

-- Per-member state across days: source problems and stale members' retry schedule.
create table screen_member_state (
    stock_asset_id bigint primary key references stock_assets (id) on delete cascade,
    source_persistent_since date,
    source_failing_dates varchar(500),
    stale_since date,
    next_attempt_on date
);

create table screen_prepared_days (
    universe_id varchar(40) not null,
    trading_day date not null,
    status varchar(16) not null check (status in ('PREPARING', 'READY', 'PARTIAL')),
    members integer not null,
    fresh integer not null default 0,
    not_checked integer not null default 0,
    requests_used integer not null default 0,
    reserve integer,
    headroom integer,
    started_at timestamptz not null default current_timestamp,
    finished_at timestamptz,
    primary key (universe_id, trading_day)
);
```

Screened-list members (decision 8) are prepared under `universe_id = 'screened-lists'`.

### Retention and limits

| Data | Kept |
|---|---|
| `screen_result_sets` and rows | Until `keep_until` (newest referencing run + 7 days); hourly cleanup |
| `screen_runs` | 7 days |
| `screen_member_facts` | Two newest candles per stock; stocks no longer prepared removed weekly |
| `screen_prepared_days`, `market_data_provider_daily_usage` | 30 days |
| `saved_screens` | Until deleted; account deletion cascades |

| Limit | Value |
|---|---|
| Members per screened universe | 600 |
| Listed matches | 100 (two pages of 50) |
| Saved screens | 25 per account |
| Rule | As custom alerts (16 KB, 4 groups, 12 conditions, 8 indicators) |
| Active runs | 1 per account |

---

## 5. API

`/api/**` and `/screener` need sign-in (`SecurityConfig.java:75–78`). JSON bodies ≤ 64 KB (`application.properties:228`).
POSTs send the CSRF header. Every path returns 404 while `screener.enabled` is false.

| Method | Path | Purpose |
|---|---|---|
| GET | `/screener`, `/screener/saved/{id}` | Page |
| GET | `/api/screens/catalog` | Universes with state (READY day, PREPARING, NOT_PREPARED), own lists with data age, screenable examples, supported kinds (outlook only with a READY index day), limits, quota left |
| POST | `/api/screens/runs` | Start or reuse (rule, universe, sort) |
| GET | `/api/screens/runs/{id}?page=0\|1` | Status, progress, a page of the listed matches in the run's sort |
| GET | `/api/screens/runs/{id}/not-checked?page=` | Not-checked members with reasons |
| POST | `/api/screens/runs/{id}/sort` | Re-sort `{ sort }`: a new run on the **same** result set while it exists (before `keep_until`), whatever `reusable_until` says. Never recomputes; moves `keep_until` forward (T2) |
| POST | `/api/screens/runs/{id}/cancel` | Cancel |
| GET | `/api/screens/runs` | Own runs, last 7 days (≤ 20); sort variants of one set are grouped as one entry |
| GET | `/api/screens/runs/{id}/alert-room` | Room for an alert on the listed matches (§8) |
| POST | `/api/screens/runs/{id}/watchlist` | Create a list of the listed matches (§8) |
| GET, POST, PUT, DELETE | `/api/screens`, `/api/screens/{id}`, `/api/screens/{id}/pinned` | Saved screens (D) |

```json
POST /api/screens/runs
{ "universe": { "kind": "WATCHLIST", "watchlistId": 12 }, "interval": "DAILY", "sort": "change,desc",
  "definition": { "version": 1, "match": "ALL", "groups": [ … ] }, "presetId": "oversold-bounce" }
```

| Response | When |
|---|---|
| 200 `{ id, status: "DONE", … first page … }` | A reusable READY set exists |
| 202 `{ id, status, progress: { done, total }, queueAhead, pollAfterMs }` | Computing, or waiting for another run's set |
| 400 `{ error, unsupported: ["c3"] }` | Unscreenable rule, unknown or unprepared universe, list over 600, bad sort |
| 404 | Watchlist of another account |
| 409 `{ error, activeRunId }` | An active run exists |
| 429 `{ error, retryAt }` | Rate limit or quota; `retryAt` in UTC, shown in local time |
| 503 | More than 50 runs queued |

```json
{ "id": "6f0c…", "status": "DONE", "dataDay": "2026-12-14", "settings": "FACTORY", "sort": "change,desc",
  "universe": { "kind": "WATCHLIST", "id": 12, "name": "Tech", "members": 60 },
  "checked": 58, "matched": 314, "listed": 100, "newerData": 0, "preparing": 0,
  "notChecked": { "total": 2, "byReason": { "STALE": 1, "SOURCE": 1 } }, "page": 0, "pages": 2,
  "rows": [ { "symbol": "NVDA", "name": "NVIDIA Corp.", "close": 181.20, "changePercent": 2.31,
              "outlook": null, "conditionsMet": 2, "totalConditions": 2,
              "conditions": [ { "id": "c1", "kind": "VALUE", "passed": true, "facts": { "value": 28.4 } } ],
              "latestSignalAt": 1765670400, "followed": true, "watchlistIds": [3] } ] }
```

`conditions` are the evaluator's `ConditionResult` (`CustomAlertEvaluator.java:99`), so the client reuses the preview
chips. `followed` and `watchlistIds` are added per reader. Sorting runs in SQL over all matches, ties by symbol, so a
sort always lists the same 100. Validation: universe in `screener.universes` and prepared, or an owned list ≤ 600
members; `DAILY`; `CustomAlertDefinition.parse` then `ScreenRules`; `sort` in `symbol | change | outlook | signal |
conditions` with `,asc|,desc`. Server messages and their Polish text go in `i18n/server-messages.txt`.

Polling: every 1 s for 10 s, then 2 s, then 5 s after a minute; `pollAfterMs` wins; paused while the tab is hidden;
after 5 minutes the page stops and points to "Recent screens".

---

## 6. UI and UX

### 6.1 Navigation

Sidebar Signals group, first item "Screener" (`fragments/app-sidebar.html:39–45`); `navigationSection` returns
`screener` for `/screener/**`. Entry points: "Screen this list" on a watchlist page; "Find stocks that match now" in the
builder and on an alert page (PR F).

### 6.2 Desktop

```
Screener                                              [Saved screens ▾] [Recent ▾]
Screens are filters to learn from, not recommendations.

Universe  [ Tech watchlist · 60 stocks ▾ ]   38 of 60 have data for 14 Dec · Keep this list current
Filter    ( Presets ) ( Quick filter ) ( Your rule )
          [Oversold bounce] [RSI divergence] [Golden cross] [Harmonic reversal] …
          Rule: RSI(14) below 30 in the last 5 candles · Bullish candlestick, confirmed, last 5
[ Run screen ]   Data: close of Mon 14 Dec 2026 (US) · 38 of 60 checked · Not checked (22)
                 Preparing patterns for 12 stocks; run again in a few minutes.

314 stocks match · 100 listed, sorted by change · 214 more: narrow the rule
[Make a list of the 100 listed] [Create alert for the 100 listed] [Save screen]
Stock | Close | Change ↓ | Why it matched | ⋯                       ‹ 1 2 ›
```

### 6.3 Phone (< 640 px)

Universe and filter stacked; after a run the filter folds to "Tech · Oversold bounce · Edit". Results are cards
(symbol and change; name; first chip; 44 px "⋯"). Bulk actions in one "Actions" menu.

### 6.4 Universe picker

Native `<select>` with groups "Your watchlists" (name · N stocks) and "Indexes" (S&P 500 · 503, Nasdaq-100 · 102,
Dow Jones · 30). Index options show their state: ready ("close of 14 Dec"), "Preparing tonight's data", or disabled
"Not prepared on this server" (§2.7). Under a watchlist, the data-age line (§2.11) and, where it applies, "4 of 60
stocks are outside the US and will not be checked". With decision 8 on: "Lists you screen are refreshed nightly."

### 6.5 Filter tabs

| Tab | Content | PR |
|---|---|---|
| Presets | Radio cards from the shared catalog (screenable examples) with a kind badge. Outlook presets stay hidden until a READY index day exists; the help text explains why (N14) | B2 |
| Quick filter | Pattern family + direction within 1–5 candles; RSI divergence; close above/below SMA 50/200; the outlook row appears with a READY index day. Builds the same rule JSON, shown as chips | B2 |
| Your rule | "Use the rule of one of my custom alerts" (existing `GET /api/custom-alerts`) and "Open in the rule builder"; the embedded editor in PR F | B2, F |

### 6.6 Results

| Column | Content | Sort (each click re-sorts the same result set, §5) |
|---|---|---|
| Stock | Symbol link, name, "Followed" tag | Symbol |
| Close | Close on `dataDay` | — |
| Change | Signed text, colour only as an extra | Yes (default) |
| Outlook | `js.outlookClass.*` label; column hidden until a READY index day exists (N14) | Score |
| Why it matched | Two chips + "+1" | Signal age, conditions met |
| ⋯ | Open stock · Add to watchlist… · Create alert for this stock | — |

No chart or sparkline per row in v1; PR G may add the watchlist sparkline (`watchlists.js:168–186`) if a 4× CPU
throttle check of a 50-row page stays under 50 ms of scripting.

### 6.7 States

| State | Text |
|---|---|
| Ready | "Data: close of Mon 14 Dec 2026 (US)" |
| Members ahead | "12 members have newer data; results use 11 Dec." |
| Preparing (index) | "Tonight's data is being prepared. Results use Fri 11 Dec." / "Pattern and outlook screens for 14 Dec open later tonight" |
| Preparing patterns | "Preparing patterns for 12 stocks; run again in a few minutes." |
| Queued / running | "Waiting: 1 screen ahead" / native `<progress>` + "Checking 240 of 503 stocks…" + Cancel |
| Over 100 matches | "314 match. 100 listed, sorted by change. 214 more: narrow the rule" |
| No matches | "No stocks match on the close of 14 Dec." + a suggestion per rule kind |
| Not checked | Disclosure with reasons (§2.6) |
| All not checked | "No stock in this list has data for the close of 14 Dec yet." + link to keep the list current |
| Quota | "You have used today's 30 screens. Saved results still open. More from 01:00" (local time of 00:00 UTC) |
| Error | Plain message + Try again; the rule stays |

`<progress>` needs no inline style (`style-src-attr 'none'` on this page).

### 6.8 Accessibility and weak GPUs

ARIA tabs; presets as a radio group; table caption, `th scope`, sort buttons with `aria-sort`; one polite status
region updated at most every 3 s; focus moves to the results heading only if it is still on Run; row menus with
`aria-haspopup`/`aria-expanded`, Escape returns focus; 44 px targets on phone. At most 50 rows in the DOM; no shadows,
transitions, blur or animated skeletons on rows; polling changes only status text.

### 6.9 Review

After B2, C and F: screenshots light, dark, phone; then the design critique loop.

#### B2 as built (2026-12-17)

- **Tab names.** The tabs are "Examples" ("Przykłady"), "Quick filter" and "Rule of my alert". "Examples" matches the
  builder's catalog and its note. Four example cards show, then "Show all 10 examples". The chosen card stays in view.
  With all ten open, Run screen sat about five screens down on a 390 px phone.
- **Quick filter.** It offers:
  - a confirmed candlestick pattern;
  - a harmonic pattern whose stop isn't hit;
  - an Elliott Wave signal;
  - RSI divergence (regular, from the zone, confirmed by a turn);
  - the close above or below the 50- or 200-day SMA.

  Each pattern choice takes a direction and the latest 1, 3 or 5 candles.
- **Rule of my alert.** Alerts that check only weekly or monthly closes are listed but disabled, with the reason.
  So are alerts that use insider or Congress trades, and alerts that use the outlook (until a READY index day exists).
- **Row actions.** The row menu has "Open" and "Add to watchlist…". "Create alert for this stock" moves to PR E,
  together with the screen draft (§8), so the builder opens with the rule rather than empty.
- **Sorting.** "Why it matched" sorts by conditions met only for rules that can match in part (an ANY group or ANY
  rule). For all-conditions rules every row has the same count.
- **Announcements.** Progress and results go to a visually hidden status region, at most once every 3 s. The visible
  status line holds only refusals and errors, so the summary isn't shown twice.
- **Preparing patterns on servers without the analysis store.** Without the store (`analysis-store.enabled`, which
  follows the background and schedule switches), a "Preparing patterns" member stays unprepared. Production runs the
  store; review servers with schedules off don't.
- **Design critique (self-run, `design:design-critique`).** Three fixes were made: the folded examples, consistent
  table header sizes, and the conditions sort. Still open for G: on one-condition rules the "Why it matched" chip
  repeats the rule on every row. Showing the measured values (close against the average) would say more.

#### F as built (2026-12-18)

**Changed from §12:** the builder is not embedded in the screener. `custom-alert-builder.js` is one 2,800-line script
bound to its own page (steps, preview, drafts, the assistant's context); embedding it would mean rebuilding it as a
component, the risk §13 names ("Builder changes break alerts"). Instead the builder page has a rule-only mode and the
rule travels between the two pages, as the assistant's and the screen's drafts already did.

- **Rule-only mode**, `/custom-alerts/new?for=screen` (only while `screener.enabled`): heading "Rule for a screen",
  breadcrumb and navigation under Screener, only the conditions step and the preview. The preview's sentence reads as
  a screen does ("A stock matches when, on its latest daily close, …"). The condition picker leaves out insider and
  congressional filings, and the outlook unless the screener passed `outlook=1`; an all-time top or bottom is refused
  before the hand-over. "Screen with this rule" (and Enter) leaves `{savedAt, name, definition}` in
  `localStorage['stockwatch.screener.rule']` and opens `/screener?from=builder`. Nothing is saved as an alert, no
  local alert draft is written or offered, and leaving asks only once the rule was changed.
- **Screener:** the tab is now "Your rule" (the rule of an alert, or one built for the screen). `?from=builder` reads
  the rule once (ignored after 10 minutes) and shows it first as "Name (from the builder)"; the address is cleaned so
  a reload doesn't bring it back. "Edit rule" beside the rule's chips opens the rule-only mode on the current rule
  (`sessionStorage['stockwatch.screen.draft']`, as PR E's draft); "Build one for this screen" opens it empty.
- **Find stocks that match now:** under the builder's preview, a link that leaves the rule as above and opens the
  screener in a new tab, so the alert being edited stays as it is. On an alert's page, "Find other stocks that match
  now" opens `/screener?alert=<id>` with that alert picked; it shows only when a screen can run the rule
  (`ScreenRunService.screenable`: daily, nothing screens can't read, outlooks prepared if it uses them).
- **Design critique:** the rule-only mode first kept "Custom alerts" in the navigation and an alert's preview sentence
  (firing, re-arming); the new-tab link had no visible sign; the alert page offered the link for rules a screen can't
  read. All four fixed. Left as is: Cancel returns to the screener's default tab, not the one the user came from.

#### G as built (2026-12-19)

- **Signal column.** Each match row stores `signalAge`, the daily closes after its newest signal (0: the latest
  close), next to the `latest_signal_at` sort column B1 already wrote. The newest signal is the latest of the passed
  conditions' pattern detection or confirmation, divergence confirmation, or the candle a window condition held on
  (`ScreenEvaluator.latestSignal`, which now also reads `confirmedAt`). The column ("Signal": the day, then "latest
  close" or "N candles ago") shows only for rules that can hold on an earlier candle: a pattern, a divergence, "at
  least once in the last", a sequence. Its heading sorts newest first (`signal,desc`).
- **Sparklines.** Each match row stores the watchlist's sparkline of the last 30 closes (`HomeStocksService.sparkline`)
  and whether it rose. It sits before the close on desktop, and in the close's place next to the change on phones;
  `aria-hidden`, as the close and change say the numbers. Sets computed before G have none.
- **Measured (4x CPU throttle, Edge, a real 53-stock list, 50-row page).** Drawing the sparklines adds no measurable
  scripting: the table rebuilt with and without them took 0–5 ms of script and the same style and layout. The gate
  (under 50 ms of scripting) holds. Found on the way, not from G: attaching the 50-row results table costs 110–1,100 ms
  of style recalculation at 4x (with or without sparklines), likely from the many `:has()` rules the page loads. Left
  for its own investigation.
- **Nightly preset warm-up** (`ScreenPresetWarmup`, `screener.warmup.enabled`, default on). Every 10 minutes it looks
  for indexes whose newest prepared day is READY and not yet warmed on this instance, and computes every preset's
  result set on it, one at a time on a screener thread (never the shared scheduler). It claims sets as a run would, so
  a set someone is computing is skipped and a run that asks meanwhile waits for it. Outlook presets wait for prepared
  outlooks; an UPDATING index waits for its new day. A preset screen of an index then reads a stored set: done at once
  and not a new screen for the quota. Test: 10 presets on a 2-stock Dow day in 292 ms.
- **Weekly universes:** not built in G; the user approved them on 2026-12-19, see "Weekly refresh as built".
- **Design critique:** sparklines aligned down the column. Still open from B2: the "Why it matched" chip repeats a
  one-condition rule on every row.
- **"Why it matched" readings (2026-12-20):** closed the item above. Each chip shows what the stock measured: a price
  against a line as its distance ("10.4% above SMA (200): 608.6"; the price is in the Close column), an indicator as its
  value (and the line it was compared with), a top or bottom as how far from it, a pattern by name and day, a divergence
  as its two readings, and the day when the reading came from an earlier candle of the window. The rule's wording is
  the chip's tooltip; negated conditions keep the rule. "N of M conditions met" shows only when some were not met.

#### Weekly refresh as built (2026-12-19)

The user's decision (2026-12-19): the screener can refresh weekly candles for index stocks, on both plans.

- **Coverage rule enforced (§1.4).** A weekly value on a daily candle is the previous week's, and which week that is
  comes from where the stored weeks begin: without the screen day's own week stored, it was silently the week before
  last. A screen now leaves such a stock "Not checked: Weekly candles out of date" (`WEEKLY_OUTDATED`), and likewise
  "Monthly candles out of date" (`MONTHLY_OUTDATED`) for monthly indicators without the day's month. The list's date is
  the newest weekly or monthly candle. It applies to every screen, watchlists included: on the review copy, 63 of 72
  watchlist stocks had weekly candles ending a week early and were checked with the wrong week before.
- **Nightly weekly refresh** (`screener.refresh.weekly.enabled`, default on, any plan). After an index member's daily
  candles are fresh, the night downloads its newest 260 weeks (1 credit) when its weekly candles don't reach D's week or
  have rows not from Twelve Data within the window: once a week, on the week's first prepared day. Weekly rows that a
  download leaves failing wait 30 days (`screen_member_state.weekly_retry_on`, V117). Stocks only on screened lists are
  left out (the decision named index stocks). Cost: one request per index stock per week (30 on the free plan's Dow,
  about 520 a week for the three indexes, which overlap).
- **Monthly refresh, and screened lists too (2026-12-20).** The user's decision: refresh weekly and monthly candles.
  The same step now keeps monthly candles current (`screener.refresh.monthly.enabled`, default on): the newest 240
  months (1 credit) when they don't reach D's month or have rows not from Twelve Data within the window, so once a
  month, on its first prepared day; rows a download leaves failing wait 30 days (`monthly_retry_on`, V118). Both now
  cover every stock the night prepares, stocks only on screened watchlists included (no longer index stocks only).
  Cost: one request per stock a week and one a month (about 520 and 520 for the three indexes, plus the screened
  lists' stocks, at most 300).
- **Design critique:** the "last data" date of these rows showed the current daily close, contradicting the reason; it
  now shows the newest weekly or monthly candle. When one reason covers every stock not checked, the rows no longer
  repeat it (the line above the list says it), for every reason.

---

## 7. Saved screens and presets

| Item | PR | Detail |
|---|---|---|
| Shared example catalog | Cat (before B2) | `src/main/resources/custom-alerts/examples.json`: id, definition, intervals, trigger mode, `side`, `screenable`; `kinds` is worked out from the definition (`CustomAlertExamples`, which parses every example at startup). Served by `GET /api/custom-alerts/catalog` (built in Cat) and `/api/screens/catalog` (B1); `custom-alert-text.js` keeps its `templates` export but fills it from the catalog response, and each example's `side` replaces `TEMPLATE_SIDES`. Ids stay, so the home page links (`home.html:548–550`) and the assistant reference (`assistant/custom-alerts/reference.md:265–270`) keep working; a test checks every id they name |
| Screenable examples | Cat | 8 of 11: all but `insider-cluster`, `congress-trend` (activity) and `uptrend-pullback` (weekly) |
| Screen-only presets | B2 / C | "Bearish RSI divergence", "Confirmed bullish candlestick today" (B2); "Strong buy outlook" (C, shown with a READY index day) |
| Recent runs | B2 | 7 days |
| Saved screens | D | Name, universe, rule, sort; run, rename, pin, delete; 25 per account; in the account data export (`AccountDataExportService`) |
| Notifications | No | The save dialog says "To hear when a stock starts matching, create an alert" |

Preset cards use the existing note "Examples to learn from and adjust, not recommendations." (`js.ca.templates.note`).

#### D as built (2026-12-18)

- **Paths.** The API lives under `/api/screens/saved`, not `/api/screens`, so it can't be confused with
  `/api/screens/runs` and `/api/screens/catalog`:
  - `GET` lists the account's screens, pinned first, then the most recently changed, with `max` (25);
  - `GET /{id}` reads one screen;
  - `POST` saves one (201);
  - `PUT /{id}` renames one;
  - `PUT /{id}/pinned` pins or unpins one (pinning doesn't count as a change);
  - `DELETE /{id}` deletes one (204).

  They count in the `screen-read` bucket. Another account's screen answers 404.
- **What is saved.** A screen is saved from a run's results ("Save screen…"), with the run's list, canonical rule,
  example id and sort. The rule is checked as a run checks it, so a saved screen always runs.
- **Running one.** A run takes `savedScreenId`. The screen must belong to the account (404 otherwise); the run stores
  the link and sets the screen's `last_run_at`. Re-sorts keep the link, and Recent shows the screen's name.
- **A deleted list** leaves the screen in place, without a list. Its card is disabled and says so; it can still be
  renamed or deleted.
- **Page.** A fourth rule tab, "Saved", has cards like the examples. Choosing a card picks its list as well as its
  rule. Each card has a menu: Pin, Rename…, Delete…. `/screener/saved/{id}` opens the tab on that screen without
  running it.
- **Export.** The account export has a `savedScreens` section.
- **Found on the way:** the Recent menu never showed, because the page read `GET /api/screens/runs` as a bare array.
  It was fixed on B2 (#119).

**Assistant prompt budget.** Shared knowledge files go into every page's prompt (`AssistantKnowledge.java:49`: system,
site map, custom alert reference and recipes), capped by `AssistantKnowledgeTest.java:41` at 65,000 characters; the
Polish custom-alert page is about 64.3 k (project notes). The catalog PR changes no shared text; the screener gets its
own `assistant/pages/screener.md` (B2); a site-map line is added only if the test still passes.

---

## 8. From a screen to a custom alert

Targets are watchlists only (`CustomAlertService.java:95`, `V91__custom_alerts.sql:36`). The builder starts from
`?watchlistId=` (whole list, `ALL_MEMBERS`, `custom-alert-builder.js:2760–2761`) and from `?symbol=` (the stock on each
of its lists that allows custom alerts, `SELECTED`, else it asks for a list; 2750–2758). The rule travels in
`sessionStorage['stockwatch.screen.draft']`, read once when `?from=screen`, like the assistant draft (2531–2540).
`applyDraft` leaves targets alone on purpose (2493–2497), so targets always come from the start parameters and show in
the "Where" step.

| Action | What happens |
|---|---|
| Create alert for the listed matches | Dialog: "Create the list 'Oversold bounce, 14 Dec' with the 100 listed stocks, then open the alert builder?" On confirm, `POST …/watchlist` creates the list from the stored rows in the run's sort, then opens `/custom-alerts/new?from=screen&watchlistId=<new id>` |
| Create alert for the whole watchlist | `/custom-alerts/new?from=screen&watchlistId=<id>`. Disabled with the reason when the list does not allow custom alerts: the `watchlistId` start path does not check `allowedTypes` (2760–2761) while the `symbol` path does (2756), and saving would fail at `WatchlistAllowedSignals.java:23` |
| Create alert for one stock (row) | `/custom-alerts/new?from=screen&symbol=NVDA` |
| Make a list of the listed matches | Same endpoint, without opening the builder |
| Whole index | Not offered: an alert can watch at most 300 stocks per account |

Builder details (N12): the screen draft joins the `dirty` and `blank` conditions (2790–2794) as `assistantDraft` does,
so `offerDraft()` never offers an older local draft over it; it is ignored when `state.id` is set (2725).

- **Room**: `alert-room` returns, for the listed matches, how many are new to the user's monitoring and how many new
  globally, against the 300 and 500 caps (queries as `TrackedInstrumentGuard.java:24–50`). Options that do not fit are
  disabled with numbers. The builder and `CustomAlertService.create` (376, 513) still enforce the caps.
- **Rule**: same JSON; "becomes true" by default; stocks already matching show as matched on save (`V91:98`).
- **Settings note**: with `from=screen` the builder says "Your alert uses your own detection and outlook settings; the
  screen used defaults, so results can differ."
- Labels always say "the 100 listed stocks (of 314 matches)".

#### E as built (2026-12-18)

- **Endpoints.**
  - `GET …/alert-room` answers with:
    - `listed` and `matched`;
    - `alertsLeft` against `custom-alerts.max-active-per-user` (25);
    - `listedMatches`;
    - `watchlist`: the list screened, while it is still the account's, with `allowsCustomAlerts`.

    `listedMatches` and the list's `alert` each give the stocks, how many are new to the account and to the
    deployment, the room each has left, and `fits`.
  - `POST …/watchlist {name}` answers 201 with `{ id, name, stocks }`.
  - Both read the listed matches of a DONE run whose set is still kept: 409 otherwise, like a re-sort.
  - The POST shares the `screen-run` rate-limit bucket.
- **Room.** `TrackedInstrumentGuard.room` is the count `enforceCapacity` uses, without the quota lock.
  `enforceCapacity` now calls it, so the two can't drift.
- **One dialog instead of three actions.** "Create alert…" opens a dialog with two choices: the listed matches
  (through a new list, named in the dialog) or the whole list.
  - Each choice says how many stocks are new to the user's monitoring.
  - A choice that doesn't fit, or a list without custom alerts, is disabled with the reason in numbers.
  - With no active alerts left, the dialog says so and offers nothing.

  "Make a list…" is its own dialog. Afterwards a status line links to the new list, and the list picker gains it.
- **Row.** "Create alert for NVDA" opens the builder with `symbol=`.
- **The draft** goes in `sessionStorage['stockwatch.screen.draft']`:
  - `{ name, description, definition, intervals: ['DAILY'], triggerMode: 'BECOMES_TRUE', runId }`;
  - the name is the example's, the alert's that was screened, or the first condition's.

  The builder:
  - applies it like the assistant's draft, but without the assistant's event;
  - counts it as dirty and not blank, so `offerDraft()` stays quiet;
  - ignores it when editing;
  - shows the settings note with a "Back to the screen" link to `/screener?run=<id>`.

---

## 9. Security, abuse and licensing

### 9.1 Who sees what

| Data | Who |
|---|---|
| A run, its rows, its not-checked list | Only its account; other ids return 404; run ids are random UUIDs |
| Saved screens | Owner |
| Shared result sets, member facts | No direct endpoint; reached only through the reader's own run |
| Signed-out visitors, public or shared screens, export | None |

### 9.2 Abuse

The 100-listed cap is a **soft limit**, a UX choice: by re-sorting, a user can see all of a set's ≤ 600 rows (each
re-sort costs one of the 200). The real protections are sign-in, owner-only results, no export, rate
limits and quotas. Expensive rules: quotas, one active run, queue cap, 2 threads per instance. Credits: screen mode has
no provider path, tested.

### 9.3 Rate limits (`RateLimitFilter.limitFor`, 134)

| Bucket | Path | Limit |
|---|---|---|
| `screen-run` | POST `/api/screens/runs` | 10/min, database-backed |
| `screen-read` | GET `/api/screens/runs/**` and POST `…/sort` | 120/min, local |
| `screen-bulk` | POST `…/watchlist` | 20/hour, database |
| `screen-manage` | `/api/screens` CRUD | 60/min, local |
| `custom-alert-preview` (new, B1) | POST `/api/custom-alerts/preview` (`CustomAlertController.java:279`) | 60/min, local; the preview can call providers for a stock nobody opened (`CustomAlertPreview.java:127–135, 140–147`) |

`limitFor` returns one limit per path; a second one would need an explicit check like `/api/stocks/search`
(`RateLimitFilter.java:56–59`). None is needed.

### 9.4 Quotas (decision 2, R11)

| Quota | Value |
|---|---|
| Computed runs per account per UTC day | 30 |
| All runs per account per UTC day | 200 |
| Per minute | 10 |
| Active runs | 1 |
| Queued runs, all accounts | 50 |
| Computed runs per day, all accounts | `screener.max-computed-runs-per-day` 2,000 |

A run counts as computed when, at POST, no reusable READY set and no COMPUTING set exists for its key. The check and the
insert run in one transaction under `pg_advisory_xact_lock(user_id)`. Cancelled and failed computed runs still count.
A run that reuses or waits counts only toward the 200, as do a re-sort (`…/sort`, never a recomputation) and a re-run
within the hour of a run that queued SCREENED preparations. Two accounts racing for one key both count as computed (safe side).

### 9.5 No CSV export

Individual and free plans are for own use and redistribution needs Enterprise; Yahoo's terms forbid redistribution; an
export would be a daily feed. The 100 cap is not what protects this (§9.2). "Make a list of the listed matches" covers
the need.

### 9.6 Multi-instance

Runs, result sets and prepared members use leases with `skip locked`; the day closes with one conditional update;
quotas and slow rate limits live in the database; polls read the database.

### 9.7 Non-US

Only US indexes; screened-list refresh fetches US members only. Watchlist members outside the US are not checked. The
21 non-US presets stay import-only.

### 9.8 Licence

Twelve Data: individual plans are "One person, for their own use"; outputs that still show prices count as its data;
derived signals shown outside the company need Venture or Enterprise; the free tier is not for commercial use. Decision
5 accepts this for all signed-in accounts until the business plan. `screener.enabled` stays the release switch (on by default since 2026-12-20). The
"what changed today" email would send results out of the app: it needs a licence decision before it is built.

---

## 10. i18n

Keys in `messages.properties` and `messages_pl.properties` (`js.` keys at `/i18n/messages.js`); server messages in
`i18n/server-messages.txt`; glossary `docs/i18n-glossary-pl.md`; plurals `.one/.few/.many/.other`.

| Area | Prefix | About |
|---|---|---|
| Navigation | `sidebar.screener*` | 2 |
| Page, disclaimer | `screener.*` | 5 |
| Universe, states, data age | `js.screener.universe.*` | 20 |
| Filter tabs, quick filter | `js.screener.filter.*` | 25 |
| Screen-only presets | `js.screener.preset.<id>.*`; examples reuse `js.ca.template.*` | 6 |
| Run, progress, data day, preparing | `js.screener.run.*`, `js.screener.data.*` | 25 |
| Results, cap, plurals | `js.screener.results.*` | 25 |
| Not-checked reasons | `js.screener.notChecked.*` | 14 |
| Empty and error states, quota | `js.screener.empty.*`, `.error.*` | 15 |
| Actions, alert dialog | `js.screener.action.*`, `js.screener.toAlert.*` | 25 |
| Saved screens | `js.screener.saved.*` | 15 |
| Builder note | `js.ca.fromScreen.*` | 3 |
| Server messages | `i18n/server-messages.txt` | 15 |

Outlook labels reuse `js.outlookClass.*` (PL "Silny sygnał kupna", `messages_pl.properties:1788`). Glossary additions:
screener → skaner, screen → skan, preset → gotowy filtr, not checked → niesprawdzone, data day → dzień danych.

---

## 11. Tests

| Area | Cases |
|---|---|
| Source (P0) | Both sync paths and `saveAll` write the source; same values with a new source is a change; Yahoo does not overwrite a completed Twelve Data row but fills gaps and the forming candle; a split keeps the source; legacy NULL rows unchanged; daily usage counts per provider |
| Migration | V112 applies with `lock_timeout`; the CHECK rejects an unknown source on insert |
| Rules | Screenable subset; canonical hash; unsupported ids named |
| Data day | Member missing D's candle is STALE (fails with `isStale`); a member with newer data is FRESH for D; watchlist day by half of US members; holiday: only the probe calls the provider; half day FRESH |
| Store (N1, R2) | Warm store: hits = members × families, no misses, zero detector calls; keys come from the same `shared()` code as checks; a miss gives NOT_PREPARED |
| Not checked | EMA(200) on 150 candles; "NOT strong buy" without outlook; Yahoo row among the 1,199 → SOURCE; NULL row: not checked in index, checked in watchlist; Yahoo hourly row → Elliott condition not checked; failing `^GSPC` rows → vote dropped; weekly rows failing → not checked |
| SCREENED (N2) | A fresh unprepared member is queued at SCREENED; `trim()` keeps it; its budget stops claims; the re-run is free toward 30 |
| Watchlist pattern day (T1) | A list with 40 % of members on D and 60 % on D−3 and a pattern rule: `dataDay` = D, the D members are checked, the others STALE, nothing is queued for members ahead of `dataDay`; running again gives the same statuses with no "Preparing" loop |
| Re-sort (T2) | Re-sorting a watchlist run 20 minutes later returns the same `dataDay` and rows, recomputes nothing, leaves the 30 unchanged and uses the `screen-read` bucket |
| No providers | Mocks of market data, Twelve Data and Yahoo services see zero calls in screen mode |
| Parity | For 20 frozen stocks, `matched` equals the preview's latest result for a factory-settings user, counting only members checked by both; borderline indicator cases get a stated tolerance |
| Budget (R3, N11) | Reserve from 7 days of daily usage; override wins; with a 760 limit the job leaves the reserve unused; no Yahoo when the share runs out; a 429 makes the slice return |
| Re-download (N1, N6) | Asks 1,200 bars on the Twelve-Data-only path; a member still failing becomes `SOURCE_PERSISTENT` and is retried monthly, not nightly |
| Pool (R4, N10) | A `channels` task starts within 1 s while universe-day, analysis-store and elliott-history are all busy and a long run is active; no slice sleeps; a leased key is skipped |
| Quotas (R11) | 31 start-and-cancel cycles: the 31st returns 429; reused runs and re-sorts count only toward 200 |
| Races (R15, N15) | Two instances: one computes a set, the other waits; cancelling the only run frees the set at once; the day closes once; 05:00 UTC ends PARTIAL |
| Retention (N4) | A set past `reusable_until` but before `keep_until` still serves its runs and "make a list" |
| API | Flow, 100-match cap, fixed sort per run, not-checked paging, 404 for others' runs and lists, 409, 503, rate buckets incl. preview |
| Screen → alert (N12) | List from stored rows in the run's sort; draft beats `offerDraft()`; ignored with `state.id`; whole-list option disabled when custom alerts are not allowed |
| Catalog | Ids named by `home.html` and the assistant reference exist; `AssistantKnowledgeTest` budget passes |
| Dev subset | `screener.refresh.universes=dow` on mocked Twelve Data: Dow READY, others NOT_PREPARED |
| JS (`node --test`) | `screener.test.cjs`: picker states and data age, presets keyboard, outlook hidden without a READY day, quick filter JSON, poll backoff and pause, cap text, header click posts a re-sort, no `style` attributes; builder `from=screen` read once |
| Browser | `scripts/check_screener_ui.cjs` (Edge and WebKit; sign in once per engine): states in light, dark, phone; 4× CPU throttle; no CSP errors; then design critique |
| Benchmark | §3.6 |

Integration tests get an empty schema and copy what they need (project notes).

---

## 12. Pull requests

| # | PR | Ships | Flag | Size | Risk |
|---|---|---|---|---|---|
| P0 | **Candle source** | V112 (`lock_timeout`, CHECK `not valid`); source on every write path; source change counts as a change; Yahoo never downgrades a completed Twelve Data row; V113 daily provider usage; after a week, the YAHOO-rows measurement | None (always on) | M | Medium: the candle write path |
| A | **Screen engine + benchmark** | `ScreenRules`, `ScreenCandleLoader` (1,199 rows), screen mode of the facts loader (keys stay in `shared()`), read-only `find`, `calculateForScan`, `ScreenDataDay`, `ScreenEvaluator` with all not-checked rules and the full source rule, data-day logic, parity test, hit-count benchmark | None (no entry point) | M | Low–medium: key extraction touches the facts loader |
| Cat | **Shared example catalog** | `examples.json` with `screenable`; builder, home page and assistant ids unchanged; prompt budget checked | None | S | Low–medium |
| M0 | **Watchlist data measurement** | Read-only query on `uptodate_ui`; results recorded in this plan; B2 texts adjusted | — (no code) | XS | None |
| B1 | **Screen API, no UI** | V114; runs with fixed sort and the re-sort endpoint, data-day choice by rule kind (T1), result sets with `reusable_until`/`keep_until`, rows, own executor, quotas, rate limits incl. preview bucket, cancel releasing sets, recent runs, not-checked, leases; SCREENED priority in the store | `screener.enabled` (404 when off) | M–L | Medium |
| B2 | **Screener page (watchlists)** | Page, nav, data-age line, presets and quick filter without outlook, "rule of my alert", results with the 100 cap, preparing message, not-checked, row actions, i18n, assistant page file, JS and browser checks, design critique | `screener.enabled` | L | Medium |
| E | **Screen → alert and list** | `alert-room`, list from listed matches, builder `from=screen` with the N12 details, settings note | `screener.enabled` | M | Medium: builder |
| D | **Saved screens** | V115; CRUD, pin, panel, account export | `screener.enabled` | M | Low |
| C | **Prepared days (indexes, screened lists)**, built as C1 (data) and C2 (screens), §2.12 | V116; `PreparedDayJob` (probe, measured reserve, Twelve-Data-only path with 1,200-bar re-download, hourly re-download, `SOURCE_PERSISTENT`, slices without sleeping, analysis-pool lanes, skipped leased keys, dead tickers), decision 8 refresh, factory outlook with the benchmark rule, outlook presets and column, picker states, `^GSPC` check, dev subset, split hook | `screener.refresh.enabled=false`, `screener.refresh.screened-lists.enabled=false`, `screener.refresh.universes` | L | High: budget and night load; only the Dow subset runs before launch |
| F | **Rule editor on the page** | Builder rule-only mode embedded; "Find stocks that match now" from builder and alert page | `screener.enabled` | L | Medium: 2,801-line builder |
| G | **Measured extras** | Signal-age sort, optional sparkline, nightly preset warm-up, weekly universes if approved | `screener.enabled` | M | Low–medium |

Order: P0 first, so rows record their source as early as possible and the usage history builds up. A gives the numbers.
The catalog comes before the page that reads it. M0 sets expectations before B1. B1 and B2 work on the free plan at no
credit cost; E and D make them a routine. C is the big value but cannot run in production until the paid plan.

Later ideas, reuse only: **market overview** reads `screen_member_facts` for the S&P 500 (signed-in only, no new
credits); **template gallery** is the shared catalog plus nightly preset result sets; **"what changed today"** diffs
two days of result sets per saved screen (licence decision first).

---

## 13. Risks

| Risk | Mitigation |
|---|---|
| Screener refresh pushes alert checks onto Yahoo | Own switches and windows; measured reserve; startup check |
| Yahoo data in screens | Source column and rule over every row read; no downgrade of Twelve Data rows; re-downloads; `SOURCE_PERSISTENT` |
| Store misses read as "no match" or recompute | 1,199-row loader; shared key code; read-only `find`; hit-count test |
| Watchlist screens mostly "not checked" | M0 measurement; SCREENED preparation; data-age line; decision 8 refresh on the paid plan |
| Free plan: followed stocks fall back to Yahoo at night, so watchlist members lose coverage | No-downgrade rule keeps completed Twelve Data rows; P0 measurement shows the size; the paid plan's limits end most fallbacks |
| Source-only rewrites (Twelve Data replacing Yahoo or NULL rows) bump `candle_revisions.generation` (V60 statement triggers), so chart caches (`ChartTechnicalIndicatorService.java:368–394`) and `HistoricalPatternInputs.java:34–40` reload, and `CandleDataChangedEvent` (`MarketDataService.java:427`) wakes its listeners | Happens once per row; P0 checks the listeners and publishes only on price changes if any does real work |
| Run cost estimates wrong | PR A measures before B1 sets the executor and quotas |
| Night CPU and dispatcher threads | Slices coordinate only; CPU on the analysis pool after the checks; no sleeping; extended pool test |
| Mixed trading days in one run | One `dataDay`; FRESH against the cut |
| Builder changes break alerts | Small, tested changes; the rule-only mode comes last |
| Licence (individual or free plan shown to all accounts) | Accepted by decision 5; release switch; no export, no public pages |

---

## Still open

| # | Question | Recommendation |
|---|---|---|
| 1 | Does the Twelve Data plan in use serve `^GSPC`? | Check with one call in PR C; if not, or if its rows fail the source rule, screens drop the market-relative vote and say so |
| 2 | Factory detection settings, a factory outlook without personal signal votes, Elliott without fetched hourly candles: agree? | Yes, with the "Default settings" label and the builder note |
| 3 | Before the night's data is READY, show the previous day? | Yes: value rules at the previous day, pattern and outlook rules only from cached results (§1.7) |
| 4 | `SOURCE_PERSISTENT` rows: delete or keep? | Keep (no delete path) until the logs show how many there are; decide then |
| 5 | Polish name | "Skaner", added to the glossary |
| 6 | "What changed today" email licence | Decide before building it; it sends results out of the app |
| 7 | Index member lists dated 2026-09-15 | A manual update PR each quarter; the page shows the date |
