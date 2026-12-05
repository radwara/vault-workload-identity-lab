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
