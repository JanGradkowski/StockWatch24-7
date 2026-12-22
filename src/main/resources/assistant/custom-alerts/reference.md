# Custom alert reference

A **custom alert** is the user's own rule built from conditions. It is saved once and watches stocks
through the user's watchlists. After every completed candle of each of the alert's intervals, StockWatch checks
each watched stock; when the rule is true, it records a **trigger**, shows it on the dashboard
(`/home`), in the alert's own list and in the watchlist, and can send an email. Each trigger has a page
explaining which conditions were met. Alerts are created at `/custom-alerts/new` (button
**{{msg:customAlerts.new}}** on `/custom-alerts`, or from a stock page). Candles are daily, weekly or
monthly only: there are no intraday alerts.

## The builder, top to bottom

On wide screens a step list on the left (**{{msg:customAlerts.builder.step.name}}**,
**{{msg:customAlerts.builder.step.rule}}**, **{{msg:customAlerts.builder.step.when}}**,
**{{msg:customAlerts.builder.step.where}}**) marks each step done, needing attention or not started, and jumps to it.

**1 · {{msg:customAlerts.builder.step.name}}** — **{{msg:customAlerts.builder.name}}** (up to 80
characters; if left empty it is named after the first condition when saved) and
**{{msg:customAlerts.builder.description}}**.

**2 · {{msg:customAlerts.builder.step.rule}}**
- While the rule is empty it says "{{msg:js.ca.builder.emptyTitle}}" and offers three examples
  ("{{msg:js.ca.builder.startWith}}") plus a link to all of them (see "Examples in the builder").
