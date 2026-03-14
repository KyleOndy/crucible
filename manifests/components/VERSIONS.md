# Component Versions

| Component              | Chart                                           | Version  | Generated                      |
|------------------------|-------------------------------------------------|----------|--------------------------------|
| ingress-nginx          | ingress-nginx/ingress-nginx                     | 4.12.0   | `helm template ingress-nginx ingress-nginx/ingress-nginx --version 4.12.0 --namespace ingress-nginx` |
| kube-prometheus-stack  | prometheus-community/kube-prometheus-stack      | 82.10.3  | `helm template kube-prometheus-stack prometheus-community/kube-prometheus-stack --version 82.10.3 --namespace monitoring --include-crds --set alertmanager.enabled=false --set grafana.enabled=true --set grafana.sidecar.datasources.enabled=true --set prometheusOperator.enabled=true --set nodeExporter.enabled=true --set kubeStateMetrics.enabled=true` |

## Updating a Component

Re-run the helm template command with the new version, replacing the vendored file:

```bash
helm repo update

# ingress-nginx (ingress-nginx repo)
helm template ingress-nginx ingress-nginx/ingress-nginx \
  --version <NEW_VERSION> \
  --namespace ingress-nginx \
  > manifests/components/ingress-nginx/vendor/ingress-nginx-<NEW_VERSION>.yaml

# kube-prometheus-stack (prometheus-community repo)
helm template kube-prometheus-stack prometheus-community/kube-prometheus-stack \
  --version <NEW_VERSION> \
  --namespace monitoring \
  --include-crds \
  --set alertmanager.enabled=false \
  --set grafana.enabled=true \
  --set grafana.sidecar.datasources.enabled=true \
  --set prometheusOperator.enabled=true \
  --set nodeExporter.enabled=true \
  --set kubeStateMetrics.enabled=true \
  > manifests/components/kube-prometheus-stack/base/vendor/kube-prometheus-stack-<NEW_VERSION>.yaml
```

Then update the manifest path in `core/lib/forge/components.clj` (or `kustomization.yaml` for
kustomize-based components) and the version in this table.
