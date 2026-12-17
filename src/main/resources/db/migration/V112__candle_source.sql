-- Where each candle row came from: TWELVE_DATA or YAHOO_FINANCE, written by every provider sync from now on.
-- Screens read Twelve Data rows only, because Yahoo's terms forbid building databases or feeds from its data
-- (docs/market-screener-plan.md §2.5). Rows written before this migration stay null (source unknown).
-- Adding a nullable column without a default does not rewrite the table. The check is added NOT VALID, so it
-- applies to new writes without scanning existing rows (all of them are null). The lock timeout makes the
-- migration fail fast instead of queueing every reader behind a long query that holds the table.
set local lock_timeout = '5s';
alter table candles add column source varchar(16);
alter table candles add constraint candles_source_check
    check (source in ('TWELVE_DATA', 'YAHOO_FINANCE')) not valid;
