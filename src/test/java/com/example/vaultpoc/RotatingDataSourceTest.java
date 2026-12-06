package com.example.vaultpoc;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.TaskScheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RotatingDataSourceTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration DRAIN = Duration.ofSeconds(20);
    private static final Duration READINESS = Duration.ofSeconds(30);
    private static final Duration CUTOFF = Duration.ofSeconds(10);
    private final TaskScheduler scheduler = mock(TaskScheduler.class);

    @Test
    void checkedOutConnectionFinishesOnOldPoolWhileNewBorrowsUseNewPool() throws SQLException {
        HikariDataSource old = pool();
        HikariDataSource next = pool();
        Connection oldConnection = connection();
        Connection freshConnection = connection();
        when(old.getConnection()).thenReturn(oldConnection);
        Connection validation = connection();
        when(next.getConnection()).thenReturn(validation, freshConnection);
        when(oldConnection.getCatalog()).thenReturn("old");
        when(freshConnection.getCatalog()).thenReturn("new");

        try (RotatingDataSource source = rotating(old, next); Connection inFlight = source.getConnection()) {
            source.accept(login(), UUID.randomUUID());
            verify(old, never()).close();
            assertThat(inFlight.getCatalog()).isEqualTo("old");
            try (Connection fresh = source.getConnection()) {
                assertThat(fresh.getCatalog()).isEqualTo("new");
            }
            inFlight.close();
            verify(old).close();
            verify(next, never()).close();
        }
        verify(next).close();
    }

    @Test
    void unsuccessfulAbortDoesNotReleaseAnOpenConnection() throws SQLException {
        HikariDataSource old = pool();
        HikariDataSource next = pool();
        Connection oldConnection = connection();
        Connection validation = connection();
        Executor executor = Runnable::run;
        SQLException failure = new SQLException("abort failed");
        doThrow(failure).when(oldConnection).abort(executor);
        when(old.getConnection()).thenReturn(oldConnection);
        when(next.getConnection()).thenReturn(validation);

        try (RotatingDataSource source = rotating(old, next); Connection inFlight = source.getConnection()) {
            source.accept(login(), UUID.randomUUID());
            assertThatThrownBy(() -> inFlight.abort(executor)).isSameAs(failure);
            verify(old, never()).close();
            inFlight.close();
            verify(old).close();
        }
    }

    @Test
    void borrowedConnectionHasIdentityEqualityAndUnwrapsToItself() throws SQLException {
        HikariDataSource old = pool();
        Connection delegate = connection();
        when(old.getConnection()).thenReturn(delegate);
        try (RotatingDataSource source = rotating(old, pool()); Connection wrapped = source.getConnection()) {
            assertThat(wrapped.equals(wrapped)).isTrue();
            assertThat(wrapped.equals(delegate)).isFalse();
            assertThat(wrapped.hashCode()).isEqualTo(System.identityHashCode(wrapped));
            assertThat(wrapped.isWrapperFor(Connection.class)).isTrue();
            assertThat(wrapped.unwrap(Connection.class)).isSameAs(wrapped);
        }
    }

    @Test
    void invalidCandidateClosesAndLeavesOriginalPoolActive() throws SQLException {
        HikariDataSource old = pool();
        HikariDataSource candidate = pool();
        Connection oldConnection = connection();
        when(oldConnection.getCatalog()).thenReturn("old");
        when(old.getConnection()).thenReturn(oldConnection);
        when(candidate.getConnection()).thenThrow(new SQLException("validation failed"));

        try (RotatingDataSource source = rotating(old, candidate)) {
            assertThatThrownBy(() -> source.accept(login(), UUID.randomUUID())).isInstanceOf(IllegalStateException.class);
            verify(candidate).close();
            verify(old, never()).close();
            try (Connection connection = source.getConnection()) {
                assertThat(connection.getCatalog()).isEqualTo("old");
            }
        }
        verify(old).close();
    }

    @Test
    void drainDeadlineClosesOldPoolAndShutdownClosesActivePool() throws SQLException {
        HikariDataSource old = pool();
        HikariDataSource next = pool();
        Connection heldConnection = connection();
        Connection validation = connection();
        when(old.getConnection()).thenReturn(heldConnection);
        when(next.getConnection()).thenReturn(validation);
        ScheduledFuture<?> deadline = mock(ScheduledFuture.class);
        doReturn(deadline).when(scheduler).schedule(any(Runnable.class), eq(NOW.plus(DRAIN)));

        try (RotatingDataSource source = rotating(old, next); Connection held = source.getConnection()) {
            source.accept(login(), UUID.randomUUID());
            ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
            verify(scheduler).schedule(task.capture(), eq(NOW.plus(DRAIN)));
            verify(old, never()).close();
            task.getValue().run();
            verify(old).close();
            assertThat(source.leaseStatus().drainTimeouts()).isEqualTo(1);
        }
        verify(next).close();
    }

    @Test
    void doesNotCreateAnotherPoolWhileRetiringAndClosesBothOnShutdown() throws SQLException {
        HikariDataSource old = pool();
        HikariDataSource next = pool();
        Connection oldConnection = connection();
        Connection validation = connection();
        when(old.getConnection()).thenReturn(oldConnection);
        when(next.getConnection()).thenReturn(validation);
        AtomicInteger created = new AtomicInteger();

        try (RotatingDataSource source = new RotatingDataSource(old, login(), ignored -> {
            created.incrementAndGet();
            return next;
        }, scheduler, Clock.fixed(NOW, ZoneOffset.UTC), DRAIN, READINESS, CUTOFF, Duration.ofMinutes(2), telemetry())) {
            Connection inFlight = source.getConnection();
            source.accept(login(), UUID.randomUUID());
            assertThatThrownBy(() -> source.accept(login(), UUID.randomUUID())).isInstanceOf(IllegalStateException.class);
            assertThat(created).hasValue(1);
            source.close();
            assertThatThrownBy(source::getConnection).isInstanceOf(SQLException.class);
            inFlight.close();
        }
        verify(old).close();
        verify(next).close();
    }

    @Test
    void readinessDropsBeforeCutoffAndSuccessfulHandoffRestoresTraffic() throws SQLException {
        HikariDataSource old = pool();
        HikariDataSource next = pool();
        Connection oldConnection = connection();
        Connection validation = connection();
        when(old.getConnection()).thenReturn(oldConnection);
        when(next.getConnection()).thenReturn(validation);
        AtomicReference<Instant> now = new AtomicReference<>(NOW);
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(ignored -> now.get());

        try (RotatingDataSource source = new RotatingDataSource(old, login(), ignored -> next, scheduler,
                clock, DRAIN, READINESS, CUTOFF, Duration.ofMinutes(2), telemetry())) {
            now.set(NOW.plusSeconds(570));
            assertThat(source.leaseStatus().ready()).isFalse();
            try (Connection connection = source.getConnection()) {
                assertThat(connection).isNotNull();
            }
            now.set(NOW.plusSeconds(590));
            assertThatThrownBy(source::getConnection).isInstanceOf(SQLException.class)
                    .hasMessageContaining("cutoff");

            VaultDatabaseLogin fresh = new VaultDatabaseLogin("next", "test-password", "fresh-lease",
                    Duration.ofMinutes(10), now.get().plusSeconds(600));
            source.accept(fresh, UUID.randomUUID());
            assertThat(source.leaseStatus().ready()).isTrue();
            try (Connection connection = source.getConnection()) {
                assertThat(connection).isNotNull();
            }
        }
    }

    @Test
    void oldPoolCanCloseWhileActivationLoggingIsBlockedButDrainIsReportedAfterward() throws Exception {
        HikariDataSource old = pool();
        HikariDataSource next = pool();
        Connection oldConnection = connection();
        Connection newConnection = connection();
        when(old.getConnection()).thenReturn(oldConnection);
        when(next.getConnection()).thenReturn(newConnection);
        UUID id = UUID.randomUUID();
        RotationTelemetry telemetry = mock(RotationTelemetry.class);
        CountDownLatch activationStarted = new CountDownLatch(1);
        CountDownLatch allowActivationLog = new CountDownLatch(1);
        doAnswer(invocation -> {
            activationStarted.countDown();
            if (!allowActivationLog.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Activation logging stayed blocked");
            }
            return null;
        }).when(telemetry).publishActivation(any());

        try (var executor = Executors.newSingleThreadExecutor();
             RotatingDataSource source = new RotatingDataSource(old, login(), ignored -> next, scheduler,
                     Clock.fixed(NOW, ZoneOffset.UTC), DRAIN, READINESS, CUTOFF, Duration.ofMinutes(2), telemetry);
             Connection held = source.getConnection()) {
            var rotation = executor.submit(() -> source.accept(login(), id));
            try {
                assertThat(activationStarted.await(3, TimeUnit.SECONDS)).isTrue();
                held.close();
                verify(old).close();
                verify(telemetry, never()).drained(id, RotationEvent.Outcome.DRAINED);
            } finally {
                allowActivationLog.countDown();
            }
            rotation.get(3, TimeUnit.SECONDS);
            verify(telemetry).drained(id, RotationEvent.Outcome.DRAINED);
        }
    }

    private RotationTelemetry telemetry() {
        return new RotationTelemetry(Clock.fixed(NOW, ZoneOffset.UTC), "test-pod", () -> 600);
    }

    private RotatingDataSource rotating(HikariDataSource initial, HikariDataSource candidate) {
        return new RotatingDataSource(initial, login(), ignored -> candidate, scheduler,
                Clock.fixed(NOW, ZoneOffset.UTC), DRAIN, READINESS, CUTOFF, Duration.ofMinutes(2), telemetry());
    }

    private static HikariDataSource pool() {
        return mock(HikariDataSource.class);
    }

    private static Connection connection() throws SQLException {
        Connection connection = mock(Connection.class);
        when(connection.createStatement()).thenReturn(mock(Statement.class));
        return connection;
    }

    private static VaultDatabaseLogin login() {
        return new VaultDatabaseLogin("login", "test-password", "test-lease", Duration.ofMinutes(10),
                NOW.plus(Duration.ofMinutes(10)));
    }
}
