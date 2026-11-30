-- A custom alert's trade plan applies to all its triggers: saving a new plan (or follow-up window) replays it on the
-- triggers recorded before, so every trigger shows the alert's current plan (service/customalert/CustomAlertTradeReplay).
-- LIVE: opened at the trigger's close, as a notification could give it. REPLAY: worked out after the fact.
alter table custom_alert_trade_plans
    add column origin varchar(8) not null default 'LIVE' check (origin in ('LIVE', 'REPLAY')),
    add column replayed_at timestamp with time zone,
    -- What was announced at the trigger close under an earlier plan, kept when a replay replaces that trade.
    add column sent_spec text check (sent_spec is null or length(sent_spec) <= 1000),
    add column sent_entry double precision,
    add column sent_stop double precision,
    add column sent_target double precision;
