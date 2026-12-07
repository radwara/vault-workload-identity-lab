# Verify the Vault workload identity lab

Run these commands from the project root in IntelliJ’s Terminal. They target the `vault-poc` Minikube cluster and its `vault-lab` namespace.

## 1. Check that the lab is running

```sh
kubectl --context vault-poc -n vault-lab get pods
kubectl --context vault-poc -n vault-lab exec deployment/vault -- \
  env VAULT_ADDR=http://127.0.0.1:8200 vault status
```

**Pass:** The PostgreSQL, Spring Boot, and Vault pods are `1/1 Running`. Vault reports `Initialized true` and `Sealed false`.

**Evidence from IntelliJ:** All three pods were ready with zero restarts. This screenshot was taken before the Spring Boot cutover, so it establishes cluster readiness.

![IntelliJ Terminal showing PostgreSQL, Spring Boot, and Vault pods ready](screenshots/vault-lab-pods.png)

## 2. Exercise Spring Boot through Kubernetes

In one terminal tab, start the port forward and leave it running. If you already have this forward open, reuse it.

```sh
kubectl --context vault-poc -n vault-lab port-forward svc/project-app 18080:8080
```

In another tab, create and list a project:

```sh
curl -fsS -H 'Content-Type: application/json' \
  -d '{"name":"Vault verification project"}' \
  http://127.0.0.1:18080/projects

curl -fsS http://127.0.0.1:18080/projects
```

**Pass:** POST returns the created project with its ID. GET returns an array containing that same record. Both requests worked during the deployment verification.

## 3. Prove which database login Spring Boot uses

After calling the API, inspect open database connections:

```sh
kubectl --context vault-poc -n vault-lab exec postgres-0 -- \
  psql -X -U postgres -d vault_poc -c "
    SELECT usename AS database_login, count(*) AS connections
    FROM pg_stat_activity
    WHERE datname = 'vault_poc' AND usename LIKE 'v-%'
    GROUP BY usename;
  "
```

**Pass:** PostgreSQL shows a Vault-generated login. The query displays usernames and connection counts.

**Evidence from IntelliJ:** The query returned one `v-kubernet-project-…` login with 10 open connections. That is one leased login shared by the JDBC connection pool.

![IntelliJ Terminal showing a Vault-issued PostgreSQL login with ten connections](screenshots/spring-boot-vault-login.png)

## 4. Prove a replacement pod gets a fresh login

Keep the username from Step 3, then restart the deployment:

```sh
kubectl --context vault-poc -n vault-lab rollout restart deployment/project-app
kubectl --context vault-poc -n vault-lab rollout status deployment/project-app
```

If the port forward stopped when the old pod exited, start it again using Step 2. Call GET and rerun the PostgreSQL query from Step 3.

```sh
curl -fsS http://127.0.0.1:18080/projects
```

**Observed during the cutover check:** The replacement pod obtained a different Vault-issued login and returned the same project record. The screenshot in Step 3 captures one login and its pool connections. The before-and-after comparison was verified separately in the automated smoke check.

Each startup uses the pod’s Kubernetes token to log in to Vault, requests a username and password from `database/creds/project-app`, and initializes the JDBC pool with that login. The initial lease is 10 minutes, with a 30-minute maximum. Lease renewal extends the same login. This check demonstrates fresh credentials on pod replacement. Live replacement inside an existing pool remains outside this test.

## 5. Verify permissions and revocation

```sh
python3 vault/verify-database.py
```

**Pass:** Vault issues a separate 600-second login. PostgreSQL allows SELECT and INSERT, denies DELETE and CREATE TABLE, and rejects a new connection after synchronous lease revocation. The test rolls back its insert and leaves Spring Boot’s login alone.

**Evidence from IntelliJ:** The script reported all four permission checks and rejected the old login after revocation.

![IntelliJ Terminal showing a ten-minute credential lease, restricted SQL permissions, and rejection after revocation](screenshots/vault-lease-revocation.png)

## Workload identity checks recorded during cutover

Vault accepted the `project-app` service account in `vault-lab` and rejected the `default` service account. A token issued to `project-app` received HTTP 403 when used to request an unrelated database credential path. These checks were recorded in the deployment verification; the screenshots above cover pod readiness, the application’s database session, and the database lease test.

## Phase 2 — Verify rotation without replacing a pod

See the [recorded Phase 2 test output](evidence/phase-2-rotation.md) for the observed timings, request counts, and recovery results.

