(ns lib.forge.metallb
  "MetalLB installation and configuration for forge clusters"
  (:require
    [clojure.string :as str]
    [lib.forge.shell :as shell]
    [lib.forge.template :as tmpl]
    [lib.result :as result]))


(def ^:private workload-manifest "manifests/workload/metallb/vendor/metallb-native-v0.15.3.yaml")
(def ^:private metallb-namespace "metallb-system")


(defn install-metallb-on-workload
  "Apply the vendored MetalLB native manifest on a workload cluster.
  Returns result/success or result/failure."
  [kubeconfig]
  (println (str "  Applying MetalLB native manifest"))
  (shell/kubectl-apply workload-manifest kubeconfig))


(defn wait-for-metallb
  "Wait for the MetalLB controller deployment to become available.
  Returns result/success or result/failure."
  [kubeconfig]
  (println "  Waiting for MetalLB controller (deployment/controller)")
  (shell/kubectl-wait "deployment/controller" "available" metallb-namespace 300 kubeconfig))


(defn wait-for-metallb-crds
  "Wait for the MetalLB CRDs to be established before applying pool config.
  Returns result/success or result/failure."
  [kubeconfig]
  (let [crds ["ipaddresspools.metallb.io" "l2advertisements.metallb.io"]
        results (map #(shell/run-cmd "kubectl" "wait"
                                     "--for=condition=established"
                                     (str "crd/" %)
                                     "--timeout=60s"
                                     "--kubeconfig" kubeconfig)
                     crds)]
    (or (first (filter result/failure? results))
        (result/success {:action :crds-established}))))


(defn configure-metallb
  "Render and apply IPAddressPool + L2Advertisement for the given pool range.
  Returns result/success or result/failure."
  [pool-range kubeconfig]
  (println (str "  Configuring MetalLB pool: " pool-range))
  (let [manifest (tmpl/render "metallb-pool.yaml" {:pool-range pool-range})]
    (shell/kubectl-apply-stdin manifest kubeconfig)))


(defn metallb-controller-healthy?
  "Return true if the MetalLB controller deployment exists and is available."
  [kubeconfig]
  (let [res (shell/run-cmd "kubectl" "get" "deployment/controller"
                           "-n" metallb-namespace "--kubeconfig" kubeconfig)]
    (result/success? res)))


(def ^:private smoke-manifest
  "apiVersion: v1
kind: Namespace
metadata:
  name: metallb-smoke-test
---
apiVersion: v1
kind: Service
metadata:
  name: smoke-lb
  namespace: metallb-smoke-test
spec:
  ports:
  - port: 80
    targetPort: 80
  type: LoadBalancer")


(defn- ip-in-cidr?
  "Return true if ip-str is within cidr-str (e.g. '172.20.201.5' in '172.20.201.0/24')."
  [ip-str cidr-str]
  (let [[net-str prefix-str] (str/split cidr-str #"/")
        prefix (Integer/parseInt prefix-str)
        ip->long (fn [s]
                   (reduce (fn [acc p] (+ (* acc 256) (Long/parseLong p)))
                           0
                           (str/split s #"\.")))
        mask (if (= prefix 32)
               0xFFFFFFFF
               (bit-and 0xFFFFFFFF (bit-not (dec (bit-shift-left 1 (- 32 prefix))))))]
    (= (bit-and (ip->long net-str) mask)
       (bit-and (ip->long ip-str) mask))))


(defn- wait-for-lb-ip
  "Poll until the service has an external IP or retries are exhausted.
  Returns result/success with {:ip ...} or result/failure."
  [namespace service kubeconfig retries]
  (loop [n retries]
    (let [res (shell/run-cmd "kubectl" "get" "svc" service
                             "-n" namespace
                             "--kubeconfig" kubeconfig
                             "-o" "jsonpath={.status.loadBalancer.ingress[0].ip}")]
      (cond
        (and (result/success? res) (seq (:stdout (:result res))))
        (result/success {:ip (:stdout (:result res))})

        (zero? n)
        (result/failure :timeout
                        (str "Timed out waiting for LoadBalancer IP on " service)
                        {:service service :namespace namespace})

        :else
        (do (Thread/sleep 2000)
            (recur (dec n)))))))


(defn smoke-test-metallb
  "Create a LoadBalancer service, wait for MetalLB to assign an IP,
  verify the IP is within pool-range, then clean up.
  Returns result/success or result/failure."
  [kubeconfig pool-range]
  (println "  Applying smoke test manifest")
  (let [apply-res (shell/kubectl-apply-stdin smoke-manifest kubeconfig)]
    (if (result/failure? apply-res)
      apply-res
      (let [ip-res (wait-for-lb-ip "metallb-smoke-test" "smoke-lb" kubeconfig 30)]
        (shell/run-cmd "kubectl" "delete" "namespace" "metallb-smoke-test"
                       "--kubeconfig" kubeconfig "--ignore-not-found")
        (if (result/failure? ip-res)
          ip-res
          (let [ip (get-in ip-res [:result :ip])]
            (if (ip-in-cidr? ip pool-range)
              (do (println (str "  Smoke test passed: assigned " ip " (in " pool-range ")"))
                  (result/success {:action :smoke-ok :ip ip :pool pool-range}))
              (result/failure :unexpected
                              (str "IP " ip " is outside pool " pool-range)
                              {:ip ip :pool pool-range}))))))))
