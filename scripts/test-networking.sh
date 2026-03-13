#!/usr/bin/env bash
# End-to-end networking validation for forge-1 and forge-2.
# Tests MetalLB IP assignment, ingress routing, host DNS, and cross-cluster connectivity.
#
# Usage: ./scripts/test-networking.sh [--no-cleanup]

set -euo pipefail

CLEANUP=true
if [[ "${1:-}" == "--no-cleanup" ]]; then
  CLEANUP=false
fi

KUBECONFIG_DIR="${HOME}/.kube/configs"
FORGE1_KUBECONFIG="${KUBECONFIG_DIR}/forge-1"
FORGE2_KUBECONFIG="${KUBECONFIG_DIR}/forge-2"
FORGE1_IP="172.20.201.1"
FORGE2_IP="172.20.202.1"

PASS=0
FAIL=0

pass() { echo "  PASS: $*"; (( PASS += 1 )); }
fail() { echo "  FAIL: $*"; (( FAIL += 1 )); }

check() {
  local desc="$1"
  local expected="$2"
  local actual="$3"
  if echo "$actual" | grep -qF "$expected"; then
    pass "$desc"
  else
    fail "$desc — expected '$expected', got: $actual"
  fi
}

# ── Phase 1: Install ingress-nginx ──────────────────────────────────────────

echo "==> Phase 1: Installing ingress-nginx"

install_ingress() {
  local cluster="$1"
  local ip="$2"
  local kubeconfig="${KUBECONFIG_DIR}/${cluster}"

  if helm status ingress-nginx --namespace ingress-nginx --kubeconfig "$kubeconfig" &>/dev/null; then
    echo "  ingress-nginx already installed on ${cluster}, skipping"
    return
  fi

  echo "  Installing ingress-nginx on ${cluster} (${ip})"
  helm install ingress-nginx ingress-nginx \
    --repo https://kubernetes.github.io/ingress-nginx \
    --namespace ingress-nginx --create-namespace \
    --set controller.service.type=LoadBalancer \
    --set controller.watchIngressWithoutClass=true \
    --set "controller.service.annotations.metallb\.universe\.tf/loadBalancerIPs=${ip}" \
    --kubeconfig "$kubeconfig"
}

install_ingress forge-1 "$FORGE1_IP" &
install_ingress forge-2 "$FORGE2_IP" &
wait

echo "  Waiting for ingress-nginx controllers to be ready..."
kubectl wait --namespace ingress-nginx \
  --for=condition=ready pod \
  --selector=app.kubernetes.io/component=controller \
  --timeout=180s \
  --kubeconfig "$FORGE1_KUBECONFIG" &
kubectl wait --namespace ingress-nginx \
  --for=condition=ready pod \
  --selector=app.kubernetes.io/component=controller \
  --timeout=180s \
  --kubeconfig "$FORGE2_KUBECONFIG" &
wait
echo "  Ingress controllers ready."

# ── Phase 2: Deploy hello-world app ─────────────────────────────────────────

echo "==> Phase 2: Deploying hello-world apps"

deploy_hello() {
  local cluster="$1"
  local kubeconfig="${KUBECONFIG_DIR}/${cluster}"

  echo "  Deploying hello-world on ${cluster}"
  kubectl apply --kubeconfig "$kubeconfig" -f - <<EOF
apiVersion: v1
kind: ConfigMap
metadata:
  name: hello-content
  namespace: default
data:
  index.html: |
    Hello from ${cluster}!
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: hello
  namespace: default
spec:
  replicas: 1
  selector:
    matchLabels:
      app: hello
  template:
    metadata:
      labels:
        app: hello
    spec:
      containers:
        - name: nginx
          image: nginx:alpine
          ports:
            - containerPort: 80
          volumeMounts:
            - name: content
              mountPath: /usr/share/nginx/html
      volumes:
        - name: content
          configMap:
            name: hello-content
---
apiVersion: v1
kind: Service
metadata:
  name: hello
  namespace: default
spec:
  selector:
    app: hello
  ports:
    - port: 80
      targetPort: 80
---
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: hello
  namespace: default
spec:
  ingressClassName: nginx
  rules:
    - host: hello.${cluster}.forge.test
      http:
        paths:
          - path: /
            pathType: Prefix
            backend:
              service:
                name: hello
                port:
                  number: 80
EOF
}

