/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc.service.coordinator;

import com.atlassian.opensearch.aosc.model.PendingSignal;
import com.atlassian.opensearch.aosc.model.SignalWait;
import com.atlassian.opensearch.aosc.model.phase.CoordinatorPhase;
import com.atlassian.opensearch.aosc.utils.AoscLogger;

import org.opensearch.common.unit.TimeValue;
import org.opensearch.test.OpenSearchTestCase;
import org.opensearch.threadpool.Scheduler;
import org.opensearch.threadpool.ThreadPool;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.mockito.ArgumentCaptor;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class SignalGateTests extends OpenSearchTestCase {

    private static SignalGate gate(String... signals) {
        return gate(mock(ThreadPool.class), signals);
    }

    private static SignalGate gate(ThreadPool threadPool, String... signals) {
        List<SignalWait> waits = Stream.of(signals)
            .map(signal -> SignalWait.builder().signal(signal).before("CUTTING_OVER").build())
            .collect(Collectors.toList());
        return new SignalGate(AoscLogger.create(SignalGate.class), threadPool, waits);
    }

    private static Set<String> pending(SignalGate gate) {
        return gate.pending().stream().map(PendingSignal::signal).collect(Collectors.toSet());
    }

    public void testCompletesWhenAllSignalsReceived() throws Exception {
        SignalGate gate = gate("approve", "window-open");
        gate.holdStarted(System.currentTimeMillis());
        assertFalse(gate.isDone());
        assertEquals(Set.of("approve", "window-open"), pending(gate));

        gate.signalReceived("approve");
        assertFalse(gate.isDone());
        assertEquals(Set.of("window-open"), pending(gate));

        gate.signalReceived("window-open");
        assertTrue(gate.isDone());
        assertTrue(gate.pending().isEmpty());
        assertEquals(SignalGate.Outcome.RECEIVED, gate.awaitable().get(1, TimeUnit.SECONDS).outcome());
    }

    public void testNoExpectedSignalsCompletesImmediately() throws Exception {
        SignalGate gate = gate();
        assertTrue(gate.isDone());
        assertEquals(SignalGate.Outcome.RECEIVED, gate.awaitable().get(1, TimeUnit.SECONDS).outcome());
    }

    public void testUnexpectedSignalIsIgnored() {
        SignalGate gate = gate("approve");
        gate.holdStarted(System.currentTimeMillis());
        gate.signalReceived("something-else");
        assertFalse(gate.isDone());
        assertEquals(Set.of("approve"), pending(gate));
    }

    public void testDuplicateSignalIsIdempotent() {
        SignalGate gate = gate("approve", "window-open");
        gate.holdStarted(System.currentTimeMillis());
        gate.signalReceived("approve");
        gate.signalReceived("approve");
        assertFalse(gate.isDone());
        assertEquals(Set.of("window-open"), pending(gate));
    }

    public void testTimeoutCompletesWithTimedOutSignal() throws Exception {
        SignalGate gate = gate("approve", "window-open");
        gate.signalReceived("approve");
        gate.timedOut("window-open");

        SignalGate.GateResult result = gate.awaitable().get(1, TimeUnit.SECONDS);
        assertEquals(SignalGate.Outcome.TIMED_OUT, result.outcome());
        assertEquals("window-open", result.signal());
    }

    public void testTimeoutForAlreadyReceivedSignalIsIgnored() {
        SignalGate gate = gate("approve", "window-open");
        gate.signalReceived("approve");
        gate.timedOut("approve");
        assertFalse(gate.isDone());
    }

    public void testAbortCarriesReason() throws Exception {
        SignalGate gate = gate("approve");
        gate.abort("shard 0 failed");

        SignalGate.GateResult result = gate.awaitable().get(1, TimeUnit.SECONDS);
        assertEquals(SignalGate.Outcome.ABORTED, result.outcome());
        assertEquals("shard 0 failed", result.reason());
    }

    public void testCancel() throws Exception {
        SignalGate gate = gate("approve");
        gate.cancel();
        assertEquals(SignalGate.Outcome.CANCELLED, gate.awaitable().get(1, TimeUnit.SECONDS).outcome());
    }

    public void testFirstCompletionWins() throws Exception {
        SignalGate gate = gate("approve");
        gate.timedOut("approve");
        gate.signalReceived("approve");
        gate.cancel();
        assertEquals(SignalGate.Outcome.TIMED_OUT, gate.awaitable().get(1, TimeUnit.SECONDS).outcome());
    }

    public void testEarlySignalIsLatchedButNotPendingUntilTheHoldStarts() {
        SignalGate gate = gate("approve", "window-open");
        gate.signalReceived("approve");
        assertTrue("Nothing is pending before the migration holds at the gate", gate.pending().isEmpty());

        gate.holdStarted(System.currentTimeMillis());
        assertEquals(Set.of("window-open"), pending(gate));
    }

    public void testHoldStartMeasuresTimeoutsFromTheGivenStart() {
        ThreadPool threadPool = mock(ThreadPool.class);
        when(threadPool.schedule(any(Runnable.class), any(TimeValue.class), any(String.class))).thenReturn(
            mock(Scheduler.ScheduledCancellable.class)
        );
        SignalGate gate = new SignalGate(
            AoscLogger.create(SignalGate.class),
            threadPool,
            List.of(
                SignalWait.builder().signal("approve").before("CUTTING_OVER").timeoutSeconds(60).build(),
                SignalWait.builder().signal("window-open").before("CUTTING_OVER").build()
            )
        );
        long startedAt = System.currentTimeMillis() - 40_000;
        gate.holdStarted(startedAt);

        ArgumentCaptor<TimeValue> delay = ArgumentCaptor.forClass(TimeValue.class);
        verify(threadPool).schedule(any(Runnable.class), delay.capture(), eq(ThreadPool.Names.GENERIC));
        assertTrue("Only the remaining ~20s is left, got " + delay.getValue(), delay.getValue().millis() <= 20_000);

        PendingSignal approve = gate.pending().get(0);
        assertEquals(Long.valueOf(startedAt), approve.waitingSinceMillis());
        assertEquals(Long.valueOf(startedAt + 60_000L), approve.deadlineMillis());
        assertNull(gate.pending().get(1).deadlineMillis());
    }

    public void testByPhaseBuildsOneGatePerPhase() {
        Map<CoordinatorPhase, SignalGate> gates = SignalGate.byPhase(
            AoscLogger.create(SignalGate.class),
            mock(ThreadPool.class),
            List.of(
                SignalWait.builder().signal("approve").before("CUTTING_OVER").build(),
                SignalWait.builder().signal("finish").before("COMPLETING").timeoutSeconds(60).build(),
                SignalWait.builder().signal("window-open").before("CUTTING_OVER").build()
            )
        );
        assertEquals(Set.of(CoordinatorPhase.CUTTING_OVER, CoordinatorPhase.COMPLETING), gates.keySet());

        gates.get(CoordinatorPhase.CUTTING_OVER).signalReceived("approve");
        assertFalse(gates.get(CoordinatorPhase.CUTTING_OVER).isDone());
        gates.get(CoordinatorPhase.CUTTING_OVER).signalReceived("window-open");
        assertTrue(gates.get(CoordinatorPhase.CUTTING_OVER).isDone());
        assertFalse(gates.get(CoordinatorPhase.COMPLETING).isDone());
    }

    public void testArmedTimeoutTimesTheSignalOut() throws Exception {
        ThreadPool threadPool = mock(ThreadPool.class);
        when(threadPool.schedule(any(Runnable.class), any(TimeValue.class), any(String.class))).thenReturn(
            mock(Scheduler.ScheduledCancellable.class)
        );
        SignalGate gate = gate(threadPool, "approve");
        gate.armTimeout("approve", 30_000);
        assertFalse(gate.isDone());

        ArgumentCaptor<Runnable> timer = ArgumentCaptor.forClass(Runnable.class);
        verify(threadPool).schedule(timer.capture(), eq(TimeValue.timeValueMillis(30_000)), eq(ThreadPool.Names.GENERIC));
        timer.getValue().run();

        SignalGate.GateResult result = gate.awaitable().get(1, TimeUnit.SECONDS);
        assertEquals(SignalGate.Outcome.TIMED_OUT, result.outcome());
        assertEquals("approve", result.signal());
    }

    public void testElapsedTimeoutTimesOutImmediately() throws Exception {
        ThreadPool threadPool = mock(ThreadPool.class);
        SignalGate gate = gate(threadPool, "approve");
        gate.armTimeout("approve", 0);

        assertEquals(SignalGate.Outcome.TIMED_OUT, gate.awaitable().get(1, TimeUnit.SECONDS).outcome());
        verify(threadPool, never()).schedule(any(Runnable.class), any(TimeValue.class), any(String.class));
    }

    public void testCompletionCancelsTimers() {
        ThreadPool threadPool = mock(ThreadPool.class);
        Scheduler.ScheduledCancellable handle = mock(Scheduler.ScheduledCancellable.class);
        when(threadPool.schedule(any(Runnable.class), any(TimeValue.class), any(String.class))).thenReturn(handle);
        SignalGate gate = gate(threadPool, "approve");
        gate.armTimeout("approve", 30_000);

        gate.signalReceived("approve");
        verify(handle).cancel();
    }

    public void testStopTimersLeavesGateOpenAndIgnoresLaterTimeouts() {
        ThreadPool threadPool = mock(ThreadPool.class);
        Scheduler.ScheduledCancellable handle = mock(Scheduler.ScheduledCancellable.class);
        when(threadPool.schedule(any(Runnable.class), any(TimeValue.class), any(String.class))).thenReturn(handle);
        SignalGate gate = gate(threadPool, "approve", "window-open");
        gate.armTimeout("approve", 30_000);

        gate.stopTimers();
        verify(handle).cancel();
        assertFalse(gate.isDone());

        // A timer that was already running when it was cancelled
        ArgumentCaptor<Runnable> timer = ArgumentCaptor.forClass(Runnable.class);
        verify(threadPool).schedule(timer.capture(), any(TimeValue.class), any(String.class));
        timer.getValue().run();
        assertFalse(gate.isDone());

        gate.armTimeout("window-open", 0);
        assertFalse(gate.isDone());
    }
}
