package com.example.vaultpoc;

import java.time.Instant;
import java.util.UUID;

/** Allowlisted event for a rotation transition. Contains no credential or lease object. */
record RotationEvent(int schemaVersion, UUID rotationId, Instant occurredAt, String pod,
                     Outcome outcome, RotationTelemetry.Stage failureStage) {
    enum Outcome {
        ATTEMPTED, ACTIVATED, FAILED, RETRY_SCHEDULED, DRAINED, DRAIN_TIMED_OUT, DRAIN_FAILED
    }
}
