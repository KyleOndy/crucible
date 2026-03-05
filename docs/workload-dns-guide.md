# Workload Cluster DNS Guide

This guide explains how forge routes DNS to workload clusters and what you need to deploy in a workload cluster to expose services via `*.forge.test`.

## How Forge DNS Routing Works

Traffic flows through three layers:

```
Browser / curl
    │  *.forge.test
    ▼
dnsmasq  (host system)
    │  *.forge.test → 127.0.0.1
    ▼
Caddy  (Docker container on host network)
    │  *.forge-1.forge.test → forge-1-control-plane:80
    │  *.forge-2.forge.test → forge-2-control-plane:80
    │  argocd.forge.test    → forge-mgmt-control-plane:80
    ▼
Ingress controller  (running in the Kind cluster, bound to hostPort 80)
    │
    ▼
Kubernetes Service → Pod
```

**dnsmasq** resolves all `*.forge.test` names to `127.0.0.1`, so every subdomain reaches Caddy on the host.

**Caddy** inspects the `Host` header and reverse-proxies to the appropriate Kind control-plane container. Caddy and the Kind containers share a Docker bridge network, so `forge-1-control-plane` is a resolvable hostname inside that network.

The Caddy configuration is generated from `forge.yaml` at `forge up` time and lives at `.forge/gateway/Caddyfile`. A workload cluster entry looks like:

```
http://*.forge-1.forge.test {
  reverse_proxy forge-1-control-plane:80
}
```

**Nothing is listening on port 80** of the control-plane container by default — that is what you must provide via an ingress controller.

## DNS Convention

```
<service>.<cluster-name>.forge.test
```

Examples using the default `forge.yaml`:

| URL | Routes to |
|-----|-----------|
| `myapp.forge-1.forge.test` | ingress on `forge-1` cluster |
| `api.forge-2.forge.test` | ingress on `forge-2` cluster |
| `argocd.forge.test` | ArgoCD on the management cluster |

No dnsmasq changes are needed — the existing wildcard `*.forge.test → 127.0.0.1` covers all subdomains automatically.

## What You Need in a Workload Cluster

An ingress controller that binds to **hostPort 80** on the control-plane node. This is the socket that Caddy proxies to.

### Option A: ingress-nginx (recommended)

This is the same pattern used by the forge management cluster for ArgoCD.

```bash
helm install ingress-nginx ingress-nginx \
  --repo https://kubernetes.github.io/ingress-nginx \
  --namespace ingress-nginx --create-namespace \
  --set controller.hostPort.enabled=true \
  --set controller.service.type=ClusterIP \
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

If you prefer the Gateway API, deploy Envoy Gateway and configure it to bind port 80 on the host.

```bash
helm install eg oci://docker.io/envoyproxy/gateway-helm \
  --version v1.2.1 \
  --namespace envoy-gateway-system --create-namespace
```

Create a `GatewayClass` and `Gateway` that uses hostPort 80:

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

Note: Envoy Gateway requires additional configuration to use `hostPort` — consult the [Envoy Gateway docs](https://gateway.envoyproxy.io/docs/) for the specific `EnvoyProxy` infrastructure configuration needed to bind to the node's port 80.

### Option C: Raw Envoy (DaemonSet)

Deploy a minimal Envoy proxy as a `DaemonSet` with `hostNetwork: true` or `hostPort: 80`. Configure it via `xDS` or a static bootstrap config to route based on the `Host` header to your services.

This approach gives maximum flexibility but requires manual Envoy configuration.

## Verifying the Routing Chain

Check each layer when debugging:

```bash
# 1. DNS resolves to 127.0.0.1
dig myapp.forge-1.forge.test

# 2. Caddy is running
docker ps | grep forge-gateway

# 3. Caddy config has the cluster entry
cat .forge/gateway/Caddyfile

# 4. Ingress controller pod is running on the right node
kubectl get pods -n ingress-nginx -o wide

# 5. End-to-end test
curl -v http://myapp.forge-1.forge.test
```

If `curl` returns `502 Bad Gateway`, Caddy is running but nothing is listening on port 80 in the cluster — deploy an ingress controller.

If `curl` hangs or returns a connection error, check that Caddy is running (`docker ps`).

## Related Docs

- [`setup-guide.md`](setup-guide.md) — Initial forge setup and configuration
- Run `bb crucible forge claude-info` to print live paths and cluster names from your current `forge.yaml`
