(ns lib.forge.cluster
  "Kind cluster lifecycle management for forge"
  (:require
    [babashka.fs :as fs]
    [clojure.string :as str]
    [lib.forge.config :as forge-config]
    [lib.forge.shell :as shell]
    [lib.forge.template :as tmpl]
    [lib.result :as result]))


(defn generate-kind-config
  "Build Kind cluster config YAML string with containerd mirror configuration."
  [cluster-cfg]
  (let [nodes (:nodes cluster-cfg)
        node-lines (str/join "\n"
                             (map (fn [node]
                                    (str "  - role: " (:role node)))
                                  nodes))]
    (tmpl/render "kind-config.yaml" {:nodes node-lines})))


(defn- get-cluster-nodes
  "Return a seq of node container names for the given cluster, or nil on failure."
  [cluster-name]
  (let [res (shell/kind-get-nodes cluster-name)]
    (when (result/success? res)
      (str/split-lines (:stdout (:result res))))))


(defn- port-conflict?
  [res]
  (str/includes? (get-in res [:error :context :stderr] "") "address already in use"))


(defn- create-cluster-attempt
  "Single attempt to create a Kind cluster. Returns result/success or result/failure."
  [cluster-name cluster-cfg kubeconfig-path kubeconfig-dir]
  (let [kind-config (generate-kind-config cluster-cfg)
        tmp-file (java.io.File/createTempFile "kind-config-" ".yaml")]
    (try
      (fs/create-dirs kubeconfig-dir)
      (spit (.getPath tmp-file) kind-config)
      (shell/kind-create-cluster cluster-name (.getPath tmp-file) kubeconfig-path)
      (finally
        (.delete tmp-file)))))


(defn create-cluster
  "Create a Kind cluster from cluster-cfg if it does not already exist.
  Writes Kind config to a temp file, creates cluster with kubeconfig written
  directly to kubeconfig-dir, then cleans up the temp config.
  Retries up to 3 times on port-binding conflicts (transient race during parallel creation).
  Idempotent. Returns result/success or result/failure."
  [cluster-cfg kubeconfig-dir]
  (let [cluster-name (:name cluster-cfg)
        kubeconfig-path (str kubeconfig-dir "/" cluster-name)]
    (if (shell/kind-cluster-exists? cluster-name)
      (do
        (println (str "Cluster " cluster-name " already exists, skipping"))
        (result/success {:action :already-exists :name cluster-name}))
      (loop [attempt 1]
        (let [res (create-cluster-attempt cluster-name cluster-cfg kubeconfig-path kubeconfig-dir)]
          (if (result/success? res)
            (do
              (println (str "Created cluster " cluster-name))
              (result/success {:action :created :name cluster-name}))
            (if (and (port-conflict? res) (< attempt 3))
              (do
                (println (str "Port conflict creating " cluster-name
                              ", retrying (attempt " (inc attempt) "/3)..."))
                (Thread/sleep 1000)
                (recur (inc attempt)))
              (do
                (println (str "Failed to create cluster " cluster-name ": "
                              (get-in res [:error :message])))
                (when-let [stderr (not-empty (get-in res [:error :context :stderr]))]
                  (println stderr))
                res))))))))


(defn connect-to-network
  "Connect all nodes of a cluster to the forge Docker network.
  Idempotent — already-connected nodes are silently skipped.
  Returns result/success or result/failure."
  [cluster-name network-name]
  (let [nodes (get-cluster-nodes cluster-name)]
    (if (nil? nodes)
      (result/failure :external
                      (str "Could not get nodes for cluster " cluster-name)
                      {:cluster cluster-name})
      (do
        (doseq [node nodes]
          (let [res (shell/docker-network-connect network-name node)]
            (when (result/failure? res)
              (let [stderr (get-in res [:error :context :stderr] "")]
                (when-not (str/includes? stderr "already exists")
                  (println (str "Warning: could not connect " node
                                " to " network-name ": " stderr)))))))
        (println (str "Connected " cluster-name " nodes to " network-name))
        (result/success {:action :connected :cluster cluster-name :network network-name})))))