deploy_hello forge-1 &
deploy_hello forge-2 &
wait

echo "  Waiting for hello deployments to roll out..."
kubectl rollout status deployment/hello --namespace default --timeout=120s \
  --kubeconfig "$FORGE1_KUBECONFIG" &
kubectl rollout status deployment/hello --namespace default --timeout=120s \
  --kubeconfig "$FORGE2_KUBECONFIG" &
wait

echo "  Waiting for ingress addresses to be assigned..."
wait_for_ingress() {
  local cluster="$1"
  local kubeconfig="${KUBECONFIG_DIR}/${cluster}"
  local deadline=$((SECONDS + 120))
  while (( SECONDS < deadline )); do
    local addr
    addr=$(kubectl get ingress hello -n default \
      -o jsonpath='{.status.loadBalancer.ingress[0].ip}' \
      --kubeconfig "$kubeconfig" 2>/dev/null || true)
    if [[ -n "$addr" ]]; then
      echo "  ${cluster} ingress ready at ${addr}"
      return
    fi
    sleep 2
  done
  echo "  WARNING: ${cluster} ingress address never appeared"
}
wait_for_ingress forge-1 &
wait_for_ingress forge-2 &
wait
echo "  Deployments ready."

# ── Phase 3: Test matrix ─────────────────────────────────────────────────────

echo "==> Phase 3: Running test matrix"

echo "  Test 1: Host -> forge-1 via DNS"
OUT=$(curl -sf --max-time 10 "http://hello.forge-1.forge.test" 2>&1 || echo "CURL_ERROR: $?")
check "Host -> forge-1 via DNS" "Hello from forge-1!" "$OUT"

echo "  Test 2: Host -> forge-2 via DNS"
OUT=$(curl -sf --max-time 10 "http://hello.forge-2.forge.test" 2>&1 || echo "CURL_ERROR: $?")
check "Host -> forge-2 via DNS" "Hello from forge-2!" "$OUT"

echo "  Test 3: Host -> forge-1 via IP + Host header"
OUT=$(curl -sf --max-time 10 -H "Host: hello.forge-1.forge.test" "http://${FORGE1_IP}" 2>&1 || echo "CURL_ERROR: $?")
check "Host -> forge-1 via IP + Host header" "Hello from forge-1!" "$OUT"

echo "  Test 4: Host -> forge-2 via IP + Host header"
OUT=$(curl -sf --max-time 10 -H "Host: hello.forge-2.forge.test" "http://${FORGE2_IP}" 2>&1 || echo "CURL_ERROR: $?")
check "Host -> forge-2 via IP + Host header" "Hello from forge-2!" "$OUT"

echo "  Test 5: forge-1 pod -> forge-2 (cross-cluster)"
OUT=$(kubectl run curl-test --rm -i --restart=Never \
  --image=curlimages/curl \
  --kubeconfig "$FORGE1_KUBECONFIG" \
  -- curl -sf --max-time 10 -H "Host: hello.forge-2.forge.test" "http://${FORGE2_IP}" 2>&1 || echo "KUBECTL_ERROR: $?")
check "forge-1 pod -> forge-2" "Hello from forge-2!" "$OUT"

echo "  Test 6: forge-2 pod -> forge-1 (cross-cluster)"
OUT=$(kubectl run curl-test --rm -i --restart=Never \
  --image=curlimages/curl \
  --kubeconfig "$FORGE2_KUBECONFIG" \
  -- curl -sf --max-time 10 -H "Host: hello.forge-1.forge.test" "http://${FORGE1_IP}" 2>&1 || echo "KUBECTL_ERROR: $?")
