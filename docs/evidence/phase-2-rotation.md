# Phase 2 verification evidence

The verification image was built from the merged application at `008828f`. The scripts ran against temporary pods in Minikube. The timestamps below are UTC, as printed by the verifier.

## Healthy rotation

Command: `python3 vault/verify-live-rotation.py`

The runtime used the two-minute rotation interval and the configured ±25-second observation tolerance. The first measured gap starts at the baseline sampled after pod readiness, while the scheduler starts when the app becomes ready. The test observed three distinct login generations, each the only login with open connections around successful API traffic. The pod UID stayed the same, its restart count stayed zero, and all 112 writes were retrieved.

```text
2026-12-05T19:11:09+00:00 | pod UID 84824cc2-21f6-4a44-9e71-a07ca2c8e05e | restarts 0 | generation 1 | only this login has open connections | GET 2 / POST 2
2026-12-05T19:13:01+00:00 | pod UID 84824cc2-21f6-4a44-9e71-a07ca2c8e05e | restarts 0 | generation 2, previous generation 111.8s ago | only this login has open connections | GET 55 / POST 55
2026-12-05T19:15:01+00:00 | pod UID 84824cc2-21f6-4a44-9e71-a07ca2c8e05e | restarts 0 | generation 3, previous generation 120.2s ago | only this login has open connections | GET 112 / POST 112
PASS: two same-pod handoffs, all 112 writes retrieved.
```

## Failure and recovery

Command: `python3 vault/verify-rotation-recovery.py`

The isolated proxy changed only the temporary pod’s Vault requests. The script used the accelerated two-second interval and advanced readiness and cutoff headrooms. It did not restart or reconfigure shared Vault.

```text
Temporary pod: vault-outage-check-65e6d726
A bad candidate was rejected; the current pool still served requests.
Vault unavailable; existing login still served requests.
Readiness dropped before the connection cutoff; new database borrows then failed.
Vault restored; same pod recovered readiness and served requests without restarting.
```

## Additional checks

- `mvn clean verify` passed all 12 application tests.
- Mocked port-forward shutdown timeouts exercised both verifier cleanup paths. Pod deletion still ran, and the healthy verifier also attempted the marker-scoped row cleanup.
- The output excludes passwords, Vault tokens, Kubernetes tokens, and lease IDs.
