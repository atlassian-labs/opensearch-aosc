/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc.action.signal;

import com.atlassian.opensearch.aosc.action.base.JacksonClusterManagerRequest;

import org.opensearch.core.common.io.stream.StreamInput;

import java.io.IOException;

/** Transport request to deliver an external signal to a running migration. */
public class SignalMigrationRequest extends JacksonClusterManagerRequest<SignalMigrationRequest, SignalMigrationBody> {

    public SignalMigrationRequest(SignalMigrationBody body) {
        super(body);
    }

    public SignalMigrationRequest(StreamInput in) throws IOException {
        super(in, SignalMigrationBody.class);
    }
}
