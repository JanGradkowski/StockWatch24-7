---
id: shared-chart
title: sharedChart.eyebrow
routes: [/shared-chart]
templates: [shared-chart]
suggestions: [assistant.suggest.sharedChart.1, assistant.suggest.sharedChart.2]
---
## What this page is for

A read-only copy of a chart another StockWatch user shared with a link. It shows the chart as it was when
the link was made: the drawings, indicators and chart settings the person chose, with prices up to the
close before that day ({{msg:sharedChart.readOnly}}). Prices after that day are never added. The person
who shared it is shown only as "{{msg:sharedChart.sharedBy}}", with an optional signature; their name
and email are never shown.

## What's on it

- The title, the optional note and the date the prices end.
- **{{msg:sharedChart.fit}}**, **{{msg:stock.dataWindow}}**, **{{msg:stock.snapshot.download}}** and
  **{{msg:sharedChart.copy}}**, which adds the drawings to the same stock in the viewer's own charts and
  saves the indicators as a new indicator set named after the chart.
- **{{msg:sharedChart.open}}** opens the live stock page with today's prices.

## Links

Only signed-in users can open a link. If a link has expired or was turned off, the page says
"{{msg:sharedChart.unavailable.heading}}". Anyone can share their own chart with
**{{msg:stock.snapshot.share}}** in the image menu above a stock chart (US-listed stocks and ETFs only for
now) and turn links off in **{{msg:settings.nav.sharedCharts}}** in Settings.