check "forge-2 pod -> forge-1" "Hello from forge-1!" "$OUT"

echo "  Test 7: forge-1 and forge-2 serve distinct content"
OUT1=$(curl -sf --max-time 10 "http://hello.forge-1.forge.test" 2>&1 || echo "CURL_ERROR")
OUT2=$(curl -sf --max-time 10 "http://hello.forge-2.forge.test" 2>&1 || echo "CURL_ERROR")
if [[ "$OUT1" != "$OUT2" ]]; then
  pass "forge-1 and forge-2 serve distinct content"
else
  fail "forge-1 and forge-2 serve identical content: '$OUT1'"
fi

# ── Phase 4: Cleanup ─────────────────────────────────────────────────────────

if $CLEANUP; then
  echo "==> Phase 4: Cleaning up"

  cleanup_cluster() {
    local cluster="$1"
    local kubeconfig="${KUBECONFIG_DIR}/${cluster}"
    echo "  Removing hello-world from ${cluster}"
    kubectl delete ingress,service,deployment,configmap hello hello-content \
      --namespace default --ignore-not-found \
      --kubeconfig "$kubeconfig" 2>/dev/null || true
    kubectl delete ingress hello --namespace default --ignore-not-found \
      --kubeconfig "$kubeconfig" 2>/dev/null || true
    echo "  Uninstalling ingress-nginx from ${cluster}"
    helm uninstall ingress-nginx --namespace ingress-nginx \
      --kubeconfig "$kubeconfig" 2>/dev/null || true
    kubectl delete namespace ingress-nginx --ignore-not-found \
      --kubeconfig "$kubeconfig" 2>/dev/null || true
  }

  cleanup_cluster forge-1 &
  cleanup_cluster forge-2 &
  wait
  echo "  Cleanup complete."
else
  echo "==> Phase 4: Skipping cleanup (--no-cleanup)"
fi

# ── Phase 5: Install Envoy Gateway ───────────────────────────────────────────

echo "==> Phase 5: Installing Envoy Gateway"

install_envoy_gw() {
  local cluster="$1"
  local kubeconfig="${KUBECONFIG_DIR}/${cluster}"

  if helm status eg --namespace envoy-gateway-system --kubeconfig "$kubeconfig" &>/dev/null; then
    echo "  Envoy Gateway already installed on ${cluster}, skipping"
    return
  fi

  echo "  Installing Envoy Gateway on ${cluster}"
  helm install eg oci://docker.io/envoyproxy/gateway-helm \
    --version v1.6.1 \
    --namespace envoy-gateway-system --create-namespace \
    --kubeconfig "$kubeconfig"
}

install_envoy_gw forge-1 &
install_envoy_gw forge-2 &
wait

echo "  Waiting for envoy-gateway deployments to be ready..."
kubectl wait --namespace envoy-gateway-system \
  --for=condition=Available deployment/envoy-gateway \
  --timeout=300s \
  --kubeconfig "$FORGE1_KUBECONFIG" &
kubectl wait --namespace envoy-gateway-system \
  --for=condition=Available deployment/envoy-gateway \
  --timeout=300s \
  --kubeconfig "$FORGE2_KUBECONFIG" &
wait
echo "  Envoy Gateway ready."

# ── Phase 6: Deploy hello-world with Gateway API ──────────────────────────────

echo "==> Phase 6: Deploying hello-world with Gateway API"

