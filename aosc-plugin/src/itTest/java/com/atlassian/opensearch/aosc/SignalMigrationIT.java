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
import com.atlassian.opensearch.aosc.action.signal.SignalMigrationResponse;
import com.atlassian.opensearch.aosc.action.status.GetMigrationStatusResponse;
import com.atlassian.opensearch.aosc.model.MigrationDocument;
import com.atlassian.opensearch.aosc.model.MigrationRequestOptions;
import com.atlassian.opensearch.aosc.model.PendingSignal;
import com.atlassian.opensearch.aosc.model.SignalWait;
import com.atlassian.opensearch.aosc.model.phase.CoordinatorPhase;

import org.opensearch.action.ActionRequestValidationException;
import org.opensearch.cluster.metadata.IndexMetadata;
import org.opensearch.test.OpenSearchIntegTestCase.ClusterScope;
import org.opensearch.test.OpenSearchIntegTestCase.Scope;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Integration tests for external-signal holds ({@code wait_for_signals} + the signal action).
 */
@ClusterScope(scope = Scope.TEST, numDataNodes = 1, numClientNodes = 0)
public class SignalMigrationIT extends AoscIntegTestBase {

    private static final String SIGNAL = "approve-cutover";

    /**
     * A migration holds in front of CUTTING_OVER until signalled. While it holds, the source
     * stays writable and writes made during the hold still reach the target.
     */
    public void testHoldsBeforeCutoverUntilSignalled() throws Exception {
        String source = indexName("sig-src");
        String target = indexName("sig-tgt");
        createSourceAndTarget(source, target, 1, 1);
        indexDocs(source, 200);

        startMigration(source, target, "sig-alias", null, waitFor(SIGNAL, "CUTTING_OVER", null));

        PendingSignal pending = awaitHold(source);
        assertEquals(SIGNAL, pending.signal());
        assertEquals("CUTTING_OVER", pending.before());
        assertNotNull(pending.waitingSinceMillis());
        assertNull(pending.deadlineMillis());
        assertEquals(CoordinatorPhase.PREPARING_TARGET, getStatus(source).body().phase());

        // Source is not write-blocked during the hold; these writes must be replayed to the target
        assertFalse(isWriteBlocked(source));
        for (int i = 200; i < 260; i++) {
            indexDoc(source, String.valueOf(i), Map.of("value", i));
        }
        // Still holding after the extra writes
        assertFalse(getStatus(source).body().waitingFor().isEmpty());

        SignalMigrationResponse response = signal(source, SIGNAL);
        assertTrue(response.body().accepted());
        assertFalse(response.body().alreadyReceived());
        assertEquals(SIGNAL, response.body().signal());

        assertMigrationCompleted(source, 90);
        assertEquals(260, getDocCount(target));
        assertTrue(getStatus(source).body().waitingFor().isEmpty());
    }

    /** A signal delivered before the migration reaches the hold is remembered, so the migration never stops. */
    public void testEarlySignalIsLatched() throws Exception {
        String source = indexName("sig-early-src");
        String target = indexName("sig-early-tgt");
        createSourceAndTarget(source, target, 1, 1);
        indexDocs(source, 100);

        startMigration(source, target, "sig-early-alias", null, waitFor(SIGNAL, "CUTTING_OVER", null));
        assertTrue(signal(source, SIGNAL).body().accepted());

        assertMigrationCompleted(source, 90);
        assertDocCountsMatch(source, target);
    }

    /** A hold before COMPLETING keeps the source write-blocked and the alias unswapped until signalled. */
    public void testHoldsBeforeCompletingUntilSignalled() throws Exception {
        String source = indexName("sig-comp-src");
        String target = indexName("sig-comp-tgt");
        createSourceAndTarget(source, target, 1, 1);
        indexDocs(source, 100);

        startMigration(source, target, "sig-comp-alias", null, waitFor("verified", "COMPLETING", 300));

        PendingSignal pending = awaitHold(source);
        assertEquals("COMPLETING", pending.before());
        assertEquals(Long.valueOf(pending.waitingSinceMillis() + 300_000L), pending.deadlineMillis());
        assertEquals(CoordinatorPhase.CATCHING_UP, getStatus(source).body().phase());
        assertTrue("Source must be write-blocked while holding before COMPLETING", isWriteBlocked(source));
        assertFalse(
            "Alias must not point at the target yet",
            client().admin().cluster().prepareState().get().getState().metadata().index(target).getAliases().containsKey("sig-comp-alias")
        );

        signal(source, "verified");
        assertMigrationCompleted(source, 90);
        assertDocCountsMatch(source, target);
    }

