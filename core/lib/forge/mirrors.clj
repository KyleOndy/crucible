(ns lib.forge.mirrors
  "Registry mirror container lifecycle for forge"
  (:require
    [babashka.fs :as fs]
    [cheshire.core :as json]
    [clojure.string :as str]
    [lib.forge.config :as forge-config]
    [lib.forge.shell :as shell]
    [lib.result :as result]))


(defn- container-running?
  "Return true if the named container exists (running or stopped)."
  [name]
  (result/success? (shell/docker-inspect name)))


(defn- container-state
  "Return container state string (running/exited/etc) or nil if not found."
  [name]
  (let [res (shell/run-cmd "docker" "inspect"
                           "--format" "{{.State.Status}}" name)]
    (when (result/success? res)
      (str/trim (:stdout (:result res))))))


(defn- zot-image
  "Return the Zot image for the current host architecture."
  []
  (if (= "aarch64" (System/getProperty "os.arch"))
    "ghcr.io/project-zot/zot-linux-arm64:latest"
    "ghcr.io/project-zot/zot-linux-amd64:latest"))


(defn- zot-config-json
  "Return Zot config JSON string. When upstream is provided, enables on-demand
  sync from that registry. When nil, creates a plain push-only registry."
  [upstream]
  (let [base {"distSpecVersion" "1.1.0"
              "storage"         {"rootDirectory" "/var/lib/zot"}
              "http"            {"address" "0.0.0.0" "port" "5000" "compat" ["docker2s2"]}}]
    (json/generate-string
      (if upstream
        (assoc base "extensions" {"sync" {"enable"     true
                                          "registries" [{"urls"      [upstream]
                                                         "onDemand"  true
                                                         "tlsVerify" true
                                                         "content"   [{"prefix" "**"}]}]}})
        base))))


(defn- write-zot-config
  "Write Zot config JSON to .forge/mirrors/<name>/config.json.
  Returns absolute path string."
  [mirror]
  (let [config-path (str ".forge/mirrors/" (:name mirror) "/config.json")
        dir (fs/parent config-path)]
    (fs/create-dirs dir)
    (spit config-path (zot-config-json (:upstream mirror)))
    (str (fs/absolutize config-path))))


(defn- wait-for-ready
  "Poll the mirror's /v2/ endpoint until it responds or retries are exhausted.
  Returns result/success on 200, result/failure on timeout."
  [cname port]
  (println (str "  Waiting for " cname " to be ready..."))
  (loop [retries 30]
    (let [res (shell/run-cmd "curl" "-sf" (str "http://localhost:" port "/v2/"))]
      (cond
        (result/success? res)
        (do
          (println (str "  " cname " ready"))
          (result/success {:action :ready :name cname}))

        (zero? retries)
        (result/failure :timeout
                        (str "Timed out waiting for " cname " to be ready")
                        {:name cname :port port})

        :else
        (do
          (Thread/sleep 1000)
          (recur (dec retries)))))))


(defn ensure-mirror
  "Create and start the registry mirror for a single mirror config entry.
  Idempotent — if container exists and is running, do nothing.
  If stopped, start it. If absent, create volume + container.
  Returns result/success or result/failure."
  [mirror network-name]
  (let [cname (forge-config/mirror-container-name mirror)
        vname (forge-config/mirror-volume-name mirror)]
    (if (container-running? cname)
      (let [state (container-state cname)]
        (if (= "running" state)
          (do
            (println (str "Mirror " cname " already running, skipping"))
            (result/success {:action :already-running :name cname}))
          (let [start-res (shell/docker-container-start cname)]
            (if (result/success? start-res)
              (do
                (println (str "Started mirror " cname))
                (wait-for-ready cname (:host_port mirror)))
              start-res))))
      ;; Container absent — write config, create volume + container
      (let [config-path (write-zot-config mirror)
            vol-res (shell/docker-volume-create vname)]
        (if (result/failure? vol-res)
          (do
            (println (str "Failed to create volume " vname))
            vol-res)
          (let [ports (when (:host_port mirror)
                        [(str (:host_port mirror) ":5000")])
                run-res (shell/docker-run
                          {:name    cname
                           :network network-name
                           :volumes [(str vname ":/var/lib/zot")
                                     (str config-path ":/etc/zot/config.json:ro")]
                           :ports   ports
                           :detach  true}
                          (zot-image))]
            (if (result/success? run-res)
              (do
                (println (str "Created mirror " cname " -> " (:upstream mirror)))
                (wait-for-ready cname (:host_port mirror)))
              (do
                (println (str "Failed to create mirror " cname ": "
                              (get-in run-res [:error :message])))
                run-res))))))))


(defn ensure-all-mirrors
  "Ensure all mirrors from config are running in parallel.
  Waits for all to complete before reporting failure.
  Returns result/success or result/failure."
  [mirrors network-name]
  (if (empty? mirrors)
    (result/success {:action :all-mirrors-ok})
    (let [futures (mapv (fn [mirror]
                          [mirror (future (ensure-mirror mirror network-name))])
                        mirrors)
          results (mapv (fn [[mirror f]] [mirror @f]) futures)
          failures (filter (fn [[_ r]] (result/failure? r)) results)]
      (if (seq failures)
        (second (first failures))
        (result/success {:action :all-mirrors-ok})))))


