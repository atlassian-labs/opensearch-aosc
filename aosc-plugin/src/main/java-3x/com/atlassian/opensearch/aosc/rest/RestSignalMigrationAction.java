/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc.rest;

import com.atlassian.opensearch.aosc.action.signal.SignalMigrationAction;
import com.atlassian.opensearch.aosc.action.signal.SignalMigrationBody;
import com.atlassian.opensearch.aosc.action.signal.SignalMigrationRequest;

import org.opensearch.rest.BaseRestHandler;
import org.opensearch.rest.RestRequest;
import org.opensearch.rest.action.RestToXContentListener;
import org.opensearch.transport.client.node.NodeClient;

import java.util.List;

/**
 * REST handler for {@code POST /_plugins/_aosc/{index}/_signal/{signal}}.
 *
 * <p>Delivers an external signal to the active migration of a source index. Dispatches to {@link SignalMigrationAction}.
 */
public class RestSignalMigrationAction extends BaseRestHandler {

    @Override
    public String getName() {
        return "aosc_signal_migration";
    }

    @Override
    public List<Route> routes() {
        return List.of(new Route(RestRequest.Method.POST, "/_plugins/_aosc/{index}/_signal/{signal}"));
    }

    @Override
    protected RestChannelConsumer prepareRequest(RestRequest request, NodeClient client) {
        String sourceIndex = request.param("index");
        String signal = request.param("signal");
        SignalMigrationRequest signalRequest = new SignalMigrationRequest(new SignalMigrationBody(sourceIndex, signal));
        return channel -> client.execute(SignalMigrationAction.INSTANCE, signalRequest, new RestToXContentListener<>(channel));
    }
}
