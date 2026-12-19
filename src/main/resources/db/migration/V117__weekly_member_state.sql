-- Weekly candles of index members (market screener, decision of 2026-12-19): weekly rows not from Twelve Data that a
-- download did not replace are tried again from this date.
alter table screen_member_state add column weekly_retry_on date;
