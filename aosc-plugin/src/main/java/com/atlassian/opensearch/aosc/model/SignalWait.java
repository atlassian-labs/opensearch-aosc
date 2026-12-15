/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 */
package com.atlassian.opensearch.aosc.model;

import com.atlassian.opensearch.aosc.model.phase.CoordinatorPhase;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import lombok.Builder;
import lombok.Value;
import lombok.experimental.Accessors;
import lombok.extern.jackson.Jacksonized;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Declares that a migration must not enter a coordinator phase until a named external signal
 * has been delivered through {@code POST /_plugins/_aosc/{index}/_signal/{signal}}.
 *
 * <p>The wait happens at the end of the preceding phase: the coordinator finishes that phase's
 * work, then holds until every signal declared for the next phase has been received.</p>
 */
@Value
@Jacksonized
@Builder
@Accessors(fluent = true)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SignalWait {

    /** Phases a migration can be held in front of. */
    public static final Set<CoordinatorPhase> SUPPORTED_BEFORE = Collections.unmodifiableSet(
        EnumSet.of(CoordinatorPhase.CUTTING_OVER, CoordinatorPhase.COMPLETING)
    );

    /**
     * Upper bound for {@code timeout_seconds} on a wait before {@link CoordinatorPhase#COMPLETING}.
     * The source index is write-blocked for the whole of that wait, so it must be bounded.
     */
    public static final int MAX_WRITE_BLOCKED_TIMEOUT_SECONDS = 3600;

    /** Signal names appear in URL paths and metadata keys, so the alphabet is restricted. */
    public static final Pattern NAME_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    /** Name of the signal to wait for. Unique within a migration. */
    @JsonProperty("signal")
    String signal;

    /** Name of the {@link CoordinatorPhase} the migration must not enter before the signal arrives. */
    @JsonProperty("before")
    String before;

    /** Fail the migration if the signal has not arrived this long after the wait began. Null means wait indefinitely. */
    @JsonProperty("timeout_seconds")
    Integer timeoutSeconds;

    /** {@link #before} as a phase, or {@code null} if it does not name one. */
    public CoordinatorPhase beforePhase() {
        if (before == null) {
            return null;
        }
        try {
            return CoordinatorPhase.valueOf(before);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
