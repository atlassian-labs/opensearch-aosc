/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc.service.worker;

import com.atlassian.opensearch.aosc.utils.AoscLogger;

import org.apache.lucene.index.Term;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.TermQuery;

import org.opensearch.index.mapper.IdFieldMapper;
import org.opensearch.index.mapper.Uid;
import org.opensearch.index.translog.Translog;

import java.io.Closeable;
import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * Streams pre-checkpoint deletes without retaining a map of IDs. Lucene history and
 * index.gc_deletes have independent lifetimes. A hole could hide a still-protected
 * delete, even if all live documents are present.
 */
final class RetainedDeletes implements Closeable {
    private final Translog.Snapshot snapshot;
    private final long checkpoint;
    private final boolean allowIncomplete;
    private final AoscLogger logger;
    private long expected;
    private boolean incomplete;
    private boolean exhausted;

    RetainedDeletes(Translog.Snapshot snapshot, long checkpoint, boolean allowIncomplete, AoscLogger logger) {
        this.snapshot = snapshot;
        this.checkpoint = checkpoint;
        this.allowIncomplete = allowIncomplete;
        this.logger = logger;
    }

    Translog.Delete next(IndexSearcher liveDocs, BooleanSupplier cancelled) throws IOException {
        while (!exhausted) {
            if (cancelled.getAsBoolean()) throw new CancellationException("Backfill cancelled");
            Translog.Operation op = snapshot.next();
            long seqNo = op == null ? checkpoint + 1 : op.seqNo();
            if (seqNo != expected) {
                if (!allowIncomplete || seqNo < expected) {
                    throw new IllegalStateException(
                        "Incomplete source history at seq_no "
                            + expected
                            + " through checkpoint "
                            + checkpoint
                            + ": cannot preserve pre-checkpoint delete versions"
                    );
                }
                if (!incomplete) {
                    logger.warn("Incomplete source history at seq_no [{}], missing deletes cannot be protected", expected);
                    incomplete = true;
                }
            }
            if (op == null) {
                exhausted = true;
                break;
            }
            expected = seqNo + 1;
            if (op instanceof Translog.Delete) {
                Translog.Delete delete = (Translog.Delete) op;
                // A later recreate (even at the same version) wins. Check the exact live reader
                // used by backfill. Operations beyond the cutoff also run in ordered replay.
                Term id = new Term(IdFieldMapper.NAME, Uid.encodeId(delete.id()));
                if (liveDocs.count(new TermQuery(id)) == 0) return delete;
            }
        }
        return null;
    }

    boolean complete() {
        return exhausted && !incomplete;
    }

    @Override
    public void close() throws IOException {
        snapshot.close();
    }
}
