# Vault workload identity POC

[Implementation notes and diagrams](docs/implementation-notes.md) cover what we built, what we verified, and the planned Vault cutover.

The first milestone is a Spring Boot API backed by PostgreSQL 15. The local database administrator creates the schema, and the app logs in separately with read and insert permissions.

## 1. Start PostgreSQL

After installing `postgresql@15` with Homebrew:

```sh
export PATH="$(brew --prefix postgresql@15)/bin:$PATH"
brew services start postgresql@15
pg_isready
```

## 2. Create the lab database and app login

Run these once against a fresh local PostgreSQL instance. If `vault_poc` and the gitignored `.env` already exist, skip to Step 3.

```sh
export DB_PASSWORD="$(openssl rand -hex 24)"
createdb vault_poc
psql -X --single-transaction --set ON_ERROR_STOP=1 --dbname vault_poc --file db/setup.sql
(umask 077; set -C; printf 'export DB_PASSWORD=%s\n' "$DB_PASSWORD" > .env)
```

## 3. Build and run the app

Use Java 21 or newer and Maven. The app listens on localhost and reads the database password from your shell environment.

```sh
. ./.env
mvn verify
java -jar target/vault-poc-0.1.0-SNAPSHOT.jar
```

This Mac has a JDK and Maven bundled with IntelliJ IDEA. If `java` or `mvn` is unavailable in your shell, set these paths first:

```sh
idea_contents='/Applications/IntelliJ IDEA.app/Contents'
export JAVA_HOME="$idea_contents/jbr/Contents/Home"
export PATH="$JAVA_HOME/bin:$idea_contents/plugins/maven-plugin/lib/maven3/bin:$PATH"
```

## 4. Verify the first milestone

From another terminal:

```sh
curl -fsS -H 'Content-Type: application/json' \
  -d '{"name":"Demo project"}' http://127.0.0.1:8080/projects
curl -fsS http://127.0.0.1:8080/projects
```

Restart the app with the same environment and call GET again. The demo project should still be present. A POST with a blank name should return HTTP 400.

The next lab moves the app and a disposable database into Minikube. Then a local HashiCorp Vault instance will verify the pod's Kubernetes service account and issue leased PostgreSQL credentials.

## 5. Run the containerized lab in Minikube

Build the JAR with `mvn verify` before building the image. Minikube builds it locally so the cluster can use it without a registry.

```sh
minikube -p vault-poc image build -t vault-poc-app:0.2.0 .
kubectl --context vault-poc create namespace vault-lab
```

Create the two lab secrets and the schema ConfigMap once. PostgreSQL initializes the schema and app login when its volume is first created.

```sh
lab() { kubectl --context vault-poc -n vault-lab "$@"; }
printf 'POSTGRES_PASSWORD=%s\n' "$(openssl rand -hex 24)" | lab create secret generic postgres-admin --from-env-file=/dev/stdin
printf 'DB_PASSWORD=%s\n' "$(openssl rand -hex 24)" | lab create secret generic project-db --from-env-file=/dev/stdin
lab create configmap postgres-init --from-file=01-projects.sql=db/setup.sql
lab apply -f k8s/postgres.yaml
lab rollout status statefulset/postgres

printf 'root-token=%s\n' "$(openssl rand -hex 32)" | lab create secret generic vault-dev-bootstrap --from-env-file=/dev/stdin
lab apply -f k8s/vault.yaml
lab rollout status deployment/vault
bash vault/configure-database.sh
bash vault/configure-kubernetes-auth.sh

lab apply -f k8s/app.yaml
lab rollout status deployment/project-app
lab get pods,services,pvc
lab port-forward svc/project-app 18080:8080
```

From another terminal, call `curl -fsS http://127.0.0.1:18080/projects`. In IntelliJ Services, select the `vault-lab` namespace to see the pods and their logs.

The Kubernetes deployment uses the Spring `vault` profile and requests a temporary database login at pod startup. If the dev Vault pod restarts, rerun both Vault configuration scripts before restarting the application deployment. The local run in Step 3 still takes its credentials from the local environment.

### Phase 2 credential acquisition preview

The `vault-acquisition` Spring profile is opt-in alongside `vault` while [the pool handoff](https://github.com/radwara/vault-workload-identity-lab/issues/2) is pending. With both profiles enabled, the same Vault client obtains the startup login and new candidate leases on a fixed delay. Set `APP_VAULT_REFRESH_INTERVAL` (default `PT2M`) to change the delay, from one second to less than nine minutes and thirty seconds for this lab. The client rereads the projected Kubernetes token for each acquisition. The schedule waits until each acquisition finishes before starting the next delay.

The scheduler offers valid leases to a typed pool-handoff handler. With no handler installed, the preview keeps its original startup pool and lets unused candidate leases expire under Vault's existing 10-minute TTL. The preview cannot keep opening database connections after the startup lease expires. Use the ordinary `vault` profile for the deployed lab until pool handoff is implemented. The local profile continues to use its existing database environment variables.
