(ns lib.forge.kubeconfig
  "Kubeconfig cleanup for forge clusters"
  (:require
    [babashka.fs :as fs]
    [lib.result :as result]))


(defn delete-kubeconfig
  "Delete the kubeconfig file for a cluster if it exists.
  Idempotent. Returns result/success."
  [cluster-name kubeconfig-dir]
  (let [path (str kubeconfig-dir "/" cluster-name)]
    (fs/delete-if-exists path)
    (println (str "Deleted kubeconfig for " cluster-name))
    (result/success {:action :deleted :cluster cluster-name :path path})))


(defn delete-all-kubeconfigs
  "Delete kubeconfigs for all clusters given as a seq of name strings. Returns result/success."
  [cluster-names kubeconfig-dir]
  (doseq [cluster-name cluster-names]
    (delete-kubeconfig cluster-name kubeconfig-dir))
  (result/success {:action :all-kubeconfigs-deleted}))
