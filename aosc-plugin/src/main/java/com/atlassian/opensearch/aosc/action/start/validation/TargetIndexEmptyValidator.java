/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc.action.start.validation;

import org.opensearch.action.admin.indices.stats.IndicesStatsRequest;
import org.opensearch.index.seqno.SequenceNumbers;

import java.util.concurrent.CompletableFuture;

/**
 * Async: verifies the target index is empty (zero documents).
 */
public final class TargetIndexEmptyValidator implements AsyncMigrationStartValidator {
    @Override
    public CompletableFuture<Void> validate(ValidationContext ctx) {
        IndicesStatsRequest statsRequest = new IndicesStatsRequest().indices(ctx.request().getTargetIndex()).docs(true);
        return ctx.clientHelper().executeIndicesStatsAsync(statsRequest).thenAccept(statsResponse -> {
            long docCount = statsResponse.getTotal().getDocs() != null ? statsResponse.getTotal().getDocs().getCount() : 0;
            if (docCount > 0) {
                throw new IllegalStateException(
                    "Migration precondition check failed: target index ["
                        + ctx.request().getTargetIndex()
                        + "] is not empty ("
                        + docCount
                        + " docs); use an empty target index"
                );
            }
            // An index with zero live docs can still have a higher version in the delete cache.
            if (ctx.request().getOptions() != null && ctx.request().getOptions().preserveVersions()) {
                int primaries = 0;
                for (var shard : statsResponse.getShards()) {
                    if (shard.getShardRouting().primary()) {
                        primaries++;
                        if (shard.getSeqNoStats() == null || shard.getSeqNoStats().getMaxSeqNo() != SequenceNumbers.NO_OPS_PERFORMED) {
                            throw new IllegalArgumentException("external_gte requires a fresh target without prior writes or deletes");
                        }
                    }
                }
                if (primaries != ctx.targetMeta().getNumberOfShards()) {
                    throw new IllegalStateException("Cannot verify external_gte target history on every primary");
                }
            }
        });
    }
}
