package com.example.vaultpoc;

import java.time.Duration;
import java.time.Instant;

record VaultDatabaseLogin(String username, String password, String leaseId, Duration lifetime, Instant expiresAt) {
    @Override
    public String toString() {
        return "VaultDatabaseLogin[redacted]";
    }
}
