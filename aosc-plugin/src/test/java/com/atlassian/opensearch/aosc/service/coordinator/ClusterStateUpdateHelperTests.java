/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc.service.coordinator;

import com.atlassian.opensearch.aosc.AoscTestUtil;
import com.atlassian.opensearch.aosc.model.AoscMigrationsClusterState;
import com.atlassian.opensearch.aosc.model.DeleteRoutingStrategy;
import com.atlassian.opensearch.aosc.model.MigrationMetadata;
import com.atlassian.opensearch.aosc.model.ShardRoutingMode;
import com.atlassian.opensearch.aosc.model.phase.CoordinatorPhase;
import com.atlassian.opensearch.aosc.utils.AoscLogger;

import org.opensearch.cluster.ClusterName;
import org.opensearch.cluster.ClusterState;
import org.opensearch.cluster.ClusterStateUpdateTask;
import org.opensearch.cluster.service.ClusterService;
import org.opensearch.test.OpenSearchTestCase;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.mockito.ArgumentCaptor;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

public class ClusterStateUpdateHelperTests extends OpenSearchTestCase {

    private static final String MIGRATION_ID = "migration-1";

    private ClusterService clusterService;
    private ClusterStateUpdateHelper helper;
    private ClusterState state;

    @Override
    public void setUp() throws Exception {
        super.setUp();
        clusterService = mock(ClusterService.class);
        helper = new ClusterStateUpdateHelper(clusterService, AoscLogger.create(ClusterStateUpdateHelper.class));
        AoscMigrationsClusterState.Entry entry = AoscMigrationsClusterState.Entry.builder()
            .migrationId(MIGRATION_ID)
            .sourceIndex("source-idx")
            .targetIndex("target-idx")
            .alias("my-alias")
            .options(AoscTestUtil.defaultMigrationOptions())
            .phase(CoordinatorPhase.PREPARING_TARGET)
            .routingMode(ShardRoutingMode.BULK_API)
            .deleteRoutingStrategy(DeleteRoutingStrategy.SHARD_TOPOLOGY)
            .startTimeMillis(1L)
            .shards(Map.of())
            .failure(null)
            .meta(MigrationMetadata.EMPTY)
            .build();
        state = ClusterState.builder(ClusterName.DEFAULT)
            .putCustom(AoscMigrationsClusterState.TYPE, new AoscMigrationsClusterState(Map.of(MIGRATION_ID, entry)))
            .build();
    }

    public void testMetaUpdateReadsMetadataWhenTheTaskExecutes() throws Exception {
        AtomicReference<MigrationMetadata> meta = new AtomicReference<>(meta("first"));
        CompletableFuture<AoscMigrationsClusterState.Entry> future = helper.submitMetaUpdate(MIGRATION_ID, meta::get);

        // Metadata changes after submission but before the cluster manager runs the task
        meta.set(meta("second"));
        AoscMigrationsClusterState.Entry updated = runSubmittedTask(future);

        assertEquals("second", updated.meta().get("key"));
        assertEquals("Phase must be left untouched", CoordinatorPhase.PREPARING_TARGET, updated.phase());
    }

    public void testPhaseAndMetaUpdateReadsMetadataWhenTheTaskExecutes() throws Exception {
        AtomicReference<MigrationMetadata> meta = new AtomicReference<>(meta("first"));
        CompletableFuture<AoscMigrationsClusterState.Entry> future = helper.submitPhaseAndMetaUpdate(
            MIGRATION_ID,
            CoordinatorPhase.CUTTING_OVER,
            meta::get
        );

        meta.set(meta("second"));
        AoscMigrationsClusterState.Entry updated = runSubmittedTask(future);

        assertEquals("second", updated.meta().get("key"));
        assertEquals(CoordinatorPhase.CUTTING_OVER, updated.phase());
    }

    private static MigrationMetadata meta(String value) {
        return MigrationMetadata.EMPTY.toBuilder().put("key", value).build();
    }

    private AoscMigrationsClusterState.Entry runSubmittedTask(CompletableFuture<AoscMigrationsClusterState.Entry> future) throws Exception {
        ArgumentCaptor<ClusterStateUpdateTask> task = ArgumentCaptor.forClass(ClusterStateUpdateTask.class);
        verify(clusterService).submitStateUpdateTask(any(String.class), task.capture());
        assertFalse(future.isDone());
        ClusterState newState = task.getValue().execute(state);
        task.getValue().clusterStateProcessed("test", state, newState);
        return future.get(1, TimeUnit.SECONDS);
    }
}
