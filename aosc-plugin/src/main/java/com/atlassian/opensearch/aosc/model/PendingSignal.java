/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import lombok.Builder;
import lombok.Value;
import lombok.experimental.Accessors;
import lombok.extern.jackson.Jacksonized;

/**
 * An external signal an active migration is currently waiting for.
 * Reported in the {@code waiting_for} field of the status response.
 */
@Value
@Jacksonized
@Builder
@Accessors(fluent = true)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class PendingSignal {

    /** Name of the signal that has not arrived yet. */
    @JsonProperty("signal")
    String signal;

    /** Coordinator phase the migration will not enter until the signal arrives. */
    @JsonProperty("before")
    String before;

    /** Epoch millis at which the coordinator started waiting. */
    @JsonProperty("waiting_since_millis")
    Long waitingSinceMillis;

    /** Epoch millis at which the wait times out and the migration fails. Absent when the wait is unbounded. */
    @JsonProperty("deadline_millis")
    Long deadlineMillis;
}
