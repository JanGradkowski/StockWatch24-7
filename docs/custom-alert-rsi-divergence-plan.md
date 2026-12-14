# Custom alert condition: RSI divergence (plan)

Date: 2026-12-13

Status: approved 13 December 2026. PR 1 (server) merged as #107; PR 2 (builder) is open and goes out with PR 3.

## The idea in one paragraph

A new condition card, **RSI divergence**, in the custom alert builder's "Add a condition". It fires when price
and RSI disagree at two lows (or two highs): for example, price makes a lower low while RSI makes a higher low,
so the selling is losing force. Every kind of divergence traders use is offered (regular, hidden and
exaggerated, each bullish or bearish), on daily, weekly and monthly candles. The user decides how far apart the two
lows may be, within fixed limits. By default the first low must start from oversold (RSI 30 / 70), and the alert
waits for a confirmation before it fires. Both can be changed or switched off. The condition works like the other
cards: in all/any groups, with "not", with "at least once in the last N candles", and as a step of a "then"
sequence.

## The six kinds

| Kind | Bullish (lows) | Bearish (highs) | What it suggests |
|---|---|---|---|
| **Regular** | Price lower low, RSI higher low | Price higher high, RSI lower high | The trend is tiring and may reverse |
| **Hidden** | Price higher low, RSI lower low | Price lower high, RSI higher high | A pullback in a trend is ending, so the trend may continue |
| **Exaggerated** | Price about the same low (double bottom), RSI higher low | Price about the same high (double top), RSI lower high | Like regular, weaker; price is testing the same level |

The three kinds never overlap: two lows count as "the same" (exaggerated) when they are closer than a quarter
of the stock's average candle range (0.25 × ATR 14). Below that band the second low is a lower low (regular),
above it a higher low (hidden). The ATR scales with the candles, so the same rule works on daily, weekly and
monthly charts.

