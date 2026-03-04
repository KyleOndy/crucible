(ns lib.forge.mirrors
  "Registry mirror container lifecycle for forge"
  (:require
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


(defn ensure-mirror
  "Create and start the registry mirror for a single mirror config entry.
  Idempotent — if container exists and is running, do nothing.
  If stopped, start it. If absent, create volume + container.
  Returns result/success or result/failure."
  [mirror network-name]
  (let [cname (forge-config/mirror-container-name mirror)
        vname (forge-config/mirror-volume-name mirror)
        upstream (:upstream mirror)]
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
                (result/success {:action :started :name cname}))
              start-res))))
      ;; Container absent — create volume + container
      (let [vol-res (shell/docker-volume-create vname)]
        (if (result/failure? vol-res)
          (do
            (println (str "Failed to create volume " vname))
            vol-res)
          (let [run-res (shell/docker-run
                          {:name cname
                           :network network-name
                           :env {"REGISTRY_PROXY_REMOTEURL" upstream}
                           :volumes [(str vname ":/var/lib/registry")]
                           :detach true}
                          "registry:2")]
            (if (result/success? run-res)
              (do
                (println (str "Created mirror " cname " -> " upstream))
                (result/success {:action :created :name cname}))
              (do
                (println (str "Failed to create mirror " cname ": "
                              (get-in run-res [:error :message])))
                run-res))))))))


(defn ensure-all-mirrors
  "Ensure all mirrors from config are running.
  Stops on first failure.
  Returns result/success or result/failure."
  [mirrors network-name]
  (loop [remaining mirrors]
    (if (empty? remaining)
      (result/success {:action :all-mirrors-ok})
      (let [mirror (first remaining)
            res (ensure-mirror mirror network-name)]
        (if (result/failure? res)
          res
          (recur (rest remaining)))))))


(defn delete-mirror
  "Stop and remove the mirror container and its data volume.
  Idempotent — skips if absent.
  Returns result/success or result/failure."
  [mirror]
  (let [cname (forge-config/mirror-container-name mirror)
        vname (forge-config/mirror-volume-name mirror)]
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
            (if (result/success? vol-res)
              (do
                (println (str "Deleted mirror " cname " and volume " vname))
                (result/success {:action :deleted :name cname}))
              (do
                (println (str "Failed to remove volume " vname ": "
                              (get-in vol-res [:error :message])))
                vol-res))))))))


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