deploy_hello_gw() {
  local cluster="$1"
  local ip="$2"
  local kubeconfig="${KUBECONFIG_DIR}/${cluster}"

  echo "  Deploying hello-world (Gateway API) on ${cluster}"
  kubectl apply --kubeconfig "$kubeconfig" -f - <<EOF
apiVersion: gateway.envoyproxy.io/v1alpha1
kind: EnvoyProxy
metadata:
  name: custom-proxy-config
  namespace: envoy-gateway-system
spec:
  provider:
    type: Kubernetes
    kubernetes:
      envoyService:
        annotations:
          metallb.universe.tf/loadBalancerIPs: "${ip}"
---
apiVersion: gateway.networking.k8s.io/v1
kind: GatewayClass
metadata:
  name: eg
spec:
  controllerName: gateway.envoyproxy.io/gatewayclass-controller
  parametersRef:
    group: gateway.envoyproxy.io
    kind: EnvoyProxy
    name: custom-proxy-config
    namespace: envoy-gateway-system
---
apiVersion: gateway.networking.k8s.io/v1
kind: Gateway
metadata:
  name: eg
  namespace: default
spec:
  gatewayClassName: eg
  listeners:
    - name: http
      protocol: HTTP
      port: 80
---
apiVersion: v1
kind: ConfigMap
metadata:
  name: hello-content
  namespace: default
data:
  index.html: |
    Hello from ${cluster}!
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: hello
  namespace: default
spec:
  replicas: 1
  selector:
    matchLabels:
      app: hello
  template:
    metadata:
      labels:
        app: hello
    spec:
      containers:
        - name: nginx
          image: nginx:alpine
          ports:
            - containerPort: 80
          volumeMounts:
            - name: content
              mountPath: /usr/share/nginx/html
      volumes:
        - name: content
          configMap:
            name: hello-content
---
apiVersion: v1
kind: Service
metadata:
  name: hello
  namespace: default
spec:
  selector:
    app: hello
  ports:
    - port: 80
      targetPort: 80
---
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: hello
  namespace: default
spec:
  parentRefs:
    - name: eg
      namespace: default
  hostnames:
    - "hello.${cluster}.forge.test"
  rules:
    - matches:
        - path:
            type: PathPrefix
            value: /
      backendRefs:
        - name: hello
          port: 80
EOF
}

deploy_hello_gw forge-1 "$FORGE1_IP" &
deploy_hello_gw forge-2 "$FORGE2_IP" &
wait

echo "  Waiting for hello deployments to roll out..."
kubectl rollout status deployment/hello --namespace default --timeout=120s \
  --kubeconfig "$FORGE1_KUBECONFIG" &
kubectl rollout status deployment/hello --namespace default --timeout=120s \
  --kubeconfig "$FORGE2_KUBECONFIG" &
wait

echo "  Waiting for gateway addresses to be assigned..."
wait_for_gateway() {
  local cluster="$1"
  local kubeconfig="${KUBECONFIG_DIR}/${cluster}"
  local deadline=$((SECONDS + 120))
  while (( SECONDS < deadline )); do
    local addr
    addr=$(kubectl get gateway eg -n default \
      -o jsonpath='{.status.addresses[0].value}' \
      --kubeconfig "$kubeconfig" 2>/dev/null || true)
    if [[ -n "$addr" ]]; then
      echo "  ${cluster} gateway ready at ${addr}"
      return
    fi
    sleep 2
  done
  echo "  WARNING: ${cluster} gateway address never appeared"
}
wait_for_gateway forge-1 &
wait_for_gateway forge-2 &
wait

echo "  Waiting for envoy proxy pods to be ready..."
wait_for_envoy_proxy() {
  local cluster="$1"
  local kubeconfig="${KUBECONFIG_DIR}/${cluster}"
  local deadline=$((SECONDS + 120))
  while (( SECONDS < deadline )); do
    local pods
    pods=$(kubectl get pods -n envoy-gateway-system \
      -l 'gateway.envoyproxy.io/owning-gateway-name=eg' \
      --kubeconfig "$kubeconfig" -o name 2>/dev/null | head -1 || true)
    if [[ -n "$pods" ]]; then
      kubectl wait pod -n envoy-gateway-system \
        -l 'gateway.envoyproxy.io/owning-gateway-name=eg' \
        --for=condition=ready --timeout=60s \
        --kubeconfig "$kubeconfig" 2>/dev/null && \
        echo "  ${cluster} envoy proxy ready" && return
    fi
    sleep 2
  done
  echo "  WARNING: ${cluster} envoy proxy never became ready"
}
wait_for_envoy_proxy forge-1 &
wait_for_envoy_proxy forge-2 &
wait
echo "  Gateway API deployments ready."

