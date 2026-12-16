# Correctness Model

AOSC's correctness model is based on backfill, source operation-history replay, and a write-blocked cutover.

## What AOSC Tries to Preserve

For supported routing and transform configurations, AOSC aims for the target index to reflect the source index at cutover time after applying the configured transform.

This is not a blanket guarantee for every index configuration. Custom routing, unsupported transform behavior, application writes that do not retry, and manual interference can break the expected result.

## Backfill

Each shard worker reads source documents from its source primary and writes transformed documents to the target. Backfill writes use document IDs and routing values from the source document and use idempotent index operations.

## Operation-History Replay

AOSC uses source-shard operation history to replay writes that happen during backfill. Workers track sequence-number progress and replay index/create/delete operations into the target.

Retention leases are used to keep required operation history available while workers are active.

## External versions

By default, OpenSearch assigns internal versions on the target. A source document at v9 can therefore arrive at v1 and accept a delayed v8 write. Select [`options.version_type: external_gte`](../reference/rest-api#preserve-application-versions) on a migration to keep the source's numeric `_version`. Install a supporting AOSC build on every node first. Older builds can ignore unknown options. Keep the plugin version consistent throughout the migration.

Use this mode for applications that maintain nondecreasing versions per logical ID across its entire history, including deletes. AOSC cannot infer the original writer's version policy. It copies the stored value, including zero, whatever produced it. The target assigns its own `_seq_no` and `_primary_term`. Never reuse source compare-and-set tokens after cutover.

- Backfill reads the root document's `_version` from the same Lucene snapshot as its source. Replay reads each index or delete operation's version. Every transformed output gets that version. The source sequence number tracks replay progress only.
- A newer target version rejects a stale copy. Equal versions are accepted, so repeated writes do not increment the target version. Equal writes with different contents, including an index and a delete, can replace one another. Make equal-version retries equivalent and avoid competing writers to the same target identity. A delayed **v8** is rejected after **v9**, but **v9** can recreate a document deleted at **v9**.
- Use a fresh target with no previous writes or deletes and keep it exclusive to AOSC. An empty document count alone cannot exclude higher retained versions. Avoid ingest pipelines that change identity or version.
- Keep routing and identity stable. A transform that rewrites IDs or routing must also send deletes to the corresponding outputs with `apply_to_deletes`. In this mode AOSC fails if it observes an identity rewrite without that flag. It cannot infer the intended identity for an ID that only occurs in deletes. The [routing limits](#routing) below apply to historical and replayed deletes alike. AOSC cannot protect a missing output, a stale routing key that hits another shard, or independent documents merged into the same target ID. On upgraded clusters, older deletes may predate storage of the original routing key.

### Delete history and retention

A live-document search cannot see deleted IDs. In external mode, AOSC requests a retention lease from sequence number zero, then scans the shard's available Lucene operation history through its backfill checkpoint. It skips deletes for IDs live in the backfill reader, including equal-version recreations. For absent IDs it sends retained deletes through the normal delete router and transform. Later operations use the usual ordered, full-range replay. This adds a history scan, a live-ID lookup per historical delete, extra target writes and potentially more disk usage while the lease pins history.

OpenSearch keeps its delete version cache and Lucene operation history separately. A merge can discard a delete while the source still rejects stale writes. The lease cannot recover discarded history. With the default strict check, **any gap** through the checkpoint fails the migration before the alias moves, even if the missing operation was an index. Gaps are common on long-lived indices. Use a fresh target for a new attempt.

Set `options.allow_incomplete_delete_history` to `true` only if you can tolerate or independently cover such gaps. AOSC still forwards available deletes and records incomplete coverage in [shard status](../reference/rest-api#preserve-application-versions). It cannot protect a delete missing from history. This override never relaxes replay after the checkpoint or suppresses read errors.

The operation history omits the original expiry time. Reissuing a delete starts a new target retention window and can reinstate an already expired version. Do not reset versions when reusing IDs. Set a positive target `index.gc_deletes` at least as long as the source's, and long enough for the migration and expected delivery delay. AOSC rejects a shorter setting and transient overrides of this setting. Avoid changing it mid-migration. Protection is temporary and depends on the target shard retaining its delete cache. Expiry, a restart or a primary change can remove it. For reliable protection beyond that window, drain older events before cutover or enforce a durable latest-version record per ID, including deleted IDs, in the application.

## Routing

Backfill and replayed index operations preserve `_routing` when it is present. On OpenSearch 3.9 and later, replayed deletes keep their recorded routing. Before 3.9, delete operations require topology-specific handling because operation history records the deleted `_id` but not the routing key.

Before OpenSearch 3.9, AOSC routes deletes by one of four routing modes:

| Mode | Topology | Correctness boundary |
|------|----------|----------------------|
| `SAME_SHARD` | Source and target have the same shard count. | Safe for custom routing because each source shard maps to the corresponding target shard. |
| `SPLIT_SHARD` | Target shard count is a power-of-2 multiple of the source shard count. | Safe for custom routing because deletes fan out to the target shard group that can contain documents from the source shard. |
| `SHRINK_SHARD` | Source shard count is a power-of-2 multiple of the target shard count. | Safe for custom routing because each source shard maps to exactly one target shard. If the same `_id` is written under routing keys on different source shards, those copies merge and can be lost. |
| `BULK_API` | Non-multiple change, or non-power-of-2 expansion or shrink. | Deletes are routed by `_id`; custom-routed deletes can leave stale target documents. |

See [Routing and Replay](./routing-and-replay) for the detailed model and the data-loss consent gate.

## Convergence

After the first replay pass, workers continue replaying until the gap to the source global checkpoint is below the configured threshold. At cutover, AOSC write-blocks the source and requires final catch-up to close the gap.

## Cutover

The coordinator:

1. Restores target settings needed for readiness.
2. Applies a source write block.
3. Flushes the source.
4. Signals workers to replay final operations.
5. Validates source and target document counts, optionally filtered by `validation_query`.
6. Swaps the alias from source to target.
7. Removes the source write block when configured.

## Important Boundaries

- Only [external version mode](#external-versions) copies numeric `_version`. Sequence numbers remain local to each shard.
- Built-in transforms are update-script based and emit one target document per source document.
- AOSC relies on applications retrying writes rejected during the cutover write block.
- Post-cutover rollback is not automatic and can lose writes if handled incorrectly.
- The target index remains after cancellation or failure for inspection and manual cleanup.
