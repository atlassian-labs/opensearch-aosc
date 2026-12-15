/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc.action.signal;

import org.opensearch.action.ActionType;

/**
 * Action to deliver an external signal to an active AOSC migration.
 */
public class SignalMigrationAction extends ActionType<SignalMigrationResponse> {

    public static final SignalMigrationAction INSTANCE = new SignalMigrationAction();
    public static final String NAME = "cluster:admin/aosc/migration/signal";

    private SignalMigrationAction() {
        super(NAME, SignalMigrationResponse::new);
    }
}
