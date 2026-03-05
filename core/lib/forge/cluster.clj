(ns lib.forge.cluster
  "Kind cluster lifecycle management for forge"
  (:require
    [clojure.string :as str]
    [lib.forge.config :as forge-config]
    [lib.forge.shell :as shell]
    [lib.forge.template :as tmpl]
    [lib.result :as result]))


(defn- git-common-dir
  "Return the absolute path to the git common directory (bare repo or .git dir)."
  []
  (let [res (shell/run-cmd "git" "rev-parse" "--git-common-dir")]
    (when (result/success? res)
      (let [dir (str/trim (:stdout (:result res)))]
        (if (.isAbsolute (java.io.File. dir))
          dir
          (str (System/getProperty "user.dir") "/" dir))))))


(defn generate-kind-config
  "Build Kind cluster config YAML string with containerd mirror configuration.
  For management clusters, injects an extraMounts entry on the control-plane node
  to expose the local git repo inside the cluster."
  [cluster-cfg]
  (let [nodes (:nodes cluster-cfg)
        git-mount (when (:management? cluster-cfg)
                    (git-common-dir))
        node-lines (str/join "\n"
                             (map (fn [node]
                                    (let [base (str "  - role: " (:role node))]
                                      (if (and git-mount (= "control-plane" (:role node)))
                                        (str base "\n    extraMounts:\n"
                                             "      - hostPath: " git-mount "\n"
                                             "        containerPath: /git/crucible\n"
                                             "        readOnly: true")
                                        base)))
                                  nodes))]
    (tmpl/render "kind-config.yaml" {:nodes node-lines})))


(defn- get-cluster-nodes
  "Return a seq of node container names for the given cluster, or nil on failure."
  [cluster-name]
  (let [res (shell/kind-get-nodes cluster-name)]
    (when (result/success? res)
      (str/split-lines (:stdout (:result res))))))


(defn create-cluster
  "Create a Kind cluster from cluster-cfg if it does not already exist.
  Writes Kind config to a temp file, creates cluster, then cleans up.
  Idempotent. Returns result/success or result/failure."
  [cluster-cfg]
  (let [cluster-name (:name cluster-cfg)]
    (if (shell/kind-cluster-exists? cluster-name)
      (do
        (println (str "Cluster " cluster-name " already exists, skipping"))
        (result/success {:action :already-exists :name cluster-name}))
      (let [kind-config (generate-kind-config cluster-cfg)
            tmp-file (java.io.File/createTempFile "kind-config-" ".yaml")]
        (try
          (spit (.getPath tmp-file) kind-config)
          (let [res (shell/kind-create-cluster cluster-name (.getPath tmp-file))]
            (if (result/success? res)
              (do
                (println (str "Created cluster " cluster-name))
                (result/success {:action :created :name cluster-name}))
              (do
                (println (str "Failed to create cluster " cluster-name ": "
                              (get-in res [:error :message])))
                res)))
          (finally
            (.delete tmp-file)))))))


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
  Returns result/success or result/failure."
  [cluster-cfg network-name mirrors]
  (let [cluster-name (:name cluster-cfg)
        create-res (create-cluster cluster-cfg)]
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
  "Ensure all clusters are created, connected, and configured.
  Stops on first failure. Returns result/success or result/failure."
  [clusters network-name mirrors]
  (loop [remaining clusters]
    (if (empty? remaining)
      (result/success {:action :all-clusters-ok})
      (let [cluster-cfg (first remaining)
            res (ensure-cluster cluster-cfg network-name mirrors)]
        (if (result/failure? res)
          res
          (recur (rest remaining)))))))


(defn delete-all-clusters
  "Delete all clusters. Stops on first failure.
  Returns result/success or result/failure."
  [clusters]
  (loop [remaining clusters]
    (if (empty? remaining)
      (result/success {:action :all-clusters-deleted})
      (let [cluster-cfg (first remaining)
            res (delete-cluster (:name cluster-cfg))]
        (if (result/failure? res)
          res
          (recur (rest remaining)))))))
