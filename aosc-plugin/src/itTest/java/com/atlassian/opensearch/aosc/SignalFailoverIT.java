/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc;

import com.atlassian.opensearch.aosc.action.signal.SignalMigrationAction;
import com.atlassian.opensearch.aosc.action.signal.SignalMigrationBody;
import com.atlassian.opensearch.aosc.action.signal.SignalMigrationRequest;
import com.atlassian.opensearch.aosc.action.status.GetMigrationStatusResponse;
import com.atlassian.opensearch.aosc.model.AoscMigrationsClusterState;
import com.atlassian.opensearch.aosc.model.MigrationMetadata;
import com.atlassian.opensearch.aosc.model.PendingSignal;
import com.atlassian.opensearch.aosc.model.phase.CoordinatorPhase;

import org.opensearch.cluster.ClusterState;
import org.opensearch.cluster.routing.ShardRouting;
import org.opensearch.common.settings.Settings;
import org.opensearch.test.OpenSearchIntegTestCase.ClusterScope;
import org.opensearch.test.OpenSearchIntegTestCase.Scope;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * External-signal holds across cluster-manager failover. The migrated indices are kept off the
 * elected cluster manager so restarting it never takes a source shard with it.
 */
@ClusterScope(scope = Scope.TEST, numDataNodes = 1, numClientNodes = 0, supportsDedicatedMasters = false)
public class SignalFailoverIT extends AoscIntegTestBase {

    private static final String SIGNAL = "approve-cutover";

    @Override
    protected int numberOfReplicas() {
        return 0;
    }

    /**
     * A migration holding on a signal keeps holding, with its original wait start, after the
     * elected cluster manager is restarted, and still completes once signalled.
     */
    public void testHoldSurvivesClusterManagerRestart() throws Exception {
        internalCluster().startClusterManagerOnlyNodes(2);
        internalCluster().startDataOnlyNode();
        int nodeCount = internalCluster().size();
        ensureStableCluster(nodeCount);
        String clusterManager = internalCluster().getClusterManagerName();

        String source = indexName("sigfo-src");
        String target = indexName("sigfo-tgt");
        createSourceAndTarget(source, target, 1, 1);
        // Move both indices off the elected cluster manager before migrating
        client().admin()
            .indices()
            .prepareUpdateSettings(source, target)
            .setSettings(Settings.builder().put("index.routing.allocation.exclude._name", clusterManager))
            .get();
        assertBusy(() -> {
            ClusterState state = client().admin().cluster().prepareState().get().getState();
            String clusterManagerId = state.nodes().getClusterManagerNodeId();
            for (String index : new String[] { source, target }) {
                ShardRouting primary = state.routingTable().index(index).shard(0).primaryShard();
                assertTrue(index + " primary should be started", primary.started());
                assertNotEquals(index + " must not live on the cluster manager", clusterManagerId, primary.currentNodeId());
            }
        }, 60, TimeUnit.SECONDS);
        indexDocs(source, 300);

        startMigration(source, target, "sigfo-alias", null, SignalMigrationIT.waitFor(SIGNAL, "CUTTING_OVER", 600));
        PendingSignal before = awaitHold(source);
        // The hold is visible in status before its start time reaches cluster state; the new
        // cluster manager can only keep the deadline once that write has landed.
        assertBusy(() -> {
            AoscMigrationsClusterState migrations = client().admin()
                .cluster()
                .prepareState()
                .get()
                .getState()
                .custom(AoscMigrationsClusterState.TYPE);
            assertNotNull("Migration should be registered in cluster state", migrations);
            AoscMigrationsClusterState.Entry entry = migrations.getEntryBySourceIndex(source);
            assertNotNull("Migration should be registered in cluster state", entry);
            assertNotNull(
                "Hold start should be persisted",
                entry.meta().get(MigrationMetadata.signalHoldStartedKey(CoordinatorPhase.CUTTING_OVER))
            );
        }, 30, TimeUnit.SECONDS);

        assertEquals("Cluster manager changed before the restart", clusterManager, internalCluster().getClusterManagerName());
        internalCluster().restartNode(clusterManager);
        ensureStableCluster(nodeCount);
        assertNotEquals("Restart should have moved the cluster manager", clusterManager, internalCluster().getClusterManagerName());
        ensureGreen(source, target);

        // The coordinator rebuilt on the new cluster manager is holding on the same signal, with the same deadline
        PendingSignal after = awaitHold(source);
        assertEquals(SIGNAL, after.signal());
        assertEquals(before.waitingSinceMillis(), after.waitingSinceMillis());
        assertEquals(before.deadlineMillis(), after.deadlineMillis());

        client().execute(SignalMigrationAction.INSTANCE, new SignalMigrationRequest(new SignalMigrationBody(source, SIGNAL))).actionGet();

        assertEquals(CoordinatorPhase.COMPLETED, awaitTerminalPhase(source, 120));
        assertDocCountsMatch(source, target);
    }

    private PendingSignal awaitHold(String sourceIndex) throws Exception {
        PendingSignal[] result = new PendingSignal[1];
        assertBusy(() -> {
            GetMigrationStatusResponse status = getStatus(sourceIndex);
            assertNotNull("Migration should be found", status.body());
            assertFalse("Migration ended before holding: " + status.body().phase(), status.body().phase().isTerminal());
            List<PendingSignal> waitingFor = status.body().waitingFor();
            assertFalse("Migration should be holding, phase: " + status.body().phase(), waitingFor.isEmpty());
            result[0] = waitingFor.get(0);
        }, 60, TimeUnit.SECONDS);
        return result[0];
    }
}
