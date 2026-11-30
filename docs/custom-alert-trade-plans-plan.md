# Stop losses and price targets for custom alerts: design plan

Date: 2026-11-27

Status: built on the branch `custom-alert-trade-plans` (phases 1–5, 2026-11-29). Names marked *(new)* were added by
it; the sections below describe what was built where it differs from the first draft.

> **Changed 2026-11-30 (V110): a plan applies to every trigger.** Decision 5 below ("plans are snapshots") was
> reversed at the user's request: saving a new plan or follow-up window replays it on all the alert's triggers so far
> (`CustomAlertTradeReplay`, same rules and bar refiner as a live trade), so every trigger shows the current plan.
> Those rows are `origin = 'REPLAY'`, labelled "Replayed" wherever a trade is shown; the headline counts them with the
> live ones and says how many were replayed, with a hindsight caution. A live trade replaced by another plan keeps the
> levels announced at its close in `sent_*`, shown on the trigger page; going back to that plan makes it `LIVE` again.
> Removing the plan removes the trades. Replays never notify. The live checks' updates carry `and spec = ?`, so a
> check running while the plan changed cannot write old-plan results onto a replayed row.

> **Review status (2026-11-29):** this plan won an independent comparison of four plans (7.65 of 10; the
> runner-up scored 7.58). [The verdict](custom-alert-trade-plans-verdict.md), section (g), listed changes it needed
> before building. They are folded in below: the target defaults to a time exit; the side suggestion maps Elliott
> stages to their expected move; the builder preview shows levels, not R; notifications never call the trigger
> close the "entry"; splits rescale `custom_alert_events.close_price` too; a not-entered plan has no entry price;
> and matched-at-save triggers stay out of the headline figures. Grafts 4–7 of the verdict (counting rules, the
> entry reference, the plain side question, the stricter hindsight gate) are folded in as well.

## The idea in one paragraph

Today a custom alert trigger only answers "where was the close N candles later?". This adds an optional
**trade plan** to an alert. The user says whether the rule is a **long** or a **short** idea, picks a **stop**
from a short menu (a multiple of ATR, a fixed percent, or the lowest low / highest high of the last N candles
plus a small buffer) and a **target** (by default none: the trade closes after the alert's follow-up window;
or a reward/risk multiple, capped by the nearest confirmed resistance or support). Every trigger is then followed as a paper trade under the rules the
candlestick, Elliott and harmonic plans already use: entry at the next open, *not entered* when that open is
already beyond the stop or target, stop first on an ambiguous candle, close at the horizon, *projection only*
when the plan breaks the interval's risk limits. Each trigger gets a result in **R after costs**, and the alert
shows how its trades did next to today's close-to-close figures. Nothing chooses levels for the user and nothing
claims to predict: the levels come from rules the user can read. Once an alert has 100+ completed triggers, a
**hindsight table** shows how a few other settings would have done on those same triggers, split into earlier
and later halves, clearly labelled as hindsight.

The design centres on one small shared model: `ExitPlan` (what the user chose) and `ExitPlanPolicy` (the pure
rules), built on the existing `TradeRiskPolicy`, `TradeOutcomePolicy` and `TradeExecutionService`. The live
engine, the builder preview and the hindsight table all call the same policy, so they cannot drift apart.

## Worked example (daily candles, real data from the local database)

Alert 82 *"Chart check: RSI above 30 + bullish candle"* (RSI(14) above 30, a bullish candlestick detected in the
last 5 candles, 10-candle follow-up) triggered for CSCO at the 5 Nov 2026 close of 95.72 (trigger 407). Trigger 407
was recorded when the alert was saved (*matched at save*), so it would be followed but counted apart from the
alert's headline; it is used here for its numbers. With the plan **Long · stop 2× ATR · target 2 R** (the
reward/risk target, not the default time exit):

| Step | What happens | Numbers |
| --- | --- | --- |
| ATR | Wilder ATR(14) through the trigger candle | 3.49 |
| Plan at the close (what the notification says) | stop = 95.72 − 2 × 3.49, rounded down to 0.01 | stop 88.73, risk 6.99 |
| | 2 R would be 109.70, but a confirmed pivot high at 108.64 (25 Sep) is nearer | target 108.64 = 1.85 R |
| | 1.85 R is below the 2 R the user chose | **projection only** |
| Fill | the 6 Nov open 96.63 is between 88.73 and 108.64 | entered at 96.63 |
| | levels rebuilt from the real entry | stop 89.64 (7.2%, 2.0 ATR: inside the daily 12.5% / 3 ATR), target 108.64 = 1.72 R, still projection only |
| Follow | 10 candles, 6–19 Nov, entry candle included: lowest low 93.35, highest high 103.18 | no level touched |
| Exit | time exit at the 19 Nov close | 94.70 |
| Result | (94.70 − 96.63) / 6.99 | **−0.28 R** before costs; (−1.93 − 0.001 × (96.63 + 94.70)) / 6.99 = **−0.30 R after costs**; −2.0% |
| For comparison | today's close-to-close figure, 95.72 → 94.70 | −1.07% |

The same trigger with other stops: **5%** → stop 91.79, target 106.31 (2 R, not capped), qualified, time exit
−0.44 R after costs. **10-candle low** (95.43) − 0.20 ATR → stop 94.73, risk only 1.90 (0.54 ATR), target 100.43,
qualified, and stopped on the entry candle (low 93.35): −1.10 R after costs. A tight stop is not safer; it is
hit sooner. That is exactly the comparison the hindsight table makes, once an alert has enough triggers.

## Precise rules (for the implementation and the tests)

