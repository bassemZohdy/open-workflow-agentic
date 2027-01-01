#!/usr/bin/env python3
"""Takeover between replicas (ADR 0042) on a disposable three-node kind cluster, without Flow's lease extension.

Workflows wait for an event while (1) a pod is deleted without a stop, (2) a rolling update replaces all pods by another
image, and new workflows start meanwhile, and (3) the node of one pod is stopped. Then all of them have to complete, and no
finished step may run again.
"""
import argparse
import json
import re
import subprocess
import tempfile
import time
import urllib.error
import uuid
from contextlib import contextmanager
from pathlib import Path

from verify_failover import (DATABASE_IMAGE, EXPERIMENT, NAMESPACE, ROOT, add_kind_config, api, eventually, free_port,
                             kind_settings, run)

EACH = 10  # workflows started through each pod


def deployment(image):
    """The deployment of cluster.yaml without the leases of Flow, on both workers, and never with fewer than two ready pods."""
    text = (EXPERIMENT / "cluster.yaml").read_text(encoding="utf-8").split("---\n")[-1]
    lines = [line for line in text.splitlines() if "QUARKUS_FLOW_DURABLE" not in line and "serviceAccountName" not in line]
    text = "\n".join(lines) + "\n"
    for before, after in (
            ("owa-wp109-kube-experiment:local", image),
            ("  replicas: 2\n", "  replicas: 2\n  strategy: { rollingUpdate: { maxUnavailable: 0, maxSurge: 1 } }\n"),
            ("    spec:\n", "    spec:\n      nodeSelector: { owa-worker: 'true' }\n      topologySpreadConstraints:\n"
                            "      - { maxSkew: 1, topologyKey: kubernetes.io/hostname, whenUnsatisfiable: DoNotSchedule,\n"
                            "          labelSelector: { matchLabels: { app: workflow } }, matchLabelKeys: [pod-template-hash] }\n")):
        if text.count(before) != 1:
            raise RuntimeError("cluster.yaml has changed: " + before)
        text = text.replace(before, after)
    return text


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", required=True, help="local image of the normal build, see README.md")
    parser.add_argument("--earlier-image", help="local image to update from, for example of the last release (default: --image)")
    add_kind_config(parser)
    args = parser.parse_args()
    earlier = args.earlier_image or args.image
    images = sorted({args.image, earlier, DATABASE_IMAGE})
    run("docker", "image", "inspect", *images)
    cluster = "owa-takeover-" + uuid.uuid4().hex[:10]
    control, workers = cluster + "-control-plane", [cluster + "-worker", cluster + "-worker2"]
    with tempfile.TemporaryDirectory(prefix="owa-takeover-") as temp:
        kubeconfig = str(Path(temp) / "kubeconfig")
        kubectl = ["kubectl", "--kubeconfig", kubeconfig, "-n", NAMESPACE]

        def sql(query):
            return run(*kubectl, "exec", "db", "--", "psql", "-U", "postgres", "-d", "agentic", "-At", "-c", query).strip()

        def pods():
            """The ready pods that are not being stopped, with their nodes."""
            return {item["metadata"]["name"]: item["spec"].get("nodeName")
                    for item in json.loads(run(*kubectl, "get", "pods", "-l", "app=workflow", "-o", "json"))["items"]
                    if not item["metadata"].get("deletionTimestamp")
                    and any(c["type"] == "Ready" and c["status"] == "True" for c in item["status"].get("conditions", []))}

        @contextmanager
        def forward(pod):
            port = free_port()
            process = subprocess.Popen([*kubectl, "port-forward", "pod/" + pod, f"{port}:8080"], cwd=ROOT,
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                eventually("port forward", lambda: process.poll() is None and api(port, "/q/health/ready")["status"] == "UP",
                           timeout=30)
                yield port
            finally:
                process.terminate()
                process.wait(timeout=10)

        workflows = {}  # instance id -> engine id

        def start(port):
            started = api(port, "/instances", scope="oa.operate", body={
                "definitionId": "agentic/lifecycle-probe", "definitionVersion": "0.1.0",
                "input": {"effectUrl": "http://127.0.0.1:8080/dev/lifecycle/effects", "mode": "ok"},
                "idempotencyKey": uuid.uuid4().hex})
            if not all(re.fullmatch(r"[0-9A-HJKMNP-TV-Z]{26}", started[key]) for key in ("id", "engineInstanceId")):
                raise ValueError("unexpected workflow identifiers")
            workflows[started["id"]] = started["engineInstanceId"]

        def held():
            """How many workflows wait, each held by a process whose lease is valid."""
            return int(sql("select count(*) from task.instance i join task.runtime_process p on p.id = i.holder "
                           "where i.status = 'WAITING' and p.ended_at is null and p.expires_at > clock_timestamp()"))

        def all_wait(label, timeout=240):
            begin = time.monotonic()
            eventually(label, lambda: held() == len(workflows), timeout=timeout)
            return time.monotonic() - begin

        def resumed():
            return int(sql("select count(*) from task.instance where resume_epoch > 0"))

        def holdings():
            """How many workflows each pod holds. The database sessions of a process have its id as their name."""
            addresses = {item["status"].get("podIP"): item["metadata"]["name"] for item in
                         json.loads(run(*kubectl, "get", "pods", "-l", "app=workflow", "-o", "json"))["items"]}
            rows = sql("select s.address, count(i.id) from (select distinct host(client_addr) as address, application_name "
                       "from pg_stat_activity where application_name like 'open-workflow %') s "
                       "join task.instance i on s.application_name = 'open-workflow ' || i.holder group by s.address")
            return {addresses[row.split("|")[0]]: int(row.split("|")[1]) for row in rows.splitlines()}

        def no_step_again(pods_to_check):
            for pod in pods_to_check:
                for line in run(*kubectl, "logs", pod).splitlines():
                    if re.search(r"probe-effect received instance=\S+ epoch=[1-9]", line):
                        raise RuntimeError("a finished step ran again: " + line)

        try:
            print("Creating an isolated three-node kind cluster", flush=True)
            config = Path(temp) / "kind.yaml"
            config.write_text(kind_settings(args) + "nodes:\n- role: control-plane\n- role: worker\n- role: worker\n",
                              encoding="utf-8")
            run("kind", "create", "cluster", "--name", cluster, "--kubeconfig", kubeconfig, "--image", "kindest/node:v1.36.1",
                "--config", str(config), "--wait", "120s", timeout=300)
            for node in workers:
                run("kubectl", "--kubeconfig", kubeconfig, "label", "node", node, "owa-worker=true")
            run("kind", "load", "docker-image", *images, "--name", cluster, timeout=480)
            database = (EXPERIMENT / "database.yaml").read_text(encoding="utf-8")
            if database.count("spec:\n  containers:") != 1:
                raise RuntimeError("database.yaml has changed")
            run("kubectl", "--kubeconfig", kubeconfig, "apply", "-f", "-",
                stdin=database.replace("spec:\n  containers:", f"spec:\n  nodeName: {control}\n  containers:"))
            run(*kubectl, "wait", "--for=condition=Ready", "pod/db", "--timeout=180s", timeout=200)
            run("kubectl", "--kubeconfig", kubeconfig, "apply", "-f", "-", stdin=deployment(earlier))
            run(*kubectl, "rollout", "status", "deployment/workflow", "--timeout=180s", timeout=200)
            first = pods()
            if sorted(first.values()) != workers:
                raise RuntimeError("the replicas are not on separate workers")
            for pod in first:
                with forward(pod) as port:
                    for _ in range(EACH):
                        start(port)
            all_wait("workflows wait")
            if sql("select count(distinct holder) from task.instance") != "2":
                raise RuntimeError("the workflows are not shared by both replicas")

            run(*kubectl, "delete", "pod", sorted(first)[0], "--force", "--grace-period=0")
            eventually("the other replica resumes the workflows", lambda: resumed() == EACH, timeout=240)
            print(f"PASS: loss of a pod, {EACH} workflows taken over after {all_wait('workflows wait again'):.0f} s more",
                  flush=True)
            run(*kubectl, "rollout", "status", "deployment/workflow", "--timeout=180s", timeout=200)

            before, accepted, refused = set(pods()), len(workflows), 0
            if earlier == args.image:
                run(*kubectl, "rollout", "restart", "deployment/workflow")
            else:
                run(*kubectl, "set", "image", "deployment/workflow", "app=" + args.image)
            limit = time.monotonic() + 300
            while before & set(pods()) or len(pods()) < 2:
                if time.monotonic() > limit:
                    raise RuntimeError("the rolling update does not end")
                for pod in pods():
                    try:
                        with forward(pod) as port:
                            start(port)
                    except (RuntimeError, urllib.error.URLError, OSError, TimeoutError):
                        refused += 1  # The pod stopped meanwhile. Its answer may be lost although the workflow has begun.
                time.sleep(1)
            run(*kubectl, "rollout", "status", "deployment/workflow", "--timeout=180s", timeout=200)
            for instance, engine in (row.split("|") for row in
                                     sql("select id, engine_instance_id from task.instance").splitlines()):
                workflows.setdefault(instance, engine)
            all_wait("workflows wait after the rolling update")
            print(f"PASS: rolling update from {earlier} to {args.image}, {len(workflows) - accepted} workflows started meanwhile "
                  f"({refused} requests without an answer)", flush=True)

            current = pods()
            if sorted(current.values()) != workers:
                raise RuntimeError("the replicas are not on separate workers after the update")
            no_step_again(current)
            with forward(sorted(current)[0]) as one, forward(sorted(current)[1]) as other:
                for port in (one, other):
                    for _ in range(EACH):
                        start(port)
            all_wait("the new workflows wait")
            holding = holdings()
            lost = max(holding, key=holding.get)
            run("docker", "stop", "--timeout", "0", current[lost])
            survivor = next(pod for pod in current if pod != lost)
            eventually("one process holds all workflows", lambda: held() == len(workflows) and
                       sql("select count(distinct holder) from task.instance") == "1", timeout=240)
            print(f"PASS: loss of a node, the other replica holds all {len(workflows)} workflows, {holding[lost]} of them "
                  "taken over", flush=True)

            with forward(survivor) as port:
                def finish():
                    api(port, "/dev/lifecycle/events", scope="oa.operate",
                        body={"type": "org.openworkflow.agentic.lifecycle.probe"})
                    return sql("select count(*) from task.instance where status = 'COMPLETED'") == str(len(workflows))
                eventually("all workflows complete", finish)
            no_step_again([survivor])
            print(f"PASS: all {len(workflows)} workflows completed, and no finished step ran again", flush=True)
        except Exception:
            if Path(kubeconfig).exists():
                evidence = ROOT / "target" / ("wp109-failure-" + cluster)
                evidence.mkdir(parents=True, exist_ok=True)
                for name, command in (
                        ("pods.txt", [*kubectl, "get", "pods", "-o", "wide"]),
                        ("workflow.log", [*kubectl, "logs", "-l", "app=workflow", "--prefix=true", "--tail=400"]),
                        ("instances.txt", [*kubectl, "exec", "db", "--", "psql", "-U", "postgres", "-d", "agentic", "-c",
                                           "select id, status, holder, resume_epoch, engine_start from task.instance",
                                           "-c", "select * from task.runtime_process"])):
                    try:
                        (evidence / name).write_text(run(*command, timeout=30), encoding="utf-8")
                    except (subprocess.SubprocessError, OSError):
                        pass
                print("Failure evidence: " + str(evidence), flush=True)
            raise
        finally:
            print("Removing the isolated kind cluster", flush=True)
            subprocess.run(["kind", "delete", "cluster", "--name", cluster, "--kubeconfig", kubeconfig],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=120)


if __name__ == "__main__":
    main()
