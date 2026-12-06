package com.example.vaultpoc;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.scheduling.TaskScheduler;

final class RotatingDataSource extends AbstractDataSource implements VaultLoginCandidateHandler, AutoCloseable {

    private final Object state = new Object();
    private final Object rotation = new Object();
    private final Function<VaultDatabaseLogin, HikariDataSource> poolFactory;
    private final TaskScheduler scheduler;
    private final Clock clock;
    private final Duration drainTimeout;
    private final Duration readinessHeadroom;
    private final Duration cutoffHeadroom;
    private final Duration minimumActiveLifetime;
    private final RotationTelemetry telemetry;

    private Generation active;
    private Generation retiring;
    private boolean closed;

    RotatingDataSource(HikariDataSource initialPool, VaultDatabaseLogin login,
                       Function<VaultDatabaseLogin, HikariDataSource> poolFactory,
                       TaskScheduler scheduler, Clock clock, Duration drainTimeout,
                       Duration readinessHeadroom, Duration cutoffHeadroom, Duration refreshInterval,
                       RotationTelemetry telemetry) {
        if (cutoffHeadroom.isNegative() || cutoffHeadroom.isZero()
                || readinessHeadroom.minus(cutoffHeadroom).compareTo(Duration.ofSeconds(4)) < 0) {
            throw new IllegalArgumentException("Readiness must lead a positive connection cutoff by at least four seconds");
        }
        this.active = new Generation(initialPool, login.expiresAt());
        this.poolFactory = poolFactory;
        this.scheduler = scheduler;
        this.clock = clock;
        this.drainTimeout = drainTimeout;
        this.readinessHeadroom = readinessHeadroom;
        this.cutoffHeadroom = cutoffHeadroom;
        this.minimumActiveLifetime = refreshInterval.plus(readinessHeadroom);
        this.telemetry = telemetry;
    }

    @Override
    public Connection getConnection() throws SQLException {
        return borrow(HikariDataSource::getConnection);
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return borrow(pool -> pool.getConnection(username, password));
    }

    @Override
    public void accept(VaultDatabaseLogin login, UUID rotationId) {
        synchronized (rotation) {
            synchronized (state) {
                if (closed || retiring != null) {
                    throw new IllegalStateException("Database pool is closed or still draining");
                }
            }
            HikariDataSource candidate = poolFactory.apply(login);
            boolean installed = false;
            try {
                validate(candidate);
                Generation previous;
                RotationEvent activation;
                synchronized (state) {
                    Instant now = clock.instant();
                    if (!login.expiresAt().isAfter(now.plus(minimumActiveLifetime))) {
                        throw new IllegalStateException("Candidate database lease cannot remain ready through the next rotation");
                    }
                    previous = active;
                    if (previous.borrowers > 0) {
                        Instant deadline = now.plus(drainTimeout);
                        Instant leaseCutoff = previous.expiresAt.minus(cutoffHeadroom);
                        previous.deadline = scheduler.schedule(() -> finishDrain(previous, true),
                                deadline.isBefore(leaseCutoff) ? deadline : leaseCutoff);
                    }
                    previous.retirementId = rotationId;
                    retiring = previous;
                    active = new Generation(candidate, login.expiresAt());
                    installed = true;
                    activation = telemetry.recordActivation(rotationId);
                }
                publishActivation(previous, activation);
                finishDrain(previous, false);
            } catch (SQLException exception) {
                throw new IllegalStateException("Candidate database pool could not query projects");
            } finally {
                if (!installed) {
                    candidate.close();
                }
            }
        }
    }

    @Override
    public void close() {
        synchronized (rotation) {
            Generation current;
            Generation previous;
            synchronized (state) {
                if (closed) {
                    return;
                }
                closed = true;
                current = active;
                previous = retiring;
            }
            try {
                current.pool.close();
            } finally {
                if (previous != null) {
                    finishDrain(previous, true);
                }
            }
        }
    }

    private Connection borrow(ConnectionFactory factory) throws SQLException {
        Generation generation;
        synchronized (state) {
            if (closed) {
                throw new SQLException("Database data source is closed");
            }
            generation = active;
            requireBeforeCutoff(generation);
            generation.borrowers++;
        }

        Connection connection;
        try {
            connection = factory.open(generation.pool);
            try {
                requireBeforeCutoff(generation);
            } catch (SQLException expired) {
                try {
                    connection.close();
                } catch (SQLException closeFailure) {
                    expired.addSuppressed(closeFailure);
                }
                throw expired;
            }
        } catch (SQLException | RuntimeException exception) {
            release(generation);
            throw exception;
        }
        AtomicBoolean released = new AtomicBoolean();
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class}, (proxy, method, arguments) -> {
                    String name = method.getName();
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (name) {
                            case "equals" -> proxy == arguments[0];
                            case "hashCode" -> System.identityHashCode(proxy);
                            default -> "Pooled JDBC connection";
                        };
                    }
                    if ((name.equals("unwrap") || name.equals("isWrapperFor"))
                            && ((Class<?>) arguments[0]).isInstance(proxy)) {
                        return name.equals("unwrap") ? proxy : true;
                    }

