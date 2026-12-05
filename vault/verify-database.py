"""Verify a leased login without printing its credentials."""
import json
import subprocess

KUBECTL = ["kubectl", "--context", "vault-poc", "-n", "vault-lab"]


def vault(*arguments):
    return subprocess.check_output(
        KUBECTL + ["exec", "deployment/vault", "--", "sh", "-c",
                   'export VAULT_ADDR=http://127.0.0.1:8200 VAULT_TOKEN="$VAULT_DEV_ROOT_TOKEN_ID"; exec vault "$@"',
                   "vault", *arguments],
        text=True,
    )


def sql(username, password, statement):
    return subprocess.run(
        KUBECTL + ["exec", "-i", "postgres-0", "--", "sh", "-c",
                   'IFS= read -r PGUSER; IFS= read -r PGPASSWORD; export PGUSER PGPASSWORD; '
                   'exec psql -X -h 127.0.0.1 -d vault_poc -At -v ON_ERROR_STOP=1 '
                   '-v VERBOSITY=verbose -c "$1"', "psql", statement],
        input=f"{username}\n{password}\n",
        capture_output=True,
        text=True,
    )


def main():
    issued = json.loads(vault("read", "-format=json", "database/creds/project-app"))
    username = issued["data"]["username"]
    password = issued["data"]["password"]

    try:
        allowed = sql(
            username, password,
            "BEGIN; SELECT count(*) FROM projects; "
            "INSERT INTO projects(name) VALUES ('Vault permission check'); ROLLBACK;",
        )
        if allowed.returncode:
            raise SystemExit("Issued login could not read and insert.")
        for statement in (
            "DELETE FROM projects WHERE false;",
            "BEGIN; CREATE TABLE public.vault_permission_check (id integer); ROLLBACK;",
        ):
            denied = sql(username, password, statement)
            if denied.returncode == 0 or "42501" not in denied.stderr:
                raise SystemExit("Expected PostgreSQL to reject the operation for insufficient privilege.")
        print(f"Lease: {issued['lease_duration']} seconds. SELECT and INSERT allowed; DELETE and CREATE TABLE denied.")
    finally:
        vault("lease", "revoke", "-sync", issued["lease_id"])

    revoked = sql(username, password, "SELECT 1;")
    rejected_login = (
        "password authentication failed" in revoked.stderr
        or f'role "{username}" does not exist' in revoked.stderr
    )
    if revoked.returncode == 0 or not rejected_login:
        raise SystemExit("Expected a new connection to reject the revoked login.")
    print("Revoked lease. A new PostgreSQL connection using the old login was rejected.")


if __name__ == "__main__":
    main()
