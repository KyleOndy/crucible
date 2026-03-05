(ns lib.forge.orchestrator
  "Sequenced up/down/nuke operations for forge"
  (:require
    [lib.config :as config]
    [lib.forge.argocd :as argocd]
    [lib.forge.cluster :as cluster]
    [lib.forge.config :as forge-config]
    [lib.forge.connectivity :as connectivity]
    [lib.forge.dns :as dns]
    [lib.forge.ingress :as ingress]
    [lib.forge.kubeconfig :as kubeconfig]
    [lib.forge.metallb :as metallb]
    [lib.forge.mirrors :as mirrors]
    [lib.forge.network :as network]
    [lib.forge.pre-push :as pre-push]
    [lib.result :as result]))


(defn- step-prefix
  []
  (if (config/terminal-supports-color?)
    (config/blue "==>")
    "==>"))


(defn- run-steps
  "Execute a sequence of [label thunk] pairs, stopping on first failure.
  Prints each label before running its thunk. Collects :warnings from step
  results and re-prints them at the end.
  Returns result/success or result/failure."
  [steps]
  (loop [remaining steps
         all-warnings []]
    (if (empty? remaining)
      (do
        (when (seq all-warnings)
          (println (str "\n" (step-prefix) " Warnings"))
          (doseq [w all-warnings]
            (println (str "  " (if (config/terminal-supports-color?)
                                 (config/yellow (str "⚠ " w))
                                 (str "WARNING: " w))))))
        (result/success {:action :all-steps-ok}))
      (let [[label thunk] (first remaining)
            _ (println (str "\n" (step-prefix) " " label))
            res (thunk)]
        (if (result/failure? res)
          (do
            (when (config/terminal-supports-color?)
              (println (config/red (str "  Failed: " label))))
            res)
          (recur (rest remaining)
                 (into all-warnings (get-in res [:result :warnings] []))))))))


(defn- load-cfg
  "Load and validate config, returning [cfg nil] or [nil error-result]."
  []
  (let [res (forge-config/load-and-validate)]
    (if (result/failure? res)
      (do
        (println (str "Config error: " (get-in res [:error :message])))
        [nil res])
      [(:result res) nil])))