Sources for the definitions: regular and hidden as in
[Babypips: regular](https://www.babypips.com/school/regular_divergence.html) and
[Babypips: hidden](https://www.babypips.com/school/hidden_divergence.html); exaggerated as in
[The Right Trader](https://therighttrader.com/learn/divergence/exaggerated-bullish-divergence). Its naming
varies between sources ("Class B" or "Class C"), but the double bottom or top with a weaker oscillator is the same everywhere.

## Settings and defaults

| Setting | Default | User can set | Why this default |
|---|---|---|---|
| Indicator | RSI (14) of the close | Period and source, through the usual indicator button | Wilder's original RSI, as on the rest of the site |
| Direction | Bullish | Bullish, bearish or either | The picker card starts with the classic case |
| Kinds | Regular | Any mix of regular, hidden and exaggerated (at least one) | Regular is the textbook divergence |
| Distance between the two lows (highs) | 5 to 60 candles | From 2 up to 120 candles, "from" below "to" | 5 and 60 are the usual defaults of TradingView's divergence scripts. 120 is about 6 months of daily, 2.3 years of weekly or 10 years of monthly candles |
| Swing size (under "More settings") | 5 candles | 2 to 10 | A low counts only when it is the lowest of 5 candles on each side. TradingView scripts use the same 5/5 by default |
| Start from oversold / overbought | On: the first low's RSI at or below **30** (bearish: the first high's at or above **70**) | Switch off, or change both levels | Wilder's 30/70 levels. Divergence from an oversold or overbought RSI is the textbook signal. The levels are the RSI's own lower/upper settings, so the RSI pane shows the same lines |
| Confirmation | **Wait for the turn**, within 10 candles | Turn, breakout or none; 1 to 30 candles | See below |
| When | On the latest candle | Or "at least once in the last N candles" (1–60) | Same as other conditions |

The oversold / overbought filter applies to **regular and exaggerated** divergences only. A hidden divergence
happens in a trend, where RSI seldom reaches 30 or 70, so that filter would hide almost all of them. When only
"hidden" is ticked, the field says so and offers one click to add a trend check to the same group ("Close
above SMA (200)" for bullish, "below" for bearish). That uses an existing condition, so nothing new is needed
for it.

### Confirmation

There are three choices in one field:

1. **Wait for the turn** (default). After the second low, a candle must **close above the high of the second
   low's candle**. Bearish: close below the low of the second high's candle. It must happen within the chosen
   number of candles, and before price breaks below that low. This is the usual "confirmation candle" of
   price-action trading. It follows the market's pace: a sharp reversal confirms on the next candle, and a slow drift
   does not confirm. On monthly candles it doesn't mean waiting a fixed 5 months.
2. **Wait for a breakout**, the stricter option. A close above the **highest high between the two lows**
   (bearish: below the lowest low between the two highs), the "neckline" of a double bottom. It's slower and more
   reliable. The Right Trader uses this one for exaggerated divergence.
3. **None.** The alert fires on the candle that makes the second low, as soon as that candle closes. It's the earliest,
   but price can keep falling afterwards, and then the divergence was only a pause.

If price breaks the second low before confirming, that setup is dropped. The new low can then be the second
low of a fresh divergence, if the rules still hold.

The builder calls this "Wait for the turn" and never "Confirmed", because candlestick conditions already use
"Confirmed" for "reached its profit target".

## Precise rules (bullish; bearish is the mirror image)

The rule is evaluated on each completed candle *i*, using only candles up to *i*. A result never changes
when later candles arrive, as for every other condition.

1. **Second low *j*.** Its low is the lowest of the swing-size candles before it and of itself.
   - With confirmation: *j* is before *i*, no candle after *j* up to *i* went lower, and *i* is the **first**
     candle that closes above the turn level (the high of *j*) or the breakout level, at most "within" candles
     after *j*.
   - Without confirmation: *j* is *i* itself.
2. **First low *k*.** It's a full swing low: the lowest of the swing-size candles on **both** sides, all known
   by *i*. It's between "from" and "to" candles before *j*. Candidates are tried from the nearest to the oldest, and the
   first one that passes every test below is used.
3. **RSI at a low** is its lowest reading from 2 candles before to 2 candles after the price low, counting only
   candles known by *i*. RSI often bottoms a candle before or after price.
4. **Kind.** The price lows are compared with the ±0.25 × ATR(14) band (see "The six kinds"). The RSI must be at least
   **2 points** higher at the second low (regular, exaggerated) or 2 points lower (hidden). The 2 points match the
   app's existing divergence check and filter out noise.
5. **Clean lines.** Between the two lows (not counting the 2 candles next to each), no candle's low goes below
   the straight line joining the two price lows, and no RSI reading goes below the line joining the two RSI
   readings. This is what someone drawing the lines by hand would check.
6. **Zone.** For regular and exaggerated, when the filter is on, the first low's RSI must be at or below the RSI's
   lower level.
7. The condition holds on *i* when steps 1–6 hold for the chosen direction and kinds. A step of a sequence counts
   on that candle. "Not" turns it into "no divergence".

## What a trigger shows

- **Evidence** stored with the trigger: kind, direction, both lows (date, price, RSI), the confirmation candle
  and level, and how many candles ago.
- **Notification text** (email, Telegram, Discord, web push, webhook), for example: "RSI (14) bullish regular
  divergence: price made a lower low (48.10 on 2 Apr, after 50.00 on 3 Mar), RSI a higher low (34.9 after
  27.4); turn confirmed on 7 Apr."
- **Trigger chart:** the RSI pane with its 30/70 lines; a line joining the two lows on the price, and one
  joining the two RSI readings; markers 1 and 2; a tick at the confirmation candle (and for a breakout, the level
  it broke as a short dashed line). The chart already widens to show the first low.
- **Builder:** the card's live reading on the test stock ("Latest: bullish regular, lows 3 Mar → 2 Apr,
  confirmed 7 Apr, 5 candles ago" or "None in the loaded history"). The existing preview counts how often the rule would
  have fired and how those triggers turned out.

## Where it plugs in

| Area | Change |
|---|---|
| `CustomAlertDefinition` | New condition kind `DIVERGENCE` (record `DivergenceCondition`): parse, validate, `toJson`, lookback, negate, sequence step (one-candle event, like a pattern). Its RSI operand counts toward the 8-indicator limit. RSI timeframe must be the chart's own, output `value` only |
| New `CustomAlertDivergences` | Pure detector: candles + RSI series → divergence hits. ATR computed from the candles. No Spring, no database |
| `CustomAlertEvaluator` | New case: window check over cached hits, evidence facts, sequence truth |
| `CustomAlertFactsLoader` | Caches hits per stock and settings, like pattern scans |
| `CustomAlertEngine`, `CustomAlertPreview` | Nothing special beyond operands and lookback (the RSI is batched with the other indicators) |
| `CustomAlertText` (server) and `custom-alert-text.js` | Sentences for the rule summary, the alert list and notifications; one template, "RSI bullish divergence" |
| `custom-alert-builder.js` | Picker card, editor fields, learn popovers, live reading |
| `CustomAlertTriggerChart` + `custom-alert-trigger-chart.js` | Points and lines on price and RSI panes |
| `messages.properties`, `messages_pl.properties`, `docs/i18n-glossary-pl.md` | English and Polish text. Glossary: regular = klasyczna, hidden = ukryta, exaggerated = przesadzona (to check against Polish trading sites when writing) |
| Assistant (`custom-alerts/reference.md`, evals) | Short draft-format lines. The Polish prompts are within ~100 characters of the 64,000 budget, so I measure every page first and trim, and I ask you before raising the budget |

Each kind gets a small drawing (two lows on price above, two on RSI below), since the words alone are hard to
picture. PR 2 puts the drawings in the kind tiles themselves rather than in the learn popovers: those are text-only
and off by default, and the tiles are where the choice is made.

**What does not change:** the RSI divergence bonus inside the candlestick and Elliott wave scores stays as
it is, because changing it would shift every signal score and past backtest. No database migration is needed,
because rules are stored as JSON. Existing alerts are untouched.

## Checks before it ships

- **Unit tests** for every kind in both directions, all three confirmation modes, the zone filter, the distance
  limits, the clean-line rule and expiry. A **no-look-ahead test** evaluates random price series candle by candle
  and checks that adding later candles never changes an earlier answer.
- **Definition tests:** round-trip, every validation message, old rules unaffected. **Engine integration
  test** with a stored rule.
- **Real-data check:** run the detector over about 30 US stocks on daily, weekly and monthly candles. Record how
  often each kind fires per stock per year with the defaults, and check 10 trigger charts by eye. The results go
  into this document. If the defaults give almost nothing (likely for monthly regular divergence with the 30/70
  filter), I report it with the numbers rather than quietly loosening them.
- **Speed:** the scheduled-check benchmark with a divergence alert on every stock, to confirm checks stay
  within the current time budget.
- **UI:** screenshots of the builder card, popovers and trigger page in light and dark, desktop and phone, and one
  design-critique round before handover.
- **Assistant:** a few evals ("alert me on bullish RSI divergence", in English and Polish), within the free
  Gemini quota.

## Results of the PR 1 checks (13 December 2026)

### How often divergences happen on real stocks

The 30 stocks: AAPL, MSFT, NVDA, AMZN, GOOGL, META, TSLA, JPM, BAC, XOM, CVX, KO, PEP, PFE, JNJ, MRK, WMT, COST,
HD, MCD, INTC, CSCO, ORCL, IBM, DIS, NKE, BA, CAT, GE and T. Candles came from the local database. Every run used
the default settings (lows 5 to 60 candles apart, swing 5, the 30/70 zone, wait for the turn within 10 candles),
with all three kinds in both directions. The last two columns change one setting each.

**Daily, December 2016 to now (208 stock-years):**

| Kind | Defaults | Per stock per year | Without confirmation | Zone off |
|---|---|---|---|---|
| Bullish regular | 126 | 0.60 | 355 | 194 |
| Bullish hidden | 534 | 2.56 | 1,709 | 534 |
| Bullish exaggerated | 63 | 0.30 | 177 | 155 |
| Bearish regular | 357 | 1.71 | 1,214 | 464 |
| Bearish hidden | 342 | 1.64 | 1,373 | 342 |
| Bearish exaggerated | 104 | 0.50 | 417 | 214 |

**Weekly, December 2006 to now (567 stock-years):**

| Kind | Defaults | Per stock per year | Without confirmation | Zone off | Zone 40/60 |
|---|---|---|---|---|---|
| Bullish regular | 26 | 0.05 | 115 | 61 | 59 |
| Bullish hidden | 350 | 0.62 | 1,010 | 350 | 350 |
| Bullish exaggerated | 25 | 0.04 | 56 | 76 | 66 |
| Bearish regular | 245 | 0.43 | 1,013 | 297 | 296 |
| Bearish hidden | 129 | 0.23 | 593 | 129 | 129 |
| Bearish exaggerated | 83 | 0.15 | 295 | 144 | 141 |

**Monthly, 1990 to now (986 stock-years):**

| Kind | Defaults | Per stock per year | Without confirmation | Zone off | Zone 40/60 |
|---|---|---|---|---|---|
| Bullish regular | 3 | 0.003 | 12 | 8 | 6 |
| Bullish hidden | 132 | 0.13 | 354 | 132 | 132 |
| Bullish exaggerated | 2 | 0.002 | 7 | 17 | 12 |
| Bearish regular | 143 | 0.15 | 760 | 157 | 156 |
| Bearish hidden | 39 | 0.04 | 213 | 39 | 39 |
| Bearish exaggerated | 44 | 0.04 | 176 | 62 | 61 |

What the numbers say:

- **Daily works as intended.** With the defaults, a stock shows a bullish regular divergence about every
  20 months (median 0.6 a year; 4 of the 30 stocks had none) and a bearish one about every 7 months.
- **Weekly and monthly bullish regular divergences are rare with the defaults, as predicted.** Large US stocks
  seldom reach a weekly RSI of 30: 26 weekly signals in 567 stock-years, and 16 of the 30 stocks had none since
  2006. On monthly candles there were 3 in 986 stock-years. Turning the zone off, or moving it to 40/60, roughly
  doubles the weekly count (59 to 61). Monthly stays almost empty either way: lows 5 to 60 months apart that
  are then confirmed within 10 months are rare in themselves.
- **Bearish divergences are more common than bullish ones on every interval.** These stocks rose for most of
  the period, so RSI 70 was reached far more often than RSI 30.
- **Waiting for the turn keeps about a third** of the divergences (daily bullish regular: 126 of 355). The rest
  had their second low broken, or no close above it within 10 candles.
- **Hidden divergence is the most common kind** everywhere, as expected in trending markets. Its counts don't
  change with the zone, because the zone doesn't apply to it.

I kept the defaults as agreed. Whether the weekly and monthly zone should start at 40/60 is a builder question
for PR 2.

Ten triggers were drawn and checked by eye: IBM, BA, COST, HD (breakout) and XOM (exaggerated) daily bullish;
AAPL daily bearish regular and bullish hidden; PFE weekly bullish; JPM weekly and KO monthly bearish. All
ten are real divergences: the price lows (or highs) and RSI go opposite ways, nothing between them crosses
either line, and the confirmation falls on the turn or breakout candle.

### Speed

A check loads at most 1,000 candles per stock and interval. The detector runs once per stock, interval and set
of settings, and its hits serve every candle the check evaluates. On MSFT's full 10,267 daily candles (on
battery, so slower than usual), one stock took:

| Settings | Time |
|---|---|
| Defaults (turn within 10, lows up to 60 apart, swing 5) | 4–6 ms |
| Turn within 30, lows up to 120 apart, swing 2, every kind, both directions, no zone | 24–32 ms |
| Breakout within 30, same wide settings | 63 ms (257 ms before the breakout search was made incremental) |

The first version of the breakout search scanned all candles between the lows for every pair it tried. It now
carries the highest high back from the second low, and stops once the close can no longer clear it. It finds
the same 21,816 hits on 6 stocks across all intervals and settings. On the 1,000 candles a check loads, even
the slowest settings take about 6 ms per stock.

The scheduled-check benchmark can now swap two of its 25 alerts for divergence alerts on every interval
(`-DbenchmarkDivergences=true`). One keeps the defaults. The other uses the slowest settings: every kind, both
directions, lows 2 to 120 candles apart, swing 2, no zone, and a breakout within 30 candles.

On 14 December 2026 I ran it twice back to back on main (5d022ac), on mains power and without interruptions.
Each run replays the same 80 real checks on 7 stocks, across daily, weekly and monthly candles:

| | Usual 25 alerts | 2 of them divergence alerts |
|---|---|---|
| All 80 checks | 188 s | 184 s |
| Slowest daily check | 3.57 s | 3.66 s |
| Slowest weekly check | 5.26 s | 4.56 s |
| Slowest monthly check | 3.51 s | 3.84 s |
| Checks over the 5 s limit | 1 | 0 |

Finding divergences took 124 ms over all 80 checks, under 0.1% of the time: 1 to 2 ms in a typical check, and
18 ms at most, in a monthly check. The one check over 5 s came from the run without divergences (AAPL weekly,
almost all of it Elliott wave counting). The other differences between the two runs are normal run-to-run noise.

## Delivery

Three pull requests from current `main`. The second and third go out together, so nobody gets a trigger whose
chart can't show the divergence yet.

1. **Detection and rule (server):** detector, condition kind, evaluator, caching, notification text, tests,
   real-data check. The builder doesn't offer it yet.
2. **Builder:** picker card, editor, kind drawings, live reading, client text, template, English and Polish.
3. **Trigger page and assistant:** chart lines and markers, evidence panel, assistant reference and evals.

## Decisions I made that you can overrule

1. **Lows and highs come from price** (candle wicks), with RSI read around them. Many TradingView scripts
   instead find RSI's own lows and read price there. Price first matches how your dad described it ("price makes
   a lower low") and what he sees on the chart.
2. **Confirmation defaults to the turn** (fast). The breakout is offered as the strict option, and "none" as the
   early one.
3. **Exaggerated is included**, with "the same level" fixed at 0.25 × ATR rather than another setting.
4. **The oversold/overbought filter covers regular and exaggerated only.** For hidden divergence, the builder offers a
   trend check instead.
5. **RSI only for now.** The rule's format names the indicator, so MACD, Stochastic or MFI divergence could be
   added later with little work.

## Later (not in this plan)

- Divergence markers on the stock page chart.
- Other oscillators (MACD histogram, Stochastic, MFI).
