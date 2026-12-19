-- Provider requests per UTC day, kept 30 days. market_data_provider_usage holds only the current window, so this
-- table is the history the screener's nightly refresh reads to measure how much of the daily budget the alert checks
-- and interactive use need (docs/market-screener-plan.md §2.4). Only granted reservations are counted.
-- provider is the budget key: TWELVE_DATA (every request) and TWELVE_DATA_INTERACTIVE (the share started by people).
create table market_data_provider_daily_usage (
    provider varchar(32) not null,
    usage_day date not null,
    request_count integer not null default 0,
    primary key (provider, usage_day)
);