Notation: trigger candle *t* (index *i* in the alert's interval), its close *Cₜ*; side *s*, with σ = +1 for long
and −1 for short; `TradeRiskPolicy.profile(interval)` gives the risk ceilings (daily 3 ATR / 12.5%, weekly
4 / 20%, monthly 5 / 30%) and the structural buffer (0.20 / 0.20 / 0.25 ATR); horizon *H* = the alert's existing
`outcome_candles` (1–60). ATRₜ = `TradeRiskPolicy.atr` (Wilder, 14) over the **200 candles ending at t**, so live
checks (1,000 loaded candles), previews and replays get the same value. Costs *c* = 10 basis points per side, the
figure `TradePlanHistoricalValidationTest` already uses.

**Side.** Long or short, chosen on the alert and stored explicitly. The builder *suggests* a side when every
non-negated pattern condition with a direction and every non-negated outlook condition point the same way; an
ANY-direction pattern, a conflict or no such condition gives no suggestion. Indicators, prices and filings never
imply a side. Each condition's expected move is:

- candlestick and harmonic patterns: BULLISH → long, BEARISH → short;
- outlook: BUY → long, SELL → short;
- Elliott Wave: the move the detector expects after the stage (`ElliottWaveDetectionService`, the `expectedMove`
  of each stage). A bullish Wave II end, Wave IV end or correction end → long; a bullish **Wave III end or Wave V
  end → short** (the next wave is a pullback); bearish stages the other way round. An Elliott condition with no
  stage chosen, or with stages that expect different moves, gives no suggestion.

The same mapping drives the builder's "the plan trades against the rule" warning. Nothing is inferred at run time,
so editing the conditions never flips a saved plan.

**Levels at a reference entry E** (E = Cₜ for the announced plan, E = the next open at the fill):

1. Stop S, before rounding:
   - *ATR k* (0.5–5, step 0.5, default 2): S = E − σ·k·ATRₜ. Without ATRₜ there is no plan (rule 9).
   - *Percent p* (0.5–30, step 0.5, default 5): S = E·(1 − σ·p/100).
   - *Structure N* (2–60, default 10): the lowest low (long) or highest high (short) of candles t−N+1 … t, moved
     out by `TradeRiskPolicy.buffer(E, ATRₜ, interval)` (the interval's ATR buffer; 0.1% of E without ATR).
   - S is rounded adversely by `TradeRiskPolicy.roundStop`. Risk ρ = σ·(E − S).
2. Target T:
   - *Time exit* (the default): no target; the trade ends at the stop or the horizon. With the capped reward/risk
     target about 87% of the local daily triggers would be projection only (the verdict's replay), so the default
     is the target that qualifies on risk alone.
   - *Reward/risk m* (1–5, step 0.5, 2 when first chosen): T* = E + σ·m·ρ, then T =
     `TradeRiskPolicy.nearestObjective(candles, i, side, E, T*)`: the nearest two-bar pivot high (long) or low
     (short) in candles t−60 … t−2, confirmed by t, that lies beyond E and nearer than T*. Reward/risk
     r = σ·(T − E)/ρ. A short whose T ≤ 0 has no plan.
3. Qualification (all must hold, first failure is the reason, in the order `TradeRiskPolicy.qualify` checks):
   valid prices and ρ ≥ one price increment (`TradeRiskPolicy.increment`); ATRₜ known; ρ/E ≤ the percent
   ceiling; ρ/ATRₜ ≤ the ATR ceiling; for reward/risk targets r ≥ m. A plan that fails is **projection only**:
   followed with exactly the same rules, reported apart. Reasons are stored as codes (`TOO_CLOSE`, `NO_ATR`,
   `RISK_PERCENT`, `RISK_ATR`, `BELOW_REWARD_RISK`) and worded per page, never with the pattern-specific
   "Structural stop has been preserved" text.

**Entry.**

4. At the trigger the plan is computed at E = Cₜ and stored as `AWAITING_FILL` with its announced stop S₀ and
   target T₀. Notifications carry the side, the stop *rule* and these levels as an example ("stop 2× ATR below the
   entry: 88.73 if it opens at 95.72"); the trigger close is never called the entry, because the entry is the next
   open.
5. On the first completed candle after t, with open O: if σ·(O − S₀) ≤ 0 or (T₀ exists and σ·(O − T₀) ≥ 0) the plan
   is `NOT_FILLED` ("not entered"): it has no entry price and no result; the open that prevented it is kept as
   `fill_open`. Otherwise the levels are rebuilt at E = O (rules 1–3; ATRₜ, the structure and the pivots are still
   read through t), so an ATR or percent stop keeps its k × ATR or p% risk, and the plan is `ACTIVE`. Qualified = qualified at the
   close **and** at the open: a projection stays one, and a qualified plan that fails at the open continues as a
   projection.
   *Deviation, kept deliberately:* `CandlestickSignalLifecycleService.fillAtNextOpen` re-derives a fixed-percent
   stop from the open before its gap check, so that check never fires for that mode. The shared policy checks
   the announced levels, which is what "gapped through the stop" means. Candlestick behaviour is not changed.

**Resolution.**

6. For each candle j = t+1 … t+H (the entry candle is the first), `TradeOutcomePolicy.evaluate` decides: an open
   at or beyond the stop exits at the open; an open at or beyond the target exits at the target; a touch of the
   stop exits at the stop; a touch of the target at the target; both touched → stop. Weekly and monthly candles
   are resolved on cached daily bars when they reconcile (`TradeExecutionService`), else on the parent bar.
7. If nothing exits by t+H, the trade closes at the close of t+H (`TIME_STOPPED`) — the same candle today's
   close-to-close outcome reads. Until then the plan is `ACTIVE`, marked at the latest close.

**Results.**

8. With exit X: gross R = σ·(X − E)/ρ; **net R = (σ·(X − E) − c·(E + X))/ρ**; return = σ·(X − E)/E (before
   costs, like every other archive result). An open plan shows the same figures "so far" at the latest close.
   Each entered plan also keeps the close of t+H (`horizon_close`), so the alert can show what simply holding to
   the time limit would have made in the same R units.
9. No plan (`UNAVAILABLE`, with its reason): an ATR stop without ATR history, a short with no positive target, an
   invalid candle in the structure. The trigger keeps today's close-to-close outcome, as signals without a usable
   plan already do ("Every signal has an outcome" in `docs/trade-plan-risk-model.md`).

No rule reads a candle after the one it decides on; the levels for trigger *t* never change when later candles
arrive.

## The shared exit-plan model

| Piece | Kind | What it pays for |
| --- | --- | --- |
| `service/ExitPlan.java` *(new)* | Public record: `side`, sealed `Stop` (`AtrStop`, `PercentStop`, `StructureStop`), sealed `Target` (`RewardRiskTarget`, `TimeExit`); `parse(JsonNode)`, `toJson()`, `VERSION = 1` | One validated, versioned description used by save, the trigger snapshot, the preview and every hindsight row |
| `service/ExitPlanPolicy.java` *(new)* | Pure static functions: `levels(plan, candles, i, interval, horizon)`, `fill(plan, announced, candles, i)`, `resolve(levels, candles, entryIndex, horizon, refiner)`, `followThrough(...)` (all three at once, for replays), `netR(...)`; `RULES = "EXIT_PLAN_V1"`, `COST_PER_SIDE = 0.001` | The only place levels, fills and R are computed. Lives in `service` so it can use the package-private `TradeRiskPolicy` and `TradeOutcomePolicy` without widening them |
| `ExitPlanPolicy.BarRefiner` *(new)* | One-method interface; `TradeExecutionService.refiner(symbol, interval)` *(new, public)* returns one that calls the existing package-private `evaluate` | Reconciled daily bars for weekly/monthly without the pure policy touching a repository |
| `TradeRiskPolicy.qualifyRisk` *(new, extracted)* and `Qualification.check` *(new enum)* | `qualify` now calls `qualifyRisk` and keeps its strings | Time-exit plans qualify on risk alone; the custom-alert texts pick neutral wording from the code instead of the pattern-specific "Valid pattern; entry risk too wide…" |
| `customalert/CustomAlertTradePlans.java` *(new)* | Storage adapter: `open(...)` at a trigger, `advance(asset, interval, candles, refiner)` each check, `summary(alertId, spec, horizon)`, `forTrigger(eventId)` | Keeps plan SQL out of `CustomAlertEngine` and `CustomAlertService` |

Not built, on purpose: a cross-family plan table, a plan strategy registry, a cost-model class, a second ATR or
pivot implementation. Storage stays per family, as it is today (`alert_events` columns for candlesticks and
harmonics, `elliott_stage_trade_plans` for Elliott). **Adoption path** for the other families, later and not in
this feature: candlestick `CandlestickSignalLifecyclePolicy.planAtStop` is the same arithmetic as
`ExitPlanPolicy.levels` with a fixed stop; an equivalence test in phase 1 pins that, so moving candlesticks
over would be a refactor, not a behaviour change. Harmonic scale-outs and Elliott target zones need two targets
and zones that this model does not have; they keep their policies and already share `TradeOutcomePolicy`.

### Versioning

| What | Version | Where | When it changes |
| --- | --- | --- | --- |
| Plan format (JSON) | `"version": 1` | `custom_alerts.exit_plan`, copied into each plan row's `spec` | A field changes meaning; a newer one is refused on save like a newer rule ("This alert was saved by a newer version…") |
| Trade rules | `EXIT_PLAN_V1` | `custom_alert_trade_plans.plan_version` | Entry, fill, resolution or cost semantics change. Rows keep the rules they were opened under (as `CANDLE_RR_V4` and `V5` coexist); an unknown version is shown as stored and not advanced |
| Rule definition | unchanged, version 1 | `custom_alerts.definition` | — |

## Definition format and validation

```json
{ "version": 1, "side": "LONG",
  "stop":   { "kind": "ATR", "multiple": 2.0 },
  "target": { "kind": "REWARD_RISK", "multiple": 2.0 } }
```

Other stops: `{"kind": "PERCENT", "percent": 5}` and `{"kind": "STRUCTURE", "candles": 10}`; time exit:
`{"kind": "TIME"}`. The horizon is not in the plan: it is the alert's `outcome_candles`, so one number means
"follow each trigger for N candles" for both the close-to-close figure and the trade, and other families can pass
their own horizons. `SaveCommand` and `PreviewCommand` gain `JsonNode exitPlan` (null: no plan).
`ExitPlan.parse` validates in the existing style:

| Field | Rule | Message |
| --- | --- | --- |
| `side` | LONG or SHORT | "Choose long or short for the trade plan." |
| ATR `multiple` | 0.5–5 | "Choose a stop of 0.5 to 5 ATR." |
| `percent` | 0.5–30 | "Choose a stop of 0.5% to 30%." |
| STRUCTURE `candles` | 2–60 | "Choose 2 to 60 candles for the stop." |
| REWARD_RISK `multiple` | 1–5 | "Choose a reward/risk of 1 to 5." |
| size | ≤ 1,000 characters | "The trade plan is incomplete." |

`toJson` writes the normalized form, so two equal plans have equal text; that text is how results are grouped by
settings.

## Data model: `V109__custom_alert_trade_plans.sql`

```sql
-- Stop losses and price targets for custom alerts: an optional trade plan per alert, and each trigger followed as a
-- paper trade under the rules of service/ExitPlanPolicy (entry at the next open, not entered on a gap beyond the
-- announced stop or target, stop first on an ambiguous candle, close at the follow-up window's last candle).
-- Design: docs/custom-alert-trade-plans-plan.md. Triggers recorded before this migration have no plan row.

-- The alert's plan as normalized JSON (service/ExitPlan); null: triggers are measured close to close only, as before.
alter table custom_alerts add column exit_plan text check (exit_plan is null or length(exit_plan) <= 1000);

-- One row per trigger whose alert had a plan. Its settings are copied from the alert, so editing the alert never
-- rewrites a plan. Prices are on the candles' basis and are rescaled with them on a split; R and percentages are not.
create table custom_alert_trade_plans (
    event_id bigint primary key references custom_alert_events(id) on delete cascade,
    plan_version varchar(16) not null check (plan_version = 'EXIT_PLAN_V1'),
    spec text not null check (length(spec) <= 1000),
    side varchar(4) not null check (side in ('BUY', 'SELL')),
    horizon_candles integer not null check (horizon_candles between 1 and 60),
    cost_bps integer not null check (cost_bps between 0 and 100),
    status varchar(16) not null check (status in ('UNAVAILABLE', 'AWAITING_FILL', 'ACTIVE', 'TARGET_REACHED',
                                                  'STOPPED', 'TIME_STOPPED', 'NOT_FILLED')),
    -- A code: why there is no plan, why the trade was not entered, or how it ended (worded where it is shown).
    reason varchar(32),
    atr double precision,
    -- Announced at the trigger close: the levels a notification could give.
    planned_entry double precision,
    planned_stop double precision,
    planned_target double precision,
    -- The next candle, entered or not, and its open (for NOT_FILLED the open that prevented the entry).
    fill_timestamp bigint,
    fill_open double precision,
    -- Set only once the trade was entered, at the levels rebuilt at that open.
    entry_price double precision,
    stop_price double precision,
    target_price double precision,
    uncapped_target_price double precision,
    reward_risk double precision,
    risk_atr double precision,
    risk_percent double precision,
    qualified boolean,
    qualification varchar(32),
    exit_timestamp bigint,
    exit_price double precision,
    candles_held integer,
    mark_price double precision,
    mark_timestamp bigint,
    -- The close of the window's last candle, for "held to the time limit".
    horizon_close double precision,
    return_percent double precision,
    r_gross double precision,
    r_net double precision,
    updated_at timestamp with time zone not null default current_timestamp,
    constraint ck_custom_plan_levels check (status = 'UNAVAILABLE'
        or (planned_entry > 0 and planned_stop > 0 and qualified is not null and qualification is not null)),
    constraint ck_custom_plan_entry check ((status in ('ACTIVE', 'TARGET_REACHED', 'STOPPED', 'TIME_STOPPED'))
        = (entry_price is not null and stop_price > 0)),
    constraint ck_custom_plan_exit check ((status in ('TARGET_REACHED', 'STOPPED', 'TIME_STOPPED'))
        = (exit_price is not null and exit_timestamp is not null and r_net is not null)),
    constraint ck_custom_plan_fill check (status <> 'NOT_FILLED' or (fill_timestamp is not null and reason is not null))
);
create index ix_custom_alert_trade_plans_open on custom_alert_trade_plans (event_id) where status in ('AWAITING_FILL', 'ACTIVE');
```

Why a 1:1 table and not columns on `custom_alert_events`: the plan has its own lifecycle and constraints, about
25 fields that only some triggers have, and old triggers simply have no row. It follows the
`elliott_stage_trade_plans` precedent. No data migration: the 704 existing triggers stay exactly as they are.

Also: `AlertCheckJobStore.enqueueScheduledRun` gains one `union` branch, stocks with an open plan (with today's
equal horizons an open plan always has a `PENDING` outcome, but scheduling should not depend on that);
`CorporateActionService.apply` gains `rescaleCustomAlerts` *(new)*: for the split's stock and interval it divides
`custom_alert_events.close_price` of triggers whose candle is at or before the cutoff (this also fixes an existing
bug: pending close-to-close outcomes compared an old-basis close with rescaled candles) and every price column of
their plans; `AccountDataExportService` exports the plan rows; account and alert deletion cascade.

## Engine and scheduler

| File | Change |
| --- | --- |
| `CustomAlertEngine` | `Target` gains `exitPlan` (read in `TARGETS`). `record(...)` calls `CustomAlertTradePlans.open` in the same transaction as the event insert, with the candles up to the trigger. `updateOutcomes(...)` calls `advance` after the forward returns, so a trigger found during a 60-candle catch-up is filled and resolved in that same check. `digestBody` adds plan lines; `sendDigest` passes the side and facts. |
| `CustomAlertTradePlans` *(new)* | `advance` selects open plans of the stock and interval, then for each: fill if `AWAITING_FILL` and the next candle exists, re-run `resolve` from the entry candle over at most H candles, update the row. Re-running gives the same answer, so retries and missed-run replays (which load only candles before `scheduledFor`) are safe. A plan whose trigger candle is older than the 1,000 loaded candles reads stored history from 200 candles before it, once, the way `ScheduledAlertService.catchUpStaleSignals` does; while checks run this cannot happen (60 catch-up + 60 horizon ≪ 1,000). |
| `CustomAlertService` | `save`/`update`/duplicate copy `exit_plan`; a plan edit does **not** bump `revision` (the rule is the same, so nothing re-baselines). `Performance` gains a `PlanResults` *(new)* part; `TriggerView` gains a `PlanView` *(new)*. |
| `CustomAlertPreview` | `PreviewCommand` gains `exitPlan`; `PreviewView` gains `plan` (`PlanPreview`): the levels a trigger at the latest close would get, and the replayed triggers in counts only (triggers, entered, within the risk limits, not entered). No R: that would be ungated hindsight on one stock. |
| `SignalArchiveQuery.customRows` | `left join custom_alert_trade_plans p on p.event_id = e.id`; `trade_return` = `coalesce(p.return_percent, case when p.status = 'NOT_FILLED' then 0 end, e.outcome_return)`; `is_open` = open plan, else `outcome_status = 'PENDING'`. Sorting and rendering keep using the same expression (`SignalOutcomeCoverageIntegrationTest`). |
| `AlertNotificationService.sendCustomAlertToChannels` | Gains `direction` and `facts` parameters (today it passes null and `Map.of()`). The facts use names that `ChannelText.tradeFields` does not print (`planSide`, `planStopRule`, `planStopAtClose`, …), so no channel labels the trigger close as "Entry". |
| `CustomAlertTriggerChart.ChartView` | Gains the plan's levels and entry/exit times. |
| `ScheduledAlertService` | No change: custom alerts are already evaluated in `evaluateFollowerStages`, also for symbols without rules. |

Reused unchanged: `TradeOutcomePolicy.evaluate`, `TradeRiskPolicy` (`atr`, `nearestObjective`, `roundStop`,
`buffer`, `profile`, `unfilledReason`, `risk`, `reward`), `TradeExecutionService.reconciles`, the email outbox
and digest queue, `ChannelText.tradeFields`, the channel direction filter in `ChannelStore.accepting`.

## Builder

A new step **4 Trade plan (optional)** between *Schedule* and *Stocks and notifications*. The
"Measure the price move for [10] candles" field moves into it, because it is now the trade's horizon too. The
step collapses to a summary like the others ("Long · stop 2× ATR · no target · 10 candles", or "No trade plan:
triggers are measured close to close").

```
4  Trade plan (optional)                                                              [?]
   If this alert triggers, I would…
     ( ) not trade it: just measure the price move      (•) buy      ( ) sell short
     Suggested: buy — your candlestick condition looks for bullish patterns  [Use buy]
   Entry    The open of the candle after the trigger
   Stop     [ATR multiple ▾]   [2.0] × ATR (14) below the entry
              ATR multiple · Fixed percent · Lowest low of the last N candles (+ 0.2 ATR buffer)
   Target   (•) None: close after the time limit   ( ) Reward/risk [2.0] R, capped by a nearer resistance
   Time     Close after [10] candles if the stop is not reached                             [?]
   ─────────────────────────────────────────────────────────────────────────────────────────
   AAPL at the 24 Nov close (354.07): stop 337.41 if it opens there (4.7%, 2.0 ATR) · no target ·
   would qualify. In this preview's history: 6 triggers, 5 would have been entered, 5 qualify.
   ⚠ Your rule looks for bullish patterns, but the plan sells short.
   Channels set to buys only won't receive this alert's short plans.
   Entry at the next open · stop first when both levels are touched · results after 0.1% costs each way
```

- The question defaults to "not trade it" for existing alerts and for a blank builder. Templates with a
  direction ("Oversold bounce", "Elliott Wave 3 setup", "Harmonic reversal", "Breakout on volume") arrive with
  "buy", 2× ATR, no target.
- When nothing can be suggested the side has no default; saving a plan asks for it. The suggestion is a button,
  never a silent choice, and updates as conditions change.
- Warnings (not blocking): a percent or ATR stop wider than the interval ceiling of any ticked interval ("A 15%
  stop is wider than the daily limit of 12.5%, so every daily trigger will be projection only"); a side against
  the rule's directional conditions; *every candle while true* ("each candle opens another paper trade, so
  results overlap"); a structural lookback shorter than a sequence's span ("a 10-candle low may not reach back to
  step 1"); with the reward/risk target, how many of the preview's past triggers it would leave projection only.
- The preview's readout line uses `ExitPlanPolicy.levels` at the test stock's latest close, as condition rows
  show live values, plus counts from the preview's history: triggers, entered, qualified. **No R figures** appear
  in the builder: R on one stock's history is unvetted hindsight, which is what the 100-trigger gate of the
  hindsight table exists to prevent.
- The summary sentence (`custom-alert-text.js` `summary`) ends with "…Each trigger is followed as a long paper
  trade: entry at the next open, stop 2× ATR below, target 2 R (capped by nearer resistance), closed after 10
  candles." Rule chips on the alerts list gain one plan chip, `Long · 2× ATR · 2 R`.
- On phones the selects and numbers wrap under their labels; nothing is side by side.

## Everywhere else

**Trigger page** (`custom-alert-trigger.html`): a server-rendered **Trade plan** panel between *Why it triggered*
and *What happened next* (which keeps the forward returns):

```
Trade plan · Long · Projection only                                                   [?]
  Announced at the 5 Nov close   stop 88.73 · target 108.64 · enter at the next open
  Entry     96.63    6 Nov open
  Stop      89.64    2× ATR (ATR 3.49) · risk 6.99 = 7.2% = 2.0 ATR
  Target   108.64    2 R would be 110.61; resistance at 108.64 (25 Sep) is nearer → 1.72 R
  Why       Projection only: the target is below the 2 R you chose.
  Result    Time exit at the 19 Nov close, 94.70, after 10 candles
            −0.28 R · −0.30 R after costs · −2.00%
```

The chart draws entry, stop and target as short line segments from the entry candle to the exit candle (three
two-point line series on the existing fixed-height chart) and an exit marker; the legend names each line, and the
panel repeats every value, so the chart is never needed to read the result. States read "Waits for the next
open", "Open · +0.4 R so far", "Not entered: the next candle opened below the stop (87.10)", "No plan: not enough
history for the 14-candle ATR". Triggers without a plan show no panel.

**Alert page** (`custom-alert.html`): a trade-plan figure as a full-width row under the three existing KPIs:

```
┌ Trade plan · Long · 2× ATR · no target ──────┐   (illustrative numbers)
│ −0.12 R per trade after costs   median −0.31 │
│ 21 trades · 9 stop · 12 time · worst −1.40 R │
│ Held to the time limit: −0.08 R · not trading: 0 R
│ 4 overlapped an earlier trade · 3 at save    │
│ 2 projection only · 3 not entered · 2 open   │
│ 6 earlier triggers used other settings       │
└──────────────────────────────────────────────┘
```

The triggers table gains a **Trade** column ("−0.30 R · time exit", "Projection · −0.30 R", "Not entered",
"Waits for the open") with its own sort; the existing *Higher / Lower* filters stay close to close.

**All signals**: a custom trigger's *Trade outcome* cell shows the modeled return like any technical signal
("−2.00%", before costs) with "−0.30 R after costs · projection" under it; not entered shows 0.00% "Not entered",
like a plan that opened nothing. (All signals filtered to one custom alert redirects to the alert's page, so it
needs no KPI line of its own.)

**Dashboard**: the custom-alert trigger rows add one `hm-note` text, "Long plan · 1.85 R · projection only". No
chart, no new query beyond a join already keyed by event id.

**Email** (`CustomAlertEngine.planLines`, under "Conditions met" for each stock's latest trigger), one line each so
`server-labels.txt` translates them:

```
Trade plan: buy at the next open
Stop: 2 × ATR below the entry (88.73 if it opens at 95.72)
Target: 108.64, capped by a nearer resistance (1.85 R)        or: Target: none, the trade closes at the close of candle 10 after the trigger
Projection only: the capped target is below the reward/risk you chose.        or: Within the interval's risk limits.
```

A trigger without a possible trade says why ("No trade for this trigger: not enough history for the 14-candle
ATR."). The closing line stays "Informational only, not financial advice."

**Telegram, push, Discord, webhook**: they carry the same body text. The digest's `AlertNotice` gets `direction`
= the alert's side (BUY/SELL; null for alerts without a plan), so a channel set to buys only skips short plans,
which custom alerts could not offer before; the builder says so. A digest whose triggers do not all share one plan
side keeps a null direction and goes to every channel, as before. A single-stock digest also gets the facts
`planSide`, `planStopRule` (`ATR_2`, `PERCENT_5`, `STRUCTURE_10`), `planTargetRule` (`TIME`, `RR_2`),
`planStopAtClose`, `planTarget` (absent for a time exit), `planQualified`, `planStatus`, `entryReference`
(`NEXT_OPEN`) and `horizonCandles`. None of them is a name
`ChannelText.tradeFields` prints, so Telegram, push and Discord never show a trigger close labelled "Entry"; the
webhook's `alert` object carries them (additive, so its `version` stays 1). No message is sent when a plan ends
(open question 2).

**Assistant**: the page files describe the new panel, KPI and step: `custom-alert-builder.md`,
`custom-alert-trigger.md`, `custom-alert.md` and `signals.md`, each at most ~600 characters, measured with
`AssistantKnowledgeTest.promptsStayWithinTheBudget` in both languages before merging. Nothing is added to the
shared `custom-alerts/reference.md`: it goes into every prompt and the Polish stock page is at about 63.9k of 64k.
`alertDraft` therefore gets no `exitPlan` yet; the assistant tells users to set the plan in step 4.

## Results in R

Per alert, `CustomAlertTradePlans.results` reads the plan rows of non-deleted triggers and counts those whose `spec`
and `horizon_candles` equal the alert's current settings:

- **Headline**: qualified trades that ended, from triggers recorded after the alert was saved, **one position
  per stock at a time** — mean net R ("per trade"), median net R, counts by exit (target, stop, time), worst net
  R (gaps can lose more than 1 R). A trade whose entry falls before the previous counted trade of the same stock
  and interval ended is left out of the headline and counted as "overlapped an earlier trade" (mostly *every
  candle while true* alerts).
- **Next to it, always**: the same trades *held to the time limit* (mean net R from `horizon_close`) and *not
  trading* (0 R), so a figure is never read without a comparison.
- **Apart**: matched-at-save triggers (followed like any other, counted on their own line), projection-only
  trades that ended (count and mean net R), not entered, open, and "n earlier triggers used other settings"
  (listed in the Trade column, never mixed into the headline).
- **No mean below 10 counted trades**: until then the KPI shows the counts and "Too few trades for an average
  yet (4 of 10)". Under 30: "Few trades so far; these figures can change a lot."
- Deleted triggers are not followed or counted, as for the close-to-close KPI. A day-clustered bootstrap and a
  "same plan on any day" baseline are deferred until alerts reach about 30 counted trades.

The close-to-close figures are kept, not replaced: they do not depend on the exits the user picked, and they are
the only figure for triggers before plans. With a plan, the R KPI comes first.

## Hindsight table (last phase)

On the alert page, below the KPIs, a collapsed section **"Other stop and target settings, in hindsight"**. It is
offered once the alert has 100 triggers with a completed horizon spread over at least 20 trading days in each
half, and says "available after 100 completed triggers (38 so far)" before that. When the row with the best
earlier-half mean is not among the best three later, it adds "The best setting in the earlier half was not among
the best later: differences this size are likely noise." On the local data only alert 3, a test rule that fires on every candle, has
that many, which is a reason to build this last and keep it gated.

```
Other stop and target settings, in hindsight                     (illustrative numbers)
Buying on this alert's own 142 completed triggers. Earlier half: 4 Sep – 14 Oct; later half: 15 Oct – 24 Nov.
Setting                       Within risk limits   Earlier: trades · mean   Later: trades · mean   Not entered
Buy · 3% stop · no target       (your plan)  97%     40 · −0.21 R             42 · +0.05 R            2   [Use]
Buy · 2× ATR · no target                    100%     43 · −0.30 R             44 · −0.02 R            2   [Use]
Buy · 1.5× ATR · no target                  100%     45 · −0.12 R             44 · −0.19 R            1   [Use]
Buy · 2.5× ATR · no target                   98%     41 · −0.25 R             40 · +0.11 R            2   [Use]
Buy · 2× ATR · 2 R target                    14%      7 · —                    9 · —                  5   [Use]
Buy · 5% stop · no target                    93%     49 · −0.16 R             50 · −0.07 R            1   [Use]
Buy · 10-candle low · no target              88%     47 · −0.44 R             46 · −0.35 R            3   [Use]
These settings were tried on past triggers after the fact. A row that looks best here was picked by looking at
the results and will probably do worse on future triggers; a setting that only works in one half is likely noise.
Informational, not financial advice.
```

- Computed on request (a **Show** button, `GET /api/custom-alerts/{id}/exit-comparison`, owner-checked, with its
  own rate limit of 20 a minute) by `CustomAlertExitComparison`: the newest 1,000 completed triggers recorded after
  the alert was saved (with or without a stored plan), stored candles only, `ExitPlanPolicy.followThrough` per
  setting, counted like the headline (qualified, ended, one position per stock; no mean below 10). Kept per alert
  until another trigger completes.
- A fixed menu of six settings (2×, 1.5× and 2.5× ATR with no target; 2× ATR with a 2 R target; a 5% stop; the
  10-candle low or high), with the user's own plan first when it is not one of them; rows always in this order,
  never sorted or highlighted by result. 2.5× rather than 3× ATR: a stop of exactly the daily ceiling is rounded
  against the trader and lands just past it, so a 3× row would always read 0% within the limits. The halves split
  at the median trigger. An alert without a plan picks the side above the table.
- The gate is configurable (`custom-alerts.hindsight.minimum-triggers`, default 100; `minimum-days`, default 20).
- **Use** opens the builder with that plan filled in (`?plan=`); nothing changes until **Save**, and only new
  triggers use it.

## Language, learning mode, accessibility and performance

- Every string in English and Polish (`messages*.properties`; server texts in `i18n/server-labels.txt`, reusing
  the existing "Not filled: …" and "Projection only: insufficient valid volatility history." lines). Polish follows
  `docs/i18n-glossary-pl.md` (pozycja długa / krótka, stop loss, cel, wyjście czasowe, R:R, "Tylko projekcja");
  add "paper trade" (transakcja na papierze), "R after costs" (R po kosztach), "in hindsight" (z perspektywy czasu).
- Learning mode "?" help *(new topics)*: `customAlerts.plan`, `.side`, `.stop`, `.target` (pivot cap),
  `.qualified` (projection only), `.rMultiple` (R and costs), `.hindsight`; `js.learn.customAlerts.outcome` gains
  "With a trade plan, the Trade plan panel shows the modeled trade."
- Side and target kind are radio groups in fieldsets with legends; number fields carry their unit in the accessible
  name ("Stop: 2 times ATR"); warnings and the preview readout use the existing polite live region; the panel is a
  description list; the hindsight table has a caption, `scope` headers and signs written as "−" with "R", never
  colour alone. Keyboard only works throughout; focus stays on the control used.
- No chart on the dashboard, alerts list, watchlist strip or alert page. The trigger page adds three two-point
  series to its existing chart. Building a plan is one ATR over 200 candles and a 60-candle pivot scan; each check
  re-runs at most 60 candles per open plan; the alert KPI is one indexed aggregate; the hindsight table runs only
  when asked.

## Edge cases

| Case | Behaviour |
| --- | --- |
| Open beyond the announced stop or target | Not entered; no R; archive 0.00% |
| Gap through the stop on a later candle | Exit at that open; the loss can exceed 1 R and is shown as it is |
| Both levels in one candle | Stop (weekly/monthly: reconciled daily bars decide when they exist) |
| Split between trigger and exit | `rescaleCustomAlertPlans` divides the plan's prices like the other families'; R and % are unchanged. Splits are applied during the candle sync, before the check fills a plan |
| Candle revised before a plan ends / after | Before: re-resolved on the revised candles. After: kept, as triggers are never retracted |
| No ATR history | ATR stop: no plan, close-to-close outcome. Percent and structure stops: projection only |
| Short with no positive target | No plan |
| Sequences | The trigger candle is the completion candle; a structure stop counts back from it |
| Several intervals | Each trigger uses its own interval's candles, ATR, ceilings and horizon (10 weekly candles = 10 weeks) |
| *Every candle while true* | A trade per trigger; overlaps counted and noted |
| Indexes, ETFs | Plans allowed (price-only). The trigger page notes an index cannot be bought directly. Index bars without volume never reconcile, so the parent bar decides |
| Rule edited | Re-baselines as today; open plans continue under their own snapshot |
| Plan edited or switched off | Since V110: every trigger is replayed with the new plan (marked "Replayed"), or its trade removed |
| Horizon edited | Since V110: the trades are replayed over the new window; each trigger keeps its own close-to-close `outcome_candles` |
| Alert paused, stock stopped | Open plans keep being followed, as forward returns are |
| Trigger deleted | Its plan is no longer followed or counted; deleting the alert cascades |
| Triggers from before this feature | No plan row; shown exactly as today; covered by the hindsight table |
| Newer `plan_version` or plan format | Not advanced or not saved; shown as stored |
| Price below 1 | Stops round to 0.0001 (`TradeRiskPolicy.increment`) |
| No next candle yet (halt, weekend, delisting) | Stays "waits for the next open" |

## Testing

- **`ExitPlanPolicyTest`** *(new)*: the CSCO example above as a golden case (levels, cap, fill, time exit,
  −0.30 R); mirrored long and short; each stop kind; each interval's ceilings at and just past the limit; missing
  ATR per stop kind; pivot cap making a plan projection only; time-exit qualification; adverse rounding;
  not entered on each gap; projection stays projection; qualified failing at the open; ambiguous candle; gap
  through the stop later; horizon counting the entry candle; net R against the
  `TradePlanHistoricalValidationTest` formula; no look-ahead (appending candles never changes a trigger's levels);
  step-wise `levels → fill → resolve` across calls equals `followThrough` on random series.
- **Equivalence** *(new)*: for the same stop, reward/risk and ATR, `ExitPlanPolicy.levels` equals
  `CandlestickSignalLifecyclePolicy.planAtStop` (target, cap, qualification) and resolution equals
  `resolveProtective`. Existing `TradeRiskPolicySidesTest`, `TradePlanRefinementTest` and
  `QualifiedTradePlanIntegrationTest` pass unchanged after the `qualifyRisk` extraction.
- **`ExitPlanTest`** *(new)*: every validation row, `toJson → parse` round trip, version refusal.
- **Integration** (dedicated schema, as the existing suites): `CustomAlertEngineIntegrationTest` extended — a
  trigger opens `AWAITING_FILL`, the next check fills, a later one resolves; retries and missed-run replays are
  idempotent; catch-up triggers get levels from their own candle; paused alerts keep following; plan edits do not
  re-baseline or touch old rows; preview replay results equal the engine's on the same candles.
  `CorporateActionServiceTest`: plan rescaling. `SignalOutcomeCoverageIntegrationTest`: ordering by trade outcome
  with plan, not-entered and plan-less custom rows. `AlertCheckJobStore`: open plans stay scheduled.
- **Messages**: `CustomAlertDigestTest` (plan lines, time exit, several stocks), webhook payload facts, channel
  direction filtering; `CustomAlertMessagesTest` (every server label has Polish).
- **JS**: `custom-alert-text.test.cjs` (side suggestion incl. negation, ANY and conflicts, and every Elliott stage:
  a bullish Wave III or V end suggests selling short; plan sentences EN/PL);
  `custom-alert-builder.test.cjs` (switch, suggestion button, warnings, payload, draft restore);
  `custom-alert-trigger-chart.test.cjs` (level segments).
- **Assistant**: `AssistantKnowledgeTest.promptsStayWithinTheBudget`, with the measured sizes in the PR.
- **Data check** (read-only): replay the 610 completed local triggers with the default plan and compare a sample
  by hand with an independent script, as the worked example was. No conclusions about the rules are drawn.
- **Browser**: builder on desktop and phone, keyboard only, light and dark; trigger page, alert page, archive and
  dashboard in both themes; screenshots and a design critique before handover.

## Delivery phases (separately mergeable)

| PR | Scope | Done when |
| --- | --- | --- |
| 1. Shared model | `ExitPlan`, `ExitPlanPolicy`, `BarRefiner`, `TradeExecutionService.refiner`, `TradeRiskPolicy.qualifyRisk`; unit and equivalence tests. No behaviour change | All new tests pass; every existing trade-plan test passes unchanged |
| 2. Engine and storage | V109; `exit_plan` on save/update/duplicate and the API; `CustomAlertTradePlans`; scheduling branch; split rescaling; export | A plan saved through the API yields correct, idempotent plan rows end to end; no visible UI change |
| 3. Showing results | Trigger panel and chart lines, alert KPI and Trade column, archive cell/header/sort, dashboard note, email lines, channel direction and facts, assistant pages for trigger/alert/signals | A plan made through the API reads correctly everywhere it appears, in both languages |
| 4. Builder | Step 4, side suggestion, warnings, preview readout and R stats, templates, summary and chip, learning help, assistant builder page | A user can add, change and remove a plan on desktop and phone |
| 5. Hindsight table | `CustomAlertExitComparison`, endpoint, section, **Use** into the builder | Shown at 100+ completed triggers, with both halves and the hindsight caption |

Phase 3 lands before the builder so that the first user-made plan already shows everywhere.

## Decisions

1. **Side** is stored on the alert; inference is only a builder suggestion from non-negated pattern and outlook
   conditions, using each Elliott stage's expected move rather than its cycle direction.
2. **One horizon**: the existing `outcome_candles` is both the close-to-close window and the trade's time exit;
   both read the same candle.
3. **Qualified** needs the capped reward/risk to reach the chosen multiple, as candlestick plans do; nearer
   resistance can therefore make a plan projection only. That is why the **default target is a time exit**,
   which qualifies on risk alone.
4. **Gap check against the announced levels** (rule 5), with the candlestick difference written down, not copied.
5. **Plans are snapshots** *(reversed 2026-11-30, see the note at the top)*: plan edits affected new triggers only;
   old triggers were not back-filled, because a plan computed later would look as if it had been announced. Now they
   are back-filled, and the "Replayed" label and the headline's replayed count keep that difference visible.
   Plan edits still never re-baseline the rule.
6. **Augment, not replace**, the close-to-close summary.
7. **Costs** are 10 basis points per side, stored per plan so a later change cannot rewrite history.
8. **Shared code, family storage**: one pure policy in `service`; a 1:1 table for custom alerts; no cross-family table.
9. **Hindsight** is on request, gated at 100 completed triggers, fixed rows, never ranked.

## Open questions

1. Rules with an ANY-direction pattern ("any candlestick pattern"): add a third side, "follow the matched pattern's
   direction"? It needs the matched hit's direction in the evidence and a per-trigger side.
2. Should a plan's end (target, stop, time exit) send a message? Candlestick plans email outcomes; for custom alerts
   it would double the messages of a busy alert and need `OUTCOME_*` kinds for custom triggers.
3. Is 100 the right gate for the hindsight table, given that only one (test) alert reaches it locally?
4. Should the structural buffer be a user setting rather than the interval's 0.20 / 0.25 ATR?
5. Demo trading from a trigger with the plan's stop and target: `virtual_trades.source_alert_event_id` references
   `alert_events` only, so it needs its own link column.
6. When the shared prompt has room, add `exitPlan` to `alertDraft` so the assistant can propose a plan.
7. The pivot cap can veto rather than trim: AAPL closed on 24 Nov at 354.07, 1.31 under a 5 Nov pivot high, so a
   2 R target becomes 0.08 R (the builder readout above is real data). Candlestick plans behave the same, and this
   plan keeps it; the alternative is to ignore pivots nearer than 1 R so the cap only trims.
