-- A held alert email that cannot be read waits here until its next attempt, so it neither blocks its account's
-- summaries nor makes them go out one by one.
alter table email_digest_items add column retry_at timestamptz;
