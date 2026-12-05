# Vault workload identity lab

The goal is to show how a Spring Boot workload proves its identity and obtains a temporary PostgreSQL login with only the permissions it needs. The app creates and lists fictional projects so we can verify database access through a real request.

> **The lab in four moves:** Build the app → put it in Kubernetes → swap the shared key for a temporary one → prove the old key stops working.

## System architecture

The running lab fits on one Mac. Colima provides the Docker engine for Minikube’s node container. Kubernetes runs Spring Boot, Vault, and PostgreSQL inside that node.

```mermaid
flowchart TB
    subgraph mac["Developer Mac"]
        Client["Postman, curl, or IntelliJ"]
        Forward["kubectl port-forward<br/>localhost:18080"]
        Client -->|"HTTP GET or POST /projects"| Forward

        subgraph colima["Colima · Docker engine"]
            subgraph cluster["Minikube · vault-poc"]
                API["Kubernetes API<br/>Service accounts and TokenReview"]
                subgraph lab["Namespace · vault-lab"]
                    AppSvc["Service · project-app:8080"]
                    App["Spring Boot pod<br/>Service account: project-app"]
                    VaultSvc["Service · vault:8200"]
                    Vault["HashiCorp Vault pod<br/>Kubernetes auth + database secrets engine"]
                    DbSvc["Service · postgres:5432"]
                    DB["PostgreSQL StatefulSet<br/>vault_poc database"]
                    PVC[("PersistentVolumeClaim<br/>Project records")]

                    AppSvc --> App
                    VaultSvc --> Vault
                    DbSvc --> DB
                    DB --> PVC

                    App -->|"2. Log in and request database credentials"| VaultSvc
                    Vault -->|"4. Create or revoke a temporary PostgreSQL login"| DbSvc
                    Vault -.->|"5. Return username, password, and lease"| App
                    App -->|"6. Read and insert project records over JDBC"| DbSvc
                end
                API -.->|"1. Issue the short-lived service account token"| App
                Vault -->|"3. Validate the pod token via TokenReview"| API
            end
        end
        Forward -->|"Target the Service; tunnel to its pod"| AppSvc
    end
```

Steps 1–5 get the app a database login when the pod starts. Step 6 uses that login through the connection pool as API requests arrive. PostgreSQL stores the records on its persistent volume. Vault’s configuration lives in memory in this lab and resets if the Vault pod restarts.

## 1. Build and verify the app locally

**Implemented and verified.**

