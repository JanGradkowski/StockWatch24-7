# Charting plan: multi-chart layouts, bar replay and shareable charts

Date: 2026-11-30 · Status: **built and merged** (#90–#106, the last on 2026-12-13). Candle replay was built and then
removed (first note below). Not built: overlays on charts 2–4, the intraday multi-timeframe view (its own plan later)
and public share links (they need a Twelve Data business plan). Before the build, the plan went through a draft, two
independent review rounds against the code (29 findings in round 1, 13 in round 2, all applied) and the user's
decisions. Read from `main` at 419c9ed.

> **Update 2026-12-12: candle replay was removed.** Replay was built (PRs 4–6 and the replay part of PR 11) and then
> taken out at the user's request in the PR that finished multi-chart: the client, `ReplayController`,
> `ReplayService`, the replay overlays, the `asOf` parameters on candles, splits and chart-indicators, and the
> `charts.replay.enabled` flag. The replay sections of this plan stay as the design record. Shared charts keep the
> as-of pieces they use: `CandleCompletionService.asOfCutoff`, `ChartTechnicalIndicatorService.calculateAsOf`,
> `ProviderPolicy.STORED_ONLY`, `SecurityInputValidator.requireChartInterval` and the cut table test
> (`AsOfCutoffsTest` with `src/test/resources/as-of-cutoffs.json`).

> **Update 2026-12-12: PR 12 built the wider grids.** D·W·M passed the frame gate with the 25% headroom on the Iris
> Xe reference GPU (§6 results), so the layout menu also offers **1 + 2** (named "1 large and 2 small") and **2×2**
> ("4 in a grid"). Every chart now has a head row, chart 1 included, so charts side by side start and end on the
> same lines. On a phone, the page's interval buttons act on the chart on screen. A chart added to a layout shows an
> interval the others don't yet (daily, weekly, then monthly). Removing a chart in the middle moves the later charts'
> indicators up with them (before, the chart moving up opened with the removed chart's). The optional overlays on every
> slot were not built.

Path shorthands: `js/` = `src/main/resources/static/js/`, `tpl/` = `src/main/resources/templates/`,
`java/` = `src/main/java/org/example/stockwatch247/`, `db/` = `src/main/resources/db/migration/`.
**(assumption)** marks anything not confirmed in code or on the web.

## A. User decisions

| # | Decision | Where it shows in this plan |
|---|---|---|
| 1 | Start on a **paid individual** Twelve Data plan; move to a **business plan** later if enough users come | §9 states what that means |
| 2 | Share links for **signed-in users only**; the public audience is not built | §4.3, §7; one "later" note in §9 |
| 3 | Intraday (1h, 15m) gets its own plan; the multi-timeframe view is **D · W · M** | §0, §13 |
| 4 | Order: **snapshots → foundation → replay → share links → multi-chart → combining** | §12 |
| 5 | Share links for **US-listed symbols only** while on the individual plan; the dialog says why | §4.3, §5, §9 |
| 6 | **FROZEN only** in v1: prices up to the share date | §3, §4.3 (LIVE, refresh and rotate removed) |
| 7 | Multi-chart ships **2 charts (side by side, stacked) + the 3-chart D · W · M view** first; the 2×2 grid and the 1 + 2 grid come later, after weak-hardware measurements | §2.3, §12 |

Engineering defaults the coordinator set:
- Replay keeps a bounded client buffer.
- A multi-chart layout collapses to the active chart during replay until the cross-feature PR.
- Hard indicator caps per layout, with fills off and volume folded on slots that are not active.
- View counts are approximate, counted in memory.
- Attribution stays neutral.
- Flags `charts.replay.enabled`, `charts.multi.enabled` and `charts.sharing.enabled`.

## B. What the reviews changed

### Round 1 (R1–R29)

Each finding was verified against the code (and R6 against Twelve Data's terms, updated 2026-11-28) before it was
applied. Round 2 found R5, R8, R11 and R15 only partly fixed; their completions are N1, N2–N3, N8 and N6 below.

| Id | Change |
|---|---|
| R1 | Applied. Fractals (`java/service/chartindicator/TrendIndicators.java:155-171`, reads `high[index + offset]`) and Pivots HL (`LevelIndicators.java:43-55`, right bars up to 100) are non-causal. The rule is now "non-causal unless the prefix test proves otherwise" (an allowlist). The prefix test compares points, markers (key, time, price, text), tones and shapes. §8, §11 |
| R2 | Applied. Added a truncated-twin differential test for every `asOf` endpoint, including a per-bar check for `reveal`. Recorded twin responses are committed and replayed by the node harness. §11 |
| R3 | Applied. §2.4 gives the exact enter/exit sequence (alerts suspended → persist flushed → store unsubscribed → swap; then the reverse, with alerts resumed last). The node test asserts zero writes except exactly one PUT, for an edit made just before entering: that edit is legitimate work, and the review's "zero PUT" would lose it |
| R4 | Applied. Starting replay collapses a layout to the active chart and restores it on exit, until PR 11. §2.3, §2.4, browser check |
| R5 | Applied. The token lives in the URL fragment (`/shared-chart#<token>`) and is sent in an `X-Share-Token` header. `sessionStorage` carries it across sign-in through `/shared-chart/sign-in`. `ApiExceptionHandler` redacts `/shared-chart/*` anyway. §4.4, §7 |
| R6 | Applied. Links are limited to US-listed symbols (user decision 5). Attribution is neutral. The non-US and ASX facts and the ToS clauses are in §9, which also states plainly that the individual plan does not cover display to other users |
| R7 | Applied. The primary gates are rAF frame intervals (headed Edge on the Iris Xe reference machine, plus a `--disable-gpu` run as a proxy). CPU throttling is a separate gate. Hard cap of 40 indicators per layout and 12 rendered on slots that are not active. Fills off and volume folded on those slots. Canvases counted per slot. §6 |
| R8 | Applied. As-of inputs get their own 4-entry cache. As-of pattern jobs run through `HistoricalSignalCacheService` database leases under key `REPLAY_V1:asOf=<cutoff>`, purged after 7 days, with a separate permit pool. §4.1 |
| R9 | Applied. Verified in the vendored file: `Gd` → `Kd(…, true)`, and `Zd(!0)` skips the crosshair-move event. `chart-sync` therefore calls `instance.showValuesAt(time)` and `clearValues()` explicitly, and the fake chart in tests does not fire. §2.3 |
| R10 | Applied. One page-level `typeDefaults` object, persisted only by slot 1's manager. §3 |
| R11 | Applied. The server assigns fresh UUIDs and rewrites payload `id`s. Templates are named `truncate(title, 66) + " (shared)"` (`2`, `3`… if taken). Indicator sets over 16 KB are refused. §4.4 |
| R12 | Applied. The client sends `{scope, drawingIds}` per slot and the server reads layouts from `user_chart_layouts`. One limit: 200 drawings per share. §4.3 |
| R13 | Applied for providers: a `ProviderPolicy.STORED_ONLY` for viewer and replay calls, tested with a mock that asserts zero calls. The anonymous-catalog part no longer applies, because viewers are signed in (decision 2) and use `/api/chart-indicators/catalog` |
| R14 | Applied. Chart alerts keep one context per symbol (`Map<symbol, {alerts, managers, syncTimer}>`). §2.2 |
| R15 | Applied. One batched `POST /api/replay/indicators` for all slots, at most once every 2 s while playing, with its own bucket. §4.1 |
| R16 | Applied. The layout owns activation (the core's `pointerenter` assignment, `js/chart-drawing-core.js:1221, 1229`, becomes optional), and the previous chart's pending persist is flushed on every switch. §2.3 |
| R17 | Applied. Slots after the first request `refresh=background`; the open-time budget is measured with the provider stubbed. §4.2, §6 |
| R18 | Applied. `ClipboardItem` gets a Promise, built synchronously in the click handler; support is feature-detected. §7 |
| R19 | Applied. `requireChartInterval` (`1d|1wk|1mo`) on every new input. §4 |
| R20 | Applied. Text is plain only, with no auto-linking. "Shared by a StockWatch user" comes before the byline; impersonating bylines are refused. The dialog says "indicator settings, including formulas". §5, §7 |
| R21 | Applied. Counts are kept in memory per instance and flushed every 60 s. §7 |
| R22 | Applied. The invariant is now "no value derived from bars after D". Shifted and gappy series use `setData`; the others track how many points each step appended. §2.4, §8 |
| R23 | Applied. PR 2 is split into 2a and 2b; the three feature flags are added. §12 |
| R24 | Applied. Higher-interval partial bars are in PR 11 |
| R25 | Applied. A split is knowable once its first post-split bar is before the cutoff (`java/service/CorporateActionService.java:44-51`: `lastTimestamp` is the last pre-split bar). §8 #20 |
| R26 | Applied. The fixed phrase is "odtwarzanie świec", with a glossary entry; bare "odtwarzanie" already means hindsight recomputation (`messages_pl.properties:1043, 1203, 7566`). §10 |
| R27 | Applied. Strings added. §10 |
| R28 | Superseded. LIVE links were dropped (decision 6), so the label is gone |
| R29 | Applied. PR 1 corrects `docs/tradingview-chart-parity-plan.md:17-20`: intraday candles exist in the data layer |

No finding was rejected. R13's anonymous-catalog part and R28 no longer apply because of the user's decisions.

### Round 2 (N1–N13)

Round 2 confirmed the round-1 fixes and checked 15 new claims. The two Major findings were re-verified in the code
before they were applied: `SecurityConfig` has no `exceptionHandling` or `requestCache` rule, and
`HistoricalSignalCacheService.getOrCompute` blocks (`:100-128`).

| Id | Severity | Change |
|---|---|---|
| N1 | Major | An anonymous `/api/**` call gets a **302 to `/login`**, not a 401, and Spring's request cache saves it with its headers in the JDBC session, `X-Share-Token` included. The anonymous shell therefore never calls the API. `SecurityConfig` gets a request cache that skips `/api/**` and a 401 entry point for `/api/shared-chart/**`. The session-table test scans the serialized bytes. §2.5, §7, §11 |
| N2 | Major | As-of pattern jobs use a new **non-blocking** `start`/`peek` entry point in `HistoricalSignalCacheService`, with its own executor and semaphore, one `claim()` attempt and no wait loop. The per-account cap is a database bucket. §4.1 |
| N3 | Minor | The as-of fingerprint is `candleFingerprint(symbol, interval, MIN, cutoff)` (`HistoricalSignalCacheService.java:195-206`), not the candle generation, which changes on every live-candle write. §4.1 |
| N4 | Minor | Replay always runs on slot 1 (overlays, `typeDefaults` writer, page symbol), switched to the active slot's interval. The collapse is never saved, and the flush awaits pending indicator saves. §2.3, §2.4 |
| N5 | Minor | Loading over the 40-indicator cap keeps the extra indicators but doesn't render them. Template apply refuses. A worst-case frame gate is added. §2.3, §6 |
| N6 | Minor | `replay/indicators`: at most 1 request per 2 s in every mode; the bucket allows 45 per minute. §2.4, §4.1, §7 |
| N7 | Minor | `UsListings.isUsListed` fails closed: stored asset, US exchange MIC, USD, equity or ETF, no `^`/`=`/suffix. It is checked at creation and on every viewer request. §4.3 |
| N8 | Minor | The template name is built from the length of the suffix in the viewer's language, so the Polish name fits 80 characters. §4.4 |
| N9 | Minor | `reload()` gets a store-epoch guard, and replay entry awaits an in-flight reload (a 409 during the flush). §2.4, §11 |
| N10 | Nit | The share token is cleared on sign-out by `app-navigation.js`, which every page loads. §2.5 |
| N11 | Nit | The anonymous shell renders without CSRF meta tags, so link-preview bots don't create sessions. §2.5 |
| N12 | Nit | The PL string now uses "odtwarzania świec". PR 6 turns `charts.replay.enabled` on. §10, §12 |
| N13 | Nit | `saveLayout()` returns its status; the share dialog stops if the save failed. §4.3 |

## 0. Findings that change the brief

| Brief | Code | Consequence |
|---|---|---|
| Intervals 15m to monthly | The chart offers D/W/M only (`tpl/stock.html:263-265`; `js/stock-workspace.js:3205-3217, 39-41`) and de-duplicates candles per UTC date (`:1443-1451`). `CandleCompletionService` throws for other intervals (`java/service/CandleCompletionService.java:54-60`), and the candlestick range rejects them (`java/controller/HistoricalCandlestickController.java:44-49`). **But the data layer has intraday:** the validator accepts `1min…60min` (`java/security/SecurityInputValidator.java:20-21`); providers map them (`java/service/MarketDataService.java:604-623`; Yahoo gives 60 days, `java/service/YahooFinanceService.java:844-857`); the anchored volume profile stores 15-minute candles (`java/service/AnchoredVolumeProfileService.java:27`); daily Elliott counts use 60-minute children (`ElliottAlertInputs.java:37-41`). | MTF is D·W·M. Intraday would need the chart, de-duplication, completion and pattern endpoints, not storage. Every new endpoint rejects intraday intervals (R19). |
| Price-scale countdown | None exists (searched `js/*.js`). | Nothing to cut. |
| Live polling per chart | Only the header quote polls (`/live`, 60 s; `js/stock-workspace.js:3125-3203`). | Extra charts add no polling. |
| Snapshots | PNG download exists (`saveChartScreenshot`, `:737-781`, `takeScreenshot(true)`). | Small work: copy, composition, attribution. |
| Assistant | The stock page registers no context hook (`js/assistant.js:254-277`; hooks only in `js/custom-alert-builder.js:2260` and `js/custom-alert-trigger.js:273`). | The model's world knowledge cannot be cut (Q2). |
| Precedents | Several drawing managers with an active one (`js/chart-page-tools.js:30-37, 248-290`); `asOfExclusive` (`java/controller/ElliottWaveHierarchyController.java:35-52`); `firstIncompleteCandleTimestamp(interval, at)` (`CandleCompletionService.java:51-61`). | Reused. |

## 1. Decisions at a glance

- **Order:**
  1. Snapshot.
  2. Foundation: 2a candle store; 2b chart instance; 3 overlays and singletons.
  3. Replay: server, client, pattern overlays.
  4. Share links: server, then UI and viewer.
  5. Multi-chart: A, then B.
  6. Combining.
  7. Wider grids after measurements.
- **Replay cut contract:**
  - There is one date D, meaning the end of trading day D. The cutoff per interval is
    `firstIncompleteCandleTimestamp(interval, D+1 00:00)`.
  - No consumer ever gets a value derived from bars after D.
  - Prefix-stable indicators (on the allowlist, proven by test) may arrive early, through a bounded private reveal
    buffer.
  - Everything else is requested `asOf=D`.
- **Multi-chart:** 2 charts or the D·W·M view, with equal core features. Pattern overlays stay on chart 1. Layouts
  use `user_chart_layouts` scopes, so no migration. Drawings stay per account and symbol.
- **Share links:** signed-in, US-listed and FROZEN only.
  - The 256-bit token sits in the URL fragment; only its SHA-256 is stored.
  - Links expire (30 days by default, 1 year at most) and can be revoked; one migration, **V111** (V110 is taken by `V110__custom_alert_trade_plan_replays.sql`, merged in #89).
  - Viewers can only read; they may copy the chart to their own account.
- **Images:** client-only.
- **Flags:** `charts.replay.enabled`, `charts.multi.enabled` and `charts.sharing.enabled`. Each is read in
  `UserViewModelAdvice` (`java/controller/UserViewModelAdvice.java:33-45`, next to `pwaEnabled`), and its
  endpoints return 404 when it is off. Each stays off while its PRs land and turns on in the PR that completes the
  feature (Q8).

## 2. Architecture

### 2.1 What is per-chart and what is shared today

| Item | Today | Target |
|---|---|---|
| `priceChart`, `priceSeries`, `volumeSeries`, `priceOnlyChart` | top-level `let` (`js/stock-workspace.js:89-97, 200-203`; 105 top-level `let`s) | per instance |
| Candles and paging (`globalCandleData`, `globalVolumeData`, `seenDates`, `isFetching`, `hasMoreHistory`, `oldestTimestamp`) | `:227-236`; 79 references | per-instance `CandleStore`; consumers read `store.bars()` |
| Interval, chart type, scale, splits | `:128, 196-208` | per instance |
| Overlays: Elliott, harmonic, candlestick, anchored volume profile; hover cards; hit targets | `:98-142, 189-194`; DOM `tpl/stock.html:315-409` | `ChartOverlays` on chart 1; one set of hover cards per page |
| Chart height and side width | `:211-218, 916-953` (layout extras) | layout level, still in scope `stock` |
| Quote, alert drafts, demo trades, insider and congressional activity | `:129-132, 238-253, 3125-3203` | page shell |
| DrawingManager | private `new ServerDrawingStore(ticker, …)` (`:1049-1069`) | per instance, `ServerDrawingStore.shared(symbol)` |
| IndicatorManager | constant `LAYOUT_SCOPE='stock'` (`js/chart-indicators.js:10`); catalog per instance (`:476-487`); `typeDefaults` inside each layout (`:1830-1837`) | `scope` option, shared catalog promise, page-level `typeDefaults` (R10) |
| Chart alerts | singleton `context` (`js/chart-alerts.js:15, 385-389`); `follow` drops the unsubscribe (`:391-396`) | one context per symbol (R14); `suspend`/`resume`; `unfollow` |
| Drawing activation | module `activeManager`, set on `pointerenter` (`js/chart-drawing-core.js:18, 1221, 1229`); `keydown` on `document` (`:1233, 1558`) | layout-owned activation (R16) |
| DOM | 306 `getElementById` calls (`tpl/stock.html:271-458`) | slot `<template>` with `data-part`; ids suffixed where ARIA needs them |
| Global listeners | `:5283-5364` | page shell forwards them |
| Theme adapter | wraps `setData` and `applyOptions` only (`js/chart-theme.js:89-123`) | also wraps `update` and `pop` |

Text-based tests move with the code: node tests extract functions from `stock-workspace.js`
(`src/test/js/candlestick-overlay.test.cjs:38`, `harmonic-formation-groups.test.cjs:46`,
`stock-alert-navigation.test.cjs:7`), and `FrontendSecurityTest` has 16 source-text assertions (for example `:1246-1257`).

### 2.2 Modules

| Module | Role |
|---|---|
| `chart-candle-store.js` (new, PR 2a) | Bars, volume, paging and de-duplication; `bars()` (cut view); `appendRevealed`/`popRevealed`. Extracted from `js/stock-workspace.js:1291-1557`. |
| `chart-instance.js` (new, PR 2b) | One chart: series, chart types, price-only view, scale, volume, splits, compare, data window, legends, managers, resize, theme, screenshot canvas. Options `{symbol, interval, scope, readOnly, fetchers, degraded}`. Adds `showValuesAt(time)` and `clearValues()` (R9). |
| `chart-overlays.js` (new, PR 3) | Overlay code moved from `:1559-3112, 3381-3840`. |
| `chart-layout.js` (new, PR 9) | Grid, activation, retargeting, links, persistence, caps, phone mode, replay collapse. |
| `chart-sync.js` (new, PR 10) | Crosshair and time mapping (pure functions). |
| `chart-replay.js` (new, PR 5) | State machine, cutoffs, buffer, replay bar, drawing session sequence. |
| `chart-snapshot.js` (new, PR 1) | Composes the image; download or copy. |
| `chart-share.js`, `shared-chart.js`, `tpl/shared-chart.html` (new, PR 8) | Dialog, Settings list, viewer. |
| `chart-indicators.js` | `scope`, shared catalog, `typeDefaults` injection, `fetchViews`/`layoutSource` injection, `revealTo(D)`, per-view `causal`, `renderLimit` (R7). |
| `chart-drawing-core.js` | `setVisibilityFilter`, `readOnly`, `setFeatures`, `useSessionLayer(store)`/`restoreStore()`, `activateOnHover` option, `StockWatchDrawing.setActive(manager)`. |
| `chart-alerts.js` | Per-symbol contexts; `suspend()`/`resume()`; `unfollow(manager)`. |
| `pattern-range-loader.js` | `asOf` in the cache key and the query (`:45, 53-61`); handles 202. |

### 2.3 Multi-chart

- **Layouts shipped first:**
  - 2 charts side by side;
  - 2 charts stacked;
  - **D·W·M**: three equal columns when the chart area is at least 1,200 px wide, otherwise three stacked rows of
    at least 260 px each.
  - The 2×2 grid and the 1 + 2 grid wait for PR 12, after the measurements in §6. *As built (PR 12):* 1 + 2 puts
    chart 1 on the left at two thirds of the width, with charts 2 and 3 stacked beside it and ending level with it,
    when the chart area is at least 1,200 px wide; otherwise chart 1 sits on top and the other two side by side
    under it. 2×2 is two rows of two. Tablets show chart 1 and the chart picked, side by side; phones show one.
  - *As built (PR 12):* every chart has a head row with its stock and its D · W · M buttons; chart 1's sits above its
    stage in the chart body. Chart 1 can't be removed, so its head row has no remove button.
- **Slots:** `slots[0]` shows the page symbol, and changing it navigates to that stock's page with the layout kept.
  Other slots hold `{symbolMode:'page'|'fixed', symbol, interval}`.
- **Retargeting:** the toolbar, rail and footer act on the active chart (today they bind globally:
  `js/stock-workspace.js:5302-5352`). There is one rail per instance, and only the active one is shown (rails are
  per manager: `js/chart-drawing-ui.js:208-275`).
- **Activation** (R16):
  - `chart-layout` calls `StockWatchDrawing.setActive(manager)` on pointerdown, focus or `Alt+1…2`; managers are
    created with `activateOnHover:false`.
  - On every switch, the previous manager is flushed with `clearTimeout(persistTimer)` and `persist()` (the debounce
    is 350 ms, `js/chart-drawing-core.js:1950-1953`). That stops a sibling's `adopt()` from dropping the edit
    (`:1986-1998`).
- **Drawings:**
  - Same symbol: the instances share `ServerDrawingStore.shared(symbol)` (`:541-560`), and each drawing's
    `intervals` decides where it shows (`:1020-1021`).
  - Different symbols: separate stores.
- **Chart alerts** keep one context per symbol (R14), and each context syncs its own managers.
- **Links:**
  - *Crosshair* (on by default):
    - map time `t` to each other chart (same interval: same `t`; higher: last bar with `ts ≤ t`; lower: first bar
      with `ts ≥ t`);
    - call `setCrosshairPosition(price, time, series)` and **also** `instance.showValuesAt(time)`, because LWC
      5.2.1 does not raise crosshair-move for programmatic positions (R9);
    - on leave, call `clearCrosshairPosition()` and `clearValues()`;
    - charts of another symbol hide their horizontal line;
    - updates are rAF-coalesced, with a re-entry guard.
  - *Time* (on by default): logical range for the same symbol and interval; otherwise the right-edge time is
    aligned and each chart keeps its own bar spacing.
  - *Symbol* (on by default) and *interval* (off by default). D·W·M forces interval off.
- **Degraded slots** (R7): a slot that is not active renders at most 12 indicators. Its legend shows
  "+n hidden while this chart isn't active". Band and cloud fills are off and the volume pane is folded. All of this
  is restored on activation.
- **Hard cap:** 40 indicators per layout (N5).
  - Adding one more is refused with a message.
  - Applying an `INDICATOR_SET` template that would go over 40 is refused with a message.
  - A layout that loads over the cap (for example switching 2h to D·W·M loads `stock.slot3`, or after "Copy to my
    charts") keeps every indicator but renders only up to the cap. The legend says "Over the layout limit: n".
    Nothing is deleted.
- **Overlays:** chart 1 only. Elsewhere the overlay menus are disabled with an explanation.
- **Replay** (R4, N4), until PR 11:
  - Replay always runs on **slot 1**: it owns the overlays, the single `typeDefaults` writer and the page symbol.
    If another slot is active, slot 1 switches to that slot's interval for the replay. If the active slot shows a
    different symbol, the bar offers "Replay {SYMBOL}", which opens that stock's page.
  - Starting replay flushes every other slot (the drawing `persist()` and an awaited `saveLayout()`, whose debounce
    is 900 ms, `js/chart-indicators.js:1839-1842`), disposes them and shows a notice.
  - The collapse is never saved: `stock.multi` is not written while replaying, so the user's layout survives.
  - Exit re-creates the slots from the saved scopes and restores slot 1's interval.
- **Phones (< 700 px):** one chart is rendered at a time, chosen with a segmented control. Tablets get 2.

### 2.4 Replay

```
ReplayController (per page)
  state: off | selecting | paused | playing | ended
  D, speed (1, 2, 3, 5, 10 bars/s), stepInterval = active chart's interval
  cutoff(interval, D) = firstIncompleteCandleTimestamp(interval, D+1) (Java and JS share a fixture table)
  buffer per slot ≤ max(60 bars, 3 s of play): raw bars plus allowlisted (causal) indicator points
```

- **Start:**
  - Collapse the layout to slot 1 (R4, N4; §2.3).
  - Reload each instance with `GET /candles?…&asOf=D`. This skips the provider refresh and the
    `SharedAnalysisStore` lookup (`java/controller/ChartController.java:147-151`).
  - Fill the buffer with `POST /api/replay/reveal`.
  - Call `PatternRangeLoader.reset()`.
- **Step forward:**
  - `series.update(bar)` for price and volume (LWC 5.2.1 has `update` and `pop`, verified in the vendored file).
  - `IndicatorManager.revealTo(D)` appends the buffered allowlisted points.
  - Shifted or gappy series are re-set with `setData` (`ChartTechnicalIndicatorService.java:237-246` skips
    non-finite points and adds future whitespace; R22).
  - Anchored overlay lines get `append()` instead of `reanchor()` (`js/chart-types.js:579-588`).
  - Each step records how many points it appended per series, so a step back pops exactly those.
- **Step back:** `pop(n)` using the recorded counts. Overlay results tagged later than D are hidden.
- **Play:** a timer runs. If a step overruns its slot, several bars are revealed in one frame. Non-causal indicators
  go through `POST /api/replay/indicators` (all slots in one call), at most **once every 2 s in every mode**: playing,
  stepping by hand or pausing. The request is sent on the trailing edge and coalesces the pending slots (R15, N6).
- **Back to live** runs `loadChartData` as today.
- **Drawing session layer** (R3; facts: `ServerDrawingStore.persist` turns ids missing from the array into
  `DELETE`s, `js/chart-drawing-core.js:630-636, 651`; `reload` and `adopt` emit `change`, `:1981, 1995`;
  `chart-alerts.sync` DELETEs alerts whose drawing is missing, `js/chart-alerts.js:358-368`, 1.2 s after a change,
  `:353-356`).
  - **Enter:**
    1. `StockWatchChartAlerts.suspend()`: `clearTimeout(syncTimer)`, then set `paused`, which `sync` and
       `scheduleSync` check first.
    2. Per manager: `clearTimeout(persistTimer)`, `await persist()`, then `await store.flush()`. If the flush hit a
       409, `persist()` started a `reload()` without awaiting it (`js/chart-drawing-core.js:1957-1960`), so also
       await any in-flight reload. `reload()` gets a store-epoch guard: it captures `storeEpoch` and drops its result
       if the epoch has changed, so a late reload can never fill the session layer with account drawings (N9).
    3. `unsubscribeStore()`.
    4. `unfollow(manager)` in chart-alerts; this keeps the unsubscribe that `on()` returns (`:819-822`).
    5. `useSessionLayer(sessionStore)`, which bumps `storeEpoch` and swaps the store, the drawings, the undo and
       redo stacks and the selection. The session store is in memory and mirrored to `sessionStorage`; it never fetches.
  - **Exit:**
    1. Capture the session drawings.
    2. `restoreStore()` (resubscribe), then `await reload()`.
    3. If the user chose Keep: `POST /drawings/import` with fresh ids, then reload again.
    4. Re-follow.
    5. `resume()` alerts last, without scheduling a sync.
- "Show drawings made before replay" shows them read-only through `setVisibilityFilter`, and only those whose every
  point is ≤ D.

### 2.5 Shared chart

`tpl/shared-chart.html` is a Thymeleaf shell at `/shared-chart`. It holds no chart data and is `permitAll`. It renders
`data-signed-in="${showAppNavigation}"`. For anonymous visitors it renders **without** the CSRF meta tags, so
link-preview bots and scanners don't create a JDBC session per visit (N11). `shared-chart.js` does the following:
1. Reads `location.hash`, keeps the token in `sessionStorage` (`stockwatch.share.token`), and removes it from the
   address bar with `history.replaceState`.
2. **Anonymous visitor** (N1): it never calls the API. It shows "Sign in to view this shared chart" at once, linking
   to `/shared-chart/sign-in`.
   - That URL is authenticated, so Spring saves it (the URL alone, with no token) and sends the viewer to login.
   - After sign-in, `PostLoginRedirect` returns there (`java/security/PostLoginRedirect.java:21-24` does not exclude
     it), and the controller redirects to `/shared-chart`, which reads the token from `sessionStorage`.
   - Why not probe the API first: this app has no API entry point, so an anonymous `/api/**` call gets a 302 to
     `/login` (the existing scripts test `response.redirected`, `js/assistant.js:278`). Spring's request cache also
     saves that request, headers included, in the JDBC session, which would store `X-Share-Token` in
     `spring_session_attributes`.
3. **Signed-in visitor:** it calls `/api/shared-chart` with `X-Share-Token`. Both a 401 and `response.redirected`
   (a session that expired meanwhile) count as "signed out" and lead to step 2.
4. The token is cleared on sign-out by `js/app-navigation.js`, which every signed-in page loads, so signing out from
   any page in the tab drops it (N10; the assistant's storage follows the same pattern, `js/assistant.js:50`).

Each instance runs with `readOnly`, `ui:false`, a `SnapshotDrawingStore` and `fetchers` aimed at
`/api/shared-chart/…`.

## 3. Data model and migrations

**Multi-chart: no migration.** It uses `user_chart_layouts` (`db/V86__chart_workspace_state.sql:17-24`; scope regex,
200 layouts and 48 KB per layout: `java/service/ChartStateService.java:24, 28, 31`).

| Scope | Content |
|---|---|
| `stock` (existing) | Slot 1's layout and the page extras; also the page-level `typeDefaults`, written only by slot 1's manager (R10) |
| `stock.multi` | `{version:1, kind:'1'\|'2h'\|'2v'\|'dwm', slots:[{symbolMode, symbol, interval}], links, weights}`; PR 12 adds `'3'` and `'4'` |
| `stock.slot2`, `stock.slot3` | Per-slot indicator layout without `typeDefaults` |

**Drawings: no change.** They stay per account and symbol, with `intervals` per drawing and limits of 1,000 per
symbol and 20,000 per account (`ChartStateService.java:26-27`).

**Replay: not persisted on the server.** `sessionStorage` keeps `{symbol, D, speed}` and the session drawings.
As-of pattern results are cached in the existing `historical_signal_cache` table under `REPLAY_V1` keys (R8, N2,
§4.1). No migration is needed for that.

**`V111__chart_shares.sql`** follows the Telegram token pattern (`db/V106__telegram_linking.sql:3-11`;
`java/service/channel/TelegramLinks.java:84-88, 203-205`).

```sql
create table chart_shares (
    id uuid primary key,
    token_hash char(64) not null unique,        -- SHA-256 hex of a 32-byte token; the token itself is never stored
    owner_id bigint not null references users(id) on delete cascade,
    symbol varchar(32) not null,                -- slot 1, for the owner's list
    title varchar(120),
    snapshot text not null,                     -- JSON ≤ 256 KB (V86 also keeps JSON as text)
    as_of date not null,                        -- every viewer request is cut here (FROZEN only)
    created_at timestamptz not null default current_timestamp,
    expires_at timestamptz not null,
    revoked_at timestamptz,
    view_count integer not null default 0,
    last_viewed_at timestamptz
);
create index chart_shares_owner on chart_shares (owner_id, created_at desc);
create index chart_shares_expiry on chart_shares (expires_at) where revoked_at is null;
```

**Snapshot JSON:**
`{version:1, kind, byline?, note?, slots:[{symbol, interval, currency, chartType, scale, volume, paneHeights, indicators, drawings, visibleRange}], links, catalogVersion}`.
- The server builds it from the owner's `user_chart_layouts` scopes and `user_chart_drawings` rows (R12).
- At most 200 drawings per share. Drawings on indicator panes keep their pane references, and the indicator ids are
  copied with them **(assumption: pane references are indicator ids; to verify in PR 7)**.
- There is no audience or data-mode column (decisions 2 and 6).

**Retention:** an idempotent scheduled delete of rows revoked or expired more than 90 days ago.

## 4. API

New inputs use `requireMarketSymbol` and a new `requireChartInterval` (`1d|1wk|1mo`; R19). JSON bodies stay under
the 64 KB filter (`java/config/SecurityConfig.java:44, 109`).

### 4.1 Replay (`asOf` = ISO date D, from the first stored bar to today − 1)

| Endpoint | Contract |
|---|---|
| `GET /api/stocks/{s}/candles?interval&before&limit&asOf` | Bars with `ts < cutoff(interval, D)`. No `refreshForFirstPage` (`java/service/MarketDataService.java:482-503`) and no `SharedAnalysisStore` lookup. Paging older than the stored history still syncs, as today. |
| `POST /api/replay/reveal` (new) | `{asOf, until, slots[≤ 3]:[{symbol, interval, indicators}]}` → per slot: `bars` with `cutoff(D) ≤ ts < cutoff(until)`, at most 60; values from **allowlisted** indicators for those bars; `nonCausal:[ids]`; `partial` (PR 11). *As built:* also `through` (the last day whose bar is complete: the values are computed as of it, and the next request starts there) and `truncated` (more bars were left). |
| `POST /api/replay/indicators` (new, R15) | `{asOf, slots:[{symbol, interval, from, to, visibleFrom, visibleTo, indicators}]}` (the range fields as on the live chart) → one `IndicatorBatchView` per slot, computed with `asOf`. The client sends at most 1 every 2 s; its own `replay-indicators` bucket allows 45 per minute (N6). |
| `POST /api/stocks/{s}/chart-indicators?interval` | Body gains `asOf`: `to = min(to, cutoff − 1)`. Higher-interval inputs keep only candles complete at D+1 (today `load(symbol, timeframe, to)` keeps the in-progress one, `ChartTechnicalIndicatorService.java:181`). *As built:* the in-progress period is kept as a price-less placeholder for the mapping only, so its bars show the last complete period's value, as the live chart did at D+1. `ProviderPolicy.STORED_ONLY` skips `alignedClose`'s provider call (`:195`; R13). Each view gains `causal`. A separate 32-entry result cache (the live one has 64, `:50`). |
| `GET …/candlestick-patterns/history/range`, `…/harmonic-formations/history/range`, `…/elliott-waves/history/range`, `…/elliott-waves/candidates/range` with `asOf` | See below. |
| `GET /api/stocks/{s}/splits?interval&asOf` | Only splits whose **first post-split bar** is before the cutoff (R25). |
| `GET /api/stocks/{s}/elliott-waves/hierarchy?asOfExclusive` | Exists; the client passes `cutoff('1d', D)`. |
| Outlook, `elliott-cards`, `anchored-volume-profile`, `/live` | Not called in replay (§8). |

**The four pattern ranges with `asOf`:**
- Inputs come from a new `AsOfPatternInputs` cache of 4 entries, never the live 8-entry one
  (`java/service/HistoricalPatternInputs.java:16, 31-47`; R8). It is keyed by the same fingerprint as the results.
- **Not through `getOrCompute`** (N2). That method is synchronous: it takes the shared `computations`
  semaphore of 4 (`java/service/HistoricalSignalCacheService.java:42, 109`) inside a stripe lock, and when another
  instance holds the lease it sleeps in the request thread for up to 6 minutes (`:113-125`). A 44 s Elliott scan
  would park Tomcat threads and starve live overlays.
- **New non-blocking entry point** in the same service:
  `JobState start(identity, fingerprint, Semaphore pool, Executor executor, Supplier<T> work)`, which returns
  `DONE(result) | RUNNING | STARTED`.
  - It first reads the cache. On a hit it returns `DONE`.
  - Otherwise it makes **one** `claim()` attempt, with no wait loop. If the claim succeeds and `pool.tryAcquire()`
    succeeds, the work runs on a bounded single-thread replay executor per instance (pool of 1). The result goes
    through the existing owned-lease write (`:130-137`), so instances dedupe.
  - If the lease is held elsewhere, or the pool is busy, it returns `RUNNING` and starts nothing.
  - `peek()` = `read()` plus a lease lookup; polls call only `peek()` until the client retries the start.
- The detector version is `REPLAY_V1:<version>`. The fingerprint is
  `candleFingerprint(symbol, interval, Long.MIN_VALUE, cutoff)` (public, `:195-206`). It covers exactly the bars the
  computation reads, so writes to today's live candle don't invalidate historical as-of results (N3; the candle
  generation would, because the `V58` trigger fires on every candle write).
- The controller answers `202 {status:"ANALYSING"}` unless the state is `DONE`. The client polls every 2 s.
- One running job per account: a `RequestRateLimiter` database bucket `replay-job:<userId>`, 1 start per 30 s
  (lease keys hold no account, `:305-309`).
- Cleanup deletes `REPLAY_V1` rows after 7 days (the existing cron deletes others after 30, `:286-290`).

### 4.2 Multi-chart

- `GET /api/chart-state/layouts?scopes=stock,stock.multi,stock.slot2,stock.slot3` (at most 8 scopes) →
  `{layouts:[StoredLayout]}`.
- `GET /candles` gains `refresh=background` for slots after the first: it returns stored candles at once and queues
  the refresh on the existing interactive executor (R17).

### 4.3 Share: owner endpoints (signed in, CSRF, `charts.sharing.enabled`)

| Endpoint | Contract |
|---|---|
| `POST /api/chart-shares` | `{expiresInDays ∈ {1,7,30,90,365}, title?, note? (≤ 1,000), byline? (≤ 60), kind, links, slots:[{scope, symbol, interval, visibleRange, drawingIds}]}` → `201 {id, url:"/shared-chart#<token>", expiresAt, asOf}`. The `url` is returned only here. Before calling, the client awaits `saveLayout()`, which now returns its status (today it swallows a failed PUT, `js/chart-indicators.js:1844-1849`). On failure the dialog stops with "Your chart settings couldn't be saved. Try again." (N13). |
| `GET /api/chart-shares` | List without tokens: `id, title, symbol, asOf, createdAt, expiresAt, revokedAt, viewCount, lastViewedAt`. |
| `PATCH /api/chart-shares/{id}` | `{title?, note?, expiresInDays?}` |
| `DELETE /api/chart-shares/{id}`, `POST /api/chart-shares/revoke-all` | Revoke one or all. Another user's share id returns 404. |

**Validation:**
- Every slot symbol, and every `SYMBOL` input such as Compare, must be **US-listed**. A new
  `UsListings.isUsListed(symbol)` **fails closed** (N7). It does not reuse `ChartController.isInconsistentUsMetadata`
  (`java/controller/ChartController.java:612-629`), a metadata-repair heuristic that accepts OTC and country-only
  matches. It requires all of:
  - a stored `StockAsset` (metadata can be missing or `UNKNOWN` until `/meta` has run, `:604-609`);
  - a MIC in `{XNAS, XNCM, XNMS, XNGS, XNYS, XASE, ARCX, BATS, IEXG}` (so OTC is out);
  - currency USD;
  - instrument type equity or ETF;
  - no `^`, `=` or venue suffix (`MarketListingSymbols.mic(symbol) == null`,
    `java/market/MarketListingSymbols.java:12-18, 40-42`). That excludes futures and currency pairs such as `GC=F`
    and `EURUSD=X`, which pass the symbol pattern (`java/security/SecurityInputValidator.java:12`).
  - Anything unknown is refused. The check runs when the link is created and again on every viewer request.
- 100 active shares per account; snapshot ≤ 256 KB; 200 drawings; at most 3 slots.
- Byline rules (R20).
- Errors are English `UserInputException`s, translated through `i18n/server-messages.txt`.

Rotate, refresh, LIVE and the public audience were removed (decisions 2 and 6). A lost link means revoke and create
again; links are shown once by design.

### 4.4 Share: viewer endpoints (signed in, token in the `X-Share-Token` header)

| Endpoint | Content |
|---|---|
| `GET /shared-chart` | The static shell (`permitAll`). |
| `GET /shared-chart/sign-in` | Authenticated; redirects to `/shared-chart`. |
| `GET /api/shared-chart` | The snapshot view, without owner id, email or name. Unknown, expired and revoked tokens all get the same 404 body. |
| `GET /api/shared-chart/candles?slot=n` | Bars in `[visibleFrom − 500 bars, cutoff(as_of))`, at most 2,000. `STORED_ONLY`. No paging beyond the window. |
| `GET /api/shared-chart/indicators?slot=n` | Computed from the snapshot's configs with `to = cutoff − 1`, `STORED_ONLY`. The viewer sends no configs. |
| `POST /api/shared-chart/copy` (CSRF) | Imports the drawings under **fresh UUIDs** (each payload's `id` rewritten; `importDrawings` keeps incoming ids, `ChartStateService.java:99-117`). Saves an `INDICATOR_SET` template named `truncate(title ?? symbol, 80 − suffix.length − 3) + suffix + (n > 1 ? " " + n : "")`, where `suffix` is " (shared)" or " (udostępniony)" in the viewer's language and `n` counts up while the name is taken. That is needed because `saveTemplate` overwrites (`:164-171`) and names are at most 80 characters (`:160`; R11, N8). Sets over 16 KB (`:25`) are refused with a message. |

## 5. UI and UX

Reuse `.view-toggle`, `.chart-control-menu`, `.chart-icon-button` and `.chart-range-button`, and dialogs styled like
`compareSymbolDialog` (`tpl/stock.html:959`).

**Layout menu (View cluster):** 1 chart · 2 side by side · 2 stacked · D · W · M, plus the link toggles. Phones offer
1 and 2 (one visible at a time).

**Slots:**
- A compact header: symbol button (compare-style search, `js/stock-workspace.js:957-1034`), D/W/M switch, maximise
  and remove.
- The active slot gets a 2 px accent outline and `aria-current="true"`. Each slot is `role="group"` with
  `aria-label="Chart 2: MSFT, weekly"`.
- `Alt+1`/`Alt+2` focuses a chart (drawing shortcuts use `Alt+letter`, `js/chart-drawing-core.js:2062-2064`;
  browser conflicts are an **(assumption)** to check).
- Grid splitters use the guide-line drag (`js/stock-workspace.js:4914-4935`).

**Replay bar** (`role="toolbar"`), shown in place of the range presets:

```
[✕ Exit]  [Jump to date ▾]  [⏮]  [▶/⏸]  [⏭]  [1× ▾]   Candle replay · Thu 12 Mar 2020 · Close 61.72   [Back to live]
```

- **States:** Selecting (banner, Esc cancels) · Paused · Playing · Ended · Loading · Error (Retry) · Collapsed-layout
  notice.
- **Keyboard:** `Shift+→`, `Shift+←`, `Shift+↓`; ignored in inputs, dialogs and resize handles. A polite live region
  announces D on step and pause.
- **Phones:** two rows with 44 px targets.
- **Entry:** "Candle replay" in the chart panel actions (`tpl/stock.html:276-284`).
- **While replaying:**
  - The header shows D's close.
  - The side panel, the Technical analysis tab and the Ticker alerts tab show a placeholder.
  - Demo trades, chart alerts, alert actions, the anchored volume profile and the assistant are disabled, each with
    a "Not available in candle replay" tooltip.
  - Overlay toggles show "as of D" chips. Elliott offers "Analyse waves at this candle".

**Snapshot menu (the camera button):** Download image · Copy image · Share link….
- For non-US symbols, *Share link…* is disabled with "Links can only be shared for US-listed stocks and ETFs for
  now, because other markets need extra data licences."
- **Share dialog:**
  - expiry;
  - what's included (drawings, "indicator settings, including formulas", charts);
  - title, note, and an optional byline;
  - on create: the link with Copy, plus "Copy the link now; it isn't shown again".
- **Settings → Shared charts:** list, Revoke, Revoke all.

**Shared page:**
- Title; "Shared by a StockWatch user" followed by the byline; the note as plain text (R20).
- "Prices up to {date}" and a Read-only badge.
- Fit, Data window, Download image, Copy to my charts, Open {SYMBOL} in StockWatch.
- Footer: "Market data: third-party providers · personal, non-commercial use · not investment advice".
- **Error states:** link unavailable (404); "Prices for this chart couldn't be loaded"; a slot without data.

## 6. Performance on weak GPUs

The project's figures show frames limited by the GPU, not the main thread. 30 overlay indicators took 10 ms of main
thread but a 28 ms frame interval on Iris Xe (`docs/tradingview-chart-parity-implementation.md:240-252`).
`Emulation.setCPUThrottlingRate` slows JavaScript, not raster or compositing (R7). So frame intervals are the
**primary** gate.

| Gate | Target | How |
|---|---|---|
| **Frame interval (primary)** | Pan with the time link on, a crosshair sweep across all slots, and replay play at 5 bars/s, with each slot carrying volume plus 5 indicators. p50 ≤ 20 ms and p90 ≤ 33 ms for 2 charts and for D·W·M | rAF intervals in **headed** Edge on the Iris Xe reference machine (the one used for the existing figures), best of 3 rounds |
| **Frame interval, worst case** (N5) | D·W·M at the caps: 30 indicators on the active slot + 12 + 12 on the others. p90 ≤ 50 ms; if it fails, lower the caps (not the gate) | same harness |
| Software-raster proxy | the same runs no worse than 1.5× the single-chart software-raster baseline | Edge with `--disable-gpu` |
| CPU (separate gate) | median main thread ≤ 16.7 ms per pan step unthrottled; ≤ 33 ms at 4× throttle; crosshair ≤ 6 ms / 24 ms | CDP trace, as in today's check (`docs/tradingview-chart-parity-implementation.md:213-219`) |
| Canvases per slot | counted and reported per slot; a test fails if a slot exceeds the measured single-chart count + 2. The review estimates about 4 per pane plus 4 for the time axis; to be measured | `querySelectorAll` per `.chart-slot` |
| Backing store | ≤ 1.25 × the single-chart total for the same grid area at DPR 2 | sum of `width × height × 4` |
| JS heap | +≤ 60 MB for D·W·M compared with 1 chart | CDP `JSHeapUsedSize` |
| Indicators | **hard** 40 per layout; slots that are not active render ≤ 12, without fills and with volume folded; 30 per chart (`js/chart-indicators.js:1864`) | UI and layout tests |
| Open time | D·W·M interactive ≤ 2.5 s with stored data and the provider stubbed; slot 1 paints first; others use `refresh=background` (an interactive refresh can wait 8 s: `MarketDataService.java:34`) | `performance.mark` |
| Replay step | ≤ 8 ms median unthrottled and ≤ 33 ms at 4× (1 chart, 5 indicators, 50 drawings); counted `setData` calls only for shifted or gappy series | CDP trace; node counter |
| Snapshot | composite ≤ 4,096 px on its longer side and ≤ 16 M pixels; intermediate canvases released | node test |
| 2×2 and 1 + 2 (PR 12) | only if D·W·M meets the frame gate with 25% headroom | the same harness |

*Results (2026-12-12, after the fixes below).* Headed Edge with the GPU on the development laptop, on mains power,
1440 × 1000, dark theme; every slot carries volume and 5 indicators; crosshair and time links on; frame intervals in ms,
best of the runs:

| Layout | Pan p50 / p90 | Crosshair sweep across all slots p50 / p90 | Before the fixes (pan · sweep) |
|---|---|---|---|
| 1 chart | 16.7 / 16.7 | 16.7 / 16.8 | 16.7 / 33.4 · not measured |
| 2 side by side (chart 2 weekly) | 16.7 / 16.8 | 16.7 / 16.8 | 33.2 / 66.7–83.2 · 33.3 / 50 |
| D·W·M | 16.7 / 16.8 | 16.7 / 16.8 | 49.9 / 66.5 · 33.3 / 50 |

The fixes, found with CPU profiles and a style-invalidation trace:
- Drawing hit tests read each pane's size from its last paint instead of `clientWidth`/`clientHeight`, which forced a
  layout for every drawing pane on every pointer move, and skip panes without drawings (`js/chart-drawing-core.js`).
- Legend values are edited in place. Rebuilding their spans on every crosshair move made the browser re-check the
  page's `body:has(...)` rules and restyle all ~2,400 elements each frame; now it restyles about 7. The legend layer
  also has `contain: strict` (`js/chart-indicators.js`, `css/chart-workbench.css`).
- The crosshair link pauses while a chart is dragged; the time link still moves the other charts
  (`js/stock-multi-chart.js`).

Open time: 229 ms for one chart and 1,741 ms for two (both under 2.5 s). The software-raster proxy and the 4× CPU
runs were first measured in PR 12 (below).

*Results, PR 12 (2026-12-12).* The development laptop draws with its Intel Iris Xe by default, the reference GPU, so
the figures above are already on it. Same setup as above. Software raster is Edge with `--disable-gpu` (SwiftShader).
CPU work per step is timed as `scripts/check_stock_chart_ui.cjs` times it (the event handlers, the frame's animation
callbacks, then style, layout and paint), with the pointer events sent in the page and the crosshair following the
pointer as it does in use. Medians in ms; bold misses its gate:

| Layout | Frames with GPU: pan · sweep (p50 / p90) | Frames, software raster: pan · sweep | CPU per pan step: 1× · 4× | CPU per crosshair step: 1× · 4× | Open |
|---|---|---|---|---|---|
| 1 chart | 16.7 / 16.8 · 16.7 / 16.8 | 16.7 / 16.7 · 16.7 / 16.7 | 3.9 · 19.1 | 3.0 · 8.5 | 178 ms |
| 2 side by side | 16.7 / 16.8 · 16.7 / 16.7 | 16.7 / 16.7 · 16.7 / 16.7 | 5.7 · **41.2** | 3.9 · 14.0 | 803 ms |
| D·W·M | 16.7 / 16.8 · 16.7 / 16.8 | 16.7 / 16.7 · 16.7 / 16.7 | 7.8 · **50.5** | 4.0 · 20.8 | 1,559 ms |
| 1 + 2 (in rows at 1440 px) | 16.7 / 16.7 · 16.7 / 16.8 | 16.7 / 16.7 · 16.7 / 16.7 | 10.6 · **55.7** | 4.3 · 21.5 | 1,390 ms |
| 2×2 | 16.7 / 16.8 · 16.7 / 16.8 | 16.7 / 16.7 · 16.7 / 16.7 | 14.2 · **69.0** | 4.9 · **26.8** | 1,774 ms |

- **Headroom (the PR 12 condition):** D·W·M with 7 indicators per chart instead of 5 and the CPU 1.25× slower still
  pans at 16.7 / 16.7 and sweeps at 16.7 / 16.8. Frames are capped by the 60 Hz display, so the real margin is larger
  than these figures show. At the caps (30 + 12 + 12 indicators) the p90 is 16.7 (gate 50).
- **Software raster:** every layout matches the single-chart baseline (gate: no worse than 1.5×).
- **Canvases** 20 for chart 1 and 19 for each other chart (gate: single + 2). **Backing store** about 8 MB in every
  layout, as the charts share one area. **Heap** 10.9 MB for one chart and 23.6 MB for 2×2 (+12.7 MB; gate +60).
- **Missed:** the 4× CPU gate (33 ms) for every layout of two or more charts, and the 4× crosshair gate (24 ms) for
  2×2. Each linked chart redraws on every pan step, so the work grows with the number of charts; frames hold on this
  laptop because its CPU is fast. On a CPU four times slower, two linked charts would pan at about 24 fps and 2×2 at
  about 14. The 2-chart and D·W·M layouts from PR 10 miss it too; it was first measured here. Not fixed in PR 12;
  fixed after it by pacing the linked charts (below).

*Pacing, after PR 12 (2026-12-12).* Three causes, found with CPU profiles, repaint counts per chart and a trace of
the renderer's main-thread time:
- Every linked chart redraws in full on every frame of a drag, and each range set in code costs Lightweight Charts
  5.2.1 **two** full redraws: it applies the range while painting, and that queues another paint for the next frame
  (`setVisibleLogicalRange` and `scrollToPosition` alike; a bare chart does the same). A drag that moves every frame
  hides the second one; a single change pays it.
- Work on every frame that did nothing: legend colours were written on every crosshair move (the check compared with
  `style.color`, which reads back as `rgb(…)`); legend rows were looked up once per indicator; every price label built
  a `JSON.stringify` key to find its number format, because English pages are tagged `en-GB` and the `en` shortcut
  never ran; the price axis asked `matchMedia` on every label; and the Elliott and harmonic hit targets read the
  stage's `clientWidth` after the legends changed, which made the browser lay the page out again on every frame.

- A linked chart's crosshair was set again, and its legends rewritten, on every pointer move over another chart,
  though a weekly chart's bar changes on about one daily move in five and a monthly chart's on one in twenty-one.

The fixes: the five frame costs are gone (`js/chart-indicators.js`, `js/chart-instance.js`, `js/stock-workspace.js`,
`I18nScriptController`). A linked chart's crosshair is set only when its bar or the price changes, and its legends
only when its bar does. And the time link **paces** the linked charts once a drag's frames run long
(`js/stock-multi-chart.js`): after three frames over 25 ms the linked charts follow one at a time, with two frames
between that redraw only the dragged chart, and all catch up on the frame after the pointer is released. While frames
stay short nothing changes. With pacing, a frame of a drag carries at most one linked chart's redraw, so every layout
costs about what two charts cost.

Same setup as PR 12's table. This laptop's speed swings from run to run with background load and clock speed (the old
code's 2-chart figure below is 29.6 ms; in PR 12's run it was 41.2), so old and new code ran in **one** run, layout by
layout in turn, the old files served in place of the new. Medians in ms, old → new:

| Layout | CPU per pan step: 1× · 4× | CPU per crosshair step: 1× · 4× | Frames with GPU, new: pan · sweep (p50 / p90) | Open, new |
|---|---|---|---|---|
| 1 chart | 3.8 → 3.8 · 18.6 → 18.2 | 3.0 → 3.0 · 9.5 → 8.0 | 16.7 / 16.8 · 16.7 / 16.7 | 203 ms |
| 2 side by side | 5.6 → 5.4 · 29.6 → 26.1 | 3.9 → 3.2 · 12.3 → 8.8 | 16.7 / 16.7 · 16.7 / 16.8 | 871 ms |
| D·W·M | 8.1 → 7.8 · **40.3** → 28.0 | 4.0 → 3.8 · 16.8 → 14.1 | 16.7 / 16.8 · 16.7 / 16.8 | 1,187 ms |
| 1 + 2 | 8.3 → 8.1 · **42.6** → 28.5 | 4.1 → 3.5 · 16.9 → 13.5 | 16.7 / 16.8 · 16.7 / 16.7 | 1,254 ms |
| 2×2 | 10.6 → 9.8 · **51.2** → 28.4 | 4.8 → 3.8 · 23.4 → 14.3 | 16.7 / 16.7 · 16.7 / 16.8 | 1,253 ms |

- **Every 4× gate now passes** (pan 33 ms, crosshair 24 ms). Across four runs of this kind the new code's 4× pan
  medians were 26–33 ms in every layout but once (1 + 2 at 37.3 ms; 32.3 when run again), against 30–64 ms for the old.
  The trace's main-thread CPU time, which other programs' load does not change, fell per 4× pan step from 8.8 to 7.4 ms
  (2 charts), 11.9 to 8.3 (D·W·M), 12.1 to 8.7 (1 + 2) and 15.6 to 8.6 (2×2).
- **Unchanged:** frames hold at 16.7 / ≤ 16.8 in every layout, D·W·M with headroom (7 indicators, CPU 1.25× slower)
  included; canvases, backing store and heap as above. After a slow drag on D·W·M, the three charts end on the same
  ranges with the new code as with the old, and hovering draws the same legends and canvas pixels on 2 charts, D·W·M
  and 1 + 2.
- **Left:** while pacing is on, each linked chart moves on every third frame with 2 charts, every sixth with 3 and
  every ninth on 2×2, until the pointer is released. Lightweight Charts' second redraw after each range change is
  still paid; avoiding it needs a change in the library.

**Server load:**

| Action | Requests | Provider impact |
|---|---|---|
| Open D·W·M | per slot: candles, splits, 1–2 indicator batches; slot 1 also ~10 pattern chunks. About 20 in total, well under `stock-data` (120 per minute, `java/security/RateLimitFilter.java:157-159`) | one symbol; slots after the first refresh in the background; cooldowns `application.properties:44-45` |
| Replay play | 1 `reveal` per ~60 bars; 1 `replay/indicators` per 2 s; patterns on pause | none |
| Elliott as-of | can take tens of seconds (`docs/pattern-detection-remediation.md:111-140`) | none; leased, 1 permit per instance |
| Viewers | candles and indicators (cached) | none (`STORED_ONLY`) |

## 7. Security

**Tokens:**
- 32 bytes from `SecureRandom`, base64url, carried in the **URL fragment**. Fragments are never sent to servers,
  proxies or referrers.
- They travel only in `X-Share-Token`, and only their SHA-256 is stored.
- `sessionStorage` carries the token across sign-in, so the JDBC saved request (`PostLoginRedirect.java:20`)
  contains only `/shared-chart/sign-in` (R5). That holds only because the anonymous shell never calls the API (N1,
  §2.5). As defence in depth, `SecurityConfig` adds:
  - `.requestCache(c -> c.requestCache(<a cache that skips /api/**>))`. `PostLoginRedirect` already discards `/api/`
    targets (`:21-24`), so nothing is lost, and no API request (with its headers) is saved in the session again;
  - `.exceptionHandling(e -> e.defaultAuthenticationEntryPointFor(new HttpStatusEntryPoint(UNAUTHORIZED),
    <matcher for /api/shared-chart/**>))`, so these endpoints answer 401 instead of redirecting to the login page.
- Lookup is by hash. Unknown, expired, revoked and deleted-owner links all get one 404 body.

**Access:**
- Every `/api/shared-chart/**` call needs sign-in (`SecurityConfig.java:72`).
- `/shared-chart` is the only new `permitAll` path, and it serves a shell with no data.
- Viewers read only the snapshot's slots; nothing takes a symbol, an interval or a config from them.

**Revocation:** every request re-checks `revoked_at`, `expires_at` and the owner account in the database, with no
cache. Account deletion cascades. Settings offers "Revoke all".

**Must not leak:** owner identity (only "Shared by a StockWatch user" and the optional byline); alerts; demo trades;
watchlists; follows; outlook; assistant chats; overlays and pattern preferences; drawings that were not selected;
other symbols; drawing ids (new on copy). Tests scan viewer JSON for the owner's email, first name and id.

**Owner text (R20):**
- Plain text, no auto-linking, rendered with `textContent`.
- A byline is refused if it contains "stockwatch", "support", "admin", "administrator", "pomoc" or "wsparcie",
  in any case.

**Logs (R5):** `ApiExceptionHandler` logs `getRequestURI()` in 10 places (calls starting near lines
`58, 74, 84, 108, 117, 129, 136, 143, 152, 158`).
A `LogSafePaths.of(request)` helper masks the segment after `/shared-chart/` and `/api/shared-chart/`, as defence in
depth for hand-typed old-style URLs. Proxy logs see no token, because it is in the fragment.

**Rate limits** (in `RateLimitFilter`):

| Bucket | Limit | Counted |
|---|---|---|
| `chart-share-create` | 20 per hour per account | in the database |
| `shared-chart-data` | 120 per minute per account | locally |
| `shared-chart-miss` | 20 per 10 minutes per account, checked in the controller through `RequestRateLimiter` | in the database |
| `replay-reveal` | 60 per minute | locally |
| `replay-indicators` | 45 per minute (the client sends at most 30) | locally |
| `replay-analysis` | 30 per hour (Elliott), 240 per hour (other families) | locally |
| `replay-job:<userId>` | 1 as-of job start per 30 s per account | in the database |

**View counts (R21):** a per-instance in-memory counter, counting once per (share, account) per hour in a local
LRU, flushed every 60 s with `view_count = view_count + n`. The counts are approximate.

**CSP:**
- The shared shell adds `/shared-chart` to the `style-src-attr 'unsafe-inline'` allowlist, which Lightweight Charts
  needs (`java/security/CspNonceFilter.java:24-30`). Nothing else changes: `connect-src 'self'` and
  `frame-ancestors 'none'` stay.
- **Snapshot export:**
  - Canvases are same-origin and fonts self-hosted (`static/css/tokens.css:6-26`), so the canvas is not tainted.
  - Download uses a `blob:` navigation, as today (`js/stock-workspace.js:770-779`).
  - The dialog shows the preview canvas itself, not a `blob:` `<img>`, so `img-src` stays `'self' data:`.
  - Copy is Safari-safe (R18): `navigator.clipboard.write([new ClipboardItem({'image/png': new Promise(r => canvas.toBlob(r, 'image/png'))})])`,
    built synchronously in the click handler. It is feature-detected with `ClipboardItem.supports?.('image/png')`
    and falls back to download.

**Headers** on `/shared-chart` and `/api/shared-chart/**`: `X-Robots-Tag: noindex, nofollow, noarchive`, robots meta,
`Referrer-Policy: no-referrer` and `Cache-Control: no-store`.

**Replay and multi-chart surfaces:**
- `asOf` is validated.
- Every new endpoint accepts only `1d|1wk|1mo` (R19).
- Pattern work is leased and capped.
- The reveal span is capped. `reveal` never returns bars at or after `cutoff(until)`.

## 8. Replay correctness: every data path and how it is cut

The invariant is: **no value shown or requested may derive from bars after D** (R22). Forward-shifted points with
times after D are allowed when they derive only from bars ≤ D.

Notation: **C** = client cut (the store holds no bar after D); **S** = server `asOf`/`to`; **H** = hidden or
disabled.

| # | Path | Where | Cut | Notes |
|---|---|---|---|---|
| 1 | Price series, all types | `js/stock-workspace.js:355-361` | C | `update`/`pop` |
| 2 | Price-only views | `:523-544` | C | rebuilt from cut closes |
| 3 | Volume | `:306-313` | C | the adapter wraps `update`/`pop` |
| 4 | Allowlisted (causal) indicators | `js/chart-indicators.js:727-729` | S then C | `reveal` only; `revealTo(D)` |
| 5 | Non-causal indicators, **including Fractals and Pivots HL** (R1) | same | S | `replay/indicators`, at most once per 2 s while playing; "Updates when paused" in the legend |
| 6 | Higher-timeframe inputs | `ChartTechnicalIndicatorService.java:173-188`; mapping `ChartIndicatorEngine.java:36-46` | S | drop the in-progress higher candle at D+1 |
| 7 | Compare and symbol inputs | `:192-211` | S | `STORED_ONLY` |
| 8 | Indicator-on-indicator | `:280-304` | S/C | causal only if every member is allowlisted |
| 9 | Visible-range indicators | `ProfileIndicators.java:52-56`; `js/chart-indicators.js:677-681` | S | non-causal |
| 10 | Shifted outputs and future whitespace | `:116, 237-246` | S | `setData` on reveal (R22) |
| 11 | Elliott structures and candidates | `ChartController.java:350-383`; `selectNonOverlappingStructures` (`java/service/ElliottWaveDetectionService.java:256-259`) | S, on demand | leased; 202 and polling; tagged with `asOf` |
| 12 | Elliott hierarchy | `asOfExclusive` | S | as 11 |
| 13 | Elliott cards | `js/stock-workspace.js:1592` | H | |
| 14 | Candlestick scan and outcomes | `HistoricalCandlestickController.java:38-59`; `js/stock-workspace.js:3626` | S, on pause | |
| 15 | Harmonic formations and outcomes | `ChartController.java:385-399`; `js/stock-workspace.js:1975-2024` | S, on pause | if p95 > 1.5 s, on demand like Elliott **(assumption)** |
| 16 | Card outcome maths | `:2941-2978` | C | |
| 17 | Pattern-range client cache | `js/pattern-range-loader.js:45, 53-55` | C | key includes `asOf`; `reset()` on enter and exit |
| 18 | Chunk ends and padding | `js/pattern-range-loader.js:13`; `js/stock-workspace.js:144-165` | S | harmless under the server cut |
| 19 | Anchored volume profile | `AnchoredVolumeProfileService.java:27, 110-112` | H | |
| 20 | Split markers | `js/stock-workspace.js:845-876`; `CorporateActionService.java:44-51` | S | first post-split bar < cutoff (R25) |
| 21 | Outlook, newest signals, side panel | `js/stock-overview.js:119-140`; `TechnicalOutlookController.java:59-106` | H | |
| 22 | Header quote | `js/stock-workspace.js:3173-3196` | H/C | shows D's close |
| 23 | Legends | `:1114-1134` | C | |
| 24 | Data window | views and candles | C/S | |
| 25 | Autoscale, last-price line | LWC | C | |
| 26 | Time scale, `fitContent`, "All" | `:672-689`; `js/chart-drawing-core.js:1504` | C | |
| 27 | History prefetch | `js/stock-workspace.js:1509-1521` | — | older bars only |
| 28 | Drawing visibility | `js/chart-drawing-core.js:1018-1023` | C | session layer (§2.4) |
| 29 | Magnet and bar maths | `:875-890, 1236-1257` | C | |
| 30 | Tools computing from later bars | bars provider | C | |
| 31 | Chart alerts | `js/chart-alerts.js:353-396` | H | suspend and unfollow (R3); `?chartAlert=` ignored (`js/stock-workspace.js:692-718`) |
| 32 | Assistant | `js/assistant.js:254-277` | H | Q2 |
| 33 | Demo trades | `js/stock-workspace.js:5186-5281` | H | |
| 34 | Snapshot in replay | `saveChartScreenshot` | C | header "Candle replay · as of D" |
| 35 | Share in replay | — | H | |
| 36 | Other slots of a layout | `chart-layout` | H until PR 11 | collapsed (R4) |
| 37 | Crosshair and time links | `chart-sync` | — | inactive while collapsed |
| 38 | Split-adjusted history | `db/V78__corporate_action_adjustments.sql` | — | documented limitation (Q5) |
| 39 | Navbar notifications | app-wide | — | not chart data; stays live |

**Causality classification** (R1) happens on the server, per configuration:
- A configuration is causal only if its definition is on `ChartIndicatorCausality.PREFIX_STABLE` **and** it has:
  - no negative shift (offsets go to −500, `IndicatorDefinition.java:92`; centred DPO, `MomentumIndicators.java:232-234`;
    Ichimoku lagging span, `TrendIndicators.java:45-50`);
  - no shapes;
  - no `visibleRangeDependent`;
  - no ZigZag;
  - an allowlisted base for a higher-timeframe version.
- Everything else is non-causal, including `WILLIAMS_FRACTALS` and `PIVOT_POINTS_HL`.
- The formula indicator (history offsets ≥ 0, `FormulaIndicator.java:395`) joins the allowlist only if the test
  proves it.
- *As built (PR 4):* the shift rule is stricter: **every** output shift must be 0. A forward offset is causal too, but
  its points past the newest bar cannot be revealed one bar at a time, so it is recalculated with the non-causal ones.
  The prefix test proved 92 types (defaults, 3 seeded sets and every choice option and switch); `COMPARE` fails it (it
  rebases at the first loaded bar), as do DPO, Ichimoku and every type with shapes or a visible range. A configuration
  that reads another indicator is causal only if that one is.

## 9. Market-data licensing

**Verified on the web (2026-11-30):**
- **Twelve Data Terms of Use** (twelvedata.com/terms, last updated 2026-11-28):
  - The licence covers "Internal Use … solely for Customer's internal business purposes" (§2.1).
  - Display to third parties is allowed only "as expressly permitted by your Subscription Tier" (§2.2(b)).
  - External display and redistribution are allowed only "if and as expressly authorized" by an add-on or a
    written agreement, "including compliance with attribution requirements" (§2.2(e), §2.4).
  - Redistribution to third parties is restricted (§2.3(b)), and Free Tier data may not be used commercially
    (§2.3(l)).
- **Twelve Data, "Commercial and personal usage"** (support article, modified 2026-11-27):
  - Individual plans are "intended strictly for personal or internal use".
  - Business plans allow "commercial display … subject to exchange licensing".
  - Redistribution needs a separate agreement.
  - Price data for regions outside the United States needs additional approval for commercial use.
  - ASX: "Any external use, including redistribution, requires an additional license directly from ASX".
- **Twelve Data pricing:** Basic is 8 credits per minute and 800 per day, "internal non-display usage". Showing
  data to customers, app users or the public requires a business plan.
- **Yahoo Terms of Service:** forbids automated collection without permission (2(d)(ix)), building databases or
  feeds from its data (2(d)(x)), commercial reuse (2(e)), reproduction and distribution (2(h)) and high-volume
  activity (2(m)).
- **Lightweight Charts docs:** IChartApi (`takeScreenshot` includes "the top layer and primitives";
  `setCrosshairPosition` is meant for syncing charts) and the sync-crosshairs example.

**From the code:**
- Yahoo is reached through the unofficial `query1.finance.yahoo.com` endpoints with a browser user agent and a
  referer (`java/service/YahooFinanceService.java:69, 459-463`).
- Candles carry no provider column, so Yahoo bars cannot be filtered.
- The app lists 24 non-US venues, including ASX (`java/market/MarketListingSymbols.java:12-18`).
- No Twelve Data attribution is shown near charts (`stock.dataProvidedBy` is used only for API Ninjas,
  `tpl/stock.html:749`).

**What this means, plainly:**
- **Twelve Data's individual plans are for personal use.** A multi-user app that shows prices to its signed-in
  users falls outside an individual plan's terms, **regardless of sharing**. Signed-in share links do not change
  that category: they are more display to the same kind of audience.
- The user plans to start on a paid individual plan and move to a business plan later. Until then, the app's
  multi-user display is outside the individual plan's terms, which is the user's risk to accept. The plan keeps
  sharing from adding a new category:
  - links go only to signed-in users;
  - only US-listed symbols, because non-US and ASX data need approvals even on a business plan;
  - frozen data;
  - neutral attribution.
- **Images** are the user's own export, as the existing PNG already is; they carry the neutral attribution line.
- **Later, needs a business plan:** a public ("anyone with the link") audience. It would also need a per-candle
  `source` column, so that Yahoo-sourced bars are never shown publicly (Q4).

## 10. i18n (EN / PL)

Template text goes in `messages*.properties`; script text uses `js.*` keys (`java/i18n/I18nScriptController.java:31,
46-61`). Counts use plural forms or the colon form (`docs/i18n-glossary-pl.md:19-21`). Server errors go in
`i18n/server-messages.txt`.

**Glossary additions:**
- bar replay = **odtwarzanie świec**: always the full phrase, because bare "odtwarzanie" already means hindsight
  recomputation (`messages_pl.properties:1043, 1203, 7566`; R26);
- layout = *układ wykresów*;
- crosshair = *kursor krzyżowy*;
- share = *udostępnij*;
- drawing = *rysunek*.

| Area | EN | PL |
|---|---|---|
| Layout | Layout · 1 chart · 2 side by side · 2 stacked · Daily, weekly, monthly | Układ wykresów · 1 wykres · 2 obok siebie · 2 jeden pod drugim · Dzienny, tygodniowy, miesięczny |
| | Link symbol · Link interval · Link crosshair · Link time (scroll and zoom) | Wspólny symbol · Wspólny interwał · Wspólny kursor krzyżowy · Wspólny zakres czasu (przewijanie i powiększenie) |
| | Chart {0}: {1}, {2} · Active chart · Maximise · Restore layout · Remove from layout · Change symbol | Wykres {0}: {1}, {2} · Aktywny wykres · Powiększ · Przywróć układ · Usuń z układu · Zmień symbol |
| | Signal overlays are available on the first chart. · Phones show one chart at a time. | Nakładki sygnałów są dostępne na pierwszym wykresie. · Na telefonie widać jeden wykres naraz. |
| | This layout already has 40 indicators. Remove one first. · Hidden while this chart isn't active: {0} | Ten układ ma już 40 wskaźników. Najpierw usuń jeden. · Ukryte, gdy wykres nie jest aktywny: {0} |
| | Over the layout limit: {0} · This set would take the layout past 40 indicators. | Ponad limit układu: {0} · Ten zestaw przekroczyłby limit 40 wskaźników w układzie. |
| Replay | Candle replay · Start candle replay · Choose a start date or click a candle · Jump to date | Odtwarzanie świec · Rozpocznij odtwarzanie świec · Wybierz datę początkową lub kliknij świecę · Przejdź do daty |
| | Next candle · Previous candle · Play · Pause · Speed · 1× · 2× · 3× · 5× · 10× · Candles per second: {0} | Następna świeca · Poprzednia świeca · Odtwarzaj · Wstrzymaj · Tempo · 1× · 2× · 3× · 5× · 10× · Świece na sekundę: {0} |
| | Candle replay · {0} · Close {1} · Candle replay · as of {0} (image header) | Odtwarzanie świec · {0} · Zamknięcie {1} · Odtwarzanie świec · stan na {0} |
| | Back to live · Exit candle replay · Newest completed candle reached | Wróć do bieżących danych · Zakończ odtwarzanie świec · To najnowsza zamknięta świeca |
| | Couldn't load the next candles. Try again. · Retry · Not available in candle replay | Nie udało się wczytać kolejnych świec. Spróbuj ponownie. · Ponów · Niedostępne podczas odtwarzania świec |
| | Candle replay works on one chart for now; the other charts come back when you exit. · Replay {0} | Odtwarzanie świec działa na razie na jednym wykresie; pozostałe wrócą po jego zakończeniu. · Odtwarzaj świece {0} |
| | Analysis is hidden during candle replay so it doesn't reveal later prices. | Analiza jest ukryta podczas odtwarzania świec, żeby nie zdradzała późniejszych cen. |
| | Analyse waves at this candle · Analysing… · As of {0} · Updates when paused | Analizuj fale na tej świecy · Trwa analiza… · Stan na {0} · Aktualizuje się po wstrzymaniu |
| | Show drawings made before replay · Keep the drawings made during replay? Drawings: {0} · Keep · Discard | Pokaż rysunki sprzed odtwarzania świec · Zachować rysunki z odtwarzania świec? Rysunki: {0} · Zachowaj · Odrzuć |
| | Choose a date after {0}. · The assistant is off during candle replay. | Wybierz datę późniejszą niż {0}. · Asystent jest wyłączony podczas odtwarzania świec. |
| | Shift+→ next candle, Shift+← previous, Shift+↓ play or pause | Shift+→ następna świeca, Shift+← poprzednia, Shift+↓ odtwarzaj lub wstrzymaj |
| Snapshot | Download image · Copy image · Image copied · This browser can't copy images, so the image was downloaded. | Pobierz obraz · Kopiuj obraz · Skopiowano obraz · Ta przeglądarka nie kopiuje obrazów, więc obraz został pobrany. |
| | Market data: third-party providers · personal, non-commercial use · not investment advice | Dane rynkowe: zewnętrzni dostawcy · do użytku osobistego, niekomercyjnego · to nie jest porada inwestycyjna |
| Share dialog | Share link… · Expires · 1 day · 7 days · 30 days · 90 days · 1 year | Udostępnij link… · Wygasa · 1 dzień · 7 dni · 30 dni · 90 dni · 1 rok |
| | Only signed-in StockWatch users can open this link. | Link otworzą tylko zalogowani użytkownicy StockWatch. |
| | Links can only be shared for US-listed stocks and ETFs for now, because other markets need extra data licences. | Na razie można udostępniać tylko akcje i fundusze ETF notowane w USA, bo inne rynki wymagają dodatkowych licencji na dane. |
| | Included: drawings: {0}, indicator settings (including formulas): {1}, charts: {2} | Zawiera: rysunki: {0}, ustawienia wskaźników (w tym formuły): {1}, wykresy: {2} |
| | Title (optional) · Note (optional) · Signature (optional) · Create link · Copy link · Link copied | Tytuł (opcjonalnie) · Notatka (opcjonalnie) · Podpis (opcjonalnie) · Utwórz link · Kopiuj link · Skopiowano link |
| | Copy the link now; it isn't shown again. · People with this link can see these drawings and notes. | Skopiuj link teraz — nie zostanie pokazany ponownie. · Osoby z tym linkiem zobaczą te rysunki i notatki. |
| | Your chart settings couldn't be saved. Try again. | Nie udało się zapisać ustawień wykresu. Spróbuj ponownie. |
| Settings | Shared charts · Views: {0} · Expires {0} · Turn off link · Turn off all links · No shared charts yet | Udostępnione wykresy · Wyświetlenia: {0} · Wygasa {0} · Wyłącz link · Wyłącz wszystkie linki · Nie udostępniono jeszcze żadnego wykresu |
| | Turn off this link? People who open it will see that it's unavailable. | Wyłączyć ten link? Osoby, które go otworzą, zobaczą, że jest niedostępny. |
| Shared page | Shared chart · Read-only · Prices up to {0} · Shared by a StockWatch user · Signature: {0} | Udostępniony wykres · Tylko do odczytu · Ceny do {0} · Udostępnione przez użytkownika StockWatch · Podpis: {0} |
| | Sign in to view this shared chart · Copy to my charts · Copied drawings: {0} · Open {0} in StockWatch | Zaloguj się, aby zobaczyć udostępniony wykres · Kopiuj do moich wykresów · Skopiowane rysunki: {0} · Otwórz {0} w StockWatch |
| | This chart link isn't available. It may have expired or been turned off. · Prices for this chart couldn't be loaded. | Ten link do wykresu jest niedostępny. Mógł wygasnąć lub zostać wyłączony. · Nie udało się wczytać cen tego wykresu. |
| | {0} (shared) (template name) | {0} (udostępniony) |
| Server errors | You have too many active links. Turn one off first. · A shared chart can have at most 200 drawings. · Choose a replay date between {0} and {1}. | Masz za dużo aktywnych linków. Najpierw wyłącz jeden z nich. · Udostępniony wykres może mieć najwyżej 200 rysunków. · Wybierz datę odtwarzania świec od {0} do {1}. |
| | Only US-listed stocks and ETFs can be shared for now. · This signature can't be used. Choose another. · This indicator set is too large to copy. | Na razie można udostępniać tylko akcje i fundusze ETF notowane w USA. · Tego podpisu nie można użyć. Wybierz inny. · Ten zestaw wskaźników jest za duży, aby go skopiować. |
| | Analysing… (status for 202) · Daily, weekly or monthly candles only. | Trwa analiza… · Tylko świece dzienne, tygodniowe lub miesięczne. |

## 11. Tests

**Java** (isolated schema: `src/test/java/.../support/IsolatedDatabaseContextCustomizerFactory.java`):
- **`ReplayCutoffsTest`:** a JSON table of D values (Friday, Saturday, month end, the 31st, a holiday) mapped to
  D/W/M cutoffs. It must agree with `CandleCompletionService`, and the node test reads the same file.
- **`ChartIndicatorCausalityTest`** (R1). For each type on `PREFIX_STABLE`:
  - inputs: defaults plus 3 seeded random sets, skipping those the configuration rules mark non-causal;
  - data: a synthetic 1,500-bar daily series with W/M versions, in trending and ranging shapes, cut at 5 points;
  - at every bar ≤ cut, the full-series and prefix results must match: **series points (|Δ| ≤ 1e-9), markers
    (key, time, price, text), tones and shapes**;
  - non-allowlisted types are run too and reported, so the allowlist grows only on purpose;
  - `WILLIAMS_FRACTALS` and `PIVOT_POINTS_HL` must fail the prefix check, which keeps the test honest.
- **`AsOfTwinIntegrationTest`** (R2). For candles; chart-indicators (including higher-timeframe, compare and
  indicator-on-indicator); splits; the four pattern ranges; and the hierarchy:
  - compare the response with `asOf=D` on the full fixture against the response without `asOf` on a twin fixture.
    The twin keeps daily bars ≤ D and W/M candles with `ts < cutoff(interval, D)`, and its `CandleCompletionService`
    has a fixed `Clock` at D+1 (package-private constructor, `CandleCompletionService.java:37-40`);
  - the two JSON documents must be identical;
  - `reveal`: the values for each bar t must equal the `asOf=t` twin.
  - The canary check stays as a cheap extra: bars after D carry close = 999,999.
  - *As built (PR 4):* the twin's higher timeframes also hold the period in progress, built from the daily bars ≤ D,
    as a provider returned it at D+1; only the chart's own interval is cut at `cutoff(interval, D)`. Without it the
    live mapping would show bars of the forming period a value one period older than the live chart did. The twin
    covers candles (every page), splits, the whole catalog with defaults and the higher-timeframe, compare and
    indicator-on-indicator cases; the pattern ranges and the hierarchy join it in the PR that gives them `asOf`.
- **Recorded fixtures:** in record mode (`-Dreplay.fixtures.record=true`, like `design.preview.capture`), the twin
  test writes its responses to `src/test/resources/replay-fixtures/`. In normal runs it asserts that the committed
  fixtures still match.
- **`ProviderPolicyTest`:** a provider mock asserts zero calls for viewer and replay calculations (R13).
- **`ChartShareServiceIntegrationTest`:**
  - create, list, revoke, revoke-all and expiry;
  - caps and limits;
  - the token never stored: an anonymous visit with the token (and, separately, an anonymous `/api/shared-chart`
    probe carrying `X-Share-Token`), then a sign-in round trip, then a scan of every column of `chart_shares` and of
    `spring_session_attributes` **as bytes**, because session attributes are serialized (R5, N1);
  - US-only checks: `.AX`, `.L`, `^GSPC`, `GC=F`, `EURUSD=X`, an OTC symbol, a symbol without stored metadata and a
    non-US Compare input are all refused; an ADR on XNAS is allowed (N7);
  - snapshot built from layouts and drawing rows;
  - cascade and cleanup.
- **`SharedChartControllerTest`** (MockMvc):
  - the shell's `permitAll` and headers; no CSRF meta tags and no session created for an anonymous visit (N11);
  - `/api/shared-chart/**` needs sign-in and answers an anonymous call with 401, not a redirect (N1);
  - the token comes only from the header (a path token gives 404);
  - one 404 body for all invalid states;
  - JSON scanned for the owner's PII;
  - the window cap;
  - `copy` gives fresh ids, template-name suffixes and refuses sets over 16 KB (R11);
  - CSRF; IDOR; 429s.
- **`ApiExceptionHandlerTest`:** paths are redacted in all 10 log calls.
- **Feature flags:** 404 when off; the page model flags.
- Plus `SecurityInputValidatorTest` (`requireChartInterval`, `asOf`), `CspNonceFilterTest`, `RateLimitFilterTest`,
  `ChartStateServiceIntegrationTest` (multi-scope GET), PL key parity and `HistoricalSignalCacheService`:
  `REPLAY_V1` purge; `start` returns `RUNNING` without waiting while another owner holds the lease; it never touches
  the live `computations` semaphore; `peek`; the `candleFingerprint(…, cutoff)` key survives a write to a later
  candle (N2, N3).

**Node** (`npm test`):
- **`replay-lookahead.test.cjs`:**
  - fakes: an LWC that records every `setData`, `update`, `pop`, `setMarkers` and `createPriceLine` and never fires
    crosshair events (R9); a `fetch` that serves the **recorded twin fixtures**;
  - 500 seeded sequences of start, step, back, play, speed changes and exit;
  - asserts the §8 invariant on every recorded value, legend and data-window string and drawing bar;
  - every request must carry `asOf ≤ D` (or be a `reveal` call with `until` ≤ the buffer limit);
  - `PatternRangeLoader` keys must contain `asOf`;
  - a step back pops exactly the recorded counts.
- **`replay-drawings.test.cjs` (R3):**
  - fake `fetch`, chart-alerts and DrawingManager;
  - sequence: edit a drawing 100 ms before entering replay → enter → draw → move → exit with Discard;
  - expect **exactly one** PUT (the pre-entry edit, flushed in step 2) and **zero** other PUT, PATCH or DELETE to
    `/api/chart-state/*` and `/api/chart-alerts*`;
  - Keep instead expects exactly one `/drawings/import`.
  - A 409 on the pre-entry flush: the late `reload()` result is dropped by the epoch guard, and the session layer
    stays empty of account drawings (N9).
- `chart-replay.test.cjs` (state machine, buffer, speed fallback, keys, cutoff fixture); `chart-sync.test.cjs`
  (mapping, `showValuesAt`, guard); `chart-layout.test.cjs` (activation flush, caps, degraded slots, replay
  collapse and restore, scopes, `typeDefaults` single writer); `chart-alerts-contexts.test.cjs` (per-symbol sync);
  `chart-snapshot.test.cjs` (sizes, attribution, ClipboardItem Promise path); `chart-theme.test.cjs`
  (`update`/`pop`).
- The text-extraction tests are ported (§2.1).

**Browser** (`scripts/check_stock_chart_ui.cjs` extended; new `scripts/check_shared_chart_ui.cjs`; Edge and WebKit,
since Firefox is blocked locally):
- layouts 2h, 2v and D·W·M; links; activation; caps; phone; light and dark; EN and PL;
- replay start, step, back, play, end and exit, including collapse and restore of a 2-chart layout (R4);
- the canary never appears on the price axis or in legends before it is revealed;
- share dialog (a US and a non-US symbol); the shell → sign-in → back flow with the token kept; the unavailable page;
- each engine signs in once and reuses `storageState` (sign-in is limited to 10 per 15 minutes);
- screenshots, then the project's design critique.

**Performance:** the §6 gates in a separate script, run on the reference machine.

## 12. Phases and PRs

Sizes: S < 300 changed lines, M 300–900, L 900–2,000, XL > 2,000 (mostly moves).

| # | PR | Ships | Risk | Size |
|---|---|---|---|---|
| 1 | Snapshot | `chart-snapshot.js`; camera menu (download, Safari-safe copy); neutral attribution; parity-doc interval fix (R29); i18n | Low | S |
| 2a | Candle store | `chart-candle-store.js`; every consumer reads `store.bars()`; flags plumbing (`charts.*.enabled` in the page model); text tests ported; browser and perf gates | Medium | L |
| 2b | Chart instance | `chart-instance.js` (one instance; the page passes its elements in); indicator manager `showValuesAt`; `showValuesAt`/`clearValues`; gates | High | XL |
| 3a | Singletons | Indicator `scope`, shared catalog, single `typeDefaults` writer; chart-alerts per-symbol contexts, `suspend`/`resume`/`unfollow`; drawing `setVisibilityFilter`, `readOnly`, `setFeatures`, session layer (`SessionDrawingStore`, store-epoch guard, `pendingReload`), `setActive` and `activateOnHover`; instance uses `ServerDrawingStore.shared`; theme adapter `update`/`pop`; two-instance smoke test (node; the browser one comes with PR 9's second chart) | Medium | M |
| 3b | Overlays module | `chart-overlays.js`: the Elliott, harmonic, candlestick and volume-profile overlays move out of `stock-workspace.js`, bound to one instance (split from PR 3 so each half stays reviewable; nothing needs it before PR 9) | Medium | L |
| 4 | Replay server | `requireChartInterval`; `asOf` on candles, splits (R25) and chart-indicators (higher-timeframe drop, `STORED_ONLY`, allowlist `causal`); `reveal`; `replay/indicators`; separate caches; buckets; causality, twin and provider tests; recorded fixtures | Medium | L |
| 5 | Replay client (one chart) | `chart-replay.js`, replay bar, incremental updates with counts, drawing session sequence (R3), header and disabled features, side-panel placeholder; overlays hidden; look-ahead and drawings tests; browser and perf checks; `charts.replay.enabled` on when 5 and 6 are done | High | L |
| 6 | Replay overlays | `AsOfPatternInputs`; non-blocking `start`/`peek` in `HistoricalSignalCacheService` with its own executor and pool (N2); `candleFingerprint(…, cutoff)` keys (N3); `REPLAY_V1` rows, 202, `replay-job` bucket; candlestick, harmonic, Elliott and hierarchy as-of; `PatternRangeLoader` `asOf`; twin tests for patterns; **turns `charts.replay.enabled` on** (N12) | Medium (CPU) | M |
| 7 | Share server | V111; `ChartShareService`; `UsListings`; owner API; header-token viewer API; `STORED_ONLY`; in-memory view counts; `LogSafePaths`; cleanup; tests | Medium | M |
| 8 | Share UI and viewer | Dialog (US-only message; stops on a failed `saveLayout()`); Settings list; `/shared-chart` shell with fragment token and the sign-in round trip (no API call while anonymous, no CSRF meta); `SecurityConfig` request cache skipping `/api/**` and 401 entry point for `/api/shared-chart/**` (N1); token cleared on sign-out in `app-navigation.js`; read-only instance; headers; CSP allowlist; Copy to my charts; browser checks; `charts.sharing.enabled` on | Medium-high | L |
| 9 | Multi-chart A | `chart-layout.js`: the slot `<template>` with `data-part` (moved here from 2b, where one chart needed none); 2h and 2v; activation and flush; retargeting; slot headers; symbol and interval links; scopes and multi-scope GET; `refresh=background`; hard caps, over-cap loading and degraded slots (N5); phone mode; **replay collapse to slot 1, never saved** (R4, N4) | High | L |
| 10 | Multi-chart B | `chart-sync.js` (crosshair with `showValuesAt`, time link); **D·W·M view**; date-range link; frame-interval, software-raster and CPU gates; `charts.multi.enabled` on. *As built:* slots that are not active lose band and cloud fills but keep volume: folding the volume pane made the price pane jump on every activation. The first frame measurements failed for 2 charts and D·W·M; three fixes brought them to the single-chart figures (§6 results) | Medium | M |
| 11 | Cross-feature | Replay across the layout: one D, partial higher-interval bars from `reveal`, collapse removed; share layouts with 2–3 slots; composite image. *As built (with 10 in one PR):* share links carry the whole layout (2–3 charts), the camera makes one image of every chart, and the layout is saved when the page closes (a keepalive request). Replay across the layout was built and then removed with candle replay (top note) | Medium | M |
| 12 | Wider grids | 2×2 and 1 + 2, only if D·W·M passes §6 with 25% headroom; optional overlays on every slot. *As built:* D·W·M held 60 fps with the headroom on the Iris Xe reference GPU (§6, PR 12 results), so 1 + 2 and 2×2 shipped; overlays on every slot were not built. The same PR gave chart 1 a head row, made the phone's interval buttons follow the chart on screen, and had new charts add an interval not yet shown | Medium | M |

**Why this order:**
- The user chose replay first.
- PRs 2a, 2b and 3 are the shared refactor; splitting them keeps each one reviewable and revertible (R23).
- Replay's server cut is reused by FROZEN links (PR 7).
- Multi-chart, the largest GPU risk, comes last, on a stable instance model.
- The flags let a release switch a feature off without a revert.

## 13. Still open (the user's other decisions are in §A)

| # | Decision | Recommendation |
|---|---|---|
| Q1 | Get Twelve Data's written answer on display to signed-in users before the app has users beyond the owner? | Yes. It costs one email and settles whether the paid individual plan covers today's multi-user display; sharing doesn't change the answer (§9). |
| Q2 | Assistant during replay | Disable it: the model knows later events. A context hook with an "as of D" instruction can come later. |
| Q3 | Yahoo fallback for data shown to other users | Add a per-candle `source` column (one migration) before the business-plan widening, or stop showing Yahoo-only symbols to others; keep neutral attribution meanwhile. |
| Q4 | A public link audience later | Only on a business plan with external display rights, after Q3; out of this build. |
| Q5 | Split-adjusted prices in replay hint at later splits | Accept it and document it in the replay help text. |
| Q6 | Indexes (`^…`) on share links | Excluded by the fail-closed US rule (§4.3). Index values often need the index provider's own licence **(assumption)**, so keep them out even after the business plan unless that licence covers them. |
| Q7 | Drawings made in replay | A session layer with Keep or Discard on exit; pre-replay drawings hidden by default. |
| Q8 | Feature flag defaults in production | Off while PRs land; on in the PR that completes each feature; production can turn any of them off. |
| Q9 | Share expiry | 30 days by default, 1 year at most, extendable through `PATCH`. |

| Risk | Mitigation |
|---|---|
| Regressions from PRs 2a and 2b | Split moves, ported tests, gates before and after, flags |
| Causality mistakes | Allowlist proven by the prefix test; twin test; recorded fixtures in the node harness |
| GPU-bound frames on weak hardware | Frame-interval gates, hard caps, degraded slots, 2×2 deferred |
| Elliott as-of CPU | Database leases, 1 permit per instance, rate limit, 7-day purge |
| Drawings or alerts deleted by a store swap | Fixed sequence; the zero-writes test |
| Token exposure | Fragment and header; no API call while anonymous; request cache skips `/api/**`; log redaction; hash only; session-table byte scan |
| Licensing | Signed-in, US-only, FROZEN, neutral attribution; Q1 and Q3 |
