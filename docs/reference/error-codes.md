# Error Reference

AOSC does not define a separate stable error-code namespace. Errors are surfaced as OpenSearch exceptions, validation messages, migration status fields, and logs.

## Start Request Validation

| Message fragment | Likely cause | Action |
|------------------|--------------|--------|
| `target.index is required` | Missing `target_index` in the body. | Add `target_index`. |
| `alias is required` | Missing alias in the body. | Add the alias AOSC should swap. |
| `source index and target.index must be different` | Source path and target body name match. | Use a separate target index. |
| `source index [...] not found` | Source index from the path is missing. | Create or correct the source index. |
| `target index [...] not found` | Target index does not exist. | Pre-create the target index. |
| `transform_script.source is required for inline scripts` | Inline transform has no source. | Provide Painless source or omit `transform_script`. |
| `transform_script.id is required for stored scripts` | Stored transform has no ID. | Provide a stored script ID. |
| `Unknown transform script_context` | Unsupported transform context. | Use `update` or omit `script_context`. |
| `Transform script dry-run failed` | Script failed validation against a sample document or missing params. With `apply_to_deletes`, it can also fail on a sample delete, which has no `ctx._source`. | Add params or make the script defensive. With `apply_to_deletes`, guard source logic with `ctx.op_type == "index"`. |
| `validation_query failed on index` | The validation query failed against source or target. | Fix the query or mappings. |
| `transient_target_settings keys must start with 'index.'` | Option contains invalid target setting key. | Use OpenSearch index setting keys. |
| `wait_for_signals.before must be one of` | A wait names a phase that cannot be held. | Use `CUTTING_OVER` or `COMPLETING`. |
| `wait_for_signals.timeout_seconds is required before COMPLETING` | A wait in front of `COMPLETING` has no timeout or one above `3600`. | Set a timeout of at most `3600` seconds; the source is write-blocked during that hold. |
| `Signal [...] is not declared in wait_for_signals` | The signal endpoint was called with a name the migration did not declare at start. | Check the signal name against `options.wait_for_signals` in status. |
| `have different [index.number_of_routing_shards]` | On OpenSearch 3.8 or earlier, a same-shard, split, or shrink migration needs both indices to hash routing the same way. | Recreate the target with the source's `index.number_of_routing_shards`, or run the migration with every node on OpenSearch 3.9 or later. |
| `Custom routing detected` or data-loss consent text | On OpenSearch 3.8 or earlier, AOSC selected `BULK_API` routing mode. Custom-routed deletes cannot be guaranteed because delete history before 3.9 does not carry routing. | Prefer a same-shard migration or a power-of-2 expansion or shrink, run the migration with every node on OpenSearch 3.9 or later, or set consent only after review. |

## Runtime Failures

| Symptom | Possible cause | Action |
|---------|----------------|--------|
| Migration enters `FAILING` then `FAILED` | Worker failure, cutover failure, validation failure, or cleanup failure. | Read `_status.error_message`, shard errors, and cluster logs. |
| Shard fails during transform | Painless runtime exception for a document. | Fix the script and rerun with a new target or cleaned target. |
| Max convergence rounds exceeded | Source write rate or global checkpoint behavior prevents convergence. | Reduce write rate, tune replay/backfill settings, or retry with a larger threshold. |
| `timed out waiting for signal [...] before ...` | An external signal did not arrive within its `timeout_seconds`. | Find out why the signal was not sent, then start a new migration. Send the signal earlier or use a longer timeout. |
| Target not ready | Target allocation or replicas did not become ready in time. | Check target health, disk, allocation, and `aosc.target.ready_timeout`. |
| Alias swap failed | Alias conflicts or cluster metadata update failure. | Inspect alias state and cluster-manager logs. |
| Lease cleanup needed | A crash left AOSC retention leases behind. | Use `_admin/_cleanup_leases` after checking active migrations. |

## Useful Diagnostics

```bash
curl -s 'http://localhost:9200/_plugins/_aosc/my-index-v1/_status' | jq '.'
curl -s 'http://localhost:9200/_plugins/_aosc/_list' | jq '.'
curl -s 'http://localhost:9200/_cluster/health' | jq '.'
curl -s 'http://localhost:9200/_cat/plugins?v'
curl -s 'http://localhost:9200/_cat/shards?v'
```

When reporting an issue, include the migration status document, relevant cluster logs, OpenSearch version, AOSC version or commit, and the start request with secrets removed.
