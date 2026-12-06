"""Verify two JDBC pool handoffs under traffic in an isolated Minikube pod."""
import argparse
from datetime import datetime, timezone
import json
import re
import selectors
import subprocess
import time
import urllib.request
import uuid

KUBECTL = ["kubectl", "--context", "vault-poc", "-n", "vault-lab"]


def kubectl(*arguments, **kwargs):
    return subprocess.check_output(KUBECTL + list(arguments), text=True, timeout=100, **kwargs)


def pod_status(name):
    return json.loads(kubectl("get", "pod", name, "-o", "json"))


def postgres(query):
    return kubectl("exec", "postgres-0", "--", "psql", "-X", "-U", "postgres", "-d", "vault_poc",
                   "-v", "ON_ERROR_STOP=1", "-Atc", query).strip()


def preview_pod(name, image, interval):
    template = json.loads(kubectl("get", "deployment", "project-app", "-o", "json"))["spec"]["template"]
    spec = template["spec"]
    spec["restartPolicy"] = "Never"
    app = next(container for container in spec["containers"] if container["name"] == "app")
    app["image"] = image
    app["imagePullPolicy"] = "Never"
    app["readinessProbe"]["httpGet"]["path"] = "/readyz"
    overrides = {"SPRING_PROFILES_ACTIVE": "vault,vault-acquisition",
                 "APP_VAULT_REFRESH_INTERVAL": f"PT{interval}S"}
    app["env"] = [entry for entry in app["env"] if entry["name"] not in overrides]
    app["env"] += [{"name": key, "value": value} for key, value in overrides.items()]
    return {"apiVersion": "v1", "kind": "Pod", "metadata": {"name": name}, "spec": spec}


def forward_url(process):
    with selectors.DefaultSelector() as selector:
        selector.register(process.stdout, selectors.EVENT_READ)
        for _ in range(8):
            if not selector.select(timeout=5):
                break
            line = process.stdout.readline().decode()
            if not line:
                break
            port = re.search(r"127\.0\.0\.1:(\d+)", line)
            if port:
                return f"http://127.0.0.1:{port[1]}/projects"
    raise RuntimeError("Could not open an isolated pod port forward")


def call_projects(url, name=None):
    request = urllib.request.Request(url)
    expected = 200
    if name is not None:
        request = urllib.request.Request(url, data=json.dumps({"name": name}).encode(),
                                         headers={"Content-Type": "application/json"})
        expected = 201
    with urllib.request.urlopen(request, timeout=8) as response:
        if response.status != expected:
            raise RuntimeError(f"Expected HTTP {expected}; received {response.status}")
        return json.load(response)


def verify(name, url, marker, interval, cadence_tolerance):
    initial = pod_status(name)
    uid = initial["metadata"]["uid"]
    # The JDBC URL is IPv4 in this Minikube lab. Validate the value before inserting it in SQL.
    ip = initial["status"]["podIP"]
    if not re.fullmatch(r"[0-9.]+", ip):
        raise RuntimeError("Expected an IPv4 pod address")
    generations = {}
    baselines = []
    posted = set()
    deadline = time.monotonic() + 2 * interval + 2 * cadence_tolerance + 20
    def exercise_projects():
        posted.add(call_projects(url, marker)["id"])
        found = {project["id"] for project in call_projects(url) if project["name"] == marker}
        if not posted <= found:
            raise RuntimeError("A successful POST is missing from GET /projects")

    def pod_logins():
        return postgres("SELECT DISTINCT usename FROM pg_stat_activity "
                        f"WHERE datname='vault_poc' AND client_addr='{ip}' AND usename LIKE 'v-%';").splitlines()

    while time.monotonic() < deadline:
        exercise_projects()
        logins = pod_logins()
        if len(logins) == 1 and logins[0] not in generations:
            # Bracket real API traffic so a validation-only connection cannot count as a handoff.
            exercise_projects()
            if pod_logins() != logins:
                continue
            login = logins[0]
            timestamp = time.monotonic()
            if baselines:
                gap = timestamp - baselines[-1]
                if abs(gap - interval) > cadence_tolerance:
                    raise RuntimeError(f"Observed {gap:.1f}s cadence; expected {interval}s ± {cadence_tolerance}s")
            baselines.append(timestamp)
            generations[login] = len(baselines)
            current = pod_status(name)
            app = next(status for status in current["status"]["containerStatuses"] if status["name"] == "app")
            if current["metadata"]["uid"] != uid or app["restartCount"] != 0:
                raise RuntimeError("Pod identity or restart count changed")
            wall_time = datetime.now(timezone.utc).isoformat(timespec="seconds")
            cadence = f", previous generation {gap:.1f}s ago" if len(baselines) > 1 else ""
            print(f"{wall_time} | pod UID {uid} | restarts 0 | generation {len(baselines)}{cadence}"
                  f" | only this login has open connections | GET {len(posted)} / POST {len(posted)}", flush=True)
            if len(baselines) == 3:
                print(f"PASS: two same-pod handoffs, all {len(posted)} writes retrieved.", flush=True)
                return
        time.sleep(min(2, interval / 4))
    raise RuntimeError("Did not observe baseline plus two drained login generations")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", default="vault-poc-app:phase-2-check")
    parser.add_argument("--interval", type=int, default=120, help="Seconds between refreshes")
    parser.add_argument("--tolerance", type=int, default=25, help="Allowed cadence deviation in seconds")
    args = parser.parse_args()
    if args.interval < 2 or args.tolerance < 1:
        parser.error("interval must be at least 2 seconds and tolerance must be positive")

    unique = uuid.uuid4().hex
    name = "vault-rotation-check-" + unique[:8]
    marker = "Vault rotation evidence " + unique
    print(f"Temporary pod: {name}; test record name: {marker}", flush=True)
    kubectl("create", "-f", "-", input=json.dumps(preview_pod(name, args.image, args.interval)))
    process = None
    try:
        kubectl("wait", "--for=condition=Ready", f"pod/{name}", "--timeout=90s")
        process = subprocess.Popen(KUBECTL + ["port-forward", "--address=127.0.0.1", f"pod/{name}", ":8080"],
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        verify(name, forward_url(process), marker, args.interval, args.tolerance)
    finally:
        try:
            if process is not None:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)
        finally:
            try:
                postgres(f"DELETE FROM projects WHERE name='{marker}';")
            finally:
                kubectl("delete", "pod", name, "--wait=false")



if __name__ == "__main__":
    main()
