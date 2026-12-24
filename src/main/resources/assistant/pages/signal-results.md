---
id: signal-results
title: signalResults.title
routes: [/signals/results]
templates: [signal-results]
suggestions: [assistant.suggest.signalResults.1, assistant.suggest.signalResults.2]
---
## What this page is for

{{msg:signalResults.lead}} It adds up what StockWatch stored for this account's signals. It does not rank patterns
and does not predict. It opens from **{{msg:signalResults.title}}** in the header of **{{msg:signals.all}}** (`/signals`).

## What's on it

- Buttons for the pattern family (**{{msg:signalResults.family.all}}**, **{{msg:signalResults.family.candlestick}}**,
  **{{msg:signalResults.family.elliott}}**, **{{msg:signalResults.family.harmonic}}**) and filters for interval, buy or
  sell, trade plan and entry dates. The filters are in the address, so a filtered page can be bookmarked.
- Four figures: **{{msg:signalResults.kpi.finished}}**, **{{msg:signalResults.kpi.target}}**,
  **{{msg:signalResults.kpi.stopped}}** and **{{msg:signalResults.kpi.average}}** with the median and the S&P 500 over the
  same days in the same direction. Under 10 finished signals there are counts only.
- The table: all signals, then **{{msg:signalResults.row.qualified}}** beside **{{msg:signalResults.row.projection}}**,
  then one row per pattern with a bar (reached target, stopped out, ran out of time), the number of signals, the average
  and the median. Under 30 signals a row says "{{msg:signalResults.row.earlyResult}}"; patterns under 10 are named below
  the table. Clicking a row lists its signals; each opens its own page.
- **{{msg:signalResults.alerts.title}}**: one row per custom alert, apart from the figures above. With a trade plan it shows
  how its trades ended, as on the alert's page but in percent before costs; without one, only how often the price was higher
  or lower after the alert's follow-up window.
- **{{msg:signalResults.howLink}}** explains the figures, and the last line opens a list of what is left out and why.

## How it counts

- {{msg:signalResults.guide.follow}} {{msg:signalResults.guide.result}}
- {{msg:signalResults.guide.wait}} "{{msg:signalResults.early.count}}" includes them.
- {{msg:signalResults.guide.plans}}
- An Elliott count can give several signals: one for each stage's plan that was entered.
- Left out: signals still open, never entered, deleted, received twice, without a plan, or from older trade rules that
  entered at a price nobody could still trade at.

An open signal's own page has one line with the past results of its pattern, qualified trades and projections apart, once
there are 10.

## Things people get wrong

- These figures differ from the archive's **{{msg:signals.kpi.outcome}}**, which includes older rules and signals whose
  time limit has not passed.
- {{msg:signalResults.guide.luck}} Never tell the user which pattern to trade.
