(ns lib.forge.discovery
  "Runtime discovery of forge-owned resources by naming convention"
  (:require
    [babashka.fs :as fs]
    [clojure.string :as str]
    [lib.forge.config :as forge-config]
    [lib.forge.shell :as shell]
    [lib.result :as result]))


(defn discover-clusters
  "Return a vector of forge-owned Kind cluster name strings.
  Filters `kind get clusters` output by forge-cluster-prefix.
  Returns [] on failure."
  []
  (let [res (shell/kind-get-clusters)]
    (if (result/success? res)
      (->> (str/split-lines (:stdout (:result res)))
           (filter #(str/starts-with? % forge-config/forge-cluster-prefix))
           vec)
      [])))


(defn discover-mirror-containers
  "Return a vector of forge mirror container name strings.
  Returns [] on failure."
  []
  (let [res (shell/docker-list-containers forge-config/forge-mirror-container-prefix)]
    (if (result/success? res)
      (let [stdout (str/trim (:stdout (:result res)))]
        (if (str/blank? stdout)
          []
          (->> (str/split-lines stdout)
               (filter #(str/starts-with? % forge-config/forge-mirror-container-prefix))
               vec)))
      [])))


(defn discover-mirror-volumes
  "Return a vector of forge mirror volume name strings.
  Returns [] on failure."
  []
  (let [res (shell/docker-list-volumes forge-config/forge-mirror-container-prefix)]
    (if (result/success? res)
      (let [stdout (str/trim (:stdout (:result res)))]
        (if (str/blank? stdout)
          []
          (->> (str/split-lines stdout)
               (filter #(str/starts-with? % forge-config/forge-mirror-container-prefix))
               vec)))
      [])))


(defn discover-network
  "Return forge-network-name if the network exists, nil otherwise."
  []
  (let [res (shell/docker-network-inspect forge-config/forge-network-name)]
    (when (result/success? res)
      forge-config/forge-network-name)))


(defn discover-dns-container
  "Return forge-dns container name if it exists (running or stopped), nil otherwise."
  []
  (let [res (shell/docker-list-containers forge-config/dns-container-name)]
    (when (and (result/success? res)
               (str/includes? (str/trim (:stdout (:result res)))
                              forge-config/dns-container-name))
      forge-config/dns-container-name)))


(defn discover-cluster-node-count
  "Return the number of nodes for a Kind cluster, or nil if cluster doesn't exist."
  [cluster-name]
  (let [res (shell/kind-get-nodes cluster-name)]
    (when (result/success? res)
      (let [stdout (str/trim (:stdout (:result res)))]
        (when-not (str/blank? stdout)
          (count (str/split-lines stdout)))))))


(defn discover-mirror-config-dirs
  "Return a vector of .forge/mirrors/* directory paths that exist.
  Returns [] if the directory is absent."
  []
  (let [mirrors-dir ".forge/mirrors"]
    (if (fs/exists? mirrors-dir)
      (try
        (vec (fs/list-dir mirrors-dir))
        (catch Exception _ []))
      [])))
