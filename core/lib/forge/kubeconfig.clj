(ns lib.forge.kubeconfig
  "Kubeconfig export and cleanup for forge clusters"
  (:require
    [babashka.fs :as fs]
    [lib.forge.shell :as shell]
    [lib.result :as result]))


(defn export-kubeconfig
  "Export kubeconfig for a Kind cluster to <kubeconfig-dir>/<cluster-name>.
  Creates the directory if needed. Returns result/success or result/failure."
  [cluster-name kubeconfig-dir]
  (let [res (shell/kind-get-kubeconfig cluster-name)]
    (if (result/failure? res)
      (do
        (println (str "Failed to get kubeconfig for " cluster-name ": "
                      (get-in res [:error :message])))
        res)
      (let [_ (fs/create-dirs kubeconfig-dir)
            path (str kubeconfig-dir "/" cluster-name)]
        (spit path (:stdout (:result res)))
        (println (str "Exported kubeconfig for " cluster-name " to " path))
        (result/success {:action :exported :cluster cluster-name :path path})))))


(defn export-all-kubeconfigs
  "Export kubeconfigs for all clusters. Stops on first failure.
  Returns result/success or result/failure."
  [clusters kubeconfig-dir]
  (loop [remaining clusters]
    (if (empty? remaining)
      (result/success {:action :all-kubeconfigs-exported})
      (let [cluster-cfg (first remaining)
            res (export-kubeconfig (:name cluster-cfg) kubeconfig-dir)]
        (if (result/failure? res)
          res
          (recur (rest remaining)))))))


(defn delete-kubeconfig
  "Delete the kubeconfig file for a cluster if it exists.
  Idempotent. Returns result/success."
  [cluster-name kubeconfig-dir]
  (let [path (str kubeconfig-dir "/" cluster-name)]
    (fs/delete-if-exists path)
    (println (str "Deleted kubeconfig for " cluster-name))
    (result/success {:action :deleted :cluster cluster-name :path path})))


(defn delete-all-kubeconfigs
  "Delete kubeconfigs for all clusters. Returns result/success."
  [clusters kubeconfig-dir]
  (doseq [cluster-cfg clusters]
    (delete-kubeconfig (:name cluster-cfg) kubeconfig-dir))
  (result/success {:action :all-kubeconfigs-deleted}))
