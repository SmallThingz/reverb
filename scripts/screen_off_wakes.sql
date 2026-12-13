-- Offline Perfetto trace_processor_shell -q screen_off_wakes.sql run.pftrace
-- Use an isolated trace of ONE warmed, screen-off interval with no process restart.
-- Results are scheduler wake transitions, not alarms, read counts or SoC wakeups.
-- Runnable-from-preemption (R+) is deliberately excluded. Null wakers are ambiguous.
WITH span AS (
    SELECT start_ts, end_ts, (end_ts-start_ts) / 60e9 AS minutes FROM trace_bounds
), target AS (
    SELECT t.utid, t.tid, t.name, p.pid
    FROM thread t JOIN process p USING (upid)
    WHERE p.name = 'app.smallthingz.reverb.reliability'
)
SELECT t.pid, t.tid, t.name,
       ROUND(COUNT(*) / span.minutes, 3) AS runnable_transitions_per_min,
       ROUND(COUNT(s.waker_utid) / span.minutes, 3) AS attributed_wakes_per_min
FROM thread_state s JOIN target t USING (utid) CROSS JOIN span
WHERE s.state = 'R' AND s.ts > span.start_ts AND s.ts < span.end_ts AND span.minutes > 0
GROUP BY t.utid, t.pid, t.tid, t.name, span.minutes
ORDER BY runnable_transitions_per_min DESC;
