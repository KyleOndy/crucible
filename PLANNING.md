# Forge — Declarative Local Kind Cluster Manager

## Overview

Forge is a subcommand of crucible (`c forge <command>`) that declaratively manages a local multi-cluster Kubernetes environment. It provisions Kind clusters, Docker pull-through registry mirrors, and ArgoCD for GitOps testing.

The desired state is defined in `forge.yaml` at the crucible project root.

## Commands

| Command | Behavior |
|---------|----------|
| `c forge up` | Converge to desired state (idempotent) |
| `c forge down` | Delete clusters; preserve mirrors and volumes |
| `c forge status` | Show current state of all resources |
| `c forge nuke` | Delete everything: clusters, mirrors, volumes, network |

## Configuration (`forge.yaml`)

```yaml
network: forge                           # Docker bridge network

mirrors:
  - name: dockerio
    upstream: https://registry-1.docker.io
  - name: ghcrio
    upstream: https://ghcr.io
  - name: quayio
    upstream: https://quay.io

management:
  name: forge-mgmt
  argocd:
    version: "9.4.7"                     # Helm chart version
  nodes:
    - role: control-plane

kubeconfig_dir: ~/.kube/configs

clusters:
  - name: forge-1
    nodes:
      - role: control-plane
      - role: worker
  - name: forge-2
    nodes:
      - role: control-plane
      - role: worker
```

## Architecture

### Shared Docker Network

All clusters and mirrors share a single Docker bridge network (`forge`). This allows:
- Kind clusters to resolve registry mirror containers by DNS name
- ArgoCD on the management cluster to reach workload cluster API servers by container name

### Pull-Through Registry Mirrors

Each mirror is a `registry:2` container that proxies pull requests to an upstream registry. They persist across `down`/`up` cycles to preserve the local image cache.

| Resource | Name pattern |
|----------|-------------|
| Container | `forge-mirror-<name>` |
| Volume | `forge-mirror-<name>-data` |

Containerd on each Kind node is configured to route pulls through the appropriate mirror via `/etc/containerd/certs.d/<registry>/hosts.toml`.

### Cluster Topology

```
forge network (Docker bridge)
│
├── forge-mirror-dockerio  (registry:2 → registry-1.docker.io)
├── forge-mirror-ghcrio    (registry:2 → ghcr.io)
├── forge-mirror-quayio    (registry:2 → quay.io)
│
├── forge-mgmt-control-plane  (management cluster, runs ArgoCD)
│
├── forge-1-control-plane     }
├── forge-1-worker            } workload cluster 1
│
├── forge-2-control-plane     }
└── forge-2-worker            } workload cluster 2
```

All clusters are created in parallel for speed.

### Management Cluster

The management cluster runs ArgoCD (via Helm). It acts as the GitOps hub and manages deployments to workload clusters.

Workload clusters are registered with ArgoCD via a service account token + cluster secret pattern. ArgoCD reaches workload cluster API servers using their Docker-internal address (`https://<cluster>-control-plane:6443`).

### Kubeconfigs

Each cluster's kubeconfig is exported to `kubeconfig_dir/<name>.yaml`.

## Resource Lifecycle

| Resource | `up` | `down` | `nuke` |
|----------|------|--------|--------|
| Docker network | create | — | delete |
| Mirrors + volumes | create/start | — | delete |
| Clusters | create | delete | delete |
| Kubeconfigs | export | delete | delete |
| ArgoCD | install | — (deleted with cluster) | — |
| Cluster registration | register | — | — |

## External Dependencies

| Tool | Purpose |
|------|---------|
| docker | Container, network, and volume management |
| kind | Kubernetes-in-Docker cluster lifecycle |
| kubectl | Kubernetes API interaction |
| helm | ArgoCD chart installation |

All pinned via Nix devShell.

## Future Investigation: Kubernetes Client Library

Currently forge shells out to `kubectl` for Kubernetes API operations. For future phases (ArgoCD installation, cluster registration, manifest application), consider replacing `kubectl` shell calls with a native JVM/Babashka client.

**Options to evaluate:**

| Library | Notes |
|---------|-------|
| [`kubernetes-api`](https://github.com/nubank/kubernetes-api) | Clojure, generates API from OpenAPI spec, data-driven. Best fit for Babashka. |
| [`client-java`](https://github.com/kubernetes-client/java) | Official Java client, full-featured, heavier. |
| [`k8s-api`](https://github.com/monkey-projects/k8s-api) | Lightweight Clojure wrapper over the REST API. |

**Why bother:** structured return values, no PATH/env issues, easier testing without mocking shell commands.

**Note:** `kind` has no API — Kind operations (create/delete cluster, get nodes, get kubeconfig) must always use the `kind` CLI. Only kubectl-equivalent operations are candidates for replacement.
