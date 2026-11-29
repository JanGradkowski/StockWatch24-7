-- Stop losses and price targets for custom alerts: an optional trade plan per alert, and each trigger followed as a
-- paper trade under the rules of service/ExitPlanPolicy (entry at the next open, not entered on a gap beyond the
-- announced stop or target, stop first on an ambiguous candle, close at the follow-up window's last candle).
-- Design: docs/custom-alert-trade-plans-plan.md. Triggers recorded before this migration have no plan row.

-- The alert's plan as normalized JSON (service/ExitPlan); null: triggers are measured close to close only, as before.
alter table custom_alerts add column exit_plan text check (exit_plan is null or length(exit_plan) <= 1000);

-- One row per trigger whose alert had a plan. Its settings are copied from the alert, so editing the alert never
-- rewrites a plan. Prices are on the candles' basis and are rescaled with them on a split; R and percentages are not.
create table custom_alert_trade_plans (
    event_id bigint primary key references custom_alert_events(id) on delete cascade,
    plan_version varchar(16) not null check (plan_version = 'EXIT_PLAN_V1'),
    spec text not null check (length(spec) <= 1000),
    side varchar(4) not null check (side in ('BUY', 'SELL')),
    horizon_candles integer not null check (horizon_candles between 1 and 60),
    cost_bps integer not null check (cost_bps between 0 and 100),
    status varchar(16) not null check (status in ('UNAVAILABLE', 'AWAITING_FILL', 'ACTIVE', 'TARGET_REACHED',
                                                  'STOPPED', 'TIME_STOPPED', 'NOT_FILLED')),
    -- A code: why there is no plan, why the trade was not entered, or how it ended (worded where it is shown).
    reason varchar(32),
    atr double precision,
    -- Announced at the trigger close: the levels a notification could give.
    planned_entry double precision,
    planned_stop double precision,
    planned_target double precision,
    -- The next candle, entered or not, and its open (for NOT_FILLED the open that prevented the entry).
    fill_timestamp bigint,
    fill_open double precision,
    -- Set only once the trade was entered, at the levels rebuilt at that open.
    entry_price double precision,
    stop_price double precision,
    target_price double precision,
    uncapped_target_price double precision,
    reward_risk double precision,
    risk_atr double precision,
    risk_percent double precision,
    qualified boolean,
    qualification varchar(32),
    exit_timestamp bigint,
    exit_price double precision,
    candles_held integer,
    mark_price double precision,
    mark_timestamp bigint,
    -- The close of the window's last candle, for "held to the time limit".
    horizon_close double precision,
    return_percent double precision,
    r_gross double precision,
    r_net double precision,
    updated_at timestamp with time zone not null default current_timestamp,
    constraint ck_custom_plan_levels check (status = 'UNAVAILABLE'
        or (planned_entry > 0 and planned_stop > 0 and qualified is not null and qualification is not null)),
    constraint ck_custom_plan_entry check ((status in ('ACTIVE', 'TARGET_REACHED', 'STOPPED', 'TIME_STOPPED'))
        = (entry_price is not null and stop_price > 0)),
    constraint ck_custom_plan_exit check ((status in ('TARGET_REACHED', 'STOPPED', 'TIME_STOPPED'))
        = (exit_price is not null and exit_timestamp is not null and r_net is not null)),
    constraint ck_custom_plan_fill check (status <> 'NOT_FILLED' or (fill_timestamp is not null and reason is not null))
);
create index ix_custom_alert_trade_plans_open on custom_alert_trade_plans (event_id) where status in ('AWAITING_FILL', 'ACTIVE');