# ── Phase 7: Envoy Gateway test matrix ───────────────────────────────────────

echo "==> Phase 7: Running Envoy Gateway test matrix"

echo "  Test 8: [GW] Host -> forge-1 via DNS"
OUT=$(curl -sf --max-time 10 "http://hello.forge-1.forge.test" 2>&1 || echo "CURL_ERROR: $?")
check "[GW] Host -> forge-1 via DNS" "Hello from forge-1!" "$OUT"

echo "  Test 9: [GW] Host -> forge-2 via DNS"
OUT=$(curl -sf --max-time 10 "http://hello.forge-2.forge.test" 2>&1 || echo "CURL_ERROR: $?")
check "[GW] Host -> forge-2 via DNS" "Hello from forge-2!" "$OUT"

echo "  Test 10: [GW] Host -> forge-1 via IP + Host header"
OUT=$(curl -sf --max-time 10 -H "Host: hello.forge-1.forge.test" "http://${FORGE1_IP}" 2>&1 || echo "CURL_ERROR: $?")
check "[GW] Host -> forge-1 via IP + Host header" "Hello from forge-1!" "$OUT"

echo "  Test 11: [GW] Host -> forge-2 via IP + Host header"
OUT=$(curl -sf --max-time 10 -H "Host: hello.forge-2.forge.test" "http://${FORGE2_IP}" 2>&1 || echo "CURL_ERROR: $?")
check "[GW] Host -> forge-2 via IP + Host header" "Hello from forge-2!" "$OUT"

echo "  Test 12: [GW] forge-1 pod -> forge-2 (cross-cluster)"
OUT=$(kubectl run curl-test-gw --rm -i --restart=Never \
  --image=curlimages/curl \
  --kubeconfig "$FORGE1_KUBECONFIG" \
  -- curl -sf --max-time 10 -H "Host: hello.forge-2.forge.test" "http://${FORGE2_IP}" 2>&1 || echo "KUBECTL_ERROR: $?")
check "[GW] forge-1 pod -> forge-2" "Hello from forge-2!" "$OUT"

echo "  Test 13: [GW] forge-2 pod -> forge-1 (cross-cluster)"
OUT=$(kubectl run curl-test-gw --rm -i --restart=Never \
  --image=curlimages/curl \
  --kubeconfig "$FORGE2_KUBECONFIG" \
  -- curl -sf --max-time 10 -H "Host: hello.forge-1.forge.test" "http://${FORGE1_IP}" 2>&1 || echo "KUBECTL_ERROR: $?")
check "[GW] forge-2 pod -> forge-1" "Hello from forge-1!" "$OUT"

echo "  Test 14: [GW] forge-1 and forge-2 serve distinct content"
OUT1=$(curl -sf --max-time 10 "http://hello.forge-1.forge.test" 2>&1 || echo "CURL_ERROR")
OUT2=$(curl -sf --max-time 10 "http://hello.forge-2.forge.test" 2>&1 || echo "CURL_ERROR")
if [[ "$OUT1" != "$OUT2" ]]; then
  pass "[GW] forge-1 and forge-2 serve distinct content"
else
  fail "[GW] forge-1 and forge-2 serve identical content: '$OUT1'"
fi

# ── Phase 8: Cleanup Envoy Gateway ───────────────────────────────────────────

