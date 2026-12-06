package com.example.vaultpoc;

import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;

final class RotationTelemetry implements MeterBinder {
    private static final Logger LOGGER = LoggerFactory.getLogger(RotationTelemetry.class);
    private static final String PREFIX = "vaultpoc.rotation.";
    private final Clock clock;
    private final String pod;
    private final LongSupplier leaseRemaining;
    private final LongAdder attempts = new LongAdder();
    private final LongAdder activations = new LongAdder();
    private final LongAdder acquisitionFailures = new LongAdder();
    private final LongAdder handoffFailures = new LongAdder();
    private final LongAdder drainTimeouts = new LongAdder();
    private final LongAdder drainFailures = new LongAdder();
    private final AtomicLong lastActivation = new AtomicLong();

    RotationTelemetry(Clock clock, String pod, LongSupplier leaseRemaining) {
        this.clock = clock;
        this.pod = pod;
        this.leaseRemaining = leaseRemaining;
    }

    UUID attempt() {
        UUID id = UUID.randomUUID();
        attempts.increment();
        event(id, RotationEvent.Outcome.ATTEMPTED, null).log("Vault rotation attempted");
        return id;
    }

    RotationEvent recordActivation(UUID id) {
        Instant now = clock.instant();
        activations.increment();
        lastActivation.set(now.getEpochSecond());
        return new RotationEvent(1, id, now, pod, RotationEvent.Outcome.ACTIVATED, null);
    }

    void publishActivation(RotationEvent activation) {
        log(activation).log("Activated a fresh Vault database connection pool");
    }

    void failed(UUID id, Stage stage, long delay, long timeUntilCutoff) {
        failures(stage).increment();
        event(id, RotationEvent.Outcome.FAILED, stage).log("Vault rotation failed");
        event(id, RotationEvent.Outcome.RETRY_SCHEDULED, stage)
                .addKeyValue("retry_delay_seconds", delay)
                .addKeyValue("connection_cutoff_seconds", timeUntilCutoff)
                .log("Vault rotation retry scheduled");
    }

    void recordDrainTimeout() {
        drainTimeouts.increment();
    }

    void drained(UUID id, RotationEvent.Outcome outcome) {
        if (outcome == RotationEvent.Outcome.DRAIN_FAILED) {
            drainFailures.increment();
            event(id, outcome, Stage.DRAIN).log("Retiring database pool cleanup failed");
        } else {
            event(id, outcome, null).log("Retiring database pool closed");
        }
    }

    VaultCredentialAcquisition.Statistics statistics() {
        return new VaultCredentialAcquisition.Statistics(attempts.sum(), acquisitionFailures.sum(),
                handoffFailures.sum(), activations.sum());
    }

    long drainTimeouts() {
        return drainTimeouts.sum();
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        counter(registry, "attempts", attempts);
        counter(registry, "activations", activations);
        counter(registry, "drain.timeouts", drainTimeouts);
        for (Stage stage : Stage.values()) {
            FunctionCounter.builder(PREFIX + "failures", failures(stage), LongAdder::doubleValue)
                    .tag("stage", stage.name().toLowerCase(Locale.ROOT))
                    .register(registry);
        }
        Gauge.builder(PREFIX + "lease.remaining", this, telemetry -> telemetry.leaseRemaining.getAsLong())
                .baseUnit("seconds").register(registry);
        Gauge.builder(PREFIX + "last.activation.timestamp", lastActivation, AtomicLong::doubleValue)
                .baseUnit("seconds").register(registry);
    }

    private static void counter(MeterRegistry registry, String name, LongAdder value) {
        FunctionCounter.builder(PREFIX + name, value, LongAdder::doubleValue).register(registry);
    }

    private LongAdder failures(Stage stage) {
        return switch (stage) {
            case ACQUISITION -> acquisitionFailures;
            case HANDOFF -> handoffFailures;
            case DRAIN -> drainFailures;
        };
    }

    private LoggingEventBuilder event(UUID id, RotationEvent.Outcome outcome, Stage stage) {
        return log(new RotationEvent(1, id, clock.instant(), pod, outcome, stage));
    }

    private static LoggingEventBuilder log(RotationEvent event) {
        LoggingEventBuilder builder = event.failureStage() != null
                || event.outcome() == RotationEvent.Outcome.DRAIN_TIMED_OUT ? LOGGER.atWarn() : LOGGER.atInfo();
        builder.addKeyValue("event_type", "credential_rotation")
                .addKeyValue("schema_version", event.schemaVersion())
                .addKeyValue("rotation_id", event.rotationId().toString())
                .addKeyValue("occurred_at", event.occurredAt().toString())
                .addKeyValue("pod", event.pod())
                .addKeyValue("outcome", event.outcome().name().toLowerCase(Locale.ROOT));
        if (event.failureStage() != null) {
            builder.addKeyValue("failure_stage", event.failureStage().name().toLowerCase(Locale.ROOT));
        }
        return builder;
    }

    enum Stage {
        ACQUISITION, HANDOFF, DRAIN
    }
}
