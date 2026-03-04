(ns lib.forge.orchestrator
  "Sequenced up/down/nuke operations for forge"
  (:require
    [lib.forge.argocd :as argocd]
    [lib.forge.cluster :as cluster]
    [lib.forge.config :as forge-config]
    [lib.forge.dns :as dns]
    [lib.forge.gateway :as gateway]
    [lib.forge.ingress :as ingress]
    [lib.forge.kubeconfig :as kubeconfig]
    [lib.forge.mirrors :as mirrors]
    [lib.forge.network :as network]
    [lib.result :as result]))


(defn- run-steps
  "Execute a sequence of [label thunk] pairs, stopping on first failure.
  Prints each label before running its thunk.
  Returns result/success or result/failure."
  [steps]
  (loop [remaining steps]
    (if (empty? remaining)
      (result/success {:action :all-steps-ok})
      (let [[label thunk] (first remaining)
            _ (println (str "\n==> " label))
            res (thunk)]
        (if (result/failure? res)
          res
          (recur (rest remaining)))))))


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
  → ArgoCD + git-server (parallel) → app-of-apps → wait-for-ingress → gateway.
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
            [["Checking DNS" #(let [{:keys [level] :as s} (dns/dns-status)]
                                (when (not= :ok level)
                                  (println (str "  WARNING: " (:message s))))
                                (result/success {:dns-status s}))]
             ["Ensuring network" #(network/ensure-network network-name)]
             ["Ensuring mirrors" #(mirrors/ensure-all-mirrors mirrors-cfg network-name)]
             ["Ensuring clusters" #(cluster/ensure-all-clusters clusters network-name mirrors-cfg)]
             ["Exporting kubeconfigs" #(kubeconfig/export-all-kubeconfigs clusters kubeconfig-dir)]
             ["Installing ArgoCD + git server" #(let [argocd-f (future (argocd/ensure-argocd argocd-cfg mgmt-kubeconfig))
                                                      git-f    (future (argocd/ensure-git-server mgmt-name mgmt-kubeconfig))
                                                      argocd-r @argocd-f
                                                      git-r    @git-f]
                                                  (or (when (result/failure? argocd-r) argocd-r)
                                                      (when (result/failure? git-r) git-r)
                                                      (result/success {:action :bootstrap-ok})))]
             ["Applying app-of-apps" #(argocd/ensure-app-of-apps mgmt-kubeconfig)]
             ["Waiting for ingress-nginx" #(ingress/wait-for-ingress mgmt-kubeconfig)]
             ["Ensuring gateway" #(gateway/ensure-gateway cfg)]])))))


(defn down
  "Delete gateway and clusters; preserve mirrors and network.
  Returns result/success or result/failure."
  []
  (let [[cfg err] (load-cfg)]
    (or err
        (let [clusters (forge-config/all-clusters cfg)
              kubeconfig-dir (forge-config/expand-kubeconfig-dir cfg)]
          (run-steps
            [["Deleting gateway" #(gateway/delete-gateway)]
             ["Deleting clusters" #(cluster/delete-all-clusters clusters)]
             ["Deleting kubeconfigs" #(kubeconfig/delete-all-kubeconfigs clusters kubeconfig-dir)]])))))


(defn nuke
  "Delete everything: gateway → clusters → kubeconfigs → mirrors → network.
  Returns result/success or result/failure."
  []
  (let [[cfg err] (load-cfg)]
    (or err
        (let [network-name (:network cfg)
              mirrors-cfg (or (:mirrors cfg) [])
              clusters (forge-config/all-clusters cfg)
              kubeconfig-dir (forge-config/expand-kubeconfig-dir cfg)]
          (run-steps
            [["Deleting gateway" #(gateway/delete-gateway)]
             ["Deleting clusters" #(cluster/delete-all-clusters clusters)]
             ["Deleting kubeconfigs" #(kubeconfig/delete-all-kubeconfigs clusters kubeconfig-dir)]
             ["Deleting mirrors" #(mirrors/delete-all-mirrors mirrors-cfg)]
             ["Deleting network" #(network/delete-network network-name)]])))))
