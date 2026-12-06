package com.example.vaultpoc;

import java.util.UUID;

/** Accepts a validated lease candidate for handoff to a replacement pool. */
@FunctionalInterface
interface VaultLoginCandidateHandler {
    void accept(VaultDatabaseLogin candidate, UUID rotationId);
}
