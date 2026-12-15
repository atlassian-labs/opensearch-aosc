# State Machine Reference

AOSC tracks migration progress at two levels:

- `CoordinatorPhase`: migration-level orchestration on the cluster-manager node.
- `ShardPhase`: per-source-shard worker progress on data nodes.

Active state is coordinated through cluster state and in-memory coordinator caches. Detailed and terminal migration documents are stored in `.aosc-migrations`.

For the visual migration walkthrough, see [How AOSC Works](../how-it-works.md). That walkthrough is checked against the phase enums and transition tables in:

- `CoordinatorPhase` and `MigrationCoordinator`
- `ShardPhase` and `ShardMigrationWorker`
- the `_status` response shape documented in [REST API](rest-api.md)

This page is the phase reference. Cancellation and failure are interrupt paths from non-terminal states; see the diagrams below for those transitions.

## Coordinator Phases

```mermaid
stateDiagram-v2
    [*] --> INITIALIZING
    INITIALIZING --> ACTIVE
    ACTIVE --> PREPARING_TARGET
    PREPARING_TARGET --> CUTTING_OVER
    CUTTING_OVER --> CATCHING_UP
    CATCHING_UP --> COMPLETING
    COMPLETING --> COMPLETED
    COMPLETED --> [*]

    INITIALIZING --> FAILING
    ACTIVE --> FAILING
    PREPARING_TARGET --> FAILING
    CUTTING_OVER --> FAILING
    CATCHING_UP --> FAILING
    COMPLETING --> FAILING
    FAILING --> FAILED
    FAILED --> [*]

    INITIALIZING --> CANCELLING
    ACTIVE --> CANCELLING
    PREPARING_TARGET --> CANCELLING
    CUTTING_OVER --> CANCELLING
    CATCHING_UP --> CANCELLING
    COMPLETING --> CANCELLING
    CANCELLING --> CANCELLED
    CANCELLED --> [*]
```

| Phase | Terminal? | Meaning |
|-------|-----------|---------|
| `INITIALIZING` | No | Validate the request, capture metadata, create the migration document, and prepare worker state. |
| `ACTIVE` | No | Shard workers are backfilling, replaying, and converging. |
| `PREPARING_TARGET` | No | Restore target settings needed for cutover and wait for target readiness. |
| `CUTTING_OVER` | No | Apply source write block and flush source. |
| `CATCHING_UP` | No | Workers replay final source operations after the write block. |
| `COMPLETING` | No | Validate document counts, swap alias, remove source write block if configured, and clean up. |
| `COMPLETED` | Yes | Migration succeeded. |
| `CANCELLING` | No | Cancellation requested; workers and coordinator are cleaning up. |
| `CANCELLED` | Yes | Cancellation complete. |
| `FAILING` | No | Failure cleanup is running. |
| `FAILED` | Yes | Migration failed and reached terminal cleanup. |

## Shard Phases

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> ACQUIRING_LEASE
    ACQUIRING_LEASE --> BACKFILLING
    BACKFILLING --> REPLAYING
    REPLAYING --> CONVERGING
    CONVERGING --> CONVERGED
    CONVERGED --> CATCHING_UP
    CATCHING_UP --> COMPLETING
    COMPLETING --> COMPLETED
    COMPLETED --> [*]

    PENDING --> CANCELLING
    ACQUIRING_LEASE --> CANCELLING
    BACKFILLING --> CANCELLING
    REPLAYING --> CANCELLING
    CONVERGING --> CANCELLING
    CONVERGED --> CANCELLING
    CATCHING_UP --> CANCELLING
    COMPLETING --> CANCELLING
    CANCELLING --> CANCELLED
    CANCELLED --> [*]

    PENDING --> FAILING
    ACQUIRING_LEASE --> FAILING
    BACKFILLING --> FAILING
    REPLAYING --> FAILING
    CONVERGING --> FAILING
    CONVERGED --> FAILING
    CATCHING_UP --> FAILING
    COMPLETING --> FAILING
    FAILING --> FAILED
    FAILED --> [*]
```

| Phase | Terminal? | Meaning |
|-------|-----------|---------|
| `PENDING` | No | Waiting for a backfill permit. |
| `ACQUIRING_LEASE` | No | Acquiring a retention lease on the source shard. |
| `BACKFILLING` | No | Copying source documents into the target. |
| `REPLAYING` | No | Applying operation history from the source shard. |
| `CONVERGING` | No | Replaying additional rounds until the gap is below the threshold. |
| `CONVERGED` | No | Waiting for the coordinator to enter cutover. |
| `CATCHING_UP` | No | Replaying final operations after the source write block. |
| `COMPLETING` | No | Releasing leases and finalizing worker state. |
| `COMPLETED` | Yes | Shard finished successfully. |
| `CANCELLING` | No | Worker is stopping and cleaning up after cancellation. |
| `CANCELLED` | Yes | Worker cancellation complete. |
| `FAILING` | No | Worker failure cleanup is running. |
| `FAILED` | Yes | Worker failed. |

## Successful Path

```text
Coordinator:
INITIALIZING -> ACTIVE -> PREPARING_TARGET -> CUTTING_OVER -> CATCHING_UP -> COMPLETING -> COMPLETED

Shard:
PENDING -> ACQUIRING_LEASE -> BACKFILLING -> REPLAYING -> CONVERGING -> CONVERGED -> CATCHING_UP -> COMPLETING -> COMPLETED
```

## External Signal Holds

A migration started with `wait_for_signals` holds at the end of the phase that precedes the declared `before` phase until every signal for that phase has been delivered. Holding does not add a phase or a transition:

| `before` | Phase reported while holding | Shard phase while holding |
|----------|------------------------------|---------------------------|
| `CUTTING_OVER` | `PREPARING_TARGET` | `CONVERGED`, still replaying |
| `COMPLETING` | `CATCHING_UP` | `COMPLETED` |

The status response lists the outstanding signals in `waiting_for`. A hold ends when the signals arrive (the normal transition follows), when a signal times out or a shard fails (`FAILING`), or when the migration is cancelled (`CANCELLING`). Received signals and hold start times are kept in the migration's cluster-state metadata, so a hold resumes with the same outstanding signals after cluster-manager failover, and with the same deadlines once the hold start has been written. The new cluster manager re-runs the holding phase's handler first.

See [Wait for External Signals](../how-to/wait-for-external-signals.md).

## Storage and Status Reads

- Active migration status is served from the coordinator cache when available.
- Terminal and historical migration data is read from `.aosc-migrations`.
- `_list` returns a slim summary projection.
- `_status` returns the detailed migration document for one source index.

## Debugging Stuck Phases

| Stuck Phase | First Checks |
|-------------|--------------|
| `PENDING` | Backfill permit limit: `aosc.backfill.max_concurrent_per_node`. |
| `ACQUIRING_LEASE` | Source primary health and retention lease errors. |
| `BACKFILLING` | Target indexing pressure, bulk rejections, batch size, worker logs. |
| `CONVERGING` | Source write rate versus replay throughput and global checkpoint progress. |
| `PREPARING_TARGET` | `waiting_for` in status (holding for an external signal), then target shard allocation and target health. |
| `CATCHING_UP` | `waiting_for` in status (holding for an external signal), then source write block state, replay errors, and global checkpoint. |
| `COMPLETING` | Alias update errors, document count validation, source write block cleanup. |

See [Runbook: Stuck Migration](../operations/runbook-stuck-migration.md).
