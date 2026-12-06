package com.example.vaultpoc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class VaultDatabaseLoginClientTest {
    @Test
    void credentialsReachTheWireButRestClientDebugLogsUseRedactedRepresentations(@TempDir Path temp)
            throws Exception {
        Path token = Files.writeString(temp.resolve("token"), "synthetic-kubernetes-jwt");
        RestClient.Builder builder = RestClient.builder().baseUrl("http://vault.invalid");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://vault.invalid/v1/auth/kubernetes/login"))
                .andExpect(jsonPath("$.jwt").value("synthetic-kubernetes-jwt"))
                .andRespond(withSuccess("""
                        {"auth":{"client_token":"synthetic-vault-token"}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://vault.invalid/v1/database/creds/project-app"))
                .andExpect(header("X-Vault-Token", "synthetic-vault-token"))
                .andRespond(withSuccess("""
                        {"lease_id":"synthetic-lease-id", "lease_duration":600,
                         "data":{"username":"synthetic-username","password":"synthetic-password"}}
                        """, MediaType.APPLICATION_JSON));

        Logger logger = (Logger) LoggerFactory.getLogger("org.springframework.web.client.DefaultRestClient");
        Level previous = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        try {
            VaultDatabaseLogin login = new VaultDatabaseLoginClient(builder.build(), token, Clock.systemUTC()).acquire();
            assertThat(login.username()).isEqualTo("synthetic-username");
            assertThat(login.password()).isEqualTo("synthetic-password");
            server.verify();
            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                    .anySatisfy(message -> assertThat(message).contains("KubernetesLogin[redacted]"))
                    .allSatisfy(message -> assertThat(message).doesNotContain("synthetic-kubernetes-jwt",
                            "synthetic-vault-token", "synthetic-username", "synthetic-password", "synthetic-lease-id"));
        } finally {
            logger.setLevel(previous);
            logger.detachAppender(appender);
            appender.stop();
        }
    }
}
