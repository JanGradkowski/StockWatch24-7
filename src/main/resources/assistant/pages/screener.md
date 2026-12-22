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
matching, the user creates a custom alert, which the page starts from the screen.

## What's on it

- **{{msg:screener.universe}}**: one of the user's watchlists (lists of up to 600 stocks). The line under it says how
  many stocks have data for the newest close; stocks with alerts, or opened recently, are kept current.
  **{{msg:js.screener.universe.keepCurrent}}** opens the list. Stocks outside the US are not checked. Or a US index
  (S&P 500, Nasdaq-100, Dow Jones), once prepared overnight (the note names that close). While the next close is
  prepared, index screens use the previous one; pattern and outlook rules wait.
- **{{msg:screener.filter}}** with four tabs: **{{msg:screener.tab.presets}}** (cards from the custom alert example
  catalog, plus a few screen-only ones), **{{msg:screener.tab.quick}}** (one pattern family or RSI divergence with a
  direction and **{{msg:screener.quick.within}}**, the close above or below the 50- or 200-day simple average, or the
  outlook once prepared) and
  **{{msg:screener.tab.alert}}** (a daily custom alert's rule, or one built for the screen; rules with insider or Congress
  trades, all-time highs and lows, or conditions on weekly or monthly candles cannot be screened), and **{{msg:screener.tab.saved}}** (the user's saved
  screens, pinned first; choosing one picks its list and rule, and it runs in its saved sort). Each has a menu to pin,
  rename or delete it; one whose list was deleted can't run. The rule shows as chips
  under the tabs; **{{msg:js.screener.rule.edit}}** opens it in the rule builder for this screen only.
- **{{msg:screener.run}}**, with how many new screens are left today.
- Results: "{{msg:js.screener.col.stock}}", "{{msg:js.screener.col.close}}", "{{msg:js.screener.col.change}}",
  "{{msg:js.screener.col.outlook}}" (if prepared), "{{msg:js.screener.col.signal}}" (when the rule last held),
  "{{msg:js.screener.col.why}}"
  (the conditions that passed) and a row menu (open the stock,
  **{{msg:js.screener.action.addToList}}**, or create an alert for that one stock).
  Column headings sort the same results without running again. At most 100 matches are
  listed, 50 per page; with more, narrow the rule.
- **{{msg:js.screener.actions.alert}}** under the summary: an alert with the screen's rule, either on the listed
  matches (they go on a new watchlist first) or on the whole list that was screened. Each choice shows how many stocks
  are new to the user's monitoring; a choice that would pass the limit of 300 monitored stocks per account, or a list
  that doesn't allow custom alerts, can't be picked and says why. It opens the custom alert builder with the rule and
  the stocks filled in; nothing is saved until the user saves the alert there.
- **{{msg:js.screener.actions.list}}**: a new watchlist of the listed matches, named by the user.
- **{{msg:js.screener.actions.save}}**: keeps the list, the rule and the sort under a name, to run again from the
  **{{msg:screener.tab.saved}}** tab (up to 25 per account). A saved screen sends nothing; it runs only when the user
  runs it, and each run counts like any other.
- A "not checked" section: stocks the screen skipped and why. Not checked is never "no match".
- A **{{msg:js.screener.fallback}}** tag on a match: some of its candles came from the backup data source; it was checked as usual.
- **{{msg:js.screener.recent}}**: screens of the last 7 days; results are kept for a week.

## Data and timing

All stocks of a screen are read on one close, named in the data line above the results ("close of" a date, US). A rule with
chart patterns reads stored pattern detections; stocks without them are prepared in the background
("{{msg:js.screener.notChecked.PREPARING}}"), and running the screen again a few minutes later checks them.
That re-run within the hour doesn't count toward the daily limit. Screens use default settings (see below). Outlooks
come overnight, for index stocks only, with no personal signals.

## Limits

30 new screens and 200 screens in all per account per UTC day; opening the same screen again within 15 minutes
reuses its results. One screen runs at a time per account.

## Things people get wrong

- A screen is not an alert: it runs once when asked and sends no emails. Saving a screen doesn't change that.
- An alert made from a screen uses the user's own detection and outlook settings, while the screen used the defaults;
  its first checks can disagree with the screen. It reports stocks when the rule becomes true, so stocks already
  matching show as matched when it is saved.
- Results are filters to learn from, not recommendations or advice.
