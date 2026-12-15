# Wait for External Signals

Use `wait_for_signals` when a migration must not move past a point until something outside the cluster says so: an operator approval, a maintenance window opening, an upstream writer being paused, or an external validation job finishing.

A wait is declared when the migration starts and released by calling the signal endpoint. AOSC never calls out to another system; the external system (or an operator) pushes the signal in.

## Declare a Wait

```bash
curl -X POST 'http://localhost:9200/_plugins/_aosc/my-index-v1/_start' \
  -H 'Content-Type: application/json' \
  -d '{
    "target_index": "my-index-v2",
    "alias": "my-index",
    "options": {
      "wait_for_signals": [
        { "signal": "approve-cutover", "before": "CUTTING_OVER", "timeout_seconds": 86400 }
      ]
    }
  }'
```

Each entry names a signal and the coordinator phase the migration must not enter until that signal arrives.

| `before` | Where the migration holds | State of the source while holding |
|----------|---------------------------|-----------------------------------|
| `CUTTING_OVER` | At the end of `PREPARING_TARGET`, after all shards have converged and the target is ready. | Writable. Shard workers keep replaying new source operations into the target, so the target stays close to the source for the whole hold. |
| `COMPLETING` | At the end of `CATCHING_UP`, after the final replay and before document-count validation and the alias swap. | **Write-blocked.** Applications writing through the alias see write failures until the signal arrives or the wait times out. |

Rules:

- `signal` must match `[A-Za-z0-9_-]{1,64}` and be unique within the migration.
- `timeout_seconds` is optional before `CUTTING_OVER`. Without it the migration holds until it is signalled or cancelled.
- `timeout_seconds` is required before `COMPLETING` and cannot exceed `3600`, because the source is write-blocked for the duration.
- Several signals can share the same `before`. The migration proceeds once all of them have arrived.

The coordinator phase does not change while holding. A migration waiting in front of `CUTTING_OVER` reports `PREPARING_TARGET`; use `waiting_for` in the status response to tell a hold from a stall.

## See What a Migration Is Waiting For

```bash
curl -s 'http://localhost:9200/_plugins/_aosc/my-index-v1/_status' | jq '{phase, waiting_for}'
```

```json
{
  "phase": "PREPARING_TARGET",
  "waiting_for": [
    {
      "signal": "approve-cutover",
      "before": "CUTTING_OVER",
      "waiting_since_millis": 1796100000000,
      "deadline_millis": 1796186400000
    }
  ]
}
```

`waiting_for` is absent when the migration is not holding. `deadline_millis` is absent for a wait with no timeout.

## Send the Signal

```bash
curl -X POST 'http://localhost:9200/_plugins/_aosc/my-index-v1/_signal/approve-cutover'
```

```json
{
  "accepted": true,
  "signal": "approve-cutover",
  "already_received": false,
  "phase": "PREPARING_TARGET"
}
```

- The signal is recorded in cluster state before the response is sent. It survives cluster-manager failover.
- A signal can be sent at any time after the migration starts. If it arrives before the migration reaches the hold, it is remembered and the migration does not stop.
- Sending the same signal again is harmless and returns `"already_received": true`.
- Releasing the hold is asynchronous. Poll `_status` to watch the migration move on.
- Retry a request that fails. During a cluster-manager failover the migration can briefly be reported as not active, and an error response does not guarantee that the signal was not recorded.

## Leaving a Hold Without the Signal

| Event | Result |
|-------|--------|
| `timeout_seconds` elapses | Migration fails with `timed out waiting for signal [...] before ...` and runs normal failure cleanup. The timeout is measured from when the hold began. The start time is written to cluster state as the hold begins, so a cluster-manager failover keeps the original deadline; if the failover happens before that write lands, the timeout restarts from the failover. |
| `_cancel` is called | Migration cancels as usual. |
| A shard fails, or stops heartbeating, while holding in front of `CUTTING_OVER` | Migration fails immediately rather than at cutover. |
| The source index is deleted or loses a primary shard | Migration fails in either hold. |
| A source shard relocates while holding in front of `CUTTING_OVER` | Migration fails. A hold in front of `COMPLETING` is not affected, because the shard workers have already finished. |

## Limits

- Holds are supported only in front of `CUTTING_OVER` and `COMPLETING`. Backfill cannot be held: shard workers start as soon as the migration is accepted.
- Signals are push-only and carry no payload. A signal means "proceed"; to stop a migration, cancel it.
- Waits cannot be added, removed, or changed after the migration starts.
- After a cluster-manager failover the new cluster manager re-runs the phase that was holding before it resumes the hold. In front of `CUTTING_OVER` that includes waiting for the target to be ready again, which can fail a held migration if the target is not ready within `target_ready_timeout_seconds`.
- Checks made before the hold are not repeated when it is released. In particular, the target is confirmed ready before a hold in front of `CUTTING_OVER`, not again when the signal arrives.
- Upgrade every cluster-manager-eligible node to a version that supports `wait_for_signals` before using it. An older node that takes over a migration ignores the option and does not hold.
