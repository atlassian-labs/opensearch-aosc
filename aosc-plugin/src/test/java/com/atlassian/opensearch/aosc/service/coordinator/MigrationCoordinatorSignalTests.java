/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc.service.coordinator;

import com.atlassian.opensearch.aosc.AoscSettings;
import com.atlassian.opensearch.aosc.AoscTestUtil;
import com.atlassian.opensearch.aosc.compat.MockClientFactory;
import com.atlassian.opensearch.aosc.model.AoscMigrationsClusterState;
import com.atlassian.opensearch.aosc.model.DeleteRoutingStrategy;
import com.atlassian.opensearch.aosc.model.MigrationDocument;
import com.atlassian.opensearch.aosc.model.MigrationMetadata;
import com.atlassian.opensearch.aosc.model.PendingSignal;
import com.atlassian.opensearch.aosc.model.ShardProgressDocument;
import com.atlassian.opensearch.aosc.model.ShardRoutingMode;
import com.atlassian.opensearch.aosc.model.SignalWait;
import com.atlassian.opensearch.aosc.model.phase.CoordinatorPhase;
import com.atlassian.opensearch.aosc.model.phase.ShardPhase;
import com.atlassian.opensearch.aosc.utils.AoscLogger;

import com.carrotsearch.randomizedtesting.annotations.ThreadLeakScope;

import org.opensearch.action.admin.indices.alias.IndicesAliasesRequest;
import org.opensearch.action.admin.indices.flush.FlushRequest;
import org.opensearch.action.admin.indices.flush.FlushResponse;
import org.opensearch.action.admin.indices.readonly.AddIndexBlockRequest;
import org.opensearch.action.admin.indices.readonly.AddIndexBlockResponse;
import org.opensearch.action.admin.indices.settings.put.UpdateSettingsRequest;
import org.opensearch.cluster.ClusterState;
import org.opensearch.cluster.ClusterStateUpdateTask;
import org.opensearch.cluster.service.ClusterService;
import org.opensearch.common.settings.ClusterSettings;
import org.opensearch.common.settings.Settings;
import org.opensearch.common.unit.TimeValue;
import org.opensearch.core.action.ActionListener;
import org.opensearch.test.OpenSearchTestCase;
import org.opensearch.threadpool.Scheduler;
import org.opensearch.threadpool.ThreadPool;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests for external-signal holds in {@link MigrationCoordinator}.
 *
 * <p>Coordinators are resumed directly at the phase preceding the hold, with shards already
 * at the phase that lets that handler finish, so each test starts at the hold itself.</p>
 */
@ThreadLeakScope(ThreadLeakScope.Scope.NONE)
public class MigrationCoordinatorSignalTests extends OpenSearchTestCase {

    private static final String SIGNAL = "approve-cutover";

    private MockClientFactory.Handle mockHandle;
    private ClusterService mockClusterService;
    private ThreadPool mockThreadPool;
    private MigrationDocumentService mockMigrationDocumentService;
    private final List<MigrationCoordinator> coordinators = new ArrayList<>();
    /** Timeout tasks handed to {@code ThreadPool.schedule}, captured so tests can fire them on demand. */
    private final List<Runnable> scheduledTimeouts = new ArrayList<>();
    private final List<TimeValue> scheduledDelays = new ArrayList<>();
    private final List<Scheduler.ScheduledCancellable> scheduledHandles = new ArrayList<>();

