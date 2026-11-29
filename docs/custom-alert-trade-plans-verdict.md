# Verdict: stop losses and targets for custom alerts

Judge: independent, read-only. Repository at `main` 20c3f7e. Database: SELECT only, on `uptodate_db`.

## (a) Winner

**Plan 4**, by a narrow margin over Plan 2 (7.65 against 7.58).

Plan 4 has the most correct trade rules. It checks the gap against the levels the notification announced, so "not filled on a gap" applies to all three stop types. It also has the soundest storage (a 1:1 plan table with lifecycle constraints, following the `elliott_stage_trade_plans` precedent), explicit versioning, and an equivalence test that pins the reuse of `planAtStop`/`resolveProtective`. Its weak points are defaults and display: a capped-2R default, R figures in the builder preview, and an "entry" fact that is really the trigger close. Plan 2 has the right answer for each of these, and they are small, local changes. Plan 2's own gaps would need structural rework: V5-style gap rules, a 15-column widening of `custom_alert_events`, and an argued-for, unfixed split bug.

## (b) Scores

| Criterion (weight) | Plan 1 | Plan 2 | Plan 3 | Plan 4 |
| --- | ---: | ---: | ---: | ---: |
| Fit with and accuracy about the codebase (25%) | 7.5 | 7.5 | 7.5 | 8.0 |
| Correctness and testability of the trade rules (20%) | 7.0 | 7.5 | 7.5 | 8.5 |
| Honesty of results (15%) | 6.0 | 7.5 | 9.0 | 6.5 |
| User clarity (15%) | 6.5 | 8.0 | 7.0 | 7.0 |
| Simplicity and delivery risk (15%) | 8.5 | 6.5 | 5.0 | 6.5 |
| Completeness against the required sections (10%) | 9.5 | 9.0 | 9.5 | 9.5 |
| **Weighted total (out of 10)** | **7.38** | **7.58** | **7.48** | **7.65** |

Short reasons:

- **Plan 1** reuses the most and is the smallest: one class, JSON plus 5 columns, and no new builder step. However, its signature "Follow the rule" side is wrong for Elliott Wave III and V ends, in the default path. It shows the pattern-specific "Structural stop has been preserved" text for ATR and percent stops. It averages from 5 trades and mixes projections into the headline. It keeps the capped-2R default, which makes about 90% of plans projection only.
- **Plan 2** has the best wording and the best default (a time exit), backed by data. It shows levels, not R, in the builder, and it is careful about channel facts. Against that, it widens `custom_alert_events` by 15 columns behind a complex check, re-implements the resolution loop, follows the V5 gap semantics, and argues that `close_price` should stay unscaled.
- **Plan 3** is the most honest: one position per stock at a time, matched-at-save triggers excluded, size tiers, baselines, and a strict hindsight gate. It is also the heaviest to deliver (6 phases, a bootstrap, an any-day replay). Its gap rule is ambiguous, and its rule that deleted triggers still count conflicts with the engine.
- **Plan 4** has the best rules, storage and tests. It loses honesty points for R statistics in the builder preview, and clarity points for the 2R default and the "Entry" fact.

## (c) Verification log

T = true, F = false, P = partly true. Paths are relative to `src/main/java/org/example/stockwatch247/` unless they start with `src/`, `docs/` or `db:`.

### Point 1: visibility and reuse