This lab checks the running app’s JDBC connections. It uses a separate pod in `vault-poc` / `vault-lab` with the existing `project-app` workload identity and no change to the running Deployment. Run from the project root after completing the [Minikube setup](../README.md#5-run-the-containerized-lab-in-minikube).

### 1. Build the verification image

```sh
kubectl --context vault-poc -n vault-lab get pods
mvn clean verify
minikube -p vault-poc image build -t vault-poc-app:phase-2-check .
```

If the in-memory Vault pod restarted, rerun the database and Kubernetes auth configuration scripts in the README before starting. Confirm the PostgreSQL pod is ready.

### 2. Observe two rotations at the default interval

```sh
set -o pipefail
python3 vault/verify-live-rotation.py | tee /tmp/vault-live-rotation.txt
```

The script creates a uniquely named preview pod, forwards its HTTP port to localhost, sends alternating POST and GET requests, and filters PostgreSQL sessions to that pod’s IP. It captures the baseline and two subsequent login generations. Each line shows a timestamp, pod UID, restart count, generation, and cumulative successful GET and POST counts. A generation is recorded when it is the only login with open sessions for the pod both before and after a successful POST and GET. This is the observed drain point. A brief overlap may finish between samples.

The default interval is **120 seconds** and the observed tolerance is **±25 seconds**, to allow for startup, query sampling, candidate validation, and drain in a local cluster. Expect the same pod UID, zero restarts, two new generations, and a final line confirming every test record was retrieved. The script fails if any request fails, posts disappear, or the cadence or pod identity changes. It removes only its own uniquely marked records and temporary pod.

To inspect a running test manually from another shell, use the temporary pod name from `kubectl get pods`:

```sh
kubectl --context vault-poc -n vault-lab get pods
kubectl --context vault-poc -n vault-lab port-forward pod/<test-pod> 18081:8080
# In another terminal:
curl -fsS http://127.0.0.1:18081/readyz
curl -fsS http://127.0.0.1:18081/projects
curl -fsS -H 'Content-Type: application/json' -d '{"name":"Manual rotation check"}' \
  http://127.0.0.1:18081/projects
kubectl --context vault-poc -n vault-lab get pod <test-pod> -o wide
kubectl --context vault-poc -n vault-lab exec postgres-0 -- \
  psql -X -U postgres -d vault_poc -c "
    SELECT usename, count(*) AS connections
    FROM pg_stat_activity
    WHERE datname = 'vault_poc' AND client_addr = '<test-pod-ip>' AND usename LIKE 'v-%'
    GROUP BY usename;
  "
```

Substitute the pod name and IP before running these commands. A manually created record is outside the automated cleanup.

### 3. Verify failure and recovery

```sh
python3 vault/verify-rotation-recovery.py | tee /tmp/vault-rotation-recovery.txt
```

The temporary pod uses a loopback proxy to simulate a bad candidate password and to interrupt only that pod’s requests to Vault. The proxy forwards valid requests while keeping Vault tokens and passwords out of its output. Shared Vault continues running, and its configuration and lease policy stay unchanged.

The test uses a **two-second refresh interval** and larger headroom values so it reaches the readiness and connection cutoffs quickly. Expect these results:

1. A bad candidate increments the handoff failure counter while GET still works on the current login.
2. With Vault requests blocked, the acquisition failure counter increments and the current login continues serving temporarily.
3. The pod reaches `Ready=False` before new database borrows are rejected.
4. The script restores the pod’s access to Vault. The app makes and validates a new pool, the pod serves GET again, and the UID and restart count stay unchanged.

The outage script requires Minikube to pull `python:3.12-alpine` for the isolated proxy. If either script is interrupted, check `kubectl --context vault-poc -n vault-lab get pods` and delete only the leftover pod named `vault-rotation-check-…` or `vault-outage-check-…` from that run. If the healthy run was terminated before cleanup, use the exact test record name printed at startup to remove only those records:

```sh
printf 'Enter the exact printed test record name: '
IFS= read -r marker
printf '%s\n' "$marker" | grep -Eq '^Vault rotation evidence [0-9a-f]{32}$' &&
  kubectl --context vault-poc -n vault-lab exec postgres-0 -- \
    psql -X -U postgres -d vault_poc -v ON_ERROR_STOP=1 \
    -c "DELETE FROM projects WHERE name='$marker';"
```

Do not restart the shared Vault pod for this test.

## Scrape API and JDBC metrics

Build the `vault-poc-app:0.4.0` image before applying the [app manifest](../k8s/app.yaml). Follow the [Minikube build steps](../README.md#5-run-the-containerized-lab-in-minikube). After the rollout completes, forward both ports from the same app pod:

```sh
pod=$(kubectl --context vault-poc -n vault-lab get pods -l app=project-app \
  --field-selector=status.phase=Running -o jsonpath='{.items[0].metadata.name}')
kubectl --context vault-poc -n vault-lab port-forward "pod/$pod" 18080:8080 19090:9090
```

In another shell, call GET and POST /projects on port 18080, then scrape port 19090:

```sh
curl -fsS http://127.0.0.1:19090/actuator/prometheus |
  rg '^(http_server_requests_seconds_(count|bucket)|vaultpoc_jdbc_connections_)'
```

- HTTP counts and latency buckets are scoped to GET and POST /projects. The counts are split by response status, and buckets support calculating latency percentiles.
- The app exports active connections, maximum connections, and pending borrows for the fixed pool roles active and retiring. A missing retiring pool reports zero.
- Kubernetes lets Prometheus scrape pod port 9090 inside the cluster. The application Service still exposes only port 8080. For direct local runs, the metrics listener binds to loopback by default.

## Inspect credential rotation telemetry

Build and deploy the current image with the opt-in profiles `vault,vault-acquisition`. Forward the management port as above. Scrape the rotation metrics:

```sh
curl -fsS http://127.0.0.1:19090/actuator/prometheus | rg '^vaultpoc_rotation_'
```

The output includes attempts, pool activations, failures by stage, drain timeouts, remaining lease seconds, and the last successful activation timestamp in Unix seconds. The last activation timestamp is zero until the first successful handoff. The startup login does not increment the rotation counters.

To follow the structured logs for one app pod:

```sh
kubectl --context vault-poc -n vault-lab logs "pod/$pod" -c app -f |
  jq -c 'select(.event_type == "credential_rotation")'
```

Match attempted, activated or failed, retry scheduled, and drained events by the generated `rotation_id`. Events include a schema version, UTC event time, pod name, outcome, and a failure stage when applicable. The generated ID appears in logs only. Credential values and Vault lease IDs never enter the event schema.

The preview keeps Spring's HTTP client diagnostics at INFO and disables raw Hikari, PostgreSQL driver, and JDK HTTP wire diagnostics so a broader DEBUG setting cannot expose connection details. Rotation failures still appear in the structured application events.

## View the golden-signals dashboard

Use the current lab image and manifest. The app pod label added by the manifest lets Prometheus discover its named metrics port. To include the rotation panels, enable the opt-in profiles during setup. Changing the profiles starts a new rollout, so finish it before starting a same-pod rotation check.

```sh
kubectl --context vault-poc -n vault-lab apply -f k8s/app.yaml
kubectl --context vault-poc -n vault-lab set env deployment/project-app \
  SPRING_PROFILES_ACTIVE=vault,vault-acquisition
kubectl --context vault-poc -n vault-lab rollout status deployment/project-app

kubectl --context vault-poc apply -k k8s/observability
kubectl --context vault-poc -n vault-lab rollout status deployment/prometheus
kubectl --context vault-poc -n vault-lab rollout status deployment/grafana
```

In separate terminal tabs, forward Grafana and the app:

```sh
kubectl --context vault-poc -n vault-lab port-forward svc/grafana 3000:3000
kubectl --context vault-poc -n vault-lab port-forward svc/project-app 18080:8080
```

Open [API health and credential rotation](http://127.0.0.1:3000/d/vault-lab-golden-signals) in your browser. The lab provisions the Prometheus data source and dashboard automatically. Grafana offers anonymous Viewer access through its internal Service and local port forward. Both monitoring pods store their lab data in temporary pod storage.

Generate requests in another tab. A blank name creates an expected 400 without writing a record.

```sh
for i in $(seq 1 12); do
  curl -sS -o /dev/null -w 'GET %{http_code}\n' http://127.0.0.1:18080/projects
  curl -sS -o /dev/null -w 'POST %{http_code}\n' \
    -H 'Content-Type: application/json' -d '{"name":" "}' http://127.0.0.1:18080/projects
  sleep 2
done
```

Expect throughput and 4xx to rise during the run. The 5xx line stays at zero while healthy requests are flowing. The error-rate panel has no value when traffic stops. Prometheus scrapes every five seconds, and the dashboard refreshes every ten. For the rotation row, allow at least one scrape before the handoff and keep the dashboard range wide enough to include the baseline. Prometheus calculates rotation increases per pod series before summing. The anchored range selector uses observed samples without extrapolating between scrapes. A new pod starts at zero. Data from before the first scrape may be missing.

Kafka is optional for this dashboard. The settings and queries are in [k8s/observability](../k8s/observability/).

To check the dashboard queries against sparse samples, counter resets, and idle traffic:

```sh
python3 k8s/observability/tests/verify_queries.py |
  kubectl --context vault-poc -n vault-lab exec -i deployment/prometheus -- promtool test rules /dev/stdin
```
