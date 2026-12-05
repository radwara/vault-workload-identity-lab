"""Verify recovery after an outage isolated to a temporary Minikube pod."""
import argparse
import json
import re
import selectors
import subprocess
import time
import urllib.error
import urllib.request
import uuid

lab = ["kubectl", "--context", "vault-poc", "-n", "vault-lab"]
name = "vault-outage-check-" + uuid.uuid4().hex[:8]
proxy_code = """
import http.server, json, pathlib, urllib.error, urllib.request
class Proxy(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass
    def forward(self):
        if pathlib.Path('/tmp/block-vault').exists():
            self.send_error(503)
            return
        length = int(self.headers.get('Content-Length', 0))
        data = self.rfile.read(length) if length else None
        if self.headers.get('Transfer-Encoding', '').lower() == 'chunked':
            chunks = []
            while True:
                size = int(self.rfile.readline().strip(), 16)
                if not size:
                    self.rfile.readline()
                    break
                chunks.append(self.rfile.read(size))
                self.rfile.read(2)
            data = b''.join(chunks)
        headers = {name: self.headers[name] for name in ('Content-Type','X-Vault-Token') if name in self.headers}
        request = urllib.request.Request('http://vault:8200' + self.path, data=data, headers=headers, method=self.command)
        try:
            response = urllib.request.urlopen(request, timeout=4)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            body = response.read()
            if response.status == 200 and '/database/creds/' in self.path and pathlib.Path('/tmp/reject-login').exists():
                payload = json.loads(body)
                payload['data']['password'] = 'invalid-test-password'
                body = json.dumps(payload).encode()
            self.send_response(response.status)
            self.send_header('Content-Type', 'application/json')
            self.end_headers()
            self.wfile.write(body)
    do_GET = do_POST = forward
http.server.ThreadingHTTPServer(('127.0.0.1', 18200), Proxy).serve_forever()
"""

def call(*args, **kwargs):
    return subprocess.check_output(lab + list(args), text=True, timeout=100, **kwargs)

def toggle(filename, enabled):
    call("exec", name, "-c", "vault-proxy", "--", "touch" if enabled else "rm", "/tmp/" + filename)

def pod_state():
    return json.loads(call("get", "pod", name, "-o", "json"))

def wait_for(predicate, timeout=25):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        value = predicate()
        if value:
            return value
        time.sleep(.5)
    raise AssertionError("Timed out waiting for " + predicate.__name__)

def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", default="vault-poc-app:phase-2-check")
    args = parser.parse_args()
    spec = json.loads(call("get", "deploy", "project-app", "-o", "json"))["spec"]["template"]["spec"]
    spec["restartPolicy"] = "Never"
    app = next(container for container in spec["containers"] if container["name"] == "app")
    app["image"] = args.image
    app["imagePullPolicy"] = "Never"
    app["readinessProbe"].update(periodSeconds=2, failureThreshold=1, timeoutSeconds=1)
    app["readinessProbe"]["httpGet"]["path"] = "/readyz"
    overrides = {"SPRING_PROFILES_ACTIVE", "APP_VAULT_REFRESH_INTERVAL", "APP_VAULT_READINESS_HEADROOM",
                     "APP_VAULT_CUTOFF_HEADROOM", "VAULT_URI"}
    app["env"] = [item for item in app["env"] if item["name"] not in overrides] + [
        {"name": "SPRING_PROFILES_ACTIVE", "value": "vault,vault-acquisition"},
        {"name": "APP_VAULT_REFRESH_INTERVAL", "value": "PT2S"},
        {"name": "APP_VAULT_READINESS_HEADROOM", "value": "PT9M43S"},
        {"name": "APP_VAULT_CUTOFF_HEADROOM", "value": "PT9M39S"},
        {"name": "VAULT_URI", "value": "http://127.0.0.1:18200"}]
    # Start the proxy before the app so the initial Vault request uses the same path.
    sidecar = {
        "name": "vault-proxy",
        "image": "python:3.12-alpine",
        "restartPolicy": "Always",
        "command": ["python", "-c", proxy_code],
        "startupProbe": {
            "exec": {"command": ["python", "-c",
                                 "import socket; socket.create_connection(('127.0.0.1', 18200), 1).close()"]},
            "periodSeconds": 2,
        },
    }
    spec.setdefault("initContainers", []).append(sidecar)
    print(f"Temporary pod: {name}", flush=True)
    call("create", "-f", "-", input=json.dumps({"apiVersion": "v1", "kind": "Pod",
                                                "metadata": {"name": name}, "spec": spec}))
    port_forward = None
    try:
        call("wait", "--for=condition=Ready", "pod/" + name, "--timeout=90s")
        uid = pod_state()["metadata"]["uid"]
        port_forward = subprocess.Popen(lab + ["port-forward", "pod/" + name, ":8080"],
                                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        with selectors.DefaultSelector() as selector:
            selector.register(port_forward.stdout, selectors.EVENT_READ)
            if not selector.select(timeout=10):
                raise RuntimeError("Timed out opening port forward")
            port = re.search(r"127\.0\.0\.1:(\d+)", port_forward.stdout.readline())
        if port is None:
            raise RuntimeError("Could not open isolated pod port forward")
        root = f"http://127.0.0.1:{port[1]}"

        def http(path):
            try:
                with urllib.request.urlopen(root + path, timeout=8) as response:
                    return response.status, json.load(response)
            except urllib.error.HTTPError as failure:
                with failure:
                    return failure.code, json.load(failure)

        def ready_with_count(counter, minimum):
            status, body = http("/readyz")
            return status == 200 and body["refresh"][counter] >= minimum

        toggle("reject-login", True)
        wait_for(lambda: ready_with_count("handoffFailures", 1), 12)
        require(http("/projects")[0] == 200, "Expected GET /projects to succeed")
        print("A bad candidate was rejected; the current pool still served requests.", flush=True)
        toggle("reject-login", False)
        baseline = http("/readyz")[1]["refresh"]["successfulHandoffs"]
        wait_for(lambda: ready_with_count("successfulHandoffs", baseline + 1))

        toggle("block-vault", True)
        wait_for(lambda: ready_with_count("acquisitionFailures", 1), 12)
        require(http("/projects")[0] == 200, "Expected GET /projects to succeed")
        print("Vault unavailable; existing login still served requests.", flush=True)
        wait_for(lambda: http("/readyz")[0] == 503)
        wait_for(lambda: any(c["type"] == "Ready" and c["status"] == "False"
                             for c in pod_state()["status"].get("conditions", [])), 4)
        require(http("/projects")[0] == 200, "Expected pod readiness to drop before the cutoff")
        wait_for(lambda: http("/projects")[0] >= 500, 12)
        print("Readiness dropped before the connection cutoff; new database borrows then failed.", flush=True)

        toggle("block-vault", False)
        wait_for(lambda: ready_with_count("successfulHandoffs", baseline + 2), 24)
        require(http("/projects")[0] == 200, "Expected GET /projects to succeed")
        state = pod_state()
        app = next(item for item in state["status"]["containerStatuses"] if item["name"] == "app")
        require(state["metadata"]["uid"] == uid and app["restartCount"] == 0, "Pod changed or restarted")
        print("Vault restored; same pod recovered readiness and served requests without restarting.", flush=True)
    finally:
        try:
            if port_forward is not None:
                port_forward.terminate()
                try:
                    port_forward.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    port_forward.kill()
                    port_forward.wait(timeout=5)
        finally:
            call("delete", "pod", name, "--wait=false")



if __name__ == "__main__":
    main()
