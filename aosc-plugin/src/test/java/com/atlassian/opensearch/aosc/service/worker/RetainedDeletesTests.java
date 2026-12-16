/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc.service.worker;

import com.atlassian.opensearch.aosc.utils.AoscLogger;

import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.TermQuery;

import org.opensearch.index.translog.Translog;
import org.opensearch.test.OpenSearchTestCase;

import java.io.IOException;
import java.util.concurrent.CancellationException;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class RetainedDeletesTests extends OpenSearchTestCase {
    private final AoscLogger logger = AoscLogger.create(RetainedDeletes.class);
    private final IndexSearcher live = mock(IndexSearcher.class);

    public void testStrictRejectsPrefixInteriorAndTailGaps() throws IOException {
        for (int gap = 0; gap < 3; gap++) {
            Translog.Snapshot snapshot = mock(Translog.Snapshot.class);
            when(snapshot.next()).thenReturn(
                new Translog.NoOp(gap == 0 ? 1 : 0, 1, "first"),
                new Translog.NoOp(gap == 2 ? 1 : 2, 1, "second"),
                null
            );
            try (RetainedDeletes history = new RetainedDeletes(snapshot, 2, false, logger)) {
                IllegalStateException ex = expectThrows(IllegalStateException.class, () -> history.next(live, () -> false));
                assertTrue(ex.getMessage(), ex.getMessage().contains("seq_no " + gap));
                assertFalse(history.complete());
            }
            verify(snapshot).close();
        }
    }

    public void testPartialHistoryStillAppliesAvailableDeletesButReportsTheGap() throws IOException {
        Translog.Snapshot snapshot = mock(Translog.Snapshot.class);
        when(snapshot.next()).thenReturn(new Translog.Delete("gone", 3, 1, 90), null);
        try (RetainedDeletes history = new RetainedDeletes(snapshot, 4, true, logger)) {
            assertEquals(90L, history.next(live, () -> false).version());
            assertNull(history.next(live, () -> false));
            assertFalse(history.complete());
        }
    }

    public void testSkipsRecreatedIdsAndStopsAfterCheckpoint() throws IOException {
        Translog.Snapshot snapshot = mock(Translog.Snapshot.class);
        when(snapshot.next()).thenReturn(new Translog.Delete("live", 0, 1, 8), new Translog.Delete("dead", 1, 1, 9), null);
        when(live.count(any(TermQuery.class))).thenReturn(1, 0);
        try (RetainedDeletes history = new RetainedDeletes(snapshot, 1, false, logger)) {
            assertEquals("dead", history.next(live, () -> false).id());
            assertNull(history.next(live, () -> false));
            assertTrue(history.complete());
            assertNull(history.next(live, () -> false));
        }
    }

    public void testReadFailuresAndCancellationAreNeverTreatedAsGaps() throws IOException {
        Translog.Snapshot snapshot = mock(Translog.Snapshot.class);
        when(snapshot.next()).thenThrow(new IOException("read error"));
        try (RetainedDeletes history = new RetainedDeletes(snapshot, 0, true, logger)) {
            expectThrows(CancellationException.class, () -> history.next(live, () -> true));
            expectThrows(IOException.class, () -> history.next(live, () -> false));
        }
        verify(snapshot).close();
    }
}
