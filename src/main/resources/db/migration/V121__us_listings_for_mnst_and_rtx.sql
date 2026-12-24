-- Monster Beverage and RTX were stored as their Vienna listings (euros), so the S&P 500 members had no US data
-- (decision of 2026-12-24). Only rows still on the Vienna exchange change.
create temporary table us_listing_repair as
select asset.id, asset.ticker_symbol as symbol, listing.exchange, listing.mic_code
from stock_assets asset
join (values ('MNST', 'NASDAQ', 'XNGS'), ('RTX', 'NYSE', 'XNYS')) as listing (symbol, exchange, mic_code)
    on asset.ticker_symbol = listing.symbol
where asset.mic_code = 'XWBO';

update stock_assets asset
set exchange = repair.exchange, mic_code = repair.mic_code, currency = 'USD', country = 'US',
    figi = null, isin = null, metadata_refreshed_at = null
from us_listing_repair repair where asset.id = repair.id;

-- The providers' names for the Vienna listings (MNST.VI). Without them both are asked for the plain ticker.
delete from asset_provider_symbols where stock_asset_id in (select id from us_listing_repair);

-- Candles are stored by ticker, so the euro ones would mix with the dollar ones. They are downloaded again when needed;
-- the delete trigger advances candle_revisions, which ends cached analyses. Alerts and past signals stay.
delete from candles where symbol in (select symbol from us_listing_repair);
delete from market_data_sync_state where symbol in (select symbol from us_listing_repair);
delete from market_data_history_state where symbol in (select symbol from us_listing_repair);
delete from market_data_analysis_state where symbol in (select symbol from us_listing_repair);
delete from live_quote_cache where symbol in (select symbol from us_listing_repair);

-- What the nightly screener refresh recorded from the euro candles, including "downloaded this month", which would
-- hold back the new download.
delete from screen_member_facts where stock_asset_id in (select id from us_listing_repair);
delete from screen_member_state where stock_asset_id in (select id from us_listing_repair);

drop table us_listing_repair;
