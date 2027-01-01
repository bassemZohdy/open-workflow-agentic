# WP-109 Kubernetes lease experiment

This is an isolated development experiment, not a deployment recipe. It uses an
empty PostgreSQL database, disposable credentials and the `itest` development
profile. It must not be pointed at production data or a shared cluster.

## Result with Flow 1.5.1 (2027-01-01)

Two replicas of the application ran on kind with Kubernetes 1.36.1, with `agentic.reconciler.multi-replica` on and with
Flow's Kubernetes lease extension. All four cases passed:

| Case | Script | Result |
|---|---|---|
| The pod that holds a waiting workflow is deleted | `verify_failover.py` | Another pod takes over its member lease, restores the workflow and completes it after an event |
| A deadline passes while the pod that holds the workflow is gone | `verify_failover.py` | The workflow is cancelled without a resume. Its next step does not run |
| The node with the workflow is stopped | `verify_node_failover.py` | The workflow is restored on the other node and completes |
| A deadline passes while the node is stopped | `verify_node_failover.py --deadline` | The workflow is cancelled without a resume. Its next step does not run |

The jobs `audit-chain-verification` and `identity-grant-expiry` of db-scheduler were still in the database after the first case.

With Flow 1.2.0 the experiment needed a scheduler bridge, because Flow called `Scheduler.newJob()`, which db-scheduler does not
support. The lease controllers of Flow 1.5.1 have an executor of their own, so the bridge is removed. The cancellations
no longer need the proposed schema V81 and the test-only reader either: the application ends such a workflow itself since ADR 0030
and ADR 0042. The scripts therefore check that the registry says `CANCELLED` and that the engine has no records of the
workflow, in place of the receipt of V81.

## Result without Flow's lease extension (2027-01-01)

The application does not need the extension: the replicas share the workflows through the database (ADR 0042). `verify_takeover.py` runs the
normal build on two nodes, in this order:

| Step | Result |
|---|---|
| A pod with 10 waiting workflows is deleted without a stop | The other pod takes them over |
| A rolling update from commit `6f3bfa0` (Flow 1.2.0) to Flow 1.5.1, while workflows are started | All workflows wait on the new pods, and each of the 8 starts was accepted |
| The node is stopped whose pod holds the most workflows | The other pod takes over its 38 workflows |
| The event comes | All 48 workflows complete, and no finished step ran again |

Not covered: network partitions, load, and workflows that are in the middle of a call of a service. `tools/try_rolling_release.py` and
`ReplicaLoadTest` check the last two with processes on one machine.

## Run it

The Maven profile `wp109-kube-experiment` adds the Kubernetes extension only to
an explicitly selected experimental build. Build the app with that profile and
copy the resulting `apps/app-runtime/target/quarkus-app` directory into this
folder before building the local image named `owa-wp109-kube-experiment:local`.
On a newly created kind cluster with a private kubeconfig, apply `database.yaml`,
wait for `db` to become ready, load the image into kind, and apply `cluster.yaml`.
Collect pod readiness, both pod logs and leases before cleaning up the dedicated
cluster. The image uses a cached Maven/JDK base for the local experiment.

For example, from a clean checkout on a machine with Java 21, Docker, kind and
kubectl, the following uses a dedicated cluster and kubeconfig:

```sh
mvn -B -pl apps/app-runtime -am package -Pwp109-kube-experiment -DskipTests -DskipITs
mkdir -p target/wp109-image
cp -R apps/app-runtime/target/quarkus-app target/wp109-image/
cp experiments/wp109-kubernetes/Dockerfile target/wp109-image/
docker build -t owa-wp109-kube-experiment:local target/wp109-image
kind create cluster --name owa-wp109-failover --kubeconfig "$PWD/target/wp109-kubeconfig"
docker pull postgres:16-alpine
kind load docker-image owa-wp109-kube-experiment:local postgres:16-alpine --name owa-wp109-failover
kubectl --kubeconfig "$PWD/target/wp109-kubeconfig" apply -f experiments/wp109-kubernetes/database.yaml
kubectl --kubeconfig "$PWD/target/wp109-kubeconfig" -n owa-wp109 wait --for=condition=Ready pod/db --timeout=180s
kubectl --kubeconfig "$PWD/target/wp109-kubeconfig" apply -f experiments/wp109-kubernetes/cluster.yaml
kubectl --kubeconfig "$PWD/target/wp109-kubeconfig" -n owa-wp109 get pods,leases
```

For the automated scenario, build and tag the image and pull `postgres:16-alpine` as above,
then run `python experiments/wp109-kubernetes/verify_failover.py` for pod and
deadline cases or `python experiments/wp109-kubernetes/verify_node_failover.py`
for the three-node case; add `--deadline` to test expiry during worker loss.
Each creates and cleans up a uniquely named kind cluster. For the manual setup, remove only the
dedicated experiment with `kind delete cluster --name owa-wp109-failover`. Do
not reuse its namespace or credentials in a shared environment.

For `verify_takeover.py` build the normal application, without the profile, for the present version and for the earlier one:

```sh
mvn -B -pl apps/app-runtime -am package -DskipTests -DskipITs
docker build -t owa-takeover:new -f experiments/wp109-kubernetes/Dockerfile apps/app-runtime/target
python3 experiments/wp109-kubernetes/verify_takeover.py --image owa-takeover:new --earlier-image owa-takeover:old
```

If `kind load` refuses an image with several platforms, build it again for one:
`echo 'FROM postgres:16-alpine' | docker build --provenance=false -t postgres:16-alpine -`.

Kubernetes 1.35 and later do not start on a host with cgroup v1, and a host can forbid lower `oom_score_adj` values. For such a host,
give the scripts `--kind-settings` with a file like this one:

```yaml
kubeadmConfigPatches:
- |
  kind: KubeletConfiguration
  failCgroupV1: false
containerdConfigPatches:
- |-
  [plugins."io.containerd.cri.v1.runtime"]
    restrict_oom_score_adj = true
```

The cluster resources, test profile and embedded credentials are intentionally isolated and are not a production-ready
Kubernetes configuration.
