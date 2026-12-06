package com.example.vaultpoc;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

class RotationTelemetryTest {
    @Test
    void countsActivationsAndCorrelatesOnlyAllowlistedLogFields() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        RotationTelemetry telemetry = new RotationTelemetry(Clock.fixed(now, ZoneOffset.UTC), "test-pod", () -> 600);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        telemetry.bindTo(registry);
        Logger logger = (Logger) LoggerFactory.getLogger(RotationTelemetry.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            UUID first = telemetry.attempt();
            telemetry.publishActivation(telemetry.recordActivation(first));
            telemetry.drained(first, RotationEvent.Outcome.DRAINED);
            UUID rejected = telemetry.attempt();
            telemetry.failed(rejected, RotationTelemetry.Stage.HANDOFF, 1, 350);
            UUID second = telemetry.attempt();
            telemetry.publishActivation(telemetry.recordActivation(second));
            telemetry.recordDrainTimeout();
            telemetry.drained(second, RotationEvent.Outcome.DRAIN_TIMED_OUT);

            assertThat(registry.get("vaultpoc.rotation.attempts").functionCounter().count()).isEqualTo(3);
            assertThat(registry.get("vaultpoc.rotation.activations").functionCounter().count()).isEqualTo(2);
            assertThat(registry.get("vaultpoc.rotation.failures").tag("stage", "handoff")
                    .functionCounter().count()).isEqualTo(1);
            assertThat(registry.get("vaultpoc.rotation.drain.timeouts").functionCounter().count()).isEqualTo(1);
            assertThat(registry.get("vaultpoc.rotation.lease.remaining").gauge().value()).isEqualTo(600);
            assertThat(registry.getMeters()).allSatisfy(meter ->
                    assertThat(meter.getId().getTags()).allSatisfy(tag ->
                            assertThat(tag.getKey()).isEqualTo("stage")));

            assertThat(appender.list).filteredOn(event -> event.getKeyValuePairs().stream()
                            .anyMatch(pair -> pair.key.equals("rotation_id") && pair.value.equals(first.toString())))
                    .hasSize(3).allSatisfy(event -> assertThat(event.getKeyValuePairs())
                            .anySatisfy(pair -> {
                                assertThat(pair.key).isEqualTo("pod");
                                assertThat(pair.value).isEqualTo("test-pod");
                            }));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            registry.close();
        }
    }
}
