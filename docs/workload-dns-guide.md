# Workload Cluster DNS Guide

This guide explains how forge routes DNS to workload clusters and what you need to deploy in a workload cluster to expose services via `*.forge.test`.

## Prerequisites

**docker-mac-net-connect** must be installed and running on the Mac host. It creates a WireGuard tunnel from macOS into the Docker VM, making Docker network IPs directly routable from the host.

```bash
brew install chipmk/tap/docker-mac-net-connect
sudo brew services start chipmk/tap/docker-mac-net-connect
```

## How Forge DNS Routing Works

Traffic flows through two layers:

```
Browser / curl
    |  *.forge.test
    v
dnsmasq  (host system)
    |  prometheus.forge.test    -> 172.20.200.1
    |  grafana.forge.test       -> 172.20.200.1
    |  *.forge-1.forge.test     -> 172.20.201.1
    |  *.forge-2.forge.test     -> 172.20.202.1
    v
Ingress controller  (MetalLB LoadBalancer IP, running in the Kind cluster)
    |
    v
Kubernetes Service -> Pod
```

**dnsmasq** resolves each subdomain pattern directly to the MetalLB LoadBalancer IP assigned to that cluster's ingress controller. With docker-mac-net-connect running, these IPs (in the `172.20.0.0/16` Docker bridge network) are reachable from macOS.

**MetalLB** assigns a deterministic IP from each cluster's pool (first host address, i.e. `.1`). The ingress controller receives a LoadBalancer service with that IP.

### dnsmasq Configuration

Update your nix-darwin dnsmasq config to resolve per-cluster names directly to MetalLB IPs:

```
address=/forge-1.forge.test/172.20.201.1
address=/forge-2.forge.test/172.20.202.1
address=/forge.test/172.20.200.1
```

dnsmasq matches more-specific entries first, so `myapp.forge-1.forge.test` hits the first rule, `argocd.forge.test` hits the catch-all third rule.

## DNS Convention

```
<service>.<cluster-name>.forge.test
```

Examples using the default `forge.yaml`:

| URL | Routes to |
|-----|-----------|
| `myapp.forge-1.forge.test` | ingress on `forge-1` cluster (172.20.201.1) |
| `api.forge-2.forge.test` | ingress on `forge-2` cluster (172.20.202.1) |
| `prometheus.forge.test` | Prometheus on the management cluster (172.20.200.1) |
| `grafana.forge.test` | Grafana on the management cluster (172.20.200.1) |

## What You Need in a Workload Cluster

An ingress controller exposed as a **LoadBalancer** service. MetalLB assigns the IP; the ingress controller receives traffic on port 80.

### Option A: ingress-nginx (recommended)

```bash
helm install ingress-nginx ingress-nginx \
  --repo https://kubernetes.github.io/ingress-nginx \
  --namespace ingress-nginx --create-namespace \
  --set controller.service.type=LoadBalancer \
  --set controller.watchIngressWithoutClass=true
```

Wait for the controller to be ready:

```bash
kubectl wait --namespace ingress-nginx \
  --for=condition=ready pod \
  --selector=app.kubernetes.io/component=controller \
  --timeout=120s
```

Create an `Ingress` resource for your service:

```yaml
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: myapp
  namespace: default
spec:
  ingressClassName: nginx
  rules:
    - host: myapp.forge-1.forge.test
      http:
        paths:
          - path: /
            pathType: Prefix
            backend:
              service:
                name: myapp
                port:
                  number: 80
```

Test it:

```bash
curl http://myapp.forge-1.forge.test
```

### Option B: Envoy Gateway (Gateway API)

If you prefer the Gateway API, deploy Envoy Gateway and configure it with a LoadBalancer service.

```bash
helm install eg oci://docker.io/envoyproxy/gateway-helm \
  --version v1.2.1 \
  --namespace envoy-gateway-system --create-namespace
```

Create a `GatewayClass` and `Gateway`:

```yaml
apiVersion: gateway.networking.k8s.io/v1
kind: GatewayClass
metadata:
  name: eg
spec:
  controllerName: gateway.envoyproxy.io/gatewayclass-controller
---
apiVersion: gateway.networking.k8s.io/v1
kind: Gateway
metadata:
  name: eg
  namespace: envoy-gateway-system
spec:
  gatewayClassName: eg
  listeners:
    - name: http
      protocol: HTTP
      port: 80
```

Then create an `HTTPRoute`:

```yaml
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: myapp
  namespace: default
spec:
  parentRefs:
    - name: eg
      namespace: envoy-gateway-system
  hostnames:
    - myapp.forge-1.forge.test
  rules:
    - matches:
        - path:
            type: PathPrefix
            value: /
      backendRefs:
        - name: myapp
          port: 80
```

## Verifying the Routing Chain

Check each layer when debugging:

```bash
# 1. DNS resolves to the MetalLB IP
dig myapp.forge-1.forge.test

# 2. docker-mac-net-connect is running
pgrep -f docker-mac-net-connect

# 3. MetalLB IP is reachable
curl -v http://172.20.201.1

# 4. Ingress controller has LoadBalancer IP assigned
kubectl get svc -n ingress-nginx

# 5. End-to-end test
curl -v http://myapp.forge-1.forge.test
```

If `curl` returns a connection error, check that docker-mac-net-connect is running and the MetalLB IP is reachable directly.

If `curl` returns `404 Not Found`, the ingress controller is reachable but no `Ingress` rule matches — check your ingress resource.

## Related Docs

- [`setup-guide.md`](setup-guide.md) — Initial forge setup and configuration
- Run `bb crucible forge claude-info` to print live paths and cluster names from your current `forge.yaml`
