INCLUDE PERFETTO MODULE slices.with_context;

SELECT 'app frames' AS fact, jank_type AS detail, COUNT(*) AS n, ROUND(MAX(dur) / 1e6, 1) AS worst_ms, NULL AS median_ms, NULL AS total_ms
FROM actual_frame_timeline_slice JOIN process USING (upid)
WHERE process.name = 'dev.deepu.fast' AND surface_frame_token IS NOT NULL
GROUP BY jank_type
UNION ALL
SELECT 'section', CASE WHEN name GLOB 'Choreographer#doFrame*' THEN 'doFrame' WHEN name GLOB 'DrawFrames*' THEN 'DrawFrames' WHEN name GLOB 'reportFullyDrawn*' THEN 'reportFullyDrawn' ELSE name END, COUNT(*), ROUND(MAX(dur) / 1e6, 2), ROUND(PERCENTILE(dur, 50) / 1e6, 3), ROUND(SUM(dur) / 1e6, 1)
FROM thread_slice
WHERE process_name = 'dev.deepu.fast' AND (name GLOB 'item_*' OR name = 'screen_compose' OR name GLOB 'Choreographer#doFrame*' OR name GLOB 'DrawFrames*' OR name GLOB 'Compose:*' OR name = 'activityStart' OR name = 'bindApplication' OR name GLOB 'reportFullyDrawn*')
GROUP BY 2
UNION ALL
SELECT 'main thread', state, COUNT(*), ROUND(MAX(dur) / 1e6, 1), NULL, ROUND(SUM(dur) / 1e6, 1)
FROM thread_state JOIN thread USING (utid) JOIN process USING (upid)
WHERE process.name = 'dev.deepu.fast' AND thread.is_main_thread
GROUP BY state
ORDER BY fact, n DESC;
