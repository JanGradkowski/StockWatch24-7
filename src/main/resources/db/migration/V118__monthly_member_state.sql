-- Monthly candles of the screener's nightly stocks (decision of 2026-12-20): monthly rows not from Twelve Data that a
-- download did not replace are tried again from this date.
alter table screen_member_state add column monthly_retry_on date;