(defn stop-mirror
  "Remove the mirror container but keep its data volume.
  Idempotent — skips if absent.
  Returns result/success or result/failure."
  [mirror]
  (let [cname (forge-config/mirror-container-name mirror)]
    (if-not (container-running? cname)
      (do
        (println (str "Mirror " cname " not found, skipping"))
        (result/success {:action :already-absent :name cname}))
      (let [rm-res (shell/docker-rm cname)]
        (if (result/failure? rm-res)
          (do
            (println (str "Failed to remove container " cname))
            rm-res)
          (do
            (println (str "Stopped mirror " cname " (volume preserved)"))
            (result/success {:action :stopped :name cname})))))))


(defn stop-all-mirrors
  "Remove all mirror containers but keep their data volumes.
  Stops on first failure.
  Returns result/success or result/failure."
  [mirrors]
  (loop [remaining mirrors]
    (if (empty? remaining)
      (result/success {:action :all-mirrors-stopped})
      (let [mirror (first remaining)
            res (stop-mirror mirror)]
        (if (result/failure? res)
          res
          (recur (rest remaining)))))))


(defn delete-mirror
  "Stop and remove the mirror container, its data volume, and config dir.
  Idempotent — skips if absent.
  Returns result/success or result/failure."
  [mirror]
  (let [cname (forge-config/mirror-container-name mirror)
        vname (forge-config/mirror-volume-name mirror)
        config-dir (str ".forge/mirrors/" (:name mirror))]
    (if-not (container-running? cname)
      (do
        (println (str "Mirror " cname " not found, skipping"))
        (result/success {:action :already-absent :name cname}))
      (let [rm-res (shell/docker-rm cname)]
        (if (result/failure? rm-res)
          (do
            (println (str "Failed to remove container " cname))
            rm-res)
          (let [vol-res (shell/docker-volume-rm vname)]
            (if (result/failure? vol-res)
              (do
                (println (str "Failed to remove volume " vname ": "
                              (get-in vol-res [:error :message])))
                vol-res)
              (do
                (when (fs/exists? config-dir)
                  (fs/delete-tree config-dir))
                (println (str "Deleted mirror " cname " and volume " vname))
                (result/success {:action :deleted :name cname})))))))))


(defn delete-all-mirrors
  "Delete all mirrors from config.
  Stops on first failure.
  Returns result/success or result/failure."
  [mirrors]
  (loop [remaining mirrors]
    (if (empty? remaining)
      (result/success {:action :all-mirrors-deleted})
      (let [mirror (first remaining)
            res (delete-mirror mirror)]
        (if (result/failure? res)
          res
          (recur (rest remaining)))))))


(defn stop-mirror-by-name
  "Remove a mirror container by container name string, preserving its data volume.
  Idempotent — skips if absent.
  Returns result/success or result/failure."
  [container-name]
  (if-not (container-running? container-name)
    (do
      (println (str "Mirror " container-name " not found, skipping"))
      (result/success {:action :already-absent :name container-name}))
    (let [rm-res (shell/docker-rm container-name)]
      (if (result/failure? rm-res)
        (do
          (println (str "Failed to remove container " container-name))
          rm-res)
        (do
          (println (str "Stopped mirror " container-name " (volume preserved)"))
          (result/success {:action :stopped :name container-name}))))))


(defn stop-all-mirrors-by-name
  "Remove all mirror containers given as a seq of container name strings.
  Stops on first failure.
  Returns result/success or result/failure."
  [container-names]
  (loop [remaining container-names]
    (if (empty? remaining)
      (result/success {:action :all-mirrors-stopped})
      (let [res (stop-mirror-by-name (first remaining))]
        (if (result/failure? res)
          res
          (recur (rest remaining)))))))


(defn delete-mirror-by-name
  "Stop and remove a mirror container and its volume by name strings.
  Also removes config dir if it can be derived from the container name.
  Idempotent — skips container removal if absent but still attempts volume removal.
  Returns result/success or result/failure."
  [container-name volume-name]
  (let [rm-res (if (container-running? container-name)
                 (shell/docker-rm container-name)
                 (result/success {:action :already-absent :name container-name}))]
    (if (result/failure? rm-res)
      (do
        (println (str "Failed to remove container " container-name))
        rm-res)
      (let [vol-res (shell/docker-volume-rm volume-name)]
        (if (result/failure? vol-res)
          (let [stderr (get-in vol-res [:error :context :stderr] "")]
            (if (str/includes? stderr "No such volume")
              (do
                (println (str "Volume " volume-name " not found, skipping"))
                (result/success {:action :volume-absent :name volume-name}))
              (do
                (println (str "Failed to remove volume " volume-name ": "
                              (get-in vol-res [:error :message])))
                vol-res)))
          (do
            (println (str "Deleted mirror " container-name " and volume " volume-name))
            (result/success {:action :deleted :name container-name})))))))


(defn delete-all-mirrors-by-name
  "Delete all mirrors given as parallel seqs of container-names and volume-names.
  Stops on first failure.
  Returns result/success or result/failure."
  [container-names volume-names]
  (loop [remaining (map vector container-names volume-names)]
    (if (empty? remaining)
      (result/success {:action :all-mirrors-deleted})
      (let [[cname vname] (first remaining)
            res (delete-mirror-by-name cname vname)]
        (if (result/failure? res)
          res
          (recur (rest remaining)))))))