1. Build the Java 21 Spring Boot app with Maven. It exposes `POST /projects` and `GET /projects`.
2. Start PostgreSQL 15 with Homebrew and create the `vault_poc` database.
3. Run the [database setup SQL](../db/setup.sql) as the database administrator. It creates the table and grants the `project_app` login permission to read and insert rows and use the ID sequence.
4. Start the app using the database password from the gitignored local `.env` file. The [README](../README.md#3-build-and-run-the-app) has the commands.

We verified that a project survives an app restart, a blank name returns HTTP 400, and the app login lacks permission to delete rows or create schema objects.

## 2. Move the app and database into Minikube

**Implemented and verified.**

1. Start Colima and create the `vault-poc` Minikube profile with the Docker driver. Use the `vault-poc` kubectl context to target this local cluster.
2. Build the custom Spring Boot image `vault-poc-app:0.1.0` from the [Dockerfile](../Dockerfile) inside Minikube.
3. Create the `vault-lab` namespace. Create separate Secrets for the database administrator and application passwords. Load the setup SQL into the `postgres-init` ConfigMap.
4. Apply the [PostgreSQL manifest](../k8s/postgres.yaml). The `postgres:15` image runs in a StatefulSet with a persistent volume. The SQL runs on first initialization and creates the restricted login.
5. Apply the [application manifest](../k8s/app.yaml). The Deployment uses the `project-app` service account. Kubernetes injects the static password through `secretKeyRef`, and the app connects through the internal `postgres` Service.
6. Port-forward the `project-app` Service and test both endpoints. We verified that both pods were ready, the PostgreSQL volume was bound, and POST and GET worked through the Service.

The Minikube database is separate from the Homebrew instance. Find both lab pods under **Services → vault-poc → vault-lab → Workloads → Pod** in IntelliJ. See the [deployment commands](../README.md#5-run-the-containerized-lab-in-minikube).

### The initial setup — one reusable key

**Remember:** Kubernetes stores the password. PostgreSQL checks it.

```mermaid
flowchart LR
    Admin["Kubernetes Secret<br/>postgres-admin / POSTGRES_PASSWORD"]
    AppSecret["Kubernetes Secret<br/>project-db / DB_PASSWORD"]
    Init["PostgreSQL initialization"]
    App["Spring Boot pod"]
    DB["PostgreSQL<br/>vault_poc database"]
    Admin -->|Sets admin login| Init
    AppSecret -->|Sets project_app login| Init
    Init --> DB
    AppSecret -->|Injects DB_PASSWORD at startup| App
    App -->|Connects as project_app| DB
```

The app password is generated during setup and stays valid until it is changed in PostgreSQL. Changing the Secret alone also leaves existing pod environment variables untouched.

## 3. Switch the app to Vault-issued database credentials

**Vault deployed and Spring Boot cut over.** The [Vault manifest](../k8s/vault.yaml) runs HashiCorp Vault 2.2.2 in in-memory dev mode. The internal Service is reachable at `http://vault:8200`. Vault loses its configuration when the pod restarts. The database secrets engine and Kubernetes authentication are configured. Spring Boot now starts with a Vault-issued login. The remaining lifecycle check is to observe what happens to an already-open app connection when its lease is revoked.

| Step | Implement | Verify |
|---|---|---|
| 1. Deploy Vault | Run a single Vault instance for this lab inside Minikube. Use a dedicated Vault service account with permission to call Kubernetes TokenReview. Keep Vault administrative access separate from the app. | Vault is healthy and reachable inside the cluster. |
| 2. Configure the database engine | Give Vault a dedicated PostgreSQL login that can create and revoke temporary logins. Configure the database role to grant read and insert access to project records. | An issued login can list and insert projects. Delete and schema creation are denied. |
| 3. Configure Kubernetes authentication | Bind the Vault auth role to the `project-app` service account in `vault-lab` and the audience of its projected token. Grant read access to `database/creds/project-app`. | The intended identity can request credentials. A different service account fails to authenticate, and the intended identity is denied access to an unrelated Vault path. |
| 4. Cut over Spring Boot | Configure Spring Cloud Vault to use the projected token and fetch the database username and password at startup. Remove the app’s static `project-db` reference from the Vault-backed deployment. | A fresh pod can create and list projects through a Vault-issued database login. Verify the login identity without displaying the password. |
| 5. Test revocation and recovery | Revoke an issued credential. Observe new connections and already-open pooled sessions separately. Restart the app pod to obtain a new login. | A fresh connection using the revoked login fails. A replacement pod obtains a new login and can read records written before the cutover. |

### Step 2 in detail — Configure and test the database secrets engine

**Implemented and verified.** Run these commands from the project root to configure the engine and repeat the checks:

```sh
bash vault/configure-database.sh
python3 vault/verify-database.py
```

Vault uses the dedicated `vault_issuer` login to create temporary logins with membership in `project_access`. The default lease is 10 minutes and the maximum is 30 minutes. The check confirmed that read and insert work, delete and schema creation are denied, and a new connection fails after synchronous revocation removes the login. The insert is rolled back. Existing pooled sessions are part of the later cutover check.

Re-run the configuration script if the in-memory Vault pod restarts. It generates a new password for `vault_issuer` and configures Vault with it.

1. **Create a dedicated PostgreSQL login for Vault.** Give it the permissions required to create and revoke temporary logins and grant them the application’s limited database access. Use this login only for Vault’s connection to PostgreSQL.
2. **Enable the database secrets engine.** Configure the PostgreSQL plugin to connect to `postgres:5432/vault_poc` with Vault’s dedicated login. Verify that Vault can connect.
3. **Define the `project-app` database role.** Give issued logins a short lease. Grant `SELECT` and `INSERT` on the `projects` table and `USAGE` on the ID sequence. Configure how Vault revokes the logins.
4. **Request and test a temporary login.** Read `database/creds/project-app` as a lab operator. Confirm that the issued login can list and insert project records and that PostgreSQL denies deletes and schema creation. Keep the password out of test output.
5. **Revoke the lease and test again.** Confirm that a new PostgreSQL connection using the revoked login fails. Record what happens to an already-open session separately.

Once these checks pass, configure the Vault auth role for the pod’s `project-app` Kubernetes service account. Then switch Spring Boot to Vault-issued credentials. The cutover removed the Spring Boot Deployment’s reference to the static `project-db` Secret. PostgreSQL still references it for its original initialization script.

### The badge-and-key story

> **Show your badge → borrow a key → open the drawer → return the key.**

Think of Vault as the person who hands out temporary keys. Your app needs to open a PostgreSQL drawer where it keeps project records.

1. **Show a badge.** Kubernetes gives the app a badge that says, “I’m `project-app`.” Vault checks that badge with Kubernetes.
2. **Get a key.** Vault asks PostgreSQL to make a temporary username and password. The app uses them to read and add project records.
3. **Give the key an expiry.** When the lease expires, Vault can revoke the login. The app can show its badge again if it needs to log in to Vault and request a fresh key.

```mermaid
flowchart LR
    K["Kubernetes<br/>Badge issuer"]
    A["Spring Boot app<br/>Needs its project drawer"]
    V["Vault<br/>Checks badges and issues keys"]
    D["PostgreSQL<br/>Project drawer"]

    K -->|1. Gives app a badge| A
    A -->|2. Shows badge| V
    V -->|3. Checks badge| K
    V -->|4. Asks for a temporary login| D
    V -->|5. Hands app its temporary key| A
    A -->|6. Reads and adds projects| D
    V -.->|7. Revokes login when lease ends| D
```

**Before the cutover**, the app got the same key from the `project-db` Kubernetes Secret at every startup. **Now**, a pod uses its badge to obtain a temporary key.

### What the story means in the lab

| Remember this | In the lab |
|---|---|
| **Badge** | Kubernetes service account token. It answers “Who are you?” |
| **Permission slip** | Scoped Vault token. It answers “What can you request from Vault?” |
| **Key** | PostgreSQL username and password. They open the database connection. |
| **Timer** | Vault lease. It tracks how long the issued login is valid. |

**Try telling it back:** Who issues the badge? Who checks it? What opens PostgreSQL? The answers are Kubernetes, Vault, and the temporary database login.

### Why companies use Vault

Before the cutover, every app replica used the same `project_app` password from the `project-db` Kubernetes Secret. If someone gets that password and can reach PostgreSQL, it can be used until the database password is changed or the login is disabled. With Vault, the app can get a temporary login using its Kubernetes identity.

| Advantage | Why it matters |
|---|---|
| **Short-lived credentials** | A leaked login has a limited window for misuse. Operators can revoke its lease early when responding to an incident. |
| **Least privilege** | Every login issued for this app gets the same narrow permissions. It can read and insert project records. It cannot delete records or change the schema. |
| **Workload identity** | A new pod can use its Kubernetes identity to get credentials. Teams can stop distributing a standing database password to every replica. |
| **Auditability** | With auditing enabled, Vault records authentication and credential requests. PostgreSQL logs help investigate what the login did in the database, depending on database logging settings. |

Vault needs a privileged database login to create and revoke temporary users. Workloads also depend on Vault when they need fresh credentials. Companies protect that database login, use TLS, enable auditing, and plan for outages. Our lab runs Vault in memory to learn the flow.

**Remember:** The badge proves who the app is, the key opens only what it needs, and the timer limits how long the login works.

### Vault-backed credential flow

```mermaid
sequenceDiagram
    participant K as Kubernetes
    participant A as Spring Boot pod
    participant V as HashiCorp Vault
    participant D as PostgreSQL

    K->>A: Mount a short-lived service account token
    A->>V: Log in with the Kubernetes token
    V->>K: Verify identity with TokenReview
    V-->>A: Issue a scoped Vault token
    A->>V: Request database/creds/project-app
    V->>D: Create a restricted temporary database login
    V-->>A: Return username, password, and lease
    A->>D: Connect and read or insert project records
```

The Kubernetes token proves the workload’s identity. The Vault token authorizes the credentials request. The database login grants access to PostgreSQL. Vault uses a separate privileged database identity to issue and revoke the app’s temporary logins.

For this lab, recovery uses a controlled pod restart. Spring Cloud Vault can supply startup credentials. Refreshing a running JDBC connection pool at maximum lease expiry requires separate handling. [Vault Kubernetes authentication](https://developer.hashicorp.com/vault/docs/auth/kubernetes) · [Spring Cloud Vault database backends](https://docs.spring.io/spring-cloud-vault/docs/current/reference/html/secret-backends.html)

### Cutover verification

See the [verification runbook and IntelliJ screenshots](verification.md) for the commands, observed results, and evidence.

- Vault accepted the `project-app` service account and rejected the `default` account. The app’s Vault token was denied on an unrelated credential path.
- Both API endpoints worked after the cutover. PostgreSQL showed a connection under a Vault-issued login.
- A replacement pod obtained a different login and retrieved the same project record.

The implementation uses [Spring’s Vault profile](../src/main/resources/application-vault.yml), the [Kubernetes authentication script](../vault/configure-kubernetes-auth.sh), and the [app manifest](../k8s/app.yaml).

## 4. Repeat against managed Vault

**Future phase.** Use the linked HCP project to evaluate HCP Vault Dedicated when a managed sandbox and its network are available. Verify pod-to-Vault and Vault-to-PostgreSQL connectivity, plus Vault-to-Kubernetes API connectivity if we retain Kubernetes auth with TokenReview. Re-run the access and revocation checks against the managed setup.
