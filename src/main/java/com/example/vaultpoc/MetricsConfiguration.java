package com.example.vaultpoc;

import javax.sql.DataSource;

import io.micrometer.core.instrument.config.MeterFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class MetricsConfiguration {
    @Bean
    JdbcPoolMetrics jdbcPoolMetrics(ObjectProvider<DataSource> source) {
        return new JdbcPoolMetrics(source::getIfAvailable);
    }

    @Bean
    MeterFilter projectRequestMetrics() {
        return MeterFilter.deny(id -> "http.server.requests".equals(id.getName())
                && (!"/projects".equals(id.getTag("uri"))
                || !("GET".equals(id.getTag("method")) || "POST".equals(id.getTag("method")))));
    }
}
