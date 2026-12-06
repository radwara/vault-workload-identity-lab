package com.example.vaultpoc;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@AutoConfigureObservability
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0", "spring.datasource.password=synthetic-never-exported"
})
class PrometheusEndpointTest {
    private static final String LIST = "SELECT id, name FROM projects ORDER BY id";
    private static final String INSERT = "INSERT INTO projects (name) VALUES (:name) RETURNING id, name";

    @LocalServerPort
    private int applicationPort;

    @LocalManagementPort
    private int managementPort;

    @MockitoBean
    private JdbcClient jdbc;

    @Test
    @SuppressWarnings("unchecked")
    void exposesProjectStatusCountsAndLatencyBucketsWithoutHealthTrafficOrSecrets() throws Exception {
        ProjectController.Project project = new ProjectController.Project(1, "Synthetic project");
        JdbcClient.StatementSpec list = mock(JdbcClient.StatementSpec.class);
        JdbcClient.MappedQuerySpec<ProjectController.Project> result = mock(JdbcClient.MappedQuerySpec.class);
        JdbcClient.StatementSpec insert = mock(JdbcClient.StatementSpec.class);
        when(jdbc.sql(LIST)).thenReturn(list);
        when(jdbc.sql(INSERT)).thenReturn(insert);
        when(list.<ProjectController.Project>query(any(RowMapper.class))).thenReturn(result);
        when(insert.param("name", "Synthetic project")).thenReturn(insert);
        when(insert.<ProjectController.Project>query(any(RowMapper.class))).thenReturn(result);
        when(result.list()).thenReturn(List.of(project));
        when(result.single()).thenReturn(project);

        try (HttpClient client = HttpClient.newHttpClient()) {
            assertThat(request(client, applicationPort, "/projects", null).statusCode()).isEqualTo(200);
            assertThat(request(client, applicationPort, "/projects", "{\"name\":\"Synthetic project\"}").statusCode())
                    .isEqualTo(201);
            assertThat(request(client, applicationPort, "/projects", "{\"name\":\" \"}").statusCode())
                    .isEqualTo(400);
            doThrow(new IllegalStateException("Controlled project request failure")).when(jdbc).sql(LIST);
            assertThat(request(client, applicationPort, "/projects", null).statusCode()).isEqualTo(500);
            assertThat(request(client, applicationPort, "/not-a-project-route", null).statusCode()).isEqualTo(404);

            HttpResponse<String> scrape = request(client, managementPort, "/actuator/prometheus", null);
            assertThat(scrape.statusCode()).isEqualTo(200);
            String output = scrape.body();
            assertMetric(output, "http_server_requests_seconds_count", "GET", "200");
            assertMetric(output, "http_server_requests_seconds_count", "POST", "201");
            assertMetric(output, "http_server_requests_seconds_count", "POST", "400");
            assertMetric(output, "http_server_requests_seconds_count", "GET", "500");
            assertMetric(output, "http_server_requests_seconds_bucket", "GET", "200");
            assertThat(output).doesNotContain("synthetic-never-exported", "not-a-project-route",
                    "uri=\"/actuator/prometheus\"", "uri=\"/readyz\"");
        }
    }

    private static void assertMetric(String output, String name, String method, String status) {
        assertThat(output.lines()).anyMatch(line -> line.startsWith(name + "{")
                && line.contains("uri=\"/projects\"") && line.contains("method=\"" + method + "\"")
                && line.contains("status=\"" + status + "\""));
    }

    private static HttpResponse<String> request(HttpClient client, int port, String path, String json) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (json != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