    @SuppressWarnings({ "unchecked", "rawtypes" })
    @Override
    public void setUp() throws Exception {
        super.setUp();
        mockHandle = MockClientFactory.createHandle();
        mockClusterService = mock(ClusterService.class);
        mockThreadPool = mock(ThreadPool.class);
        mockMigrationDocumentService = mock(MigrationDocumentService.class);

        // Liveness checker: never fires in these tests
        when(mockThreadPool.scheduleWithFixedDelay(any(), any(), any())).thenReturn(mock(Scheduler.Cancellable.class));
        // Signal timeouts: capture instead of running on a clock
        doAnswer(invocation -> {
            Scheduler.ScheduledCancellable handle = mock(Scheduler.ScheduledCancellable.class);
            synchronized (scheduledTimeouts) {
                scheduledTimeouts.add(invocation.getArgument(0));
                scheduledDelays.add(invocation.getArgument(1));
                scheduledHandles.add(handle);
            }
            return handle;
        }).when(mockThreadPool).schedule(any(Runnable.class), any(TimeValue.class), any(String.class));

        ClusterState mockState = mock(ClusterState.class);
        when(mockClusterService.state()).thenReturn(mockState);
        when(mockClusterService.getSettings()).thenReturn(Settings.EMPTY);
        when(mockClusterService.getClusterSettings()).thenReturn(new ClusterSettings(Settings.EMPTY, new HashSet<>(AoscSettings.ALL)));
        doAnswer(invocation -> {
            ClusterStateUpdateTask task = invocation.getArgument(1);
            try {
                ClusterState newState = task.execute(mockState);
                task.clusterStateProcessed(invocation.getArgument(0), mockState, newState);
            } catch (Exception e) {
                task.onFailure(invocation.getArgument(0), e);
            }
            return null;
        }).when(mockClusterService).submitStateUpdateTask(any(String.class), any(ClusterStateUpdateTask.class));

        when(mockMigrationDocumentService.createMigrationDocument(any(MigrationDocument.class))).thenReturn(
            CompletableFuture.completedFuture(null)
        );
        when(mockMigrationDocumentService.persistFinalState(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

        doAnswer(invocation -> {
            ActionListener listener = invocation.getArgument(1);
            listener.onResponse(MockClientFactory.acknowledgedResponse(true));
            return null;
        }).when(mockHandle.indicesAdmin()).updateSettings(any(UpdateSettingsRequest.class), any(ActionListener.class));
        doAnswer(invocation -> {
            ActionListener listener = invocation.getArgument(1);
            listener.onResponse(MockClientFactory.acknowledgedResponse(true));
            return null;
        }).when(mockHandle.indicesAdmin()).aliases(any(IndicesAliasesRequest.class), any(ActionListener.class));
        doAnswer(invocation -> {
            ActionListener listener = invocation.getArgument(1);
            listener.onResponse(mock(AddIndexBlockResponse.class));
            return null;
        }).when(mockHandle.indicesAdmin()).addBlock(any(AddIndexBlockRequest.class), any(ActionListener.class));
        doAnswer(invocation -> {
            ActionListener listener = invocation.getArgument(1);
            listener.onResponse(mock(FlushResponse.class));
            return null;
        }).when(mockHandle.indicesAdmin()).flush(any(FlushRequest.class), any(ActionListener.class));
    }

    @Override
    public void tearDown() throws Exception {
        coordinators.forEach(MigrationCoordinator::close);
        super.tearDown();
    }

    // ---- Hold and release ----

    public void testHoldsBeforeCuttingOverUntilSignalled() throws Exception {
        MigrationCoordinator coordinator = startHeldBeforeCuttingOver(null, MigrationMetadata.EMPTY);

        MigrationDocument status = coordinator.buildStatusDocument();
        assertEquals(CoordinatorPhase.PREPARING_TARGET, status.phase());
        assertEquals(1, status.waitingFor().size());
        PendingSignal pending = status.waitingFor().get(0);
        assertEquals(SIGNAL, pending.signal());
        assertEquals("CUTTING_OVER", pending.before());
        assertNotNull(pending.waitingSinceMillis());
        assertNull("Unbounded wait has no deadline", pending.deadlineMillis());
        // The source must not be write-blocked while holding in front of CUTTING_OVER
        verifyNoWriteBlock();

        assertFalse("First delivery is not a repeat", coordinator.acceptSignal(SIGNAL).get(5, TimeUnit.SECONDS));

        // CUTTING_OVER runs (write block + flush), then CATCHING_UP waits for shards
        assertBusy(() -> assertEquals(CoordinatorPhase.CATCHING_UP, coordinator.phase()), 5, TimeUnit.SECONDS);
        MigrationDocument after = coordinator.buildStatusDocument();
        assertTrue(after.waitingFor().isEmpty());
        assertNotNull(after.meta().get(MigrationMetadata.signalReceivedKey(SIGNAL)));
    }

    public void testHoldNeedsEverySignalDeclaredForThePhase() throws Exception {
        List<SignalWait> waits = List.of(
            waitBefore("CUTTING_OVER", null),
            SignalWait.builder().signal("window-open").before("CUTTING_OVER").build(),
            SignalWait.builder().signal("approve-completion").before("COMPLETING").timeoutSeconds(60).build()
        );
        MigrationCoordinator coordinator = newCoordinator(
            CoordinatorPhase.PREPARING_TARGET,
            ShardPhase.CONVERGED,
            waits,
            MigrationMetadata.EMPTY
        );
        coordinator.start();
        assertBusy(() -> assertFalse(coordinator.buildStatusDocument().waitingFor().isEmpty()), 5, TimeUnit.SECONDS);
        assertEquals(List.of(SIGNAL, "window-open"), pendingNames(coordinator));

        // A signal for a later phase is latched but does not release this hold
        coordinator.acceptSignal("approve-completion").get(5, TimeUnit.SECONDS);
        coordinator.acceptSignal("window-open").get(5, TimeUnit.SECONDS);
        assertEquals(List.of(SIGNAL), pendingNames(coordinator));
        assertEquals(CoordinatorPhase.PREPARING_TARGET, coordinator.phase());

        coordinator.acceptSignal(SIGNAL).get(5, TimeUnit.SECONDS);
        assertBusy(() -> assertEquals(CoordinatorPhase.CATCHING_UP, coordinator.phase()), 5, TimeUnit.SECONDS);
    }

    public void testSignalDeliveredBeforeHoldIsLatched() throws Exception {
        // Shard is still backfilling, so the coordinator sits in ACTIVE — well before the hold
        MigrationCoordinator coordinator = newCoordinator(
            CoordinatorPhase.ACTIVE,
            ShardPhase.BACKFILLING,
            waitBefore("CUTTING_OVER", null),
            MigrationMetadata.EMPTY
        );
        coordinator.start();
        assertBusy(() -> assertEquals(CoordinatorPhase.ACTIVE, coordinator.phase()));

        coordinator.acceptSignal(SIGNAL).get(5, TimeUnit.SECONDS);
        assertEquals("Early signal must not move the migration", CoordinatorPhase.ACTIVE, coordinator.phase());

        // Shard converges: the coordinator passes straight through the hold
        coordinator.acceptShardUpdate(0, ShardProgressDocument.builder().phase(ShardPhase.CONVERGED).build());
        assertBusy(() -> assertEquals(CoordinatorPhase.CATCHING_UP, coordinator.phase()), 5, TimeUnit.SECONDS);
    }

    public void testRepeatDeliveryIsIdempotent() throws Exception {
        MigrationCoordinator coordinator = startHeldBeforeCuttingOver(null, MigrationMetadata.EMPTY);

        assertFalse(coordinator.acceptSignal(SIGNAL).get(5, TimeUnit.SECONDS));
        String receivedAt = coordinator.buildStatusDocument().meta().get(MigrationMetadata.signalReceivedKey(SIGNAL));
        assertTrue("Second delivery reports a repeat", coordinator.acceptSignal(SIGNAL).get(5, TimeUnit.SECONDS));
        assertEquals(
            "Repeat must not overwrite the original receipt",
            receivedAt,
            coordinator.buildStatusDocument().meta().get(MigrationMetadata.signalReceivedKey(SIGNAL))
        );
    }

    public void testHoldsBeforeCompletingUnderWriteBlock() throws Exception {
        MigrationCoordinator coordinator = newCoordinator(
            CoordinatorPhase.CATCHING_UP,
            ShardPhase.COMPLETED,
            waitBefore("COMPLETING", 600),
            MigrationMetadata.EMPTY
        );
        coordinator.start();
        assertBusy(() -> assertFalse(coordinator.buildStatusDocument().waitingFor().isEmpty()), 5, TimeUnit.SECONDS);

        MigrationDocument status = coordinator.buildStatusDocument();
        assertEquals(CoordinatorPhase.CATCHING_UP, status.phase());
        PendingSignal pending = status.waitingFor().get(0);
        assertEquals("COMPLETING", pending.before());
        assertEquals(Long.valueOf(pending.waitingSinceMillis() + 600_000L), pending.deadlineMillis());
        // No alias swap while holding
        verify(mockHandle.indicesAdmin(), never()).aliases(any(IndicesAliasesRequest.class), anyListener());

        coordinator.acceptSignal(SIGNAL).get(5, TimeUnit.SECONDS);
        assertBusy(() -> assertNotEquals(CoordinatorPhase.CATCHING_UP, coordinator.phase()), 5, TimeUnit.SECONDS);
    }

    // ---- Failover ----

    public void testSignalReceivedBeforeFailoverIsNotRequiredAgain() throws Exception {
        MigrationMetadata recovered = MigrationMetadata.builder()
            .put(MigrationMetadata.signalHoldStartedKey(CoordinatorPhase.CUTTING_OVER), System.currentTimeMillis() - 5_000)
            .put(MigrationMetadata.signalReceivedKey(SIGNAL), System.currentTimeMillis() - 1_000)
            .build();
        MigrationCoordinator coordinator = newCoordinator(
            CoordinatorPhase.PREPARING_TARGET,
            ShardPhase.CONVERGED,
            waitBefore("CUTTING_OVER", null),
            recovered
        );
        coordinator.start();

        assertBusy(() -> assertEquals(CoordinatorPhase.CATCHING_UP, coordinator.phase()), 5, TimeUnit.SECONDS);
    }

    public void testFailoverKeepsOriginalDeadline() throws Exception {
        long startedAt = System.currentTimeMillis() - 40_000;
        MigrationMetadata recovered = MigrationMetadata.builder()
            .put(MigrationMetadata.signalHoldStartedKey(CoordinatorPhase.CUTTING_OVER), startedAt)
            .build();
        MigrationCoordinator coordinator = startHeldBeforeCuttingOver(60, recovered);

        PendingSignal pending = coordinator.buildStatusDocument().waitingFor().get(0);
        assertEquals(Long.valueOf(startedAt), pending.waitingSinceMillis());
        assertEquals(Long.valueOf(startedAt + 60_000L), pending.deadlineMillis());
        synchronized (scheduledTimeouts) {
            assertEquals(1, scheduledDelays.size());
            long remaining = scheduledDelays.get(0).millis();
            assertTrue("Timer must cover only the remaining ~20s, got " + remaining, remaining > 0 && remaining <= 20_000);
        }
    }

    public void testDeadlineAlreadyPassedAtFailoverFailsMigration() throws Exception {
        MigrationMetadata recovered = MigrationMetadata.builder()
            .put(MigrationMetadata.signalHoldStartedKey(CoordinatorPhase.CUTTING_OVER), System.currentTimeMillis() - 120_000)
            .build();
        MigrationCoordinator coordinator = newCoordinator(
            CoordinatorPhase.PREPARING_TARGET,
            ShardPhase.CONVERGED,
            waitBefore("CUTTING_OVER", 60),
            recovered
        );
        coordinator.start();

        assertBusy(() -> assertTrue(isFailingOrFailed(coordinator)), 5, TimeUnit.SECONDS);
        assertTrue(coordinator.buildStatusDocument().errorMessage().contains("timed out waiting for signal [" + SIGNAL + "]"));
        verifyNoWriteBlock();
    }

    public void testCloseDoesNotChangePhase() throws Exception {
        MigrationCoordinator coordinator = startHeldBeforeCuttingOver(60, MigrationMetadata.EMPTY);

        // Losing the coordinator role must leave the migration exactly where it is for the next cluster manager
        coordinator.close();

        Runnable timeout;
        synchronized (scheduledTimeouts) {
            assertEquals(1, scheduledHandles.size());
            verify(scheduledHandles.get(0)).cancel();
            timeout = scheduledTimeouts.get(0);
        }
        // Even a timer that fires despite being cancelled must not fail the migration
        timeout.run();
        assertEquals(CoordinatorPhase.PREPARING_TARGET, coordinator.phase());
        assertNull(coordinator.buildStatusDocument().errorMessage());
    }

    // ---- Leaving a hold without the signal ----

    public void testTimeoutFailsMigration() throws Exception {
        MigrationCoordinator coordinator = startHeldBeforeCuttingOver(30, MigrationMetadata.EMPTY);

        Runnable timeout;
        synchronized (scheduledTimeouts) {
            assertEquals(1, scheduledTimeouts.size());
            assertEquals(30_000L, scheduledDelays.get(0).millis(), 1_000L);
            timeout = scheduledTimeouts.get(0);
        }
        timeout.run();

        assertBusy(() -> assertTrue(isFailingOrFailed(coordinator)), 5, TimeUnit.SECONDS);
        assertTrue(coordinator.buildStatusDocument().errorMessage().contains("timed out waiting for signal [" + SIGNAL + "]"));
        assertTrue(coordinator.buildStatusDocument().waitingFor().isEmpty());
        verifyNoWriteBlock();
    }

    public void testSignalCancelsTimeoutTimer() throws Exception {
        MigrationCoordinator coordinator = startHeldBeforeCuttingOver(30, MigrationMetadata.EMPTY);

        coordinator.acceptSignal(SIGNAL).get(5, TimeUnit.SECONDS);
        assertBusy(() -> assertEquals(CoordinatorPhase.CATCHING_UP, coordinator.phase()), 5, TimeUnit.SECONDS);

        Runnable timeout;
        synchronized (scheduledTimeouts) {
            verify(scheduledHandles.get(0)).cancel();
            timeout = scheduledTimeouts.get(0);
        }
        // A late timer firing after the signal must be harmless
        timeout.run();
        assertEquals(CoordinatorPhase.CATCHING_UP, coordinator.phase());
        assertNull(coordinator.buildStatusDocument().errorMessage());
    }

    public void testCancelDuringHold() throws Exception {
        MigrationCoordinator coordinator = startHeldBeforeCuttingOver(null, MigrationMetadata.EMPTY);

        coordinator.cancel();
        coordinator.acceptShardUpdate(0, ShardProgressDocument.builder().phase(ShardPhase.CANCELLED).build());

        assertBusy(() -> assertEquals(CoordinatorPhase.CANCELLED, coordinator.phase()), 5, TimeUnit.SECONDS);
        assertTrue(coordinator.buildStatusDocument().waitingFor().isEmpty());
        verifyNoWriteBlock();
    }

    public void testExternalFailureDuringHold() throws Exception {
        MigrationCoordinator coordinator = startHeldBeforeCuttingOver(null, MigrationMetadata.EMPTY);

        coordinator.failWithReason("source index deleted");
        coordinator.acceptShardUpdate(0, ShardProgressDocument.builder().phase(ShardPhase.CANCELLED).build());

        assertBusy(() -> assertEquals(CoordinatorPhase.FAILED, coordinator.phase()), 5, TimeUnit.SECONDS);
        assertEquals("source index deleted", coordinator.buildStatusDocument().errorMessage());
        assertTrue(coordinator.buildStatusDocument().waitingFor().isEmpty());
        verifyNoWriteBlock();
    }

    public void testShardFailureDuringHoldFailsMigration() throws Exception {
        MigrationCoordinator coordinator = startHeldBeforeCuttingOver(null, MigrationMetadata.EMPTY);

        coordinator.acceptShardUpdate(0, ShardProgressDocument.builder().phase(ShardPhase.FAILED).error("replay blew up").build());

        assertBusy(() -> assertEquals(CoordinatorPhase.FAILED, coordinator.phase()), 5, TimeUnit.SECONDS);
        String error = coordinator.buildStatusDocument().errorMessage();
        assertTrue("Unexpected error: " + error, error.contains("failed: replay blew up"));
        verifyNoWriteBlock();
    }

    // ---- Rejections ----

    public void testUndeclaredSignalIsRejected() throws Exception {
        MigrationCoordinator coordinator = startHeldBeforeCuttingOver(null, MigrationMetadata.EMPTY);

        IllegalArgumentException e = expectThrows(IllegalArgumentException.class, () -> coordinator.acceptSignal("not-declared"));
        assertTrue(e.getMessage().contains("not declared in wait_for_signals"));
        assertEquals(CoordinatorPhase.PREPARING_TARGET, coordinator.phase());
    }

    public void testSignalRejectedWhileShuttingDown() throws Exception {
        MigrationCoordinator coordinator = startHeldBeforeCuttingOver(null, MigrationMetadata.EMPTY);
        coordinator.cancel();
        assertBusy(() -> assertEquals(CoordinatorPhase.CANCELLING, coordinator.phase()), 5, TimeUnit.SECONDS);

        IllegalStateException e = expectThrows(IllegalStateException.class, () -> coordinator.acceptSignal(SIGNAL));
        assertTrue(e.getMessage().contains("CANCELLING"));
    }

    public void testMigrationWithoutWaitsDoesNotHold() throws Exception {
        MigrationCoordinator coordinator = newCoordinator(
            CoordinatorPhase.PREPARING_TARGET,
            ShardPhase.CONVERGED,
            (List<SignalWait>) null,
            MigrationMetadata.EMPTY
        );
        coordinator.start();

        assertBusy(() -> assertEquals(CoordinatorPhase.CATCHING_UP, coordinator.phase()), 5, TimeUnit.SECONDS);
        assertTrue(coordinator.buildStatusDocument().waitingFor().isEmpty());
    }

    // ---- Helpers ----

    /** Starts a coordinator and waits until it is holding in front of CUTTING_OVER. */
    private MigrationCoordinator startHeldBeforeCuttingOver(Integer timeoutSeconds, MigrationMetadata meta) throws Exception {
        MigrationCoordinator coordinator = newCoordinator(
            CoordinatorPhase.PREPARING_TARGET,
            ShardPhase.CONVERGED,
            waitBefore("CUTTING_OVER", timeoutSeconds),
            meta
        );
        coordinator.start();
        assertBusy(
            () -> assertFalse("Coordinator should be holding", coordinator.buildStatusDocument().waitingFor().isEmpty()),
            5,
            TimeUnit.SECONDS
        );
        if (timeoutSeconds != null) {
            // The hold becomes visible in status just before its timeout timer is armed; wait for the timer too
            assertBusy(() -> {
                synchronized (scheduledTimeouts) {
                    assertEquals(1, scheduledTimeouts.size());
                }
            }, 5, TimeUnit.SECONDS);
        }
        return coordinator;
    }

    private static SignalWait waitBefore(String phase, Integer timeoutSeconds) {
        return SignalWait.builder().signal(SIGNAL).before(phase).timeoutSeconds(timeoutSeconds).build();
    }

    private MigrationCoordinator newCoordinator(CoordinatorPhase phase, ShardPhase shardPhase, SignalWait wait, MigrationMetadata meta) {
        return newCoordinator(phase, shardPhase, wait == null ? null : List.of(wait), meta);
    }

    private MigrationCoordinator newCoordinator(
        CoordinatorPhase phase,
        ShardPhase shardPhase,
        List<SignalWait> waits,
        MigrationMetadata meta
    ) {
        Map<Integer, AoscMigrationsClusterState.ShardMigrationClusterState> shards = new HashMap<>();
        shards.put(
            0,
            AoscMigrationsClusterState.ShardMigrationClusterState.builder()
                .phase(shardPhase)
                .lastReplayedSeqNo(0L)
                .backfillCutoffSeqNo(0L)
                .failure(null)
                .meta(MigrationMetadata.EMPTY)
                .build()
        );
        // No transient target settings: PREPARING_TARGET then has nothing to do but hand over
        AoscMigrationsClusterState.Entry entry = AoscMigrationsClusterState.Entry.builder()
            .migrationId("migration-signal")
            .sourceIndex("source-idx")
            .targetIndex("target-idx")
            .alias("my-alias")
            .options(AoscTestUtil.defaultMigrationOptions().setTransientTargetSettings(null).setWaitForSignals(waits))
            .phase(phase)
            .routingMode(ShardRoutingMode.BULK_API)
            .deleteRoutingStrategy(DeleteRoutingStrategy.SHARD_TOPOLOGY)
            .startTimeMillis(System.currentTimeMillis())
            .shards(shards)
            .failure(null)
            .meta(meta)
            .build();
        MigrationCoordinator coordinator = new MigrationCoordinator(
            AoscLogger.create(MigrationCoordinator.class),
            "migration-signal",
            phase,
            entry,
            mockHandle.helper(),
            mockClusterService,
            mockThreadPool,
            mockMigrationDocumentService,
            () -> {}
        );
        coordinators.add(coordinator);
        return coordinator;
    }

    private static List<String> pendingNames(MigrationCoordinator coordinator) {
        return coordinator.buildStatusDocument().waitingFor().stream().map(PendingSignal::signal).collect(Collectors.toList());
    }

    private static boolean isFailingOrFailed(MigrationCoordinator coordinator) {
        CoordinatorPhase phase = coordinator.phase();
        return phase == CoordinatorPhase.FAILING || phase == CoordinatorPhase.FAILED;
    }

    private void verifyNoWriteBlock() {
        verify(mockHandle.indicesAdmin(), never()).addBlock(any(AddIndexBlockRequest.class), anyListener());
    }

    @SuppressWarnings("unchecked")
    private static <T> ActionListener<T> anyListener() {
        return any(ActionListener.class);
    }
}
