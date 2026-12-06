package com.example.vaultpoc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

final class VaultDatabaseLoginClient {
    private final RestClient client;
    private final Path tokenFile;
    private final Clock clock;

    VaultDatabaseLoginClient(RestClient client, Path tokenFile, Clock clock) {
        this.client = client;
        this.tokenFile = tokenFile;
        this.clock = clock;
    }

    VaultDatabaseLogin acquire() {
        try {
            Authentication authentication = client.post()
                    .uri("/v1/auth/kubernetes/login")
                    .body(new KubernetesLogin("project-app", Files.readString(tokenFile).strip()))
                    .retrieve().body(Authentication.class);
            if (authentication == null || authentication.auth() == null || blank(authentication.auth().token())) {
                throw new IllegalStateException("Vault did not return a Kubernetes session token");
            }

            Instant leaseRequestedAt = clock.instant();
            Lease lease = client.get()
                    .uri("/v1/database/creds/project-app")
                    .header("X-Vault-Token", authentication.auth().token())
                    .retrieve().body(Lease.class);
            if (lease == null || lease.data() == null || blank(lease.data().username())
                    || blank(lease.data().password()) || blank(lease.id()) || lease.seconds() <= 0) {
                throw new IllegalStateException("Vault did not return a usable database lease");
            }

            Duration lifetime = Duration.ofSeconds(lease.seconds());
            return new VaultDatabaseLogin(lease.data().username(), lease.data().password(), lease.id(),
                    lifetime, leaseRequestedAt.plus(lifetime));
        } catch (RestClientException | IOException exception) {
            throw new IllegalStateException("Could not acquire PostgreSQL credentials from Vault");
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private record KubernetesLogin(String role, String jwt) {
        @Override
        public String toString() {
            return "KubernetesLogin[redacted]";
        }
    }

    private record Authentication(Session auth) {}

    private record Session(@JsonProperty("client_token") String token) {
        @Override
        public String toString() {
            return "Session[redacted]";
        }
    }

    private record Lease(@JsonProperty("lease_id") String id, @JsonProperty("lease_duration") long seconds,
                         Credentials data) {
        @Override
        public String toString() {
            return "Lease[redacted]";
        }
    }

    private record Credentials(String username, String password) {
        @Override
        public String toString() {
            return "Credentials[redacted]";
        }
    }
}
