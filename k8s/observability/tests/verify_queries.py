"""Render promtool test inputs using the checked-in Grafana queries."""
import json
from pathlib import Path

DASHBOARD = Path(__file__).resolve().parent.parent / "vault-lab-dashboard.json"
PANELS = {panel["id"]: panel for panel in json.loads(DASHBOARD.read_text())["panels"]}


def query(panel_id, index=0):
    return (PANELS[panel_id]["targets"][index]["expr"]
            .replace("$__range", "10m").replace("$__rate_interval", "2m"))


def expect(expression, time, value=None):
    return {
        "expr": expression,
        "eval_time": time,
        "exp_samples": [] if value is None else [{"labels": "{}", "value": value}],
    }


def counter(metric, fields, values):
    labels = {"job": "vault-project-app", **fields}
    selector = ",".join(f'{key}="{value}"' for key, value in labels.items())
    return {"series": f"{metric}{{{selector}}}", "values": values}


def main():
    http = "http_server_requests_seconds_count"
    activations = "vaultpoc_rotation_activations_total"
    drain_timeouts = "vaultpoc_rotation_drain_timeouts_total"
    fixture = {
        "evaluation_interval": "1m",
        "tests": [
            {
                "interval": "1m",
                "input_series": [
                    counter(http, {"uri": "/projects", "method": "GET", "status": "200"}, "0 2 4 4 4 4"),
                    counter(http, {"uri": "/projects", "method": "POST", "status": "400"}, "0 1 2 2 2 2"),
                ],
                "promql_expr_test": [
                    expect(query(4), "2m", 0), expect(query(4, 1), "2m", 1 / 3),
                    expect(query(4), "5m"), expect(query(4, 1), "5m"),
                ],
            },
            {
                "interval": "1m",
                "input_series": [
                    counter(activations, {"pod": "old", "instance": "old"}, "0 0 1 1 2 2 0 0 0 0 0"),
                    counter(activations, {"pod": "replacement", "instance": "new"}, "_ _ _ _ _ _ 0 0 0 0 0"),
                ],
                "promql_expr_test": [expect(query(8), "10m", 2)],
            },
            {
                "interval": "1m",
                "input_series": [
                    counter(metric, {"pod": pod}, "_ _ _ _ 0 1 stale _ _ _ _")
                    for metric in (activations, drain_timeouts)
                    for pod in ("short-lived-a", "short-lived-b")
                ],
                "promql_expr_test": [expect(query(8), "10m", 2), expect(query(10), "10m", 2)],
            },
        ],
    }
    print(json.dumps(fixture))


if __name__ == "__main__":
    main()
