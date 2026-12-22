# Custom alert conditions on different candles, and Elliott waves under way

Date: 2026-12-22

Status: built on the `custom-alert-condition-intervals` branch.

## The idea

A custom alert is checked after the close of its own candles, daily by default. Until now every condition read those
candles too. Now each condition can read **longer** ones: a daily alert can hold a condition on weekly or monthly candles,
a weekly alert one on monthly candles.

> Something has to happen on the weekly chart and something else on the daily one, for example a wave 3 on weekly and a
> wave 5 on daily.

That is one daily alert with two conditions:

1. **Weekly candles** · bullish Elliott Wave under way, wave III, started in the last 26 candles.
2. **Daily candles** · bullish Elliott Wave signal, end of wave V, in the last 5 candles.

It is also an example rule in the builder ("Weekly wave 3 + daily wave 5"). A bullish wave V that ends says the rise is
probably over for now, so the rule finds pullbacks inside a larger move. It is not a buy signal, and the example starts
without a trade plan.

## Rules

- **What can read longer candles:** indicator and price tests, all three pattern families and RSI divergences. Outlook,
  insider and Congress conditions, and the steps of a sequence, read the alert's own candles.
- **Longer only.** The candles must be longer than every interval ticked for the alert. When the user ticks a longer interval
  later, the condition says so and saving is refused, rather than changing the rule silently.
- **Finished candles only.** A daily candle reads the last weekly candle that ended before its own week. A week therefore
  counts from the following Monday's close, in checks, previews and trade replays alike, so nothing looks ahead.
  A live check also waits until a later weekly candle is stored: that proves the week it reads is final.
- **Windows count the condition's own candles.** "In the last 5 candles" on weekly candles is 5 weeks.
- **No longer candle yet** (a new listing), or none from the last three weeks or months because their refresh keeps
  failing: the condition is not met, reversed or not.
- **The first check after saving** works from stored candles, but refreshes weekly and monthly ones that stop too early:
  nobody may have opened the stock on them for months. When they stay outdated, the next scheduled check sets the baseline.
  Weekly and monthly timeframes of single indicators get the same refresh.
- **The alert fires on its own candle**, the one on which the last missing part became true.

In the JSON a condition has `"timeframe": "1wk"` or `"1mo"`, the names indicators already used for their own timeframe.
Without it the condition reads the alert's candles, so saved alerts are unchanged and no migration was needed.

## Waves under way

The detector finds wave *ends*. "In a wave 3 on weekly" means the wave has started and has not ended, which is a state that
lasts for months, so Elliott conditions got a second reading (`"status": "UNDER_WAY"`):

| Under way | Starts at | Is over when |
|---|---|---|
| Wave III | the end of wave II | a later turn of the same direction ends wave III or a later wave |
| Wave IV | the end of wave III | the same, from wave IV on |
| Wave V | the end of wave IV | the same, for wave V |
| Correction | the end of wave V | the end of the correction |

It also stops when a candle **closes** beyond the point the wave started from: a close below wave II's low says a bullish
wave III never was one. The window says how long ago the wave may have started. Wave II cannot be watched while it runs,
because its start (the end of wave I) is not a signal of its own. `ElliottWaveUnderWay` holds these rules.

## Previews and live checks

A live check reads the wave count as it stands on that candle. A preview replays about two years and, for speed, keeps each
wave end from the first count that showed it, even when a later count dropped it. For waves that *ended* that is what a user
would have been told. For waves *under way* it can count a start that the detector has since withdrawn.

Measured on 10 stocks over their last 78 weekly candles, both directions (1,560 readings per row):

| Wave under way | Started within | Live | Preview | Both |
|---|---|---|---|---|
| III | 26 / 52 | 463 / 586 | 463 / 586 | 463 / 586 |
| IV | 26 / 52 | 215 / 286 | 235 / 343 | 214 / 285 |
| V | 26 / 52 | 164 / 202 | 195 / 246 | 164 / 202 |
| Correction | 26 / 52 | 202 / 229 | 202 / 229 | 202 / 229 |

Wave III and the correction agree exactly. For waves IV and V a preview counts 9–22% more candles than live checks would.
Removing that needs the candle on which each signal was last shown, which means a new column and rebuilding the stored
history. That is left for later.

The first preview of a weekly wave on a stock tests only its latest candle until the weekly history has been built in the
background, which takes a few minutes per stock. The page fills in by itself, as for daily waves.

## Where it shows

- **Builder:** every such condition starts with **Candles**. Elliott conditions have **Watch for**: a wave that ended, or one
  under way. The summary names the candles of every part once they differ.
- **Trigger page:** "Why it triggered" names the weekly or monthly candle each condition read. The chart has a Daily / Weekly
  switch and draws one at a time, because two full charts are slow on weak graphics cards and too small on a phone.
- **E-mails:** the rule names its candles, with the longer candle that was read and the wave under way.
- **Assistant:** knows the choices and can draft such rules.

## Left out

- **Sequences** count the alert's own candles, so their steps cannot read longer ones.
- **Screens** read stored daily candles only and refuse conditions on longer ones with a message. Waves under way on daily
  candles can be screened.
- **Nesting:** nothing checks that the daily waves belong to the weekly one. Both conditions simply have to be true together.
