package com.example.vaultpoc;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;

import com.zaxxer.hikari.HikariDataSource;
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
        scheduler.setThreadNamePrefix("vault-refresh-");
        return scheduler;
    }

    @Bean
    VaultCredentialAcquisition vaultCredentialAcquisition(
            ThreadPoolTaskScheduler vaultRefreshScheduler,
            Optional<VaultLoginCandidateHandler> candidateHandler,
            @Value("${spring.cloud.vault.uri}") String vaultUri,
            @Value("${spring.cloud.vault.kubernetes.service-account-token-file}") Path tokenFile,
            @Value("${app.vault.refresh-interval:PT2M}") Duration interval) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(5));
        requestFactory.setReadTimeout(Duration.ofSeconds(5));
        RestClient client = RestClient.builder().baseUrl(vaultUri).requestFactory(requestFactory).build();
        Clock clock = vaultRefreshScheduler.getClock();
        VaultDatabaseLoginClient source = new VaultDatabaseLoginClient(client, tokenFile, clock);

        VaultLoginCandidateHandler handler = candidateHandler.orElse(candidate -> {
            // Until the pool handoff is installed, Vault expires unclaimed leases.
        });
        return new VaultCredentialAcquisition(source::acquire, vaultRefreshScheduler, clock, interval, handler);
    }

    @Bean
    HikariDataSource dataSource(DataSourceProperties properties, VaultCredentialAcquisition acquisition) {
        VaultDatabaseLogin login = acquisition.startupLogin();
        return properties.initializeDataSourceBuilder().type(HikariDataSource.class)
                .username(login.username()).password(login.password()).build();
    }

    @Bean
    ApplicationListener<ApplicationReadyEvent> startVaultRefresh(VaultCredentialAcquisition acquisition) {
        return event -> acquisition.startRefresh();
    }
}
