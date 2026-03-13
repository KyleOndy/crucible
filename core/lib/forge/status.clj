(ns lib.forge.status
  "Status detection and display for forge resources"
  (:require
    [babashka.fs :as fs]
    [lib.config :as config]
    [lib.forge.components :as components]
    [lib.forge.config :as forge-config]
    [lib.forge.connectivity :as connectivity]
    [lib.forge.dns :as dns]
    [lib.forge.ingress :as ingress]
    [lib.forge.metallb :as metallb]
    [lib.forge.shell :as shell]
    [lib.result :as result]))


;; --- Status level display (mirrors doctor.clj pattern) ---

(def ^:private status-levels
  {:ok      {:text "OK"     :color config/green}
   :absent  {:text "ABSENT" :color config/yellow}
   :error   {:text "ERROR"  :color config/red}
   :info    {:text "INFO"   :color config/blue}})


(defn- format-status-line
  [level category message]
  (let [{:keys [text color]} (get status-levels level {:text (name level) :color identity})
        padded (format "%-8s" text)]
    (if (config/terminal-supports-color?)
      (str (color padded) " " category ": " message)
      (str padded " " category ": " message))))


(defn print-status
  "Print a single status line."
  [level category message]
  (println (format-status-line level category message)))


;; --- Individual resource status queries ---

(defn network-status
  "Query whether the Docker bridge network exists.
  Returns {:level :ok/:absent :category :message}."
  [network-name]
  (let [res (shell/docker-network-inspect network-name)]
    (if (result/success? res)
      {:level :ok :category "Network" :message (str network-name " exists")}
      {:level :absent :category "Network" :message (str network-name " not found")})))


(defn mirror-status
  "Query status of a single registry mirror container.
  Returns {:level :ok/:absent/:error :category :message}."
  [mirror]
  (let [cname (forge-config/mirror-container-name mirror)
        res (shell/docker-inspect cname)]
    (if (result/success? res)
      {:level :ok :category "Mirror" :message (str cname " running")}
      {:level :absent :category "Mirror" :message (str cname " not found")})))


(defn kubeconfig-status
  "Check whether a kubeconfig file exists for a cluster.
  Returns {:level :ok/:absent :category :message}."
  [kubeconfig-dir cluster-name]
  (let [path (str kubeconfig-dir "/" cluster-name)]
    (if (fs/exists? path)
      {:level :ok :category "Kubeconfig" :message (str cluster-name " exists")}
      {:level :absent :category "Kubeconfig" :message (str cluster-name " not found")})))


(defn cluster-status
  "Query whether a Kind cluster exists.
  Returns {:level :ok/:absent :category :message}."
  [cluster-name]
  (if (shell/kind-cluster-exists? cluster-name)
    {:level :ok :category "Cluster" :message (str cluster-name " exists")}
    {:level :absent :category "Cluster" :message (str cluster-name " not found")}))


(defn ingress-status
  "Check whether ingress-nginx-controller deployment exists.
  Returns {:level :ok/:absent :category :message}."
  [kubeconfig-dir mgmt-name]
  (let [kubeconfig (str kubeconfig-dir "/" mgmt-name)]
    (if-not (fs/exists? kubeconfig)
      {:level :absent :category "Ingress" :message "kubeconfig not found"}
      (if (ingress/ingress-installed? kubeconfig)
        {:level :ok :category "Ingress" :message "ingress-nginx healthy"}
        {:level :absent :category "Ingress" :message "ingress-nginx not healthy"}))))


(defn metallb-status
  "Check whether MetalLB controller is healthy on a cluster.
  Returns {:level :ok/:absent :category :message}."
  [kubeconfig-dir cluster]
  (let [cluster-name (:name cluster)
        kubeconfig (str kubeconfig-dir "/" cluster-name)]
    (if-not (fs/exists? kubeconfig)
      {:level :absent :category "MetalLB" :message (str cluster-name ": kubeconfig not found")}
      (if (metallb/metallb-controller-healthy? kubeconfig)
        {:level :ok :category "MetalLB" :message (str cluster-name ": controller healthy")}
        {:level :absent :category "MetalLB" :message (str cluster-name ": controller not found")}))))


(defn- info-lines
  "Return info lines with kubeconfig paths."
  [cfg]
  (let [clusters (forge-config/all-clusters cfg)
        kubeconfig-dir (forge-config/expand-kubeconfig-dir cfg)
        kubeconfig-infos (map (fn [cluster]
                                {:level :info
                                 :category "Kubeconfig"
                                 :message (str (:name cluster) " → " kubeconfig-dir "/" (:name cluster))})
                              clusters)]
    (vec kubeconfig-infos)))


(defn all-status
  "Collect status for all forge resources from config.
  Returns a vector of status maps."
  [cfg]
  (let [network-name (:network cfg)
        mirrors (or (:mirrors cfg) [])
        clusters (forge-config/all-clusters cfg)
        kubeconfig-dir (forge-config/expand-kubeconfig-dir cfg)
        mgmt-name (get-in cfg [:management :name])
        net-line (network-status network-name)
        mirror-lines (map mirror-status mirrors)
        cluster-lines (map #(cluster-status (:name %)) clusters)
        kubeconfig-lines (map #(kubeconfig-status kubeconfig-dir (:name %)) clusters)
        ingress-line (ingress-status kubeconfig-dir mgmt-name)
        metallb-lines (map #(metallb-status kubeconfig-dir %) clusters)
        component-lines (mapcat (fn [cluster]
                                  (map #(components/component-status kubeconfig-dir (:name cluster) %)
                                       (forge-config/components-for-cluster cluster)))
                                clusters)
        connectivity-line (connectivity/connectivity-status cfg)
        dns-line (dns/dns-status cfg)]
    (concat [net-line] mirror-lines cluster-lines kubeconfig-lines
            [ingress-line] metallb-lines component-lines
            [connectivity-line dns-line]
            (info-lines cfg))))


;; --- Top-level status command ---

(defn status-command
  "Load config and print status for all forge resources."
  ([] (status-command nil))
  ([config-path]
   (let [cfg-result (forge-config/load-and-validate config-path)]
     (if (result/failure? cfg-result)
       (do
         (print-status :error "Config" (get-in cfg-result [:error :message]))
         cfg-result)
       (let [cfg (:result cfg-result)
             statuses (all-status cfg)]
         (doseq [{:keys [level category message]} statuses]
           (print-status level category message))
         (result/success {:statuses statuses}))))))
