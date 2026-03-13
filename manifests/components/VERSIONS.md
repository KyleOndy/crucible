# Component Versions

| Component              | Chart                                           | Version  | Generated                      |
|------------------------|-------------------------------------------------|----------|--------------------------------|
| kube-prometheus-stack  | prometheus-community/kube-prometheus-stack      | 82.10.3  | `helm template kube-prometheus-stack prometheus-community/kube-prometheus-stack --version 82.10.3 --namespace monitoring --include-crds --set alertmanager.enabled=false --set grafana.enabled=true --set grafana.sidecar.datasources.enabled=true --set prometheusOperator.enabled=true --set nodeExporter.enabled=true --set kubeStateMetrics.enabled=true` |

## Updating a Component

Re-run the helm template command with the new version, replacing the vendored file:

```bash
helm repo update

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

Then update the resource reference in `manifests/components/kube-prometheus-stack/base/kustomization.yaml`
and the version in this table.
