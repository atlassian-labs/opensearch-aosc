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
import org.opensearch.threadpool.Scheduler;
import org.opensearch.threadpool.ThreadPool;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Tracks delivery of the external signals a migration must receive before entering a phase.
 *
 * <p>The external counterpart of {@link ShardGate}: it completes with {@link Outcome#RECEIVED}
 * once every expected signal has been reported, or earlier with a non-success outcome when a
 * signal times out, the wait is aborted, or the migration is cancelled.</p>
 *
 * <p>A coordinator builds one gate per phase that declares signals, up front, so a signal that
 * arrives before the migration reaches the hold is latched like any other.</p>
 *
 * <p>Thread-safe. Only the first completion wins; later calls are no-ops. The gate owns the
 * timeout timers of its waits and performs no I/O — the coordinator owns durable bookkeeping.</p>
 */
class SignalGate {

    enum Outcome {
        /** Every expected signal was received. */
        RECEIVED,
        /** A signal did not arrive within its timeout. */
        TIMED_OUT,
        /** The wait was abandoned because the migration can no longer proceed. */
        ABORTED,
        /** The migration was cancelled or failed from outside while waiting. */
        CANCELLED
    }

    /** Result of gate completion. */
    static final class GateResult {
        private final Outcome outcome;
        private final String signal;
        private final String reason;

        private GateResult(Outcome outcome, String signal, String reason) {
            this.outcome = outcome;
            this.signal = signal;
            this.reason = reason;
        }

        Outcome outcome() {
            return outcome;
        }

        /** The signal that timed out, or {@code null} for other outcomes. */
        String signal() {
            return signal;
        }

        /** Why the wait was aborted, or {@code null} for other outcomes. */
        String reason() {
            return reason;
        }
    }

    private final AoscLogger logger;
    private final ThreadPool threadPool;
    private final List<SignalWait> waits;
    private final Set<String> expected;
    private final Set<String> received = ConcurrentHashMap.newKeySet();
    private final CompletableFuture<GateResult> future = new CompletableFuture<>();
    // When the migration began holding at this gate; -1 until it does.
    private volatile long holdStartedAtMillis = -1;
    // Guarded by this
    private final List<Scheduler.Cancellable> timers = new ArrayList<>();
    private boolean timersStopped;

    /** One gate per phase that {@code waits} hold the migration in front of. */
    static Map<CoordinatorPhase, SignalGate> byPhase(AoscLogger logger, ThreadPool threadPool, List<SignalWait> waits) {
        Map<CoordinatorPhase, SignalGate> gates = new EnumMap<>(CoordinatorPhase.class);
        waits.stream()
            .collect(Collectors.groupingBy(SignalWait::beforePhase))
            .forEach((phase, phaseWaits) -> gates.put(phase, new SignalGate(logger, threadPool, phaseWaits)));
        return gates;
    }

    SignalGate(AoscLogger logger, ThreadPool threadPool, List<SignalWait> waits) {
        this.logger = Objects.requireNonNull(logger, "logger").forClass(SignalGate.class);
        this.threadPool = Objects.requireNonNull(threadPool, "threadPool");
        this.waits = List.copyOf(waits);
        this.expected = this.waits.stream().map(SignalWait::signal).collect(Collectors.toUnmodifiableSet());
        future.whenComplete((result, e) -> stopTimers());
        if (this.expected.isEmpty()) {
            future.complete(new GateResult(Outcome.RECEIVED, null, null));
        }
    }

    /** Report that a signal arrived. Signals this gate does not expect are ignored. */
    void signalReceived(String signal) {
        if (future.isDone() || !expected.contains(signal)) {
            return;
        }
        received.add(signal);
        if (received.containsAll(expected)) {
            logger.debug("Gate: all {} signals received — completing", expected.size());
            future.complete(new GateResult(Outcome.RECEIVED, null, null));
        }
    }

    /** Report that the timeout for a signal elapsed. A no-op if that signal already arrived. */
    void timedOut(String signal) {
        if (!expected.contains(signal) || received.contains(signal)) {
            return;
        }
        future.complete(new GateResult(Outcome.TIMED_OUT, signal, null));
    }

    /**
     * The migration began holding at this gate at {@code startedAtMillis}: start the timeout of every
     * wait that has one, measured from then. Timers are not started once the gate has completed or
     * its timers have been stopped.
     */
    void holdStarted(long startedAtMillis) {
        holdStartedAtMillis = startedAtMillis;
        long now = System.currentTimeMillis();
        for (SignalWait wait : waits) {
            if (wait.timeoutSeconds() != null) {
                armTimeout(wait.signal(), startedAtMillis + wait.timeoutSeconds() * 1000L - now);
            }
        }
    }

    /** Time the signal out after {@code delayMillis}; immediately if the delay has already elapsed. */
    void armTimeout(String signal, long delayMillis) {
        synchronized (this) {
            if (timersStopped) {
                return;
            }
            if (delayMillis > 0) {
                timers.add(threadPool.schedule(() -> timerFired(signal), TimeValue.timeValueMillis(delayMillis), ThreadPool.Names.GENERIC));
                return;
            }
        }
        // Already elapsed. Completed outside the lock so the gate's dependents never run while holding it.
        timedOut(signal);
    }

    /** Ignores a timer that fires after the timers were stopped, e.g. one already running when it was cancelled. */
    private void timerFired(String signal) {
        synchronized (this) {
            if (timersStopped) {
                return;
            }
        }
        timedOut(signal);
    }

    /**
     * Cancel the timeout timers without completing the gate. Called on completion, and by the
     * coordinator when it shuts down without the migration ending (e.g. losing the cluster-manager role).
     */
    synchronized void stopTimers() {
        timersStopped = true;
        timers.forEach(Scheduler.Cancellable::cancel);
        timers.clear();
    }

    /** Abandon the wait because the migration cannot proceed (e.g. a shard failed while holding). */
    void abort(String reason) {
        future.complete(new GateResult(Outcome.ABORTED, null, reason));
    }

    /** Cancel the gate (migration cancelled or failed from outside). */
    void cancel() {
        future.complete(new GateResult(Outcome.CANCELLED, null, null));
    }

    /** The future to await. Completes when the gate condition is met. */
    CompletableFuture<GateResult> awaitable() {
        return future;
    }

    /** Signals the migration is held on right now, in declaration order. Empty unless it is holding at this gate. */
    List<PendingSignal> pending() {
        long since = holdStartedAtMillis;
        if (since < 0 || future.isDone()) {
            return List.of();
        }
        List<PendingSignal> pending = new ArrayList<>();
        for (SignalWait wait : waits) {
            if (received.contains(wait.signal())) {
                continue;
            }
            PendingSignal.PendingSignalBuilder b = PendingSignal.builder()
                .signal(wait.signal())
                .before(wait.before())
                .waitingSinceMillis(since);
            if (wait.timeoutSeconds() != null) {
                b.deadlineMillis(since + wait.timeoutSeconds() * 1000L);
            }
            pending.add(b.build());
        }
        return pending;
    }

    /** True if the gate's future has already completed. */
    boolean isDone() {
        return future.isDone();
    }
}