- **{{msg:customAlerts.builder.addCondition}}** opens the window **{{msg:js.ca.conditionPicker.title}}**: a search
  field (**{{msg:js.ca.conditionPicker.search}}**; typing an indicator's name lists matching indicators too) and
  these choices in sections (each creates a condition you can then change):
  - **{{msg:js.ca.picker.rsi.title}}** — RSI (14) is below 30.
  - **{{msg:js.ca.picker.maCross.title}}** — EMA (50) crosses above EMA (200).
  - **{{msg:js.ca.picker.volume.title}}** — Relative volume is above 2.
  - **{{msg:js.ca.picker.breakout.title}}** — the close makes a new high compared with the last 20 candles.
  - **{{msg:js.ca.picker.priceLevel.title}}** — the close crosses above a level (pre-filled near the latest close).
  - **{{msg:js.ca.picker.priceChange.title}}** — the close rises by at least 5% over 5 candles.
  - **{{msg:js.ca.picker.fromTop.title}}** — the close is at least 20% below its all-time high.
  - **{{msg:js.ca.picker.candlestick.title}}** — a bullish candlestick pattern, confirmed within the last 3 candles.
  - **{{msg:js.ca.picker.elliott.title}}** — a bullish Elliott Wave II end within the last 5 candles.
  - **{{msg:js.ca.picker.harmonic.title}}** — a bullish harmonic pattern within the last 3 candles.
  - **{{msg:js.ca.picker.outlook.title}}** — the automated outlook is at least a moderate buy.
  - **{{msg:js.ca.picker.insider.title}}** — insider purchases in the last 30 days.
  - **{{msg:js.ca.picker.congress.title}}** — congressional purchases in the last 45 days.
  - **{{msg:js.ca.picker.anyIndicator.title}}** — opens **{{msg:js.ca.indicatorDialog.title}}** to pick any
    indicator from the list below.
  - **{{msg:js.ca.picker.sequence.title}}** — starts an ordered sequence (see "Sequences").
- **{{msg:customAlerts.builder.addGroup}}** adds another group (see "Groups"). When the whole rule is one
  sequence, it grows from inside the sequence instead: **{{msg:js.ca.builder.addStep}}** and
  **{{msg:js.ca.builder.combine}}**.

**3 · {{msg:customAlerts.builder.step.when}}**
- **{{msg:customAlerts.builder.checkEvery}}**: tick **{{msg:customAlerts.builder.interval.DAILY}}**,
  **{{msg:customAlerts.builder.interval.WEEKLY}}**, **{{msg:customAlerts.builder.interval.MONTHLY}}** or several of
  them. With several, the same rule runs on each interval's own candles (windows and quiet periods count that
  interval's candles), each trigger names its interval, and the preview has a toggle to test each one.
  {{learn:customAlerts.interval}}
- **{{msg:customAlerts.builder.firesLabel}}** — one of:
  - **{{msg:customAlerts.mode.BECOMES_TRUE}}** (default, recommended): {{msg:customAlerts.mode.BECOMES_TRUE.help}}
  - **{{msg:customAlerts.mode.ONCE}}**: {{msg:customAlerts.mode.ONCE.help}}
  - **{{msg:customAlerts.mode.EVERY_CANDLE}}**: {{msg:customAlerts.mode.EVERY_CANDLE.help}}
- "{{msg:customAlerts.builder.quietBefore}} … {{msg:customAlerts.builder.candlesUnit}}" (0–60, default 0):
  {{learn:customAlerts.quiet}}

**4 · {{msg:customAlerts.builder.step.where}}** — {{msg:customAlerts.builder.whereHelp}} Tick a watchlist,
then choose **{{msg:js.ca.targets.allStocks}}** ({{msg:js.ca.targets.allNote}}) or
**{{msg:js.ca.targets.chosenStocks}}** (tick members). A list whose allowed signal types exclude custom
alerts cannot be ticked. To watch a single stock that is in no list, type its ticker under the lists and
press **{{msg:js.ca.targets.singleAdd}}**; StockWatch asks which watchlist it goes in (or a new one) and
adds it when the alert is saved. An alert cannot be saved without stocks to watch: Save then jumps here.
An account can monitor a limited number of instruments in total; the preview shows how many the alert adds.
Under **{{msg:customAlerts.builder.afterTitle}}**:
- **{{msg:customAlerts.builder.email}}** (ticked by default). {{msg:customAlerts.builder.emailNote}}
  {{msg:customAlerts.builder.emailSettings}} (`/settings/analysis-alerts`).
- **{{msg:customAlerts.builder.notifyExisting}}**: {{learn:customAlerts.notifyExisting}}
- "{{msg:customAlerts.builder.outcomeBefore}} … {{msg:customAlerts.builder.outcomeAfter}}" (1–60, default 10):
  {{learn:customAlerts.outcome}}

**{{msg:customAlerts.preview.title}}** (right side; on phones a **{{msg:customAlerts.preview.title}}** button in the
Save bar opens it as a sheet, and step 2 shows the latest reading) — {{learn:customAlerts.preview}}
Type a ticker in **{{msg:customAlerts.preview.testOn}}** and press **{{msg:customAlerts.preview.test}}** (or
Ctrl+Enter anywhere). It shows whether the stock matches now, "{{msg:js.ca.preview.conditionsMet}}", a strip of
past triggers (green where the price was higher afterwards, red where lower) and what the price did after them.
Each condition card also shows **{{msg:js.ca.readout.met}}** / **{{msg:js.ca.readout.unmet}}** for the test stock.

The Save bar at the bottom says what the alert will watch, or what is still missing (with its step).
**{{msg:customAlerts.builder.save}}** saves; **{{msg:common.cancel}}** leaves without saving. An unsaved new alert is
kept in the browser: opening the builder again offers to restore it.

## Conditions

Every condition card shows its kind and the condition in words, its reading on the test stock, a menu and
× **{{msg:js.ca.builder.remove}}** (removing can be undone for a few seconds from the Save bar). The menu has
**{{msg:js.ca.builder.negate}}** ({{learn:customAlerts.negate}} A reversed condition shows a NOT badge, and the
menu then offers **{{msg:js.ca.builder.unreverse}}**), **{{msg:js.ca.builder.then}}** (makes it the first step of a
sequence), **{{msg:js.ca.builder.duplicate}}**, **{{msg:js.ca.builder.moveUp}}** and **{{msg:js.ca.builder.moveDown}}**.

Indicator, price, pattern and divergence conditions have **{{msg:js.ca.builder.candleSize}}**: the alert's own, or longer
ones (daily alert: weekly or monthly; weekly alert: monthly). Only finished ones count, a week from the next Monday's close,
and the condition's windows count them (5 = 5 weeks). Not in sequences or screens.

### Indicator or price (kind `VALUE`)

- **{{msg:js.ca.builder.watch}}**: **{{msg:js.ca.price.CLOSE}}**, **{{msg:js.ca.price.OPEN}}**,
  **{{msg:js.ca.price.HIGH}}**, **{{msg:js.ca.price.LOW}}**, **{{msg:js.ca.price.VOLUME}}** or
  **{{msg:js.ca.builder.anIndicator}}**. For an indicator, the **{{msg:js.ca.builder.indicator}}** button opens
  **{{msg:js.ca.indicatorDialog.title}}**: search or pick, set its numbers, choose
  **{{msg:js.ca.indicatorDialog.line}}** when it has several lines, then **{{msg:js.ca.indicatorDialog.use}}**.
  An indicator can also have a longer timeframe of its own (**{{msg:js.ca.timeframe.option.1wk}}**,
  **{{msg:js.ca.timeframe.option.1mo}}**).
- **{{msg:js.ca.builder.condition}}** (operator):
  - **{{msg:js.ca.opLabel.ABOVE}}** / **{{msg:js.ca.opLabel.BELOW}}** — on every candle on that side.
  - **{{msg:js.ca.opLabel.CROSSES_ABOVE}}** / **{{msg:js.ca.opLabel.CROSSES_BELOW}}** — only on the candle
    that moves across. {{learn:customAlerts.operator}}
  - For these four, **{{msg:js.ca.builder.comparedWith}}**: **{{msg:js.ca.builder.aNumber}}** (then
    **{{msg:js.ca.builder.value}}**; for RSI and similar, one-click buttons offer the usual levels such as 30
    and 70), **{{msg:js.ca.builder.theClose}}**, or **{{msg:js.ca.builder.anotherIndicator}}** (then
    **{{msg:js.ca.builder.otherIndicator}}**). It may be another line of the same indicator (MACD line vs
    signal line) but not the very same line.
  - **{{msg:js.ca.opLabel.BETWEEN}}** / **{{msg:js.ca.opLabel.OUTSIDE}}** — **{{msg:js.ca.builder.lower}}**
    and **{{msg:js.ca.builder.upper}}** (lower must be below upper).
  - **{{msg:js.ca.opLabel.RISING}}** / **{{msg:js.ca.opLabel.FALLING}}** — **{{msg:js.ca.builder.inARow}}** (1–20).
  - **{{msg:js.ca.opLabel.CHANGE_ABOVE}}** / **{{msg:js.ca.opLabel.CHANGE_BELOW}}** —
    **{{msg:js.ca.builder.percent}}** (0–1000) and **{{msg:js.ca.builder.overCandles}}** (1–250).
  - **{{msg:js.ca.opLabel.NEW_HIGH}}** / **{{msg:js.ca.opLabel.NEW_LOW}}** —
    **{{msg:js.ca.builder.lookback}}** (2–250).
  - **{{msg:js.ca.opLabel.DOWN_FROM_HIGH}}** / **{{msg:js.ca.opLabel.UP_FROM_LOW}}** — **{{msg:js.ca.builder.percent}}**,
    **{{msg:js.ca.builder.measuredFrom}}** **{{msg:js.ca.builder.allTimeHigh}}** (default) or the last N candles (2–500;
    52-week: 250 daily). A price counts candle highs (lows).
- **{{msg:js.ca.builder.when}}** (not shown inside a sequence): **{{msg:js.ca.window.label.LATEST}}**,
  **{{msg:js.ca.window.label.ANY}}** or **{{msg:js.ca.window.label.EVERY}}** (the last one is not offered for
  crosses, new highs and new lows), with **{{msg:js.ca.builder.candles}}** (1–60). {{learn:customAlerts.window}}

### Chart pattern (kind `PATTERN`)

- **{{msg:js.ca.builder.patternFamily}}**: **{{msg:js.ca.kind.CANDLESTICK}}**, **{{msg:js.ca.kind.ELLIOTT_WAVE}}**
  or **{{msg:js.ca.kind.HARMONIC_FORMATION}}**. Detection follows the user's own pattern settings
  (Settings → Candlestick patterns / Elliott waves / Harmonic patterns).
- Candlesticks only, **{{msg:js.ca.builder.status}}**: **{{msg:js.ca.patternStatus.CONFIRMED}}** (default) or
  **{{msg:js.ca.patternStatus.DETECTED}}**. {{learn:customAlerts.status}}
- Elliott only, **{{msg:js.ca.builder.waveStatus}}**: **{{msg:js.ca.waveStatus.ENDED}}** or
  **{{msg:js.ca.waveStatus.UNDER_WAY}}** (started, end not found, no close beyond its start; the window says how long
  ago it may have started). Not in sequences.
- **{{msg:js.ca.builder.direction}}**: **{{msg:js.ca.direction.BULLISH}}**, **{{msg:js.ca.direction.BEARISH}}**
  or **{{msg:js.ca.direction.ANY}}**. {{learn:customAlerts.direction}}
- **{{msg:js.ca.builder.withinCandles}}** (or **{{msg:js.ca.builder.confirmedWithin}}** for confirmed
  candlesticks), 1–60. {{learn:customAlerts.detected}}
- **{{msg:js.ca.builder.minScore}}**, 0–100. {{learn:customAlerts.minScore}}
- **{{msg:js.ca.builder.patterns}}**: "{{msg:js.ca.builder.anyPattern}}" or tick specific ones (names below).
- Harmonic only: **{{msg:js.ca.builder.stillValid}}**.

### Automated outlook (kind `OUTLOOK`)

**{{msg:js.ca.builder.direction}}** **{{msg:js.ca.outlookDirection.BUY}}** or **{{msg:js.ca.outlookDirection.SELL}}**,
**{{msg:js.ca.builder.atLeast}}** **{{msg:js.ca.strength.SLIGHT}}**, **{{msg:js.ca.strength.MODERATE}}** or
**{{msg:js.ca.strength.STRONG}}**. {{learn:customAlerts.outlook}}

### Insider or Congress trades (kinds `INSIDER`, `CONGRESS`)

**{{msg:js.ca.builder.transaction}}** **{{msg:js.ca.transaction.PURCHASE}}** or **{{msg:js.ca.transaction.SALE}}**;
**{{msg:js.ca.builder.inLastDays}}** (insiders 1–730, Congress 1–365); **{{msg:js.ca.builder.minPeople}}**
(1–20; {{learn:customAlerts.minPeople}}); **{{msg:js.ca.builder.minTotalInsider}}** /
**{{msg:js.ca.builder.minTotalCongress}}**; **{{msg:js.ca.builder.roles}}** ({{msg:js.ca.activity.role.OFFICER}},
{{msg:js.ca.activity.role.DIRECTOR}}, {{msg:js.ca.activity.role.OWNER}}) or **{{msg:js.ca.builder.chambers}}**
({{msg:js.ca.activity.chamber.HOUSE}}, {{msg:js.ca.activity.chamber.SENATE}}).
Insiders: {{learn:customAlerts.filingDate}} Congress: {{msg:js.ca.builder.congressNote}}
Filings exist for stocks only: for indexes and ETFs such a condition is skipped. An alert made only of
filing conditions is checked whenever new filings arrive instead of after each candle.

## Groups

With one group, its conditions are joined by a switch shown once it has two conditions:
**{{msg:js.ca.builder.allConditions}}** (AND), **{{msg:js.ca.builder.anyCondition}}** (OR) or
**{{msg:js.ca.builder.inOrder}}** (a sequence). {{learn:customAlerts.groups}} With two or more groups, a line
"{{msg:js.ca.builder.triggerWhen}} [{{msg:js.ca.builder.all}} / {{msg:js.ca.builder.any}}]
{{msg:js.ca.builder.ofTheseGroups}}" joins the groups, and each group has
**{{msg:js.ca.builder.addToGroup}}**. Example: (RSI below 30 AND bullish candlestick) OR (insider buying) is
two groups joined with **{{msg:js.ca.builder.any}}**.

## Sequences ("{{msg:js.ca.builder.inOrder}}")

{{learn:customAlerts.inOrder}} Build one with **{{msg:js.ca.builder.then}}** on a condition (it becomes step 1
and the step picker opens), with **{{msg:js.ca.picker.sequence.title}}** in the picker, or by switching a
group to **{{msg:js.ca.builder.inOrder}}**. Next steps are added with **{{msg:js.ca.builder.addStep}}**.
- Steps can be indicator/price conditions and chart patterns only (not outlook, insider or Congress), 2–4
  steps. A pattern step cannot be reversed.
- **{{msg:js.ca.builder.stepInARow}}** (on indicator and price steps, except crosses and rises/falls):
  {{learn:customAlerts.inARow}}
- Between steps: "↓ {{msg:js.ca.builder.thenWithin}} [N] {{msg:js.ca.builder.thenUnit}}" (1–60, default 5).
  {{learn:customAlerts.within}}
- **{{msg:js.ca.builder.span}}** (2–120): {{learn:customAlerts.span}}
- **{{msg:js.ca.builder.completed}}**: **{{msg:js.ca.builder.completedLatest}}** or
  **{{msg:js.ca.builder.completedRecent}}** with a number. {{learn:customAlerts.completed}}
- To combine a sequence with other conditions, put those in another group joined with
  **{{msg:js.ca.builder.all}}**. Where a condition sits decides the timing: in its own group it may happen
  around the same time as the sequence; as the last step it must happen after the previous step. ↑ on a
  condition just below a sequence makes it the last step; ↓ on the last step takes it out again.

## Limits

{{limits}}. Conditions on another stock (for example "when the S&P 500 falls") are not possible: every
condition reads the stock being checked.

## Choices that change the meaning

- **Crosses** marks one candle; **is above/below** holds for as long as the value stays there. For
  "tell me when it happens" use a cross or the default trigger mode **{{msg:customAlerts.mode.BECOMES_TRUE}}**.
- "Fell 20%": **{{msg:js.ca.opLabel.CHANGE_BELOW}}** = vs N candles ago, **{{msg:js.ca.opLabel.DOWN_FROM_HIGH}}** =
  vs the top. Ask when both fit.
- **{{msg:js.ca.window.label.LATEST}}** vs **{{msg:js.ca.window.label.ANY}}**: conditions joined with AND must
  all be true; a window of a few candles lets them happen close together instead of on the same candle.
- Candlestick **{{msg:js.ca.patternStatus.CONFIRMED}}** comes late and rarely (most patterns never reach
  their target); **{{msg:js.ca.patternStatus.DETECTED}}** comes early, outcome open. Ask when unclear.
- Give Elliott wave ends, known a few candles late, a window of about 5 candles or more.
- "X on weekly and Y on daily" = one daily alert whose X has `"timeframe": "1wk"`, not two intervals. "In wave 3" =
  under way; "wave 3 finished" = ended.

## The alertDraft format

`alertDraft` is JSON text of this object (field names and values exactly as written; labels in
parentheses):

```
{"name": "...", "description": "...", "intervals": ["DAILY" | "WEEKLY" | "MONTHLY", ...],
 "triggerMode": "BECOMES_TRUE" | "ONCE" | "EVERY_CANDLE", "quietCandles": 0, "outcomeCandles": 10,
 "definition": {"version": 1, "match": "ALL" | "ANY", "groups": [GROUP, ...]}}
```

- `intervals`: one to three; usually `["DAILY"]`. Several only when the user asks for the same rule on more than
  one candle length. A `timeframe` must be longer than all of them.

- GROUP: `{"id": "g1", "match": "ALL" | "ANY" | "THEN", "conditions": [CONDITION, ...]}`. `match` of the
  definition joins groups (only matters with 2+ groups). A `THEN` group (sequence) also has
  `"span": 2–120` and `"window": {"mode": "LATEST"}` or `{"mode": "ANY", "candles": N}`
  (**{{msg:js.ca.builder.completed}}**), and every condition in it has `"step": {"candles": N}` (in a row;
  first step) or `"step": {"candles": N, "within": M}` (later steps).
- Every condition has `"id"` (c1, c2, … unique) and `"kind"`; `"negate": true` reverses it (default false).
  `VALUE`, `PATTERN` and `DIVERGENCE` can have `"timeframe": "1wk" | "1mo"`: read on those candles.
- `VALUE`: `"subject": OPERAND, "operator": OP`, optional `"window": WINDOW` (default latest candle), plus, by operator:
  `ABOVE`, `BELOW`, `CROSSES_ABOVE`, `CROSSES_BELOW` → `"compare": OPERAND`;
  `BETWEEN`, `OUTSIDE` → `"lower": n, "upper": n`; `RISING`, `FALLING` → `"candles": 1–20`;
  `CHANGE_ABOVE`, `CHANGE_BELOW` → `"percent": 0–1000, "candles": 1–250`; `NEW_HIGH`, `NEW_LOW` →
  `"candles": 2–250`; `DOWN_FROM_HIGH`, `UP_FROM_LOW` → `"percent": 0–100` / `0–1000`, `"candles": 2–500` (none: all-time).
  - OPERAND: `{"kind": "VALUE", "value": 30}` · `{"kind": "PRICE", "field": "CLOSE" | "OPEN" | "HIGH" | "LOW" | "VOLUME"}`
    · `{"kind": "INDICATOR", "type": "RSI", "parameters": {"period": 14}, "output": "value"}`. `type`,
    parameter names and `output` come from the indicator list below; parameters left out take their
    defaults.
  - WINDOW: `{"mode": "LATEST"}` · `{"mode": "ANY", "candles": 1–60}` · `{"mode": "EVERY", "candles": 1–60}`
    (`EVERY` not with crosses, `NEW_HIGH`, `NEW_LOW`).
- `PATTERN`: `"family": "CANDLESTICK" | "ELLIOTT_WAVE" | "HARMONIC_FORMATION", "direction": "BULLISH" |
  "BEARISH" | "ANY", "patterns": [names, or empty for any], "window": {"mode": "ANY", "candles": 1–60}`;
  candlesticks also `"status": "CONFIRMED" | "DETECTED"`; Elliott `"status": "UNDER_WAY"` for a wave under way
  (`WAVE_III_END` = wave III; not `WAVE_II_END`; about 26 candles); optional `"minScore": 0–100`; harmonics optional
  `"stillValid": true`.
- `DIVERGENCE` (RSI divergence): `"direction"` as `PATTERN` (default `BULLISH`), `"kinds"` of `REGULAR` (default),
  `HIDDEN`, `EXAGGERATED`, `"minCandles"`/`"maxCandles"` between the lows (5/60, 2–120), `"zone": true` (first
  low at or below RSI 30), `"confirm": "TURN"` (or `BREAKOUT`, `NONE`) within `"confirmWithin": 10` (1–30), window
  as `PATTERN`. Omit defaults.
- `OUTLOOK`: `"direction": "BUY" | "SELL", "strength": "SLIGHT" | "MODERATE" | "STRONG"`.
- `INSIDER`: `"transaction": "PURCHASE" | "SALE", "days": 1–730, "minCount": 1–20`, optional
  `"minTotal": dollars`, `"roles": [] or some of "OFFICER", "DIRECTOR", "OWNER"`.
- `CONGRESS`: the same with `"days": 1–365` and `"chambers": [] or "HOUSE" / "SENATE"` instead of roles.

## Indicators a custom alert can use

Each line: `TYPE` name: settings (`key` label = default [range] {choices}) → lines (`output` label).
`period` is the field labelled **{{msg:js.ind.input.period}}**. Lengths take 1 (or 2) to 500 unless a range is shown. `source` takes a price: close, open, high, low, hl2, hlc3,
ohlc4, hlcc4. `timeframe` takes chart (default), 1wk or 1mo. Settings left out keep their default.

{{catalog:indicators}}

## Pattern names

{{catalog:patterns}}

## Examples in the builder

The empty builder offers these starting points (names as shown): {{msg:js.ca.template.oversold-bounce.name}},
{{msg:js.ca.template.golden-cross.name}}, {{msg:js.ca.template.insider-cluster.name}},
{{msg:js.ca.template.congress-trend.name}}, {{msg:js.ca.template.elliott-wave-three.name}},
{{msg:js.ca.template.breakout-volume.name}}, {{msg:js.ca.template.harmonic-reversal.name}},
{{msg:js.ca.template.uptrend-pullback.name}}, {{msg:js.ca.template.oversold-recovery.name}},
{{msg:js.ca.template.oversold-recovery-then-candle.name}}. When a goal matches one closely, you may say the
user can click it and then adjust it.
