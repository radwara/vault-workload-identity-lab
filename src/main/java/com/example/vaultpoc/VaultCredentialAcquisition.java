package com.example.vaultpoc;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.TaskScheduler;

final class VaultCredentialAcquisition implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(VaultCredentialAcquisition.class);
    private static final Duration MINIMUM_INTERVAL = Duration.ofSeconds(1);
    private static final Duration HANDOFF_HEADROOM = Duration.ofSeconds(30);
    private static final Duration LAB_LEASE = Duration.ofMinutes(10);
    private static final long MAX_RETRY_SECONDS = 15;

    private final Supplier<VaultDatabaseLogin> source;
    private final TaskScheduler scheduler;
    private final Clock clock;
    private final Duration interval;
    private final Duration minimumActiveLifetime;
    private final VaultLoginCandidateHandler candidateHandler;
    private final Supplier<Duration> timeUntilCutoff;
    private final LongAdder attempts = new LongAdder();
    private final LongAdder acquisitionFailures = new LongAdder();
    private final LongAdder handoffFailures = new LongAdder();
    private final LongAdder successes = new LongAdder();

    private ScheduledFuture<?> pending;
    private boolean started;
    private boolean closed;
    private long nextRetrySeconds = 1;

    VaultCredentialAcquisition(Supplier<VaultDatabaseLogin> source, TaskScheduler scheduler, Clock clock,
                               Duration interval, VaultLoginCandidateHandler candidateHandler,
                               Supplier<Duration> timeUntilCutoff, Duration readinessHeadroom) {
        Duration headroom = readinessHeadroom.compareTo(HANDOFF_HEADROOM) > 0
                ? readinessHeadroom : HANDOFF_HEADROOM;
        if (interval.compareTo(MINIMUM_INTERVAL) < 0
                || interval.compareTo(LAB_LEASE.minus(headroom)) >= 0) {
            throw new IllegalArgumentException("The Vault refresh interval must be at least 1 second and fit before readiness headroom begins");
        }
        this.minimumActiveLifetime = interval.plus(headroom);
        this.source = source;
        this.scheduler = scheduler;
        this.clock = clock;
        this.interval = interval;
        this.candidateHandler = candidateHandler;
        this.timeUntilCutoff = timeUntilCutoff;
    }

    VaultDatabaseLogin startupLogin() {
        return acquire();
    }

    synchronized void startRefresh() {
        if (!started && !closed) {
            started = true;
            schedule(interval);
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (pending != null) {
            pending.cancel(false);
        }
    }

    Statistics statistics() {
        return new Statistics(attempts.sum(), acquisitionFailures.sum(), handoffFailures.sum(), successes.sum());
    }

    private synchronized void schedule(Duration delay) {
        if (!closed) {
            try {
                pending = scheduler.schedule(this::refresh, clock.instant().plus(delay));
            } catch (TaskRejectedException rejected) {
                LOGGER.warn("Vault rotation scheduler stopped accepting refreshes");
            }
        }
    }

    private void refresh() {
        attempts.increment();
        VaultDatabaseLogin login;
        try {
            login = acquire();
        } catch (RuntimeException failure) {
            acquisitionFailures.increment();
            retry("credential acquisition");
            return;
        }

        try {
            candidateHandler.accept(login);
        } catch (RuntimeException failure) {
            handoffFailures.increment();
            retry("pool handoff");
            return;
        }
        successes.increment();
        nextRetrySeconds = 1;
        schedule(interval);
    }

    private void retry(String category) {
        Duration remaining = timeUntilCutoff.get();
        long delay = nextRetrySeconds;
        if (remaining.isPositive()) {
            delay = Math.min(delay, Math.max(1, remaining.toSeconds()));
        }
        nextRetrySeconds = Math.min(MAX_RETRY_SECONDS, nextRetrySeconds * 2);
        LOGGER.warn("Vault rotation failed during {}; retrying in {}s; connection cutoff in {}s",
                category, delay, Math.max(0, remaining.toSeconds()));
        schedule(Duration.ofSeconds(delay));
    }

    private VaultDatabaseLogin acquire() {
        VaultDatabaseLogin login = source.get();
        if (!login.expiresAt().isAfter(clock.instant().plus(minimumActiveLifetime))) {
            throw new IllegalStateException("Vault database lease has insufficient time for refresh and handoff");
        }
        return login;
    }

    record Statistics(long attempts, long acquisitionFailures, long handoffFailures, long successfulHandoffs) {}
}
