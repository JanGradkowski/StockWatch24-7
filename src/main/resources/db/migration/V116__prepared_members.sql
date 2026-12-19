-- Prepared index days (docs/market-screener-plan.md §2.3–§2.6, §4, PR C1): the nightly job keeps the members of the US
-- indexes current from Twelve Data alone, inside the credits left after checks, and records per day what it prepared.
-- Nothing runs unless screener.refresh.enabled is on.

-- Index membership, rebuilt from market/watchlist-indexes.json for the universes the job prepares.
create table screen_universe_members (
    universe_id varchar(40) not null,
    stock_asset_id bigint not null references stock_assets (id) on delete cascade,
    primary key (universe_id, stock_asset_id)
);
create index ix_screen_universe_members_asset on screen_universe_members (stock_asset_id);

-- One row per prepared stock and trading day: the night's work queue (PENDING rows, claimed with a lease by any
-- instance's slice) and then what a screen needs besides candles. The outlook columns are filled from PR C2. Kept for
-- the two newest trading days of each stock.
create table screen_member_facts (
    stock_asset_id bigint not null references stock_assets (id) on delete cascade,
    interval varchar(16) not null check (interval in ('DAILY')),
    candle_timestamp bigint not null,
    status varchar(16) not null check (status in ('PENDING', 'FRESH', 'STALE', 'SOURCE', 'MISSING', 'SKIPPED')),
    close numeric(19, 6),
    previous_close numeric(19, 6),
    volume bigint,
    outlook_classification varchar(24),
    outlook_score double precision,
    benchmark_vote_dropped boolean not null default false,
    patterns_ready boolean not null default false,
    analysed_at timestamptz,
    lease_owner varchar(64),
    lease_until timestamptz,
    attempts integer not null default 0,
    last_error varchar(300),
    primary key (stock_asset_id, interval, candle_timestamp)
);
create index ix_screen_member_facts_pending on screen_member_facts (candle_timestamp desc, stock_asset_id) where status = 'PENDING';

-- Per-stock state across days: rows that stay outside the source rule, and the retry schedule of stale members.
create table screen_member_state (
    stock_asset_id bigint primary key references stock_assets (id) on delete cascade,
    source_persistent_since date,
    source_failing_dates varchar(500),
    stale_since date,
    next_attempt_on date,
    -- The last 1,200-bar download: a window shorter than 1,199 rows after one is a young listing, re-checked monthly.
    whole_download_on date,
    -- Hourly rows not from Twelve Data that a download did not replace: tried again from this date.
    hourly_retry_on date
);

create table screen_prepared_days (
    universe_id varchar(40) not null,
    trading_day date not null,
    status varchar(16) not null check (status in ('PREPARING', 'READY', 'PARTIAL')),
    members integer not null,
    fresh integer not null default 0,
    not_checked integer not null default 0,
    -- Credits the passes that prepared this day spent; universes prepared together each show the shared total.
    requests_used integer not null default 0,
    reserve integer,
    headroom integer,
    started_at timestamptz not null default current_timestamp,
    finished_at timestamptz,
    -- Set by the 05:00 UTC pass: members its slices cannot reach for lack of credits are skipped and the day ends PARTIAL.
    final_pass boolean not null default false,
    primary key (universe_id, trading_day)
);
create index ix_screen_prepared_days_ready on screen_prepared_days (trading_day desc) where status in ('READY', 'PARTIAL');
