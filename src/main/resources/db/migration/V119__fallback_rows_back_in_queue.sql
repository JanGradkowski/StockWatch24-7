-- Market screener, decision of 2026-12-20: Yahoo rows count as fallback data, so a member whose window keeps rows not
-- from Twelve Data is no longer held out of the nightly queue for a month. Members waiting only for that go back in;
-- long-stale members keep their weekly wait.
update screen_member_state set next_attempt_on = null where source_persistent_since is not null and stale_since is null;