if $CLEANUP; then
  echo "==> Phase 8: Cleaning up Envoy Gateway"

  cleanup_gw_cluster() {
    local cluster="$1"
    local kubeconfig="${KUBECONFIG_DIR}/${cluster}"
    echo "  Removing Gateway API resources from ${cluster}"
    kubectl delete httproute hello --namespace default --ignore-not-found \
      --kubeconfig "$kubeconfig" 2>/dev/null || true
    kubectl delete gateway eg --namespace default --ignore-not-found \
      --kubeconfig "$kubeconfig" 2>/dev/null || true
    kubectl delete gatewayclass eg --ignore-not-found \
      --kubeconfig "$kubeconfig" 2>/dev/null || true
    kubectl delete envoyproxy custom-proxy-config --namespace envoy-gateway-system --ignore-not-found \
      --kubeconfig "$kubeconfig" 2>/dev/null || true
    echo "  Removing hello-world from ${cluster}"
    kubectl delete service,deployment,configmap hello hello-content \
      --namespace default --ignore-not-found \
      --kubeconfig "$kubeconfig" 2>/dev/null || true
    echo "  Uninstalling Envoy Gateway from ${cluster}"
    helm uninstall eg --namespace envoy-gateway-system \
      --kubeconfig "$kubeconfig" 2>/dev/null || true
    kubectl delete namespace envoy-gateway-system --ignore-not-found \
      --kubeconfig "$kubeconfig" 2>/dev/null || true
  }

  cleanup_gw_cluster forge-1 &
  cleanup_gw_cluster forge-2 &
  wait
  echo "  Envoy Gateway cleanup complete."
else
  echo "==> Phase 8: Skipping Envoy Gateway cleanup (--no-cleanup)"
fi

# ── Phase 9: In-cluster DNS tests ────────────────────────────────────────────

echo "==> Phase 9: In-cluster DNS tests (requires forge-dns + CoreDNS patch)"

FORGEMGMT_KUBECONFIG="${KUBECONFIG_DIR}/forge-mgmt"
FORGE1_INGRESS_IP="172.20.201.1"
FORGEMGMT_INGRESS_IP="172.20.200.1"

echo "  Test 15: [DNS] forge-1 pod resolves hello.forge-1.forge.test (intra-cluster)"
OUT=$(kubectl run dns-test-1 --rm -i --restart=Never \
  --image=busybox --timeout=60s \
  --kubeconfig "$FORGE1_KUBECONFIG" \
  -- nslookup hello.forge-1.forge.test 2>&1 || echo "KUBECTL_ERROR: $?")
check "[DNS] forge-1 pod resolves hello.forge-1.forge.test" "$FORGE1_INGRESS_IP" "$OUT"

echo "  Test 16: [DNS] forge-1 pod resolves grafana.forge.test (cross-cluster to mgmt)"
OUT=$(kubectl run dns-test-2 --rm -i --restart=Never \
  --image=busybox --timeout=60s \
  --kubeconfig "$FORGE1_KUBECONFIG" \
  -- nslookup grafana.forge.test 2>&1 || echo "KUBECTL_ERROR: $?")
check "[DNS] forge-1 pod resolves grafana.forge.test" "$FORGEMGMT_INGRESS_IP" "$OUT"

echo "  Test 17: [DNS] forge-mgmt pod resolves hello.forge-1.forge.test (cross-cluster to workload)"
OUT=$(kubectl run dns-test-3 --rm -i --restart=Never \
  --image=busybox --timeout=60s \
  --kubeconfig "$FORGEMGMT_KUBECONFIG" \
  -- nslookup hello.forge-1.forge.test 2>&1 || echo "KUBECTL_ERROR: $?")
check "[DNS] forge-mgmt pod resolves hello.forge-1.forge.test" "$FORGE1_INGRESS_IP" "$OUT"

# ── Summary ───────────────────────────────────────────────────────────────────

echo ""
echo "Results: ${PASS} passed, ${FAIL} failed"
if (( FAIL > 0 )); then
  exit 1
fi
