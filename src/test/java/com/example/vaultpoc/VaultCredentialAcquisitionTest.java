package com.example.vaultpoc;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class VaultCredentialAcquisitionTest {
    private static final Instant START = Instant.parse("2026-01-01T12:00:00Z");
    private static final Duration INTERVAL = Duration.ofMinutes(2);
    private static final Duration READINESS = Duration.ofSeconds(30);
    private static final Clock CLOCK = Clock.fixed(START, ZoneOffset.UTC);

    @Test
    void startupAndScheduledRefreshUseSameSource() {
        AtomicInteger acquisitions = new AtomicInteger();
        TaskScheduler scheduler = mock(TaskScheduler.class);
        List<VaultDatabaseLogin> candidates = new ArrayList<>();
        VaultCredentialAcquisition acquisition = new VaultCredentialAcquisition(
                () -> login(acquisitions.incrementAndGet(), Duration.ofMinutes(10)),
                scheduler, CLOCK, INTERVAL, candidates::add, () -> Duration.ofMinutes(5), READINESS);

        assertThat(acquisition.startupLogin().leaseId()).isEqualTo("lease-1");
        assertThat(acquisitions).hasValue(1);
        acquisition.startRefresh();

        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(task.capture(), eq(START.plus(INTERVAL)));
        task.getValue().run();
        task.getValue().run();

        assertThat(candidates).containsExactly(login(2, Duration.ofMinutes(10)), login(3, Duration.ofMinutes(10)));
        assertThat(candidates.getFirst().toString()).doesNotContain("test-only-password", "lease-2");
    }

    @Test
    void slowRefreshDoesNotOverlapTheNextRefresh() throws InterruptedException {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.initialize();

        CountDownLatch firstRefresh = new CountDownLatch(1);
        CountDownLatch finishFirstRefresh = new CountDownLatch(1);
        CountDownLatch nextRefresh = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        Clock clock = scheduler.getClock();
        VaultCredentialAcquisition acquisition = new VaultCredentialAcquisition(() -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
                firstRefresh.countDown();
                try {
                    finishFirstRefresh.await();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            } else {
                nextRefresh.countDown();
            }
            Duration lifetime = Duration.ofMinutes(10);
            return new VaultDatabaseLogin("login", "test-only-password", "lease", lifetime,
                    clock.instant().plus(lifetime));
        }, scheduler, clock, Duration.ofSeconds(1), candidate -> {}, () -> Duration.ofMinutes(5), READINESS);

        try {
            acquisition.startRefresh();
            assertThat(firstRefresh.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(nextRefresh.await(1250, TimeUnit.MILLISECONDS)).isFalse();
            finishFirstRefresh.countDown();
            assertThat(nextRefresh.await(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            finishFirstRefresh.countDown();
            acquisition.close();
            scheduler.shutdown();
        }
    }

    @Test
    void retriesBothFailureTypesAndReturnsToNormalCadenceAfterHandoff() {
        TaskScheduler scheduler = mock(TaskScheduler.class);
        AtomicReference<Instant> now = new AtomicReference<>(START);
        Clock clock = mock(Clock.class);
        org.mockito.Mockito.when(clock.instant()).thenAnswer(ignored -> now.get());
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger validations = new AtomicInteger();
        Supplier<VaultDatabaseLogin> source = () -> {
            if (requests.incrementAndGet() == 2) {
                throw new IllegalStateException("simulated Vault outage");
            }
            return login(requests.get(), Duration.ofMinutes(10));
        };
        VaultCredentialAcquisition acquisition = new VaultCredentialAcquisition(source, scheduler, clock,
                INTERVAL, candidate -> {
                    if (validations.incrementAndGet() == 1) {
                        throw new IllegalStateException("simulated candidate rejection");
                    }
                }, () -> Duration.ofMinutes(5), READINESS);

        acquisition.startupLogin();
        acquisition.startRefresh();
        runScheduled(scheduler, now, START.plusSeconds(120));
        runScheduled(scheduler, now, START.plusSeconds(121));
        runScheduled(scheduler, now, START.plusSeconds(123));
        verify(scheduler).schedule(org.mockito.ArgumentMatchers.any(Runnable.class), eq(START.plusSeconds(243)));
        assertThat(acquisition.statistics().acquisitionFailures()).isEqualTo(1);
        assertThat(acquisition.statistics().handoffFailures()).isEqualTo(1);
        assertThat(acquisition.statistics().successfulHandoffs()).isEqualTo(1);
    }

    private static void runScheduled(TaskScheduler scheduler, AtomicReference<Instant> now, Instant at) {
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(task.capture(), eq(at));
        now.set(at);
        task.getValue().run();
    }

    @Test
    void rejectsInsufficientLeaseHeadroomAndInvalidTiming() {
        TaskScheduler scheduler = mock(TaskScheduler.class);
        for (Duration invalid : List.of(Duration.ZERO, Duration.ofMillis(999), Duration.ofSeconds(570))) {
            assertThatThrownBy(() -> new VaultCredentialAcquisition(
                    () -> login(1, Duration.ofMinutes(10)), scheduler, CLOCK, invalid, candidate -> {}, () -> Duration.ofMinutes(5), READINESS))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        VaultCredentialAcquisition acquisition = new VaultCredentialAcquisition(
                () -> login(1, Duration.ofMinutes(2)), scheduler, CLOCK, INTERVAL, candidate -> {}, () -> Duration.ofMinutes(5), READINESS);
        assertThatThrownBy(acquisition::startupLogin)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("lease");
    }

    @Test
    void rejectsIntervalThatWouldOutlastConfiguredReadiness() {
        TaskScheduler scheduler = mock(TaskScheduler.class);
        assertThatThrownBy(() -> new VaultCredentialAcquisition(
                () -> login(1, Duration.ofMinutes(10)), scheduler, CLOCK, Duration.ofMinutes(9),
                candidate -> {}, () -> Duration.ofMinutes(2), Duration.ofMinutes(2)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private VaultDatabaseLogin login(int generation, Duration lifetime) {
        return new VaultDatabaseLogin("login-" + generation, "test-only-password", "lease-" + generation,
                lifetime, START.plus(lifetime));
    }
}
