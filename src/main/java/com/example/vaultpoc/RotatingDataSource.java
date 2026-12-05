package com.example.vaultpoc;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.scheduling.TaskScheduler;

final class RotatingDataSource extends AbstractDataSource implements VaultLoginCandidateHandler, AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(RotatingDataSource.class);
    private static final Duration LEASE_MARGIN = Duration.ofSeconds(5);

    private final Object state = new Object();
    private final Object rotation = new Object();
    private final Function<VaultDatabaseLogin, HikariDataSource> poolFactory;
    private final TaskScheduler scheduler;
    private final Clock clock;
    private final Duration drainTimeout;

    private Generation active;
    private Generation retiring;
    private boolean closed;

    RotatingDataSource(HikariDataSource initialPool, VaultDatabaseLogin login,
                       Function<VaultDatabaseLogin, HikariDataSource> poolFactory,
                       TaskScheduler scheduler, Clock clock, Duration drainTimeout) {
        this.active = new Generation(initialPool, login.expiresAt());
        this.poolFactory = poolFactory;
        this.scheduler = scheduler;
        this.clock = clock;
        this.drainTimeout = drainTimeout;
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
    public void accept(VaultDatabaseLogin login) {
        synchronized (rotation) {
            synchronized (state) {
                if (closed || retiring != null) {
                    LOGGER.info("Skipped database pool handoff while closed or draining; unused lease will expire");
                    return;
                }
            }
            HikariDataSource candidate = poolFactory.apply(login);
            boolean installed = false;
            try {
                validate(candidate);
                Generation previous;
                synchronized (state) {
                    Instant now = clock.instant();
                    if (!login.expiresAt().isAfter(now.plus(drainTimeout).plus(LEASE_MARGIN))) {
                        throw new IllegalStateException("Candidate database lease has insufficient drain headroom");
                    }
                    previous = active;
                    if (previous.borrowers > 0) {
                        Instant deadline = now.plus(drainTimeout);
                        Instant leaseCutoff = previous.expiresAt.minus(LEASE_MARGIN);
                        previous.deadline = scheduler.schedule(() -> finishDrain(previous, true),
                                deadline.isBefore(leaseCutoff) ? deadline : leaseCutoff);
                    }
                    retiring = previous;
                    active = new Generation(candidate, login.expiresAt());
                    installed = true;
                }
                LOGGER.info("Activated a fresh Vault database connection pool");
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
            generation.borrowers++;
        }

        Connection connection;
        try {
            connection = factory.open(generation.pool);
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

    private void finishDrain(Generation generation, boolean force) {
        int borrowers;
        synchronized (state) {
            if (retiring != generation || generation.closing || (!force && generation.borrowers > 0)) {
                return;
            }
            generation.closing = true;
            borrowers = generation.borrowers;
            if (generation.deadline != null) {
                generation.deadline.cancel(false);
            }
        }
        try {
            if (force && borrowers > 0) {
                LOGGER.warn("Closing retiring database pool with {} outstanding connection borrows", borrowers);
            }
            generation.pool.close();
        } finally {
            synchronized (state) {
                retiring = null;
            }
        }
    }

    private static void validate(HikariDataSource candidate) throws SQLException {
        try (Connection connection = candidate.getConnection(); Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(5);
            statement.execute("SELECT id FROM projects LIMIT 1");
        }
    }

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

        private Generation(HikariDataSource pool, Instant expiresAt) {
            this.pool = pool;
            this.expiresAt = expiresAt;
        }
    }
}