| Claim | Verdict | Evidence |
| --- | --- | --- |
| `TradeRiskPolicy` is package-private | T | `service/TradeRiskPolicy.java:9` `final class TradeRiskPolicy` |
| `TradeOutcomePolicy` is package-private | T | `service/TradeOutcomePolicy.java:7` |
| `TradeExecutionService` is package-private (Plan 2 says the class is) | P | The class is `public` (`service/TradeExecutionService.java:14`). Only `evaluate` (`:17`) and `reconciles` (`:34`) are package-private. Plans 1, 3 and 4 state this correctly |
| `CandlestickSignalLifecyclePolicy` is package-private; `planAtStop` and `resolveProtective` exist | T | `service/CandlestickSignalLifecyclePolicy.java:18`, `:243-251`, `:271-284` |
| A new class in `service` can reuse them unchanged | P | Same-package access works. But: (1) public signatures cannot expose `TradePlan`, `Outcome` or `Profile` to `service.customalert`; (2) code in `customalert` cannot write `TradeExecutionService::evaluate`, so a public adapter is needed (only Plan 4 names one, `TradeExecutionService.refiner`); (3) `planAtStop` always builds an R:R target and needs `requiredRr > 0` (`:247-250`, `:259-263`), so a time exit cannot go through it unchanged. Plans 1 and 4 add `qualifyRisk`; Plan 3 writes its own checks |
| `build` accepts null settings (Plan 1) | T | `CandlestickSignalLifecyclePolicy.java:266` |
| The uncapped 2R level is kept as `secondaryTarget` (Plan 1) | T | `:264-268` |
| `planAtStop` throws "No positive primary target" (Plans 1 and 4) | T | `:262` |
| The existing qualification texts suit custom stops (Plan 1 reuses them) | F | `TradeRiskPolicy.java:87`: "Valid pattern; entry risk too wide. Structural stop has been preserved." is wrong for an ATR or percent stop. Plans 2, 3 and 4 use neutral codes or text instead |
| `resolveProtective` with a NaN target gives a time exit | T | `TradeOutcomePolicy.java:16,19` uses `positive(target)`, so NaN means no target, and `:281-282` exits at the horizon close |
| Pivot window covers candles t−60 … t−2 and is confirmed by t (Plan 4) | T | `TradeRiskPolicy.java:112` |
| ATR is NaN if any candle 0…t is invalid (supports Plan 4's 200-candle window) | T | `TradeRiskPolicy.java:96-99` |

### Point 2: CANDLE_RR_V5 fill

| Claim | Verdict | Evidence |
| --- | --- | --- |
| V5 rebuilds the percent stop from the next open before the gap check | T | `service/CandlestickSignalLifecycleService.java:722` `stopFor(event, open)`, then `:724` `unfilledReason(side, open, stop, event.getProfitTargetPrice())`; `FIXED_ENTRY_PERCENT` gives entry ∓ p% (`CandlestickSignalLifecyclePolicy.java:178-180`) |
| V5 has an ATR stop mode | F | Only `STRUCTURAL_BUFFER` and `FIXED_ENTRY_PERCENT` exist (`:174-181`). Plan 3's "as CANDLE_RR_V5 does" for ATR stops is loose |
| So the stop-gap branch never fires for percent (and the proposed ATR) stops (Plan 4) | T, with a caveat | open > open×(1−p) always holds. The target-gap branch can still fire, because the target is the provisional one from the close (`:724`). Plans 1 and 2 state this caveat correctly |
| The weekly/monthly refinement goes through `TradeExecutionService.evaluate` | T | `CandlestickSignalLifecycleService.java:620-626` |

### Point 3: corporate actions

| Claim | Verdict | Evidence |
| --- | --- | --- |
| `CorporateActionService` never rescales `custom_alert_events` | T | `service/CorporateActionService.java:165-255` touches `alert_events`, `elliott_stage_trade_plans` and the projection tables only; `apply` (`:128-163`) also does candles and demo trades |
| This is an existing bug (Plans 1 and 3) | T | `customalert/CustomAlertEngine.java:470-477` measures pending outcomes from the stored `close_price` against rescaled candle closes, so a split inside the window gives a false move |
| Keeping `close_price` unscaled is what the trigger page's note expects (Plan 2) | P/F | The "revised close" note exists (`src/main/resources/static/js/custom-alert-trigger-chart.js:316-323`), but it does not justify keeping the bug in the outcome |
| "Rescale the JSON as it already does for Elliott snapshots" (Plan 1) | P | Elliott snapshots are pipe-separated rows (`CorporateActionService.java:280-281`), not JSON |

### Point 4: storage

| Claim | Verdict | Evidence |
| --- | --- | --- |
| `custom_alert_events` already has about 21 columns and 2 JSON texts | T | `src/main/resources/db/migration/V91__custom_alerts.sql:93-124`, plus `interval` in `V101:21` |
| `elliott_stage_trade_plans` is a precedent for a separate plan table | P | `V51__elliott_fibonacci_trade_plans.sql` (`create table … elliott_stage_trade_plans`) is keyed by `alert_event_id`, one row per stage revision, so 1:N, not 1:1 |
| Reads of `custom_alert_events` name their columns, so extra columns are safe | T | The 27 uses are in 11 files, none with `select *` on this table; for example `CustomAlertEngine.java:457`, `service/SignalArchiveQuery.java:431-436`, `service/AccountDataExportService.java:96` |
| A rule edit bumps `revision` only for definition or trigger-mode changes (Plan 1) | T | `customalert/CustomAlertService.java:384,390-394` |
| Deleting a trigger is soft; KPIs and outcomes skip deleted triggers | T | `CustomAlertService.java:907`, `:973`; `CustomAlertEngine.java:458`; `service/AlertCheckJobStore.java:126` |
| Pending custom outcomes stay scheduled for paused alerts | T | `AlertCheckJobStore.java:121-126` |

### Point 5: side

| Claim | Verdict | Evidence |
| --- | --- | --- |
| Every pattern hit has a `bullish` fact in the evidence (Plan 1) | T | `customalert/CustomAlertEvaluator.java:78`, `:327-331` |
| `bullish` is the trade direction for every family | F | Candlestick and harmonic: `tradeSignal()==BUY` (`customalert/CustomAlertFactsLoader.java:701-702`, `:934-935`). Elliott: `pattern().name().contains("BULLISH")`, the cycle direction (`:721-722`). The built-in expected move is SELL after a bullish Wave III or V end (`service/ElliottWaveDetectionService.java:3461-3482`). The custom condition offers Elliott stages as patterns (`customalert/CustomAlertDefinition.java:483`), labelled "Bullish (points up)" (`src/main/resources/messages.properties:6170`) |
| db: how often this bites | — | Alerts 8 and 84 (Elliott, any direction): 12 of 66 Elliott-hit triggers are Wave III or V ends, all of which Plan 1's AUTO would trade the wrong way |
| 4 of 21 alerts would get a suggestion: 1, 23, 81, 82 (Plan 2) | T | db: definitions read; only these have directional pattern conditions and no ANY |

### Point 6: default target and the data claim

| Claim | Verdict | Evidence |
| --- | --- | --- |
| A capped 2R target leaves 82–90% of local daily plans projection only | T (plausible) | db: own SQL approximation (2×ATR with a simple-average TR, the pivot rule of `nearestObjective`, reference plan at the close): 613 of 704 (87.1%) were capped below 2R, 86.1% excluding alert 3, and 8.5% were wider than the ceilings |
| 704 triggers, 610 complete, 87 matched at save, 0 deleted; only alert 3 has 100+ | T | db (alert 3: 395 triggers, 362 complete; next largest is alert 11 with 51) |
| Alert 84: 33 triggers on 8 dates, 23 on one day (Plan 3) | T | db |

### Point 7: channels

| Claim | Verdict | Evidence |
| --- | --- | --- |
| Custom alerts pass a null direction and an empty map of facts | T | `service/AlertNotificationService.java:2037-2038` |
| A null direction reaches every channel; BUY or SELL is filtered | T | `service/channel/ChannelStore.java:41-42`, `:92-95`; default `{BUY,SELL}` in `V104__alert_channels.sql:17`; the form has one generic "Directions" fieldset (`src/main/resources/templates/fragments/alert-delivery.html:129-131`) |
| `ChannelText.tradeFields` prints entry, stop and target | T | `service/channel/ChannelText.java:38-45`: a fact named `entry` is labelled "Entry", so passing the trigger close there (Plans 1 and 4) is misleading |
| The pre-check uses a null direction | T | `AlertNotificationService.java:2029-2031`: harmless, only over-inclusive, if a direction is added |

### Point 8: results counting

| Claim | Verdict | Evidence |
| --- | --- | --- |
| The existing KPI counts matched-at-save triggers and excludes deleted ones | T | `CustomAlertService.java:967-978` |
| Overlap is real: alert 11 has 51 triggers on 24 days, alert 3 has 395 on 57 days | T | db |

### Point 9: spot checks (at least 5 per plan)

| Plan | Claim | Verdict | Evidence |
| --- | --- | --- | --- |
| 1 | `CandlestickSignalLifecycleService.stopFor` | T | `:689-702` |
| 1 | `HISTORY_CANDLES = 1000`, `MAX_CATCH_UP = 60` | T | `CustomAlertFactsLoader.java:60`, `CustomAlertEngine.java:53` |
| 1 | Cost formula of `TradePlanHistoricalValidationTest` | T | `src/test/.../TradePlanHistoricalValidationTest.java:124` |
| 1 | Glossary keys `entry`, `stopLoss`, `profitTarget`, `riskReward`, `atr`, `supportResistance`, `timeStop`, `tradeHorizon`, `modeledExit`; `rMultiple` new | T | `messages.properties` (each `js.glossary.<key>.term` present; `rMultiple` absent) |
| 1 | `signal-trade-plan-card`, `signal-trade-plan-grid`, `signalDetail.planDisclaimer` | T | `static/css/refresh.css:427`, `static/css/design.css:178`, `messages.properties` |
| 1 | Chips in the "All signals header" | F (moot) | `/signals?customAlertId=` redirects to the alert page (`controller/AuthController.java:464-470`) |
| 1 | Alert 85 trigger 584: only the price rise passed | T | db: c1 false, c2 true |
| 1 | Worked example (AAPL 344.17 → 338.73 open; pivots 345.34 on 22 Sep and 342.99 on 28 Sep; +0.20R / +0.55R; +1.46%) | T | db candles |
| 2 | `AssistantKnowledge.SHARED` holds the custom-alert reference and recipes | T | `assistant/AssistantKnowledge.java:49` |
| 2 | `/signals?customAlertId=` redirects | T | `AuthController.java:464-470` |
| 2 | `Plurals`, `.ca-sentence`, `settings.delivery.webhook.example`, `CustomAlertAssistantReferenceTest` | T | `i18n/Plurals.java:11`, `custom-alerts.css:603`, `messages.properties:7018`, test file present |
| 2 | List of 10 templates | T | `src/main/resources/static/js/custom-alert-text.js` (ids `oversold-bounce` … `oversold-recovery-then-candle`) |
| 2 | "CandlestickSignalLifecyclePolicy … tied to a pattern's formation" | P/F | `planAtStop` and `resolveProtective` take no formation (`:243-284`) |
| 2 | Worked example (CSCO 98.65 → 97.33; low 89.99; −0.10R; −1.88%; structural −1.04R; pivot 108.64 at 1.53R) | T | db candles |
| 3 | `InstrumentType.INDEX` | T | `model/enums/InstrumentType.java:8` |
| 3 | `AlertEvent` fields `trade_fill_status`, `tradeHorizonCandles`, `tradeResolutionPrice` | T | `model/AlertEvent.java:665-678` |
| 3 | `ScheduledAlertService.catchUpStaleSignals` | T | `service/ScheduledAlertService.java:1409` |
| 3 | Deleted triggers stay counted | F (as designed) | Followed? No: `CustomAlertEngine.java:458` and `AlertCheckJobStore.java:126` skip deleted triggers, and the KPI excludes them (`CustomAlertService.java:973`) |
| 3 | Worked example numbers (AAPL 355.63 → 357.81, −0.545R, −2.44%, −1.84%) | T, with a caveat | db candles. But alert 6 has `outcome_candles` 3, not 8 (db), which the plan does not say |
| 4 | `TradeExecutionService.reconciles` | T | `:34` |
| 4 | Custom alerts are evaluated in `evaluateFollowerStages`, even without rules | T | `ScheduledAlertService.java:673-674`, `:813` |
| 4 | `hm-note`; `TradePlanRefinementTest`; `QualifiedTradePlanIntegrationTest` | T | `static/css/home.css:137`; both test files present |
| 4 | "The header filtered by `customAlertId` adds the KPI line" | F | Redirect (`AuthController.java:464-470`) |
| 4 | Worked example (CSCO 95.72 → 96.63, pivot 108.64, 1.85R / 1.72R, −0.30R; the 5% and 10-candle-low variants) | T, with a caveat | db candles. Trigger 407 is `MATCHED_ON_APPLY` (db), which the plan does not say |
| 4 | "610 completed local triggers" | T | db |

## (d) Factual errors per plan

**Plan 1**
1. "A pattern declared BULLISH → long; ANY → the hit's `bullish` fact": wrong for Elliott Wave III and V ends, where `bullish` is the cycle direction. This sits in the default AUTO path.
2. It reuses the translated qualification sentences, which say "Valid pattern … Structural stop has been preserved" for ATR and percent stops.
3. "Refiner is the `TradeExecutionService::evaluate` hook": the engine in `customalert` cannot reference that package-private method; an adapter is needed.
4. Chips in the "All signals header": that page redirects for a custom alert.
5. "As it already does for Elliott snapshots" for rescaling JSON: those snapshots are pipe-separated text.

**Plan 2**
1. It calls `TradeExecutionService` package-private; the class is public and only `evaluate` is package-private.
2. "CandlestickSignalLifecyclePolicy … tied to a pattern's formation": `planAtStop` and `resolveProtective` are not.
3. It keeps `close_price` unscaled "as the note expects". That leaves the existing pending-outcome split bug, and puts trade prices and the close on different bases in the same panel.
4. The suggestion maps BULLISH Elliott to long, which is wrong for Wave III and V ends. It is only a suggestion, but the plan applies it by itself until the user picks a side.

**Plan 3**
1. Deleted triggers "still counted": the engine stops following deleted triggers, and the existing KPI excludes them.
2. "ATR and PERCENT stops are recomputed … as CANDLE_RR_V5 does": V5 has no ATR mode. It is also unclear whether `unfilledReason` sees the announced stop or the rebuilt one; the edge-case table implies the announced stop.
3. The worked example uses an 8-candle limit on alert 6, whose window is 3 candles, without saying so.
4. Channels: `direction` is listed among the facts. It is unclear whether `AlertNotice.direction` is set.
5. The side suggestion has the same Elliott Wave III/V problem.

**Plan 4**
1. "The header filtered by `customAlertId` adds the KPI line": that page redirects.
2. The `entry` fact is set to the trigger close, which `ChannelText` labels "Entry", while the real entry is the next open.
3. It misses the existing `close_price` split bug, and rescales only the new plan table.
4. The worked example's trigger 407 is `MATCHED_ON_APPLY`, which the plan does not say.
5. The qualification order (ATR before the increment check) differs slightly from `TradeRiskPolicy.qualify`, which checks prices and the increment first. This only changes which reason is shown.
6. The side suggestion and its "against the rule" warning have the same Elliott Wave III/V problem.

## (e) Rulings on the disputed points

**2. The gap check.** Check the gap against the levels announced at the trigger close (Plan 4), then rebuild ATR and percent stops from the real open so that the risk stays k × ATR or p%. V5's order (rebuild first, then check) means a percent stop, and the proposed ATR stop, can never be "not filled" by a gap through the stop. That drops half of the owner's "not-filled on gaps" rule for two of the three stop modes. It also contradicts the notification: a user told "stop about 91.28" who sees the stock open at 90 has been stopped before entering. Write the notification as a distance with an example ("stop 2 × ATR below the entry, 338.31 if it opens at 355.63", Plan 3's wording), and document the deviation from V5 in `docs/trade-plan-risk-model.md`.

**4. Storage.** Use a separate 1:1 `custom_alert_trade_plans` table (Plans 3 and 4). Both choices keep old triggers safe (null columns or no row) and alert edits safe (a snapshot per trigger), so this is about upkeep, not safety. The table gives typed price columns, so a split rescale is one `update … / ?` instead of reading, scaling and writing JSON (Plan 1). It gives the plan its own lifecycle constraints and a partial index on open plans. It also avoids widening `custom_alert_events` from about 21 to about 36 columns behind a multi-clause check (Plan 2). The cost is a primary-key left join in `SignalArchiveQuery.customRows` and in the summary. `elliott_stage_trade_plans` is a precedent for a separate per-event plan table, although it is 1:N.

**5. Side.** Make it an explicit per-alert choice with a builder suggestion (Plans 2, 3 and 4). Do not infer it per trigger (Plan 1's AUTO). The `bullish` fact exists for all three families. For Elliott, though, it is the cycle direction, and a bullish Wave III or Wave V end expects a fall. Any suggestion must map Elliott stage plus cycle to the expected move, and should give no suggestion when the stages are unspecified or mixed. A per-alert side also gives every digest one side, which settles point 7.

**6. Default target.** Default to a time exit; the capped 2R stays as an option. The data claim is plausible: my own approximation gives 87% of local plans capped below 2R. With that default, almost every trigger a new user sees would read "Projection only", and the "qualified" headline would be nearly empty. With a time exit, about 90% qualify, and the trade ends on the same candle as the close-to-close measure, which makes the two easy to compare. Plan 2 is the only plan that makes this call; Plans 1, 3 and 4 raise it as an open question.

**7. Channel direction.** Set `AlertNotice.direction` to the side when the alert has a plan, and keep null for alerts without one. The Buy/Sell setting in delivery is generic ("Directions"), and a user who chose "Buy only" does not want explicit short stop and target lines. Plan 1's argument for null holds only for its per-trigger AUTO side. Say it once in the builder: "Channels set to Buy only won't receive this alert's short plans."

**8. Results counting.** Adopt the cheap parts of Plan 3 now:
- One position per stock at a time in the headline, using `lag(exit_timestamp)` over the stock. At minimum, show the non-overlapping count; it matters for every-candle alerts (alert 3: 395 triggers on 57 days).
- Matched-at-save triggers excluded from the headline and counted on their own line (87 of 704 locally).
- No average below 10 trades.
- Always show "not trading = 0 R" and "held to the time limit" (one stored horizon close per plan).

Defer the day-clustered bootstrap and the "same plan on any day" replay until an alert reaches about 30 counted trades, or to the hindsight phase. At today's sizes (the largest real alert has 36 to 51 triggers) they add a results engine and a candle replay for figures that would mostly read "not distinguishable". Keep deleted triggers excluded, as the existing KPI does; Plan 3's "count deleted" conflicts with the engine dropping them.

## (f) Grafts into Plan 4, ranked

1. **The time-exit default** (Plan 2, Decisions 1 and Builder "Defaults"): "No target: close after N candles" is the default; the capped 2R stays an option.
2. **Rescale `custom_alert_events.close_price` in `rescaleSignals`** (Plan 1, "Engine and scheduler", `CorporateActionService` row; Plan 3, Engine table): this fixes the existing pending-outcome bug and keeps the close and the plan prices on one basis.
3. **Levels, not R, in the builder preview** (Plan 2, Builder "Preview" and Decisions 6; Plan 3, Builder "Preview"): show the latest-candle levels plus "4 of 6 past triggers would have qualified", and drop the history strip's R colouring and median R.
4. **Lightweight counting rules** (Plan 3, "Which trades count" and "Sample size"): one position per stock, matched-at-save excluded and counted apart, no mean below 10, "held to the time limit" from a stored `horizon_exit_price`, and "not trading 0 R".
5. **The entry reference in notifications** (Plan 3, Telegram/Discord/push/webhook row and Email row; Plan 2's "no `entry` fact"): an `entryReference` fact labelled "Entry ≈ next open", and stops written as a distance with an example level.
6. **Plain-language side question and template sides** (Plan 2, Builder and "Language"): "If this triggers, I would… buy / sell short / not trade it", the Polish phrasing, and sides on the directional templates.
7. **The stricter hindsight gate and its warning** (Plan 3, "Hindsight sensitivity table"): at least 20 trading days in each half, and the note "The best setting in the earlier half was not among the best later".
8. **Optional, simpler builder placement** (Plan 1, Builder): an "After a trigger" subsection inside step 4 instead of a new step, which avoids renumbering the steps and their tests.

## (g) What must change in Plan 4 before it is built

1. **Elliott side mapping.** The suggestion and the "side against the rule" warning must use the expected move: a bullish Wave III or V end means short, a bearish one means long, and Wave II, Wave IV and correction ends follow the cycle (`ElliottWaveDetectionService.java:3455-3482`). With no stage listed, or with mixed stages, there is no suggestion. Test it.
2. **Remove R statistics from the builder preview.** The history-strip colouring by net R and "median −0.3 R after costs" are ungated hindsight on one stock, which is what the owner's 100-trigger gate exists to prevent.
3. **Do not send the trigger close as the `entry` fact.** Use `entryReference` ("Entry ≈ next open") or omit it, and word the stop in the email and channels as a distance with an example level.
4. **Rescale `custom_alert_events.close_price` together with the new plan prices.** Scope it by symbol, interval and `candle_timestamp ≤ cutoff`; otherwise pending close-to-close outcomes stay wrong after a split (`CustomAlertEngine.java:470-477`).
5. **Default target: time exit.** At the least, the builder must show the projection-only consequence before saving. As written, about 87% of default plans would be projections.
6. **Drop the "header filtered by `customAlertId`" KPI.** That URL redirects to the alert page (`AuthController.java:464-470`).
7. **Fix the meaning of `entry_price`.** `ck_custom_plan_fill` forces `entry_price` to be non-null for `NOT_FILLED`. Store the blocking open in its own column (for example `fill_open`) or allow null, so that "has an `entry_price`" means "entered".
8. **Exclude matched-at-save triggers from the headline** and count them apart; also correct the worked example, which uses a matched-at-save trigger (407), or say that it does.
