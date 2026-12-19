-- Saved screens (docs/market-screener-plan.md §4, §7, PR D): a person's named screen, its universe, rule and sort,
-- run again from the screener's Saved tab. 25 per account. A deleted watchlist leaves its screens in place with no
-- list (they can still be renamed or deleted); deleting the account deletes them.

create table saved_screens (
    id bigserial primary key,
    user_id bigint not null references users (id) on delete cascade,
    name varchar(100) not null,
    universe_kind varchar(16) not null check (universe_kind in ('INDEX', 'WATCHLIST')),
    universe_id varchar(40),
    watchlist_id bigint references watchlists (id) on delete set null,
    interval varchar(16) not null default 'DAILY' check (interval in ('DAILY')),
    definition jsonb not null,
    preset_id varchar(40),
    sort varchar(24) not null default 'change,desc',
    pinned boolean not null default false,
    created_at timestamptz not null default current_timestamp,
    updated_at timestamptz not null default current_timestamp,
    last_run_at timestamptz,
    constraint saved_screens_universe_check check ((universe_kind = 'INDEX') = (universe_id is not null))
);

create index ix_saved_screens_user on saved_screens (user_id, pinned desc, updated_at desc);
create index ix_saved_screens_watchlist on saved_screens (watchlist_id) where watchlist_id is not null;

-- Runs started from a saved screen point back to it; a deleted screen leaves its runs.
alter table screen_runs add constraint screen_runs_saved_screen_fk
    foreign key (saved_screen_id) references saved_screens (id) on delete set null;
create index ix_screen_runs_saved_screen on screen_runs (saved_screen_id) where saved_screen_id is not null;
