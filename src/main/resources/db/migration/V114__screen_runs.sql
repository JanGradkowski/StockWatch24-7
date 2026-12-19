-- Market screener runs (docs/market-screener-plan.md §4, PR B1). A run is one person's request; a result set is the
-- shared outcome of one rule on one universe and data day, reused by every equal request while it is current.

create table screen_result_sets (
    cache_key char(64) primary key,
    universe_key varchar(120) not null,
    interval varchar(16) not null check (interval in ('DAILY')),
    data_day date not null,
    status varchar(16) not null check (status in ('COMPUTING', 'READY', 'FAILED')),
    lease_owner varchar(64),
    lease_until timestamptz,
    member_count integer not null default 0,
    checked_count integer not null default 0,
    matched_count integer not null default 0,
    not_checked_count integer not null default 0,
    preparing_count integer not null default 0,
    newer_count integer not null default 0,
    created_at timestamptz not null default current_timestamp,
    computed_at timestamptz,
    reusable_until timestamptz not null,
    keep_until timestamptz not null
);
create index screen_result_sets_keep on screen_result_sets (keep_until);

-- Matched and not-checked members of one set (at most 600); non-matches are only counted.
create table screen_result_rows (
    cache_key char(64) not null references screen_result_sets (cache_key) on delete cascade,
    stock_asset_id bigint not null references stock_assets (id) on delete cascade,
    symbol varchar(32) not null,
    matched boolean not null,
    reason varchar(32),
    change_percent double precision,
    outlook_score double precision,
    latest_signal_at bigint,
    conditions_met smallint,
    row jsonb not null,
    primary key (cache_key, stock_asset_id)
);

create table screen_runs (
    id uuid primary key,
    user_id bigint not null references users (id) on delete cascade,
    saved_screen_id bigint,
    universe_kind varchar(16) not null check (universe_kind in ('INDEX', 'WATCHLIST')),
    universe_id varchar(40),
    universe_key varchar(120) not null,
    watchlist_id bigint references watchlists (id) on delete set null,
    interval varchar(16) not null check (interval in ('DAILY')),
    data_day date not null,
    definition jsonb not null,
    preset_id varchar(40),
    sort varchar(24) not null default 'change,desc',
    cache_key char(64) not null,
    status varchar(16) not null check (status in ('QUEUED', 'RUNNING', 'DONE', 'FAILED', 'CANCELLED')),
    computed boolean not null default false,
    free_rerun boolean not null default false,
    progress_done integer not null default 0,
    progress_total integer not null default 0,
    error varchar(300),
    lease_owner varchar(64),
    lease_until timestamptz,
    created_at timestamptz not null default current_timestamp,
    started_at timestamptz,
    finished_at timestamptz
);
create index screen_runs_owner on screen_runs (user_id, created_at desc);
create index screen_runs_queue on screen_runs (created_at) where status in ('QUEUED', 'RUNNING');
create index screen_runs_watchlist on screen_runs (watchlist_id, created_at) where watchlist_id is not null;
create index screen_runs_key on screen_runs (cache_key);
-- The daily cap on computed runs across all accounts counts these.
create index screen_runs_computed on screen_runs (created_at) where computed;
create unique index screen_runs_one_active on screen_runs (user_id) where status in ('QUEUED', 'RUNNING');
