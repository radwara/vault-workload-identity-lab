package com.example.vaultpoc;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.TaskScheduler;

import static org.assertj.core.api.Assertions.assertThat;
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
                Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofMinutes(2));
             Connection held = source.getConnection()) {
            new JdbcPoolMetrics(() -> source).bindTo(registry);
            assertThat(measure(registry, "active", "active")).isEqualTo(2);
            assertThat(measure(registry, "pending", "active")).isEqualTo(1);
            assertThat(measure(registry, "max", "active")).isEqualTo(10);
            assertThat(measure(registry, "active", "retiring")).isZero();

            source.accept(login);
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
