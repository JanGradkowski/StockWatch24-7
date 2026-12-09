-- Shared charts (docs/charting-multichart-replay-sharing-plan.md §3): a read-only, frozen copy of a chart that
-- signed-in users open with a link. The link carries a 32-byte token in its fragment; only the token's SHA-256 is
-- stored, as for Telegram links (V106). Every viewer request is cut at as_of and re-checks revoked_at, expires_at
-- and the owner account.
create table chart_shares (
    id uuid primary key,
    token_hash char(64) not null unique,
    owner_id bigint not null references users(id) on delete cascade,
    symbol varchar(32) not null,               -- the first chart's symbol, for the owner's list
    title varchar(120),
    snapshot text not null,                    -- JSON of at most 256 KB: charts, indicator settings, drawings, note
    as_of date not null,
    created_at timestamptz not null default current_timestamp,
    expires_at timestamptz not null,
    revoked_at timestamptz,
    view_count integer not null default 0,
    last_viewed_at timestamptz
);
create index chart_shares_owner on chart_shares (owner_id, created_at desc);
create index chart_shares_expiry on chart_shares (expires_at) where revoked_at is null;