(defn configure-mirrors
  "Write containerd mirror hosts.toml for each mirror on each cluster node.
  Idempotent. Returns result/success or result/failure."
  [cluster-name mirrors]
  (let [nodes (get-cluster-nodes cluster-name)]
    (if (nil? nodes)
      (result/failure :external
                      (str "Could not get nodes for cluster " cluster-name)
                      {:cluster cluster-name})
      (let [failures (for [mirror mirrors
                           node nodes
                           :let [registry (:registry mirror)
                                 registry-dir (str "/etc/containerd/certs.d/" registry)
                                 mkdir-res (shell/docker-exec node "mkdir" "-p" registry-dir)]
                           :when (result/failure? mkdir-res)]
                       mkdir-res)]
        (if (seq failures)
          (first failures)
          (let [write-failures (for [mirror mirrors
                                     node nodes
                                     :let [registry (:registry mirror)
                                           upstream (or (:upstream mirror)
                                                        (str "https://" (:registry mirror)))
                                           cname (forge-config/mirror-container-name mirror)
                                           hosts-toml (tmpl/render "hosts.toml" {:upstream upstream
                                                                                 :container-name cname})
                                           dest (str "/etc/containerd/certs.d/" registry "/hosts.toml")
                                           write-res (shell/docker-exec-in hosts-toml node "tee" dest)]
                                     :when (result/failure? write-res)]
                                 write-res)]
            (if (seq write-failures)
              (first write-failures)
              (do
                (println (str "Configured mirrors on " cluster-name))
                (result/success {:action :configured :cluster cluster-name})))))))))


(defn ensure-cluster
  "Create cluster, connect to network, and configure mirrors.
  Kubeconfig is written directly to kubeconfig-dir during creation.
  Returns result/success or result/failure."
  [cluster-cfg network-name mirrors kubeconfig-dir]
  (let [cluster-name (:name cluster-cfg)
        create-res (create-cluster cluster-cfg kubeconfig-dir)]
    (if (result/failure? create-res)
      create-res
      (let [connect-res (connect-to-network cluster-name network-name)]
        (if (result/failure? connect-res)
          connect-res
          (configure-mirrors cluster-name mirrors))))))


(defn delete-cluster
  "Delete a Kind cluster by name if it exists.
  Idempotent. Returns result/success or result/failure."
  [cluster-name]
  (if-not (shell/kind-cluster-exists? cluster-name)
    (do
      (println (str "Cluster " cluster-name " not found, skipping"))
      (result/success {:action :already-absent :name cluster-name}))
    (let [res (shell/kind-delete-cluster cluster-name)]
      (if (result/success? res)
        (do
          (println (str "Deleted cluster " cluster-name))
          (result/success {:action :deleted :name cluster-name}))
        (do
          (println (str "Failed to delete cluster " cluster-name ": "
                        (get-in res [:error :message])))
          res)))))


(defn ensure-all-clusters
  "Ensure all clusters are created, connected, and configured in parallel.
  Kubeconfigs are written directly to kubeconfig-dir during creation.
  Waits for all to complete before reporting failure.
  Returns result/success or result/failure."
  [clusters network-name mirrors kubeconfig-dir]
  (if (empty? clusters)
    (result/success {:action :all-clusters-ok})
    (let [futures (mapv (fn [cluster-cfg]
                          [cluster-cfg (future (ensure-cluster cluster-cfg network-name mirrors kubeconfig-dir))])
                        clusters)
          results (mapv (fn [[cluster-cfg f]] [cluster-cfg @f]) futures)
          failures (filter (fn [[_ r]] (result/failure? r)) results)]
      (if (seq failures)
        (second (first failures))
        (result/success {:action :all-clusters-ok})))))


(defn delete-all-clusters
  "Delete all clusters given as a seq of name strings. Stops on first failure.
  Returns result/success or result/failure."
  [cluster-names]
  (loop [remaining cluster-names]
    (if (empty? remaining)
      (result/success {:action :all-clusters-deleted})
      (let [res (delete-cluster (first remaining))]
        (if (result/failure? res)
          res
          (recur (rest remaining)))))))