(defn up
  "Converge forge to desired state:
  network → mirrors → clusters → kubeconfigs
  → ArgoCD + git-server (parallel) → app-of-apps → wait-for-ingress → connectivity check.
  Idempotent. Returns result/success or result/failure."
  []
  (let [[cfg err] (load-cfg)]
    (or err
        (let [network-name (:network cfg)
              mirrors-cfg (or (:mirrors cfg) [])
              clusters (forge-config/all-clusters cfg)
              kubeconfig-dir (forge-config/expand-kubeconfig-dir cfg)
              mgmt-name (get-in cfg [:management :name])
              mgmt-kubeconfig (str kubeconfig-dir "/" mgmt-name)
              argocd-cfg (get-in cfg [:management :argocd])]
          (run-steps
            [["Checking DNS" #(let [{:keys [level] :as s} (dns/dns-status cfg)]
                                (if (not= :ok level)
                                  (result/success {:dns-status s :warnings [(str (:message s))]})
                                  (result/success {:dns-status s})))]
             ["Ensuring network" #(network/ensure-network network-name (forge-config/subnet cfg))]
             ["Ensuring mirrors" #(mirrors/ensure-all-mirrors mirrors-cfg network-name)]
             ["Pre-pushing cached images" #(pre-push/pre-push-images (or (:pre_push cfg) []) mirrors-cfg)]
             ["Ensuring clusters" #(cluster/ensure-all-clusters clusters network-name mirrors-cfg)]
             ["Exporting kubeconfigs" #(kubeconfig/export-all-kubeconfigs clusters kubeconfig-dir)]
             ["Installing ArgoCD + git server" #(let [argocd-f (future (argocd/ensure-argocd argocd-cfg mgmt-kubeconfig))
                                                      git-f    (future (argocd/ensure-git-server mgmt-name mgmt-kubeconfig mirrors-cfg))
                                                      argocd-r @argocd-f
                                                      git-r    @git-f]
                                                  (or (when (result/failure? argocd-r) argocd-r)
                                                      (when (result/failure? git-r) git-r)
                                                      (result/success {:action :bootstrap-ok})))]
             ["Applying app-of-apps" #(argocd/ensure-app-of-apps mgmt-kubeconfig)]
             ["Installing MetalLB on all clusters"
              #(let [results (map (fn [cluster]
                                    (let [kubeconfig (str kubeconfig-dir "/" (:name cluster))]
                                      (println (str "  [" (:name cluster) "] Applying MetalLB manifest"))
                                      (metallb/install-metallb-on-workload kubeconfig)))
                                  clusters)]
                 (or (first (filter result/failure? results))
                     (result/success {:action :metallb-install-ok})))]
             ["Waiting for MetalLB on all clusters"
              #(let [results (map (fn [cluster]
                                    (let [kubeconfig (str kubeconfig-dir "/" (:name cluster))]
                                      (println (str "  [" (:name cluster) "] Waiting for controller"))
                                      (metallb/wait-for-metallb kubeconfig)))
                                  clusters)]
                 (or (first (filter result/failure? results))
                     (result/success {:action :metallb-wait-ok})))]
             ["Waiting for MetalLB CRDs on all clusters"
              #(let [results (map (fn [cluster]
                                    (let [kubeconfig (str kubeconfig-dir "/" (:name cluster))]
                                      (println (str "  [" (:name cluster) "] Waiting for CRDs"))
                                      (metallb/wait-for-metallb-crds kubeconfig)))
                                  clusters)]
                 (or (first (filter result/failure? results))
                     (result/success {:action :metallb-crds-ok})))]
             ["Configuring MetalLB pools on all clusters"
              #(let [results (map (fn [cluster]
                                    (let [kubeconfig (str kubeconfig-dir "/" (:name cluster))
                                          pool (forge-config/metallb-pool-for-cluster cfg (:name cluster))]
                                      (if pool
                                        (metallb/configure-metallb pool kubeconfig)
                                        (result/success {:action :no-pool}))))
                                  clusters)]
                 (or (first (filter result/failure? results))
                     (result/success {:action :metallb-configure-ok})))]
             ["Smoke testing MetalLB on workload clusters"
              #(let [workload-clusters (remove :management? clusters)
                     results (map (fn [cluster]
                                    (let [kubeconfig (str kubeconfig-dir "/" (:name cluster))
                                          pool (forge-config/metallb-pool-for-cluster cfg (:name cluster))]
                                      (println (str "  [" (:name cluster) "] Running smoke test"))
                                      (if pool
                                        (metallb/smoke-test-metallb kubeconfig pool)
                                        (do (println (str "  [" (:name cluster) "] No pool configured, skipping"))
                                            (result/success {:action :no-pool})))))
                                  workload-clusters)]
                 (or (first (filter result/failure? results))
                     (result/success {:action :metallb-smoke-ok})))]
             ["Waiting for ingress-nginx" #(ingress/wait-for-ingress mgmt-kubeconfig)]
             ["Checking connectivity" #(connectivity/check-connectivity cfg)]])))))


(defn down
  "Delete clusters; stop mirror containers but preserve their data volumes.
  Returns result/success or result/failure."
  []
  (let [[cfg err] (load-cfg)]
    (or err
        (let [clusters (forge-config/all-clusters cfg)
              mirrors-cfg (or (:mirrors cfg) [])
              kubeconfig-dir (forge-config/expand-kubeconfig-dir cfg)]
          (run-steps
            [["Deleting clusters" #(cluster/delete-all-clusters clusters)]
             ["Deleting kubeconfigs" #(kubeconfig/delete-all-kubeconfigs clusters kubeconfig-dir)]
             ["Stopping mirrors" #(mirrors/stop-all-mirrors mirrors-cfg)]])))))


(defn nuke
  "Delete everything: clusters → kubeconfigs → mirrors → network.
  Returns result/success or result/failure."
  []
  (let [[cfg err] (load-cfg)]
    (or err
        (let [network-name (:network cfg)
              mirrors-cfg (or (:mirrors cfg) [])
              clusters (forge-config/all-clusters cfg)
              kubeconfig-dir (forge-config/expand-kubeconfig-dir cfg)]
          (run-steps
            [["Deleting clusters" #(cluster/delete-all-clusters clusters)]
             ["Deleting kubeconfigs" #(kubeconfig/delete-all-kubeconfigs clusters kubeconfig-dir)]
             ["Deleting mirrors" #(mirrors/delete-all-mirrors mirrors-cfg)]
             ["Deleting network" #(network/delete-network network-name)]])))))
