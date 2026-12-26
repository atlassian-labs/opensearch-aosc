/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc.service.worker;

import com.atlassian.opensearch.aosc.compat.TranslogDeleteOp;
import com.atlassian.opensearch.aosc.model.DeletedDoc;
import com.atlassian.opensearch.aosc.model.IndexDoc;
import com.atlassian.opensearch.aosc.service.worker.routing.DeleteOperationRouter;
import com.atlassian.opensearch.aosc.transform.TransformFunction;

import org.opensearch.action.DocWriteRequest;
import org.opensearch.action.delete.DeleteRequest;
import org.opensearch.action.index.IndexRequest;
import org.opensearch.index.VersionType;
import org.opensearch.index.translog.Translog;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Apply the original operation's version to every output, outside the script's mutable context. */
final class TargetWrites {
    private final String target;
    private final TransformFunction transform;
    final boolean preserveVersions;

    TargetWrites(String target, TransformFunction transform, boolean preserveVersions) {
        this.target = Objects.requireNonNull(target, "targetIndex");
        this.transform = Objects.requireNonNull(transform, "transform");
        this.preserveVersions = preserveVersions;
    }

    /** Without a delete transform the router only knows the original identity. */
    static TransformFunction requireStableIdentity(TransformFunction transform) {
        return input -> {
            List<IndexDoc> outputs = transform.apply(input);
            for (IndexDoc output : outputs) {
                if (!input.id().equals(output.id()) || !Objects.equals(input.routing(), output.routing())) {
                    throw new IllegalStateException("external_gte requires apply_to_deletes=true when rewriting IDs or routing");
                }
            }
            return outputs;
        };
    }

    List<DocWriteRequest<?>> index(IndexDoc input, long version) {
        List<IndexDoc> outputs = transform.apply(input);
        List<DocWriteRequest<?>> requests = new ArrayList<>(outputs.size());
        for (IndexDoc out : outputs) {
            IndexRequest request = new IndexRequest(target).id(out.id()).source(out.source()).routing(out.routing());
            applyVersion(request, version);
            requests.add(request);
        }
        return requests;
    }

    List<DocWriteRequest<?>> delete(Translog.Delete delete, DeleteOperationRouter router) {
        List<DocWriteRequest<?>> requests = new ArrayList<>();
        for (DeletedDoc candidate : router.route(new TranslogDeleteOp(delete))) {
            for (DeletedDoc out : transform.applyDelete(candidate)) {
                DeleteRequest request = new DeleteRequest(target, out.id()).routing(out.routing());
                applyVersion(request, delete.version());
                requests.add(request);
            }
        }
        return requests;
    }

    private void applyVersion(DocWriteRequest<?> request, long version) {
        if (preserveVersions) {
            if (!VersionType.EXTERNAL_GTE.validateVersionForWrites(version)) {
                throw new IllegalStateException("Invalid source _version for external_gte: " + version);
            }
            request.version(version);
            request.versionType(VersionType.EXTERNAL_GTE);
        }
    }
}
