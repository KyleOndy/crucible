(ns lib.forge.config
  "Parse and validate forge.yaml configuration"
  (:require
    [babashka.fs :as fs]
    [clj-yaml.core :as yaml]
    [clojure.string :as str]
    [lib.result :as result]))


(def default-config-path "forge.yaml")


(defn resolve-config-path
  "Resolve forge.yaml path using precedence:
   1. Explicit path (from --config flag or FORGE_CONFIG env var)
   2. forge.yaml in CRUCIBLE_USER_DIR (where user invoked c from)
   3. forge.yaml in current directory (repo default)"
  [explicit-path]
  (or explicit-path
      (System/getenv "FORGE_CONFIG")
      (let [user-dir (System/getenv "CRUCIBLE_USER_DIR")]
        (when (and user-dir (fs/exists? (str user-dir "/forge.yaml")))
          (str user-dir "/forge.yaml")))
      default-config-path))


(defn load-config
  "Load and parse forge.yaml from the given path (default: forge.yaml).
  Returns result/success with parsed config or result/failure."
  ([] (load-config default-config-path))
  ([path]
   (let [resolved (str (fs/expand-home path))]
     (if-not (fs/exists? resolved)
       (result/failure :not-found
                       (str "forge.yaml not found: " resolved)
                       {:path resolved})
       (try
         (let [raw (slurp resolved)
               config (yaml/parse-string raw)]
           (result/success config))
         (catch Exception e
           (result/failure :parse
                           (str "Failed to parse forge.yaml: " (.getMessage e))
                           {:path resolved})))))))


(defn validate-config
  "Validate that required top-level keys are present.
  Returns result/success with config or result/failure."
  [config]
  (let [missing (cond-> []
                  (not (:network config)) (conj ":network")
                  (not (:mirrors config)) (conj ":mirrors")
                  (not (:management config)) (conj ":management")
                  (not (:clusters config)) (conj ":clusters"))]
    (if (seq missing)
      (result/failure :validation
                      (str "forge.yaml missing required fields: "
                           (str/join ", " missing)))
      (result/success config))))


(defn load-and-validate
  "Load and validate forge.yaml. Returns result/success with config or result/failure."
  ([] (load-and-validate nil))
  ([explicit-path]
   (let [path (resolve-config-path explicit-path)]
     (println (str "Using forge config: " path))
     (result/chain path load-config validate-config))))


(def forge-cluster-prefix "forge-")
(def forge-mirror-container-prefix "forge-mirror-")
(def forge-network-name "forge")
(def default-kubeconfig-dir "~/.kube/configs")
(def dns-container-name "forge-dns")
(def dns-image-name "forge-dns:latest")


(defn dns-ip
  "Return the static IP for the forge-dns container from config, or default."
  [config]
  (get-in config [:dns :ip] "172.20.0.2"))


;; --- Helper fns ---

(defn mirror-container-name
  "Return the Docker container name for a mirror entry."
  [mirror]
  (str "forge-mirror-" (:name mirror)))


(defn mirror-volume-name
  "Return the Docker volume name for a mirror entry."
  [mirror]
  (str "forge-mirror-" (:name mirror) "-data"))


(defn all-clusters
  "Return all clusters including the management cluster."
  [config]
  (let [mgmt (assoc (:management config) :management? true)]
    (into [mgmt] (:clusters config))))


(defn parse-image-ref
  "Split an image string into {:registry :path :tag}.
  Images without a registry prefix are assumed to be docker.io."
  [image]
  (let [[name-part tag] (str/split image #":" 2)
        tag (or tag "latest")
        parts (str/split name-part #"/")
        known-registries #{"docker.io" "ghcr.io" "quay.io" "gcr.io" "registry.k8s.io"}
        has-registry? (and (> (count parts) 1)
                           (or (contains? known-registries (first parts))
                               (str/includes? (first parts) ".")))]
    (if has-registry?
      {:registry (first parts)
       :path (str/join "/" (rest parts))
       :tag tag}
      {:registry "docker.io"
       :path name-part
       :tag tag})))


(defn find-mirror-for-registry
  "Return the mirror config entry whose :registry matches the given registry string, or nil."
  [mirrors registry]
  (first (filter #(= (:registry %) registry) mirrors)))


(defn subnet
  "Return the Docker network subnet from config, or nil if not set."
  [config]
  (:subnet config))


(defn metallb-version
  "Return the MetalLB version string from config, or nil if not set."
  [config]
  (get-in config [:metallb :version]))


(defn metallb-pool-for-cluster
  "Return the IP pool CIDR for the given cluster name, or nil if not configured."
  [config cluster-name]
  (get-in config [:metallb :pools (keyword cluster-name)]))


(defn ingress-ip-for-cluster
  "Return the ingress IP for a cluster — first host address in its MetalLB pool.
  E.g. '172.20.200.0/24' -> '172.20.200.1'."
  [config cluster-name]
  (when-let [pool (metallb-pool-for-cluster config cluster-name)]
    (let [[base _] (str/split pool #"/" 2)
          octets (str/split base #"\.")
          last-octet (Integer/parseInt (last octets))]
      (str (str/join "." (butlast octets)) "." (inc last-octet)))))


(defn expand-kubeconfig-dir
  "Expand the kubeconfig_dir path, defaulting to ~/.kube/configs."
  [config]
  (let [dir (or (:kubeconfig_dir config) "~/.kube/configs")]
    (str (fs/expand-home dir))))


(defn components-for-cluster
  "Return the list of component name strings declared for a cluster, or []."
  [cluster]
  (:components cluster []))


(defn desired-node-count
  "Return the desired number of nodes for a cluster config entry."
  [cluster-cfg]
  (count (:nodes cluster-cfg)))


(defn all-cluster-components
  "Return a flat seq of {:cluster-name :component :kubeconfig-path} across all clusters."
  [config]
  (let [kubeconfig-dir (expand-kubeconfig-dir config)]
    (for [cluster (all-clusters config)
          component (components-for-cluster cluster)]
      {:cluster-name (:name cluster)
       :component component
       :kubeconfig-path (str kubeconfig-dir "/" (:name cluster))})))