                    boolean endsBorrow = name.equals("close") || name.equals("abort");
                    boolean finished = false;
                    try {
                        Object result = method.invoke(connection, arguments);
                        finished = endsBorrow;
                        return result;
                    } catch (InvocationTargetException exception) {
                        finished = endsBorrow && delegateIsClosed(connection);
                        throw exception.getCause();
                    } finally {
                        if (finished && released.compareAndSet(false, true)) {
                            release(generation);
                        }
                    }
                });
    }

    private void requireBeforeCutoff(Generation generation) throws SQLException {
        if (!clock.instant().isBefore(generation.expiresAt.minus(cutoffHeadroom))) {
            throw new SQLException("Database lease reached the connection cutoff");
        }
    }

    private static boolean delegateIsClosed(Connection connection) {
        try {
            return connection.isClosed();
        } catch (SQLException | RuntimeException ignored) {
            // Keep the borrow until a confirmed close or the drain deadline.
            return false;
        }
    }

    private void release(Generation generation) {
        synchronized (state) {
            generation.borrowers--;
        }
        finishDrain(generation, false);
    }

    HikariDataSource poolForMetrics(boolean retiringPool) {
        synchronized (state) {
            Generation generation = retiringPool ? retiring : active;
            return closed || generation == null ? null : generation.pool;
        }
    }

    LeaseStatus leaseStatus() {
        synchronized (state) {
            Instant now = clock.instant();
            Duration remaining = Duration.between(now, active.expiresAt);
            return new LeaseStatus(!closed && remaining.compareTo(readinessHeadroom) > 0,
                    Math.max(0, remaining.toSeconds()), remaining.minus(cutoffHeadroom), telemetry.drainTimeouts());
        }
    }

    private void publishActivation(Generation previous, RotationEvent activation) {
        try {
            telemetry.publishActivation(activation);
        } finally {
            RotationEvent.Outcome earlyDrain;
            synchronized (state) {
                previous.activationPublished = true;
                earlyDrain = previous.earlyDrain;
            }
            if (earlyDrain != null) {
                telemetry.drained(previous.retirementId, earlyDrain);
            }
        }
    }

    private void finishDrain(Generation generation, boolean force) {
        boolean report;
        RotationEvent.Outcome outcome;
        synchronized (state) {
            if (retiring != generation || generation.closing || (!force && generation.borrowers > 0)) {
                return;
            }
            generation.closing = true;
            report = !closed;
            boolean timedOut = report && force && generation.borrowers > 0;
            outcome = timedOut ? RotationEvent.Outcome.DRAIN_TIMED_OUT : RotationEvent.Outcome.DRAINED;
            if (timedOut) {
                telemetry.recordDrainTimeout();
            }
            if (generation.deadline != null) {
                generation.deadline.cancel(false);
            }
        }
        try {
            generation.pool.close();
        } catch (RuntimeException failure) {
            outcome = RotationEvent.Outcome.DRAIN_FAILED;
        }
        boolean publish;
        synchronized (state) {
            retiring = null;
            publish = report && generation.activationPublished;
            if (report && !publish) {
                generation.earlyDrain = outcome;
            }
        }
        if (publish) {
            telemetry.drained(generation.retirementId, outcome);
        }
    }

    static void validate(HikariDataSource candidate) throws SQLException {
        try (Connection connection = candidate.getConnection(); Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(5);
            statement.execute("SELECT id FROM projects LIMIT 1");
        }
    }

    record LeaseStatus(boolean ready, long leaseRemainingSeconds, Duration timeUntilCutoff, long drainTimeouts) {}

    @FunctionalInterface
    private interface ConnectionFactory {
        Connection open(HikariDataSource pool) throws SQLException;
    }

    private static final class Generation {
        private final HikariDataSource pool;
        private final Instant expiresAt;
        private int borrowers;
        private boolean closing;
        private ScheduledFuture<?> deadline;
        private UUID retirementId;
        private boolean activationPublished;
        private RotationEvent.Outcome earlyDrain;

        private Generation(HikariDataSource pool, Instant expiresAt) {
            this.pool = pool;
            this.expiresAt = expiresAt;
        }
    }
}
