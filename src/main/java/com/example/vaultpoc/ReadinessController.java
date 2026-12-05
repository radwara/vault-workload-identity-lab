package com.example.vaultpoc;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ReadinessController {
    private final JdbcClient jdbc;
    private final ObjectProvider<RotatingDataSource> rotating;
    private final ObjectProvider<VaultCredentialAcquisition> acquisition;

    ReadinessController(JdbcClient jdbc, ObjectProvider<RotatingDataSource> rotating,
                        ObjectProvider<VaultCredentialAcquisition> acquisition) {
        this.jdbc = jdbc;
        this.rotating = rotating;
        this.acquisition = acquisition;
    }

    @GetMapping("/readyz")
    ResponseEntity<Status> readiness() {
        RotatingDataSource source = rotating.getIfAvailable();
        RotatingDataSource.LeaseStatus lease = source == null ? null : source.leaseStatus();
        boolean accessible = (lease == null || lease.ready()) && databaseAccessible();
        if (source != null) {
            lease = source.leaseStatus();
        }
        boolean ready = accessible && (lease == null || lease.ready());
        return ResponseEntity.status(ready ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(new Status(ready, lease == null ? null : lease.leaseRemainingSeconds(),
                        lease == null ? null : lease.drainTimeouts(),
                        lease == null ? null : acquisition.getObject().statistics()));
    }

    private boolean databaseAccessible() {
        try {
            jdbc.sql("SELECT id FROM projects LIMIT 1").query(Long.class).optional();
            return true;
        } catch (DataAccessException failure) {
            return false;
        }
    }

    record Status(boolean ready, Long leaseRemainingSeconds, Long drainTimeouts,
                  VaultCredentialAcquisition.Statistics refresh) {}
}
