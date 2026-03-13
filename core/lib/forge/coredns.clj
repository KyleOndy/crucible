(ns lib.forge.coredns
  "Patch per-cluster CoreDNS to forward forge.test queries to the forge-dns container"
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [lib.forge.shell :as shell]
    [lib.result :as result]))


(def ^:private forge-block-marker "forge.test:53")


(defn- forge-test-server-block
  "Return the CoreDNS server block that forwards forge.test queries to dns-ip."
  [dns-ip]
  (str "\nforge.test:53 {\n"
       "    forward . " dns-ip "\n"
       "    cache 30\n"
       "}\n"))


(defn smoke-test-coredns
  "Run a one-shot busybox pod in the cluster and verify it can resolve forge.test.
  expected-ip is the address that forge.test should resolve to.
  Returns result/success or result/failure."
  [expected-ip kubeconfig]
  (println (str "  Running DNS smoke test (forge.test -> " expected-ip ")"))
  (let [res (shell/run-cmd "kubectl" "run" "dns-smoke-test"
                           "--rm" "-i" "--restart=Never"
                           "--image=busybox"
                           "--kubeconfig" kubeconfig
                           "--timeout=60s"
                           "--" "nslookup" "forge.test")]
    (cond
      (result/failure? res)
      res

      (str/includes? (:stdout (:result res)) expected-ip)
      (do
        (println (str "  DNS smoke test passed: forge.test -> " expected-ip))
        (result/success {:action :smoke-ok :resolved expected-ip}))

      :else
      (result/failure :unexpected
                      (str "forge.test did not resolve to " expected-ip)
                      {:output (:stdout (:result res)) :expected expected-ip}))))


(defn patch-coredns
  "Patch the CoreDNS ConfigMap in the given cluster to forward forge.test to dns-ip.
  Idempotent — skips if the forge.test block is already present.
  Restarts CoreDNS pods after patching.
  Returns result/success or result/failure."
  [dns-ip kubeconfig]
  (let [get-res (shell/run-cmd "kubectl" "get" "configmap" "coredns"
                               "-n" "kube-system"
                               "--kubeconfig" kubeconfig
                               "-o" "jsonpath={.data.Corefile}")]
    (if (result/failure? get-res)
      get-res
      (let [corefile (:stdout (:result get-res))]
        (if (str/includes? corefile forge-block-marker)
          (do
            (println "  CoreDNS already has forge.test block, skipping")
            (result/success {:action :already-patched}))
          (let [patched-corefile (str corefile (forge-test-server-block dns-ip))
                patch-json (json/generate-string {:data {:Corefile patched-corefile}})
                patch-res (shell/run-cmd "kubectl" "patch" "configmap" "coredns"
                                         "-n" "kube-system"
                                         "--type" "merge"
                                         "--patch" patch-json
                                         "--kubeconfig" kubeconfig)]
            (if (result/failure? patch-res)
              patch-res
              (let [restart-res (shell/run-cmd "kubectl" "rollout" "restart"
                                               "deployment/coredns"
                                               "-n" "kube-system"
                                               "--kubeconfig" kubeconfig)]
                (if (result/success? restart-res)
                  (do
                    (println "  CoreDNS patched and restarted")
                    (result/success {:action :patched}))
                  restart-res)))))))))
