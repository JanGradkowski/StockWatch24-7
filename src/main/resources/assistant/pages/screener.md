---
id: screener
title: sidebar.screener
routes: [/screener]
templates: [screener]
suggestions: [assistant.suggest.screener.1, assistant.suggest.screener.2]
---
## What this page is for

{{msg:screener.lead}} {{msg:screener.disclaimer}} A screen checks every US stock of the chosen list once, on the
latest daily close, with the same rule language as custom alerts. It sends nothing; to hear when a stock starts
matching, the user creates a custom alert.

## What's on it

- **{{msg:screener.universe}}**: one of the user's watchlists (lists of up to 600 stocks). The line under it says how
  many stocks have data for the newest close; stocks with alerts, or opened recently, are kept current.
  **{{msg:js.screener.universe.keepCurrent}}** opens the list. Stocks outside the US are not checked. Index universes
  (S&P 500, Nasdaq-100, Dow Jones) are listed but not prepared on this server yet.
- **{{msg:screener.filter}}** with three tabs: **{{msg:screener.tab.presets}}** (cards from the custom alert example
  catalog, plus a few screen-only ones), **{{msg:screener.tab.quick}}** (one pattern family or RSI divergence with a
  direction and **{{msg:screener.quick.within}}**, or the close above or below the 50- or 200-day simple average) and
  **{{msg:screener.tab.alert}}** (the rule of one of the user's daily custom alerts; rules with insider or Congress
  trades, or all-time highs and lows, cannot be screened). The rule shows as chips under the tabs.
- **{{msg:screener.run}}**, with how many new screens are left today.
- Results: "{{msg:js.screener.col.stock}}", "{{msg:js.screener.col.close}}", "{{msg:js.screener.col.change}}",
  "{{msg:js.screener.col.why}}" (the conditions that passed) and a row menu (**{{msg:js.screener.action.addToList}}**).
  Click a column heading to sort; it re-sorts the same results without running again. At most 100 matches are
  listed, 50 per page; with more, narrow the rule.
- A "not checked" section: stocks the screen skipped and why. Not checked is never "no match".
- **{{msg:js.screener.recent}}**: screens of the last 7 days; results are kept for a week.

## Data and timing

All stocks of a screen are read on one close, named in the data line above the results ("close of" a date, US). A rule with
chart patterns reads stored pattern detections; stocks without them are prepared in the background
("{{msg:js.screener.notChecked.PREPARING}}"), and running the screen again a few minutes later checks them.
That re-run within the hour doesn't count toward the daily limit. Screens use the default detection settings, not
the user's own, so they can differ from the user's alerts.

## Limits

30 new screens and 200 screens in all per account per UTC day; opening the same screen again within 15 minutes
reuses its results. One screen runs at a time per account.

## Things people get wrong

- A screen is not an alert: it runs once when asked and sends no emails.
- Results are filters to learn from, not recommendations or advice.
