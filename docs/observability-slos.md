# Initial reliability indicators

These are configurable engineering targets for a simulated workload. Validate under representative load before adopting any production objective. Use a rolling seven-day evaluation with external history or a shorter window within local retention. Report no traffic and missing samples separately.

| Indicator | Initial target and measurement |
|---|---|
| Gateway availability | At least 99.9% of routed requests complete without 5xx or aborted response, excluding local health checks. Pair with an independent client probe because a dead gateway cannot count requests. |
| Trading API availability | At least 99.5% technical success on authenticated Account, Order and Portfolio traffic. Exclude invalid credentials and client quota rejections. Use gateway groups as a proxy and controlled authenticated probes to verify the end-to-end journey. |
| Latency | p95 below two seconds over ten minutes per service using rate of histogram buckets. Report p99 separately. |
| Financial recovery | No placement or cancellation remains over 60 seconds past its retry deadline for two successive minutes. Review paused work separately. |
| Settlement | No pending execution older than 120 seconds for two minutes with workers enabled. This samples backlog age, not the distribution of completed execution times. |
| Telemetry freshness | Every expected exporter scraped within one minute and workflow sample younger than 90 seconds. A stale snapshot invalidates conclusions about an empty queue. |

HTTP success does not establish a fill or settlement. Publication acknowledgement does not establish consumption. Replays inflate request and worker counts. Verify immutable receipts, confirmed executions and the inbox before assessing consistency. Trace gaps can reflect bounded queues or restarts. Never infer lost funds from telemetry alone.
