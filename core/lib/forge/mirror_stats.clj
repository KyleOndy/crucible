(ns lib.forge.mirror-stats
  "Mirror statistics fetching for forge look dashboard"
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [lib.forge.config :as forge-config]
    [lib.forge.shell :as shell]
    [lib.result :as result]))


(defn- mirror-catalog-count
  "Fetch cached repository count from the mirror's /v2/_catalog endpoint.
  Returns integer or nil on failure."
  [mirror]
  (let [res (shell/run-cmd "curl" "-sf" "--max-time" "1"
                           (str "http://localhost:" (:host_port mirror) "/v2/_catalog"))]
    (when (result/success? res)
      (try
        (-> (:stdout (:result res))
            (json/parse-string true)
            :repositories
            count)
        (catch Exception _ nil)))))


(defn- mirror-sync-activity
  "Check recent docker logs for sync activity. Returns {:syncing? bool} or nil
  if the mirror has no :upstream (e.g. an internal-only registry)."
  [mirror]
  (when (:upstream mirror)
    (let [cname (forge-config/mirror-container-name mirror)
          res   (shell/docker-logs cname "--since" "10s")]
      (if (result/success? res)
        (let [output   (:stdout (:result res))
              syncing? (boolean (re-find #"(?i)(sync|fetch|pull|download|manifest)" output))]
          {:syncing? syncing?})
        {:syncing? false}))))


(defn- container-status
  "Return container state string (running/exited/absent/etc)."
  [cname]
  (let [res (shell/run-cmd "docker" "inspect" "--format" "{{.State.Status}}" cname)]
    (if (result/success? res)
      (str/trim (:stdout (:result res)))
      "absent")))


(defn fetch-mirror-stats
  "Fetch statistics for all mirrors in parallel.
  Returns seq of {:name :status :repos :syncing?} maps."
  [mirrors]
  (let [futures (mapv (fn [mirror]
                        (future
                          (let [cname   (forge-config/mirror-container-name mirror)
                                status  (container-status cname)
                                running? (= "running" status)
                                repos   (when running? (mirror-catalog-count mirror))
                                sync    (when running? (mirror-sync-activity mirror))]
                            {:name     (:name mirror)
                             :status   status
                             :repos    repos
                             :syncing? (boolean (:syncing? sync))
                             :upstream (:upstream mirror)})))
                      mirrors)]
    (mapv #(try @% (catch Exception _ nil)) futures)))
