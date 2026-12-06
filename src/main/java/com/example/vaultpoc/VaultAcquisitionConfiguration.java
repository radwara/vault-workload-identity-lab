package com.example.vaultpoc;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.function.Function;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
@Profile("vault & vault-acquisition")
class VaultAcquisitionConfiguration {
    @Bean
    ThreadPoolTaskScheduler vaultRefreshScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("vault-refresh-");
        return scheduler;
    }

    @Bean
    RotationTelemetry rotationTelemetry(ThreadPoolTaskScheduler vaultRefreshScheduler,
                                        ObjectProvider<RotatingDataSource> dataSource,
                                        @Value("${POD_NAME:${HOSTNAME:local}}") String podName) {
        return new RotationTelemetry(vaultRefreshScheduler.getClock(), podName,
                () -> dataSource.getObject().leaseStatus().leaseRemainingSeconds());
    }

    @Bean
    VaultCredentialAcquisition vaultCredentialAcquisition(
            ThreadPoolTaskScheduler vaultRefreshScheduler,
            ObjectProvider<RotatingDataSource> dataSource,
            RotationTelemetry telemetry,
            @Value("${spring.cloud.vault.uri}") String vaultUri,
            @Value("${spring.cloud.vault.kubernetes.service-account-token-file}") Path tokenFile,
            @Value("${app.vault.refresh-interval:PT2M}") Duration interval,
            @Value("${app.vault.readiness-headroom:PT30S}") Duration readinessHeadroom) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(5));
        requestFactory.setReadTimeout(Duration.ofSeconds(5));
        RestClient client = RestClient.builder().baseUrl(vaultUri).requestFactory(requestFactory).build();
        Clock clock = vaultRefreshScheduler.getClock();
        VaultDatabaseLoginClient source = new VaultDatabaseLoginClient(client, tokenFile, clock);

        return new VaultCredentialAcquisition(source::acquire, vaultRefreshScheduler, clock, interval,
                (candidate, rotationId) -> dataSource.getObject().accept(candidate, rotationId),
                () -> dataSource.getObject().leaseStatus().timeUntilCutoff(), readinessHeadroom, telemetry);
    }

    @Bean
    RotatingDataSource dataSource(DataSourceProperties properties, VaultCredentialAcquisition acquisition,
                                  ThreadPoolTaskScheduler vaultRefreshScheduler, RotationTelemetry telemetry,
                                  @Value("${app.vault.readiness-headroom:PT30S}") Duration readinessHeadroom,
                                  @Value("${app.vault.cutoff-headroom:PT10S}") Duration cutoffHeadroom,
                                  @Value("${app.vault.refresh-interval:PT2M}") Duration refreshInterval) {
        Function<VaultDatabaseLogin, HikariDataSource> poolFactory = login -> {
            HikariDataSource pool = properties.initializeDataSourceBuilder().type(HikariDataSource.class)
                    .username(login.username()).password(login.password()).build();
            pool.setMinimumIdle(0);
            pool.setConnectionTimeout(5_000);
            return pool;
        };
        VaultDatabaseLogin login = acquisition.startupLogin();
        HikariDataSource initial = poolFactory.apply(login);
        try {
            RotatingDataSource.validate(initial);
            RotatingDataSource source = new RotatingDataSource(initial, login, poolFactory, vaultRefreshScheduler,
                    vaultRefreshScheduler.getClock(), Duration.ofSeconds(20), readinessHeadroom, cutoffHeadroom, refreshInterval, telemetry);
            if (!login.expiresAt().isAfter(vaultRefreshScheduler.getClock().instant()
                    .plus(refreshInterval).plus(readinessHeadroom))) {
                throw new IllegalStateException("Startup database lease lacks readiness headroom");
            }
            return source;
        } catch (SQLException | RuntimeException failure) {
            initial.close();
            throw new IllegalStateException("Could not start with a validated Vault database pool");
        }
    }

    @Bean
    ApplicationListener<ApplicationReadyEvent> startVaultRefresh(VaultCredentialAcquisition acquisition) {
        return event -> acquisition.startRefresh();
    }
}