    /** A bounded wait that is never signalled fails the migration without write-blocking the source. */
    public void testTimeoutFailsMigration() throws Exception {
        String source = indexName("sig-to-src");
        String target = indexName("sig-to-tgt");
        createSourceAndTarget(source, target, 1, 1);
        indexDocs(source, 50);

        startMigration(source, target, "sig-to-alias", null, waitFor(SIGNAL, "CUTTING_OVER", 3));

        assertEquals(CoordinatorPhase.FAILED, awaitTerminalPhase(source, 90));
        MigrationDocument status = getStatus(source).body();
        assertTrue(
            "Unexpected error: " + status.errorMessage(),
            status.errorMessage().contains("timed out waiting for signal [" + SIGNAL + "] before CUTTING_OVER")
        );
        assertFalse(isWriteBlocked(source));
    }

    /** Cancelling a held migration works without the signal. */
    public void testCancelWhileHolding() throws Exception {
        String source = indexName("sig-cancel-src");
        String target = indexName("sig-cancel-tgt");
        createSourceAndTarget(source, target, 1, 1);
        indexDocs(source, 50);

        startMigration(source, target, "sig-cancel-alias", null, waitFor(SIGNAL, "CUTTING_OVER", null));
        awaitHold(source);

        assertTrue(cancelMigration(source).body().accepted());
        assertEquals(CoordinatorPhase.CANCELLED, awaitTerminalPhase(source, 90));
    }

    public void testSignalRejections() throws Exception {
        String source = indexName("sig-rej-src");
        String target = indexName("sig-rej-tgt");
        createSourceAndTarget(source, target, 1, 1);
        indexDocs(source, 50);

        // No migration at all
        IllegalStateException noMigration = expectThrows(IllegalStateException.class, () -> signal(source, SIGNAL));
        assertTrue(noMigration.getMessage(), noMigration.getMessage().contains("No active migration"));

        startMigration(source, target, "sig-rej-alias", null, waitFor(SIGNAL, "CUTTING_OVER", null));
        awaitHold(source);

        // Signal the migration never declared
        IllegalArgumentException undeclared = expectThrows(IllegalArgumentException.class, () -> signal(source, "something-else"));
        assertTrue(undeclared.getMessage(), undeclared.getMessage().contains("not declared in wait_for_signals"));
        assertFalse("Rejected signal must not release the hold", getStatus(source).body().waitingFor().isEmpty());

        // Repeat delivery is accepted and flagged
        assertFalse(signal(source, SIGNAL).body().alreadyReceived());
        assertMigrationCompleted(source, 90);
    }

    /** An unbounded wait in front of COMPLETING would leave the source write-blocked indefinitely, so start rejects it. */
    public void testStartRejectsUnboundedWaitBeforeCompleting() {
        String source = indexName("sig-val-src");
        String target = indexName("sig-val-tgt");
        createSourceAndTarget(source, target, 1, 1);

        ActionRequestValidationException e = expectThrows(
            ActionRequestValidationException.class,
            () -> startMigration(source, target, "sig-val-alias", null, waitFor("verified", "COMPLETING", null))
        );
        assertTrue(e.getMessage(), e.getMessage().contains("required before COMPLETING"));
    }

    // ---- Helpers ----

    static MigrationRequestOptions waitFor(String signal, String before, Integer timeoutSeconds) {
        return new MigrationRequestOptions().setWaitForSignals(
            List.of(SignalWait.builder().signal(signal).before(before).timeoutSeconds(timeoutSeconds).build())
        );
    }

    SignalMigrationResponse signal(String sourceIndex, String signal) {
        SignalMigrationRequest request = new SignalMigrationRequest(new SignalMigrationBody(sourceIndex, signal));
        return client().execute(SignalMigrationAction.INSTANCE, request).actionGet();
    }

    /** Polls status until the migration reports it is waiting for a signal, and returns that entry. */
    PendingSignal awaitHold(String sourceIndex) throws Exception {
        PendingSignal[] result = new PendingSignal[1];
        assertBusy(() -> {
            GetMigrationStatusResponse status = getStatus(sourceIndex);
            assertNotNull("Migration should be found", status.body());
            assertFalse("Migration ended before holding: " + status.body().phase(), status.body().phase().isTerminal());
            List<PendingSignal> waitingFor = status.body().waitingFor();
            assertEquals("Migration should be holding, phase: " + status.body().phase(), 1, waitingFor.size());
            result[0] = waitingFor.get(0);
        }, 60, TimeUnit.SECONDS);
        return result[0];
    }

    boolean isWriteBlocked(String index) {
        return client().admin()
            .cluster()
            .prepareState()
            .get()
            .getState()
            .metadata()
            .index(index)
            .getSettings()
            .getAsBoolean(IndexMetadata.SETTING_BLOCKS_WRITE, false);
    }
}
