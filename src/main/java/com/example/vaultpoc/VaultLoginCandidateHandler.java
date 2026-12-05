package com.example.vaultpoc;

/** Accepts a validated lease candidate for handoff to a replacement pool. */
@FunctionalInterface
interface VaultLoginCandidateHandler {
    void accept(VaultDatabaseLogin candidate);
}
