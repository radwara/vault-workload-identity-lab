package com.example.vaultpoc;

import java.util.function.Supplier;
import java.util.function.ToIntFunction;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;

final class JdbcPoolMetrics implements MeterBinder {
    private final Supplier<DataSource> source;

    JdbcPoolMetrics(Supplier<DataSource> source) {
        this.source = source;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        bindRole(registry, "active", false);
        bindRole(registry, "retiring", true);
    }

    private void bindRole(MeterRegistry registry, String role, boolean retiring) {
        register(registry, "active", "JDBC connections currently borrowed",
                role, retiring, pool -> read(pool, HikariPoolMXBean::getActiveConnections));
        register(registry, "max", "Configured JDBC connection limit",
                role, retiring, pool -> Math.max(0, pool.getMaximumPoolSize()));
        register(registry, "pending", "Threads waiting to borrow a JDBC connection",
                role, retiring, pool -> read(pool, HikariPoolMXBean::getThreadsAwaitingConnection));
    }

    private void register(MeterRegistry registry, String name, String description, String role,
                          boolean retiring, ToIntFunction<HikariDataSource> measurement) {
        Gauge.builder("vaultpoc.jdbc.connections." + name, this, binder -> {
                    HikariDataSource pool = binder.pool(retiring);
                    return pool == null || pool.isClosed() ? 0 : measurement.applyAsInt(pool);
                })
                .description(description)
                .tag("pool_role", role)
                .register(registry);
    }

    private HikariDataSource pool(boolean retiring) {
        DataSource dataSource = source.get();
        if (dataSource instanceof RotatingDataSource rotating) {
            return rotating.poolForMetrics(retiring);
        }
        return !retiring && dataSource instanceof HikariDataSource hikari ? hikari : null;
    }

    private static int read(HikariDataSource pool, ToIntFunction<HikariPoolMXBean> measurement) {
        HikariPoolMXBean bean = pool.getHikariPoolMXBean();
        return bean == null ? 0 : measurement.applyAsInt(bean);
    }
}
