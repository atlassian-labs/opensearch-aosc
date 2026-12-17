/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc.action.signal;

import com.atlassian.opensearch.aosc.service.coordinator.AoscCoordinatorService;
import com.atlassian.opensearch.aosc.utils.AsyncUtils;

import org.opensearch.action.support.ActionFilters;
import org.opensearch.action.support.clustermanager.TransportClusterManagerNodeAction;
import org.opensearch.cluster.ClusterState;
import org.opensearch.cluster.block.ClusterBlockException;
import org.opensearch.cluster.block.ClusterBlockLevel;
import org.opensearch.cluster.metadata.IndexNameExpressionResolver;
import org.opensearch.cluster.service.ClusterService;
import org.opensearch.common.inject.Inject;
import org.opensearch.core.action.ActionListener;
import org.opensearch.core.common.io.stream.StreamInput;
import org.opensearch.threadpool.ThreadPool;
import org.opensearch.transport.TransportService;

import java.io.IOException;
import java.util.Objects;

/**
 * Transport handler for {@link SignalMigrationAction}.
 *
 * <p>Extends {@link TransportClusterManagerNodeAction} so that the request is automatically
 * forwarded to the active cluster manager node, where the coordinator records the signal in
 * cluster state and releases the migration if it was holding on it.
 *
 * <p>The response is sent once the receipt is durable. Releasing the hold is asynchronous —
 * poll {@code _status} to observe the migration move to its next phase.
 */
public class TransportSignalMigrationAction extends TransportClusterManagerNodeAction<SignalMigrationRequest, SignalMigrationResponse> {

    private final AoscCoordinatorService coordinatorService;

    @Inject
    public TransportSignalMigrationAction(
        TransportService transportService,
        ClusterService clusterService,
        ThreadPool threadPool,
        ActionFilters actionFilters,
        IndexNameExpressionResolver indexNameExpressionResolver,
        AoscCoordinatorService coordinatorService
    ) {
        super(
            SignalMigrationAction.NAME,
            transportService,
            clusterService,
            threadPool,
            actionFilters,
            SignalMigrationRequest::new,
            indexNameExpressionResolver
        );
        this.coordinatorService = Objects.requireNonNull(coordinatorService, "coordinatorService");
    }

    @Override
    protected String executor() {
        return ThreadPool.Names.SAME;
    }

    @Override
    protected SignalMigrationResponse read(StreamInput in) throws IOException {
        return new SignalMigrationResponse(in);
    }

    @Override
    protected void clusterManagerOperation(
        SignalMigrationRequest request,
        ClusterState state,
        ActionListener<SignalMigrationResponse> listener
    ) {
        AsyncUtils.bridgeToListener(coordinatorService.signalMigration(request.body().sourceIndex(), request.body().signal()), listener);
    }

    @Override
    protected ClusterBlockException checkBlock(SignalMigrationRequest request, ClusterState state) {
        return state.blocks().globalBlockedException(ClusterBlockLevel.METADATA_WRITE);
    }
}
