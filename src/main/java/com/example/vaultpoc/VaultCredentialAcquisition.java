package com.example.vaultpoc;

import java.time.Clock;
import java.time.Duration;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.TaskScheduler;

final class VaultCredentialAcquisition {
    private static final Logger LOGGER = LoggerFactory.getLogger(VaultCredentialAcquisition.class);
    private static final Duration MINIMUM_INTERVAL = Duration.ofSeconds(1);
    private static final Duration HANDOFF_HEADROOM = Duration.ofSeconds(30);
    private static final Duration LAB_LEASE = Duration.ofMinutes(10);

    private final Supplier<VaultDatabaseLogin> source;
    private final TaskScheduler scheduler;
    private final Clock clock;
    private final Duration interval;
    private final VaultLoginCandidateHandler candidateHandler;

    VaultCredentialAcquisition(Supplier<VaultDatabaseLogin> source, TaskScheduler scheduler, Clock clock,
                               Duration interval, VaultLoginCandidateHandler candidateHandler) {
        if (interval.compareTo(MINIMUM_INTERVAL) < 0
                || interval.compareTo(LAB_LEASE.minus(HANDOFF_HEADROOM)) >= 0) {
            throw new IllegalArgumentException("The Vault refresh interval must be at least 1 second and leave at least 30 seconds of lease headroom");
        }
        this.source = source;
        this.scheduler = scheduler;
        this.clock = clock;
        this.interval = interval;
        this.candidateHandler = candidateHandler;
    }

    VaultDatabaseLogin startupLogin() {
        return acquire();
    }

    void startRefresh() {
        scheduler.scheduleWithFixedDelay(this::refresh, clock.instant().plus(interval), interval);
    }

    private void refresh() {
        try {
            candidateHandler.accept(acquire());
            LOGGER.info("Acquired a fresh Vault database login");
        } catch (RuntimeException exception) {
            LOGGER.warn("Vault database login refresh failed");
        }
    }

    private VaultDatabaseLogin acquire() {
        VaultDatabaseLogin login = source.get();
        if (!login.expiresAt().isAfter(clock.instant().plus(interval).plus(HANDOFF_HEADROOM))) {
            throw new IllegalStateException("Vault database lease has insufficient time for refresh and handoff");
        }
        return login;
    }
}
