package com.example.vaultpoc;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.TaskScheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JdbcPoolMetricsTest {
    @Test
    void gaugesFollowActiveAndRetiringRolesAcrossHandoff() throws SQLException {
        HikariDataSource original = pool(2, 10, 1);
        HikariDataSource replacement = pool(1, 10, 0);
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        Duration ttl = Duration.ofMinutes(10);
        VaultDatabaseLogin login = new VaultDatabaseLogin("synthetic-user", "secret-marker",
                "synthetic-lease", ttl, now.plus(ttl));

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (RotatingDataSource source = new RotatingDataSource(original, login, candidate -> replacement,
                mock(TaskScheduler.class), Clock.fixed(now, ZoneOffset.UTC), Duration.ofSeconds(20),
                Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofMinutes(2),
                new RotationTelemetry(Clock.fixed(now, ZoneOffset.UTC), "test-pod", () -> 600));
             Connection held = source.getConnection()) {
            new JdbcPoolMetrics(() -> source).bindTo(registry);
            assertThat(measure(registry, "active", "active")).isEqualTo(2);
            assertThat(measure(registry, "pending", "active")).isEqualTo(1);
            assertThat(measure(registry, "max", "active")).isEqualTo(10);
            assertThat(measure(registry, "active", "retiring")).isZero();

            source.accept(login, UUID.randomUUID());
            assertThat(measure(registry, "active", "active")).isEqualTo(1);
            assertThat(measure(registry, "active", "retiring")).isEqualTo(2);
            assertThat(measure(registry, "max", "retiring")).isEqualTo(10);
            held.close();
            assertThat(measure(registry, "active", "retiring")).isZero();
            assertThat(registry.getMeters()).hasSize(6);
            assertThat(registry.getMeters()).allSatisfy(meter ->
                    assertThat(meter.getId().getTags()).allSatisfy(tag ->
                            assertThat(tag.getValue()).isIn("active", "retiring")));
        } finally {
            registry.close();
        }
    }

    @Test
    void ordinaryHikariPoolHasOnlyActiveValues() throws SQLException {
        HikariDataSource pool = pool(3, 10, 2);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try {
            new JdbcPoolMetrics(() -> pool).bindTo(registry);
            assertThat(measure(registry, "active", "active")).isEqualTo(3);
            assertThat(measure(registry, "pending", "active")).isEqualTo(2);
            assertThat(measure(registry, "max", "retiring")).isZero();
        } finally {
            registry.close();
        }
    }

    @Test
    void realHikariPoolReportsABorrowerWaitingUntilTheHeldConnectionReturns() throws Exception {
        DataSource delegate = mock(DataSource.class);
        Connection physical = mock(Connection.class);
        when(physical.isValid(anyInt())).thenReturn(true);
        when(physical.getAutoCommit()).thenReturn(true);
        when(delegate.getConnection()).thenReturn(physical);

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (var executor = Executors.newSingleThreadExecutor();
             HikariDataSource pool = new HikariDataSource()) {
            pool.setDataSource(delegate);
            pool.setMaximumPoolSize(1);
            pool.setMinimumIdle(0);
            pool.setConnectionTimeout(5_000);
            new JdbcPoolMetrics(() -> pool).bindTo(registry);

            try (Connection held = pool.getConnection()) {
                var borrower = executor.submit(() -> {
                    try (Connection connection = pool.getConnection()) {
                        return !connection.isClosed();
                    }
                });
                await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
                    assertThat(measure(registry, "active", "active")).isEqualTo(1);
                    assertThat(measure(registry, "max", "active")).isEqualTo(1);
                    assertThat(measure(registry, "pending", "active")).isEqualTo(1);
                });
                held.close();
                assertThat(borrower.get(3, TimeUnit.SECONDS)).isTrue();
                assertThat(measure(registry, "pending", "active")).isZero();
            }
        } finally {
            registry.close();
        }
    }

    private double measure(SimpleMeterRegistry registry, String measurement, String role) {
        return registry.get("vaultpoc.jdbc.connections." + measurement)
                .tag("pool_role", role).gauge().value();
    }

    private HikariDataSource pool(int active, int max, int pending) throws SQLException {
        HikariPoolMXBean metrics = mock(HikariPoolMXBean.class);
        when(metrics.getActiveConnections()).thenReturn(active);
        when(metrics.getThreadsAwaitingConnection()).thenReturn(pending);
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        HikariDataSource pool = mock(HikariDataSource.class);
        when(pool.getHikariPoolMXBean()).thenReturn(metrics);
        when(pool.getMaximumPoolSize()).thenReturn(max);
        when(pool.getConnection()).thenReturn(connection);
        return pool;
    }
}
