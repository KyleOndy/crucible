(ns lib.forge.reconcile
  "Drift detection and cleanup for forge resources.
  Compares desired state (config) with actual state (discovered resources)
  and removes orphans."
  (:require
    [clojure.set :as set]
    [lib.forge.cluster :as cluster]
    [lib.forge.config :as forge-config]
    [lib.forge.discovery :as discovery]
    [lib.forge.kubeconfig :as kubeconfig]
    [lib.forge.mirrors :as mirrors]
    [lib.result :as result]))


(defn compute-drift
  "Compare desired config with discovered resources.
  Returns {:orphaned-clusters [...] :orphaned-mirrors [...] :stale-clusters [...]}."
  [cfg]
  (let [desired-clusters (set (map :name (forge-config/all-clusters cfg)))
        actual-clusters (set (discovery/discover-clusters))
        desired-mirrors (set (map forge-config/mirror-container-name (or (:mirrors cfg) [])))
        actual-mirrors (set (discovery/discover-mirror-containers))
        orphaned-clusters (vec (set/difference actual-clusters desired-clusters))
        orphaned-mirrors (vec (set/difference actual-mirrors desired-mirrors))
        stale-clusters (vec (for [c (forge-config/all-clusters cfg)
                                  :let [cname (:name c)
                                        desired (forge-config/desired-node-count c)
                                        actual (discovery/discover-cluster-node-count cname)]
                                  :when (and actual (not= desired actual))]
                              {:name cname :desired-nodes desired :actual-nodes actual}))]
    {:orphaned-clusters orphaned-clusters
     :orphaned-mirrors orphaned-mirrors
     :stale-clusters stale-clusters}))


(defn reconcile!
  "Detect drift and clean up orphaned/stale resources.
  Returns result/success or result/failure."
  [cfg]
  (let [kubeconfig-dir (forge-config/expand-kubeconfig-dir cfg)
        drift (compute-drift cfg)]
    (if (and (empty? (:orphaned-clusters drift))
             (empty? (:orphaned-mirrors drift))
             (empty? (:stale-clusters drift)))
      (do (println "  No drift detected")
          (result/success {:action :no-drift}))
      (do
        (doseq [cname (:orphaned-clusters drift)]
          (println (str "  Removing orphaned cluster: " cname))
          (cluster/delete-cluster cname)
          (kubeconfig/delete-kubeconfig cname kubeconfig-dir))
        (doseq [mname (:orphaned-mirrors drift)]
          (println (str "  Removing orphaned mirror: " mname))
          (mirrors/stop-mirror-by-name mname))
        (doseq [{:keys [name desired-nodes actual-nodes]} (:stale-clusters drift)]
          (println (str "  Recreating stale cluster: " name
                        " (" actual-nodes " nodes, want " desired-nodes ")"))
          (cluster/delete-cluster name)
          (kubeconfig/delete-kubeconfig name kubeconfig-dir))
        (result/success {:action :reconciled :drift drift})))))
