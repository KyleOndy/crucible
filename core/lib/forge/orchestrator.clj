(ns lib.forge.orchestrator
  "Sequenced up/down/nuke operations for forge"
  (:require
    [babashka.fs :as fs]
    [lib.config :as config]
    [lib.forge.cluster :as cluster]
    [lib.forge.cluster-dns :as cluster-dns]
    [lib.forge.config :as forge-config]
    [lib.forge.dag :as dag]
    [lib.forge.dag-plan :as dag-plan]
    [lib.forge.discovery :as discovery]
    [lib.forge.kubeconfig :as kubeconfig]
    [lib.forge.mirrors :as mirrors]
    [lib.forge.network :as network]
    [lib.result :as result]))


(defn- step-prefix
  []
  (if (config/terminal-supports-color?)
    (config/blue "==>")
    "==>"))


(defn- run-steps
  "Execute a sequence of [label thunk] pairs, stopping on first failure.
  Prints each label before running its thunk. Collects :warnings from step
  results and re-prints them at the end.
  Returns result/success or result/failure."
  [steps]
  (loop [remaining steps
         all-warnings []]
    (if (empty? remaining)
      (do
        (when (seq all-warnings)
          (println (str "\n" (step-prefix) " Warnings"))
          (doseq [w all-warnings]
            (println (str "  " (if (config/terminal-supports-color?)
                                 (config/yellow (str "⚠ " w))
                                 (str "WARNING: " w))))))
        (result/success {:action :all-steps-ok}))
      (let [[label thunk] (first remaining)
            _ (println (str "\n" (step-prefix) " " label))
            res (thunk)]
        (if (result/failure? res)
          (do
            (when (config/terminal-supports-color?)
              (println (config/red (str "  Failed: " label))))
            res)
          (recur (rest remaining)
                 (into all-warnings (get-in res [:result :warnings] []))))))))


(defn- load-cfg
  "Load and validate config, returning [cfg nil] or [nil error-result]."
  [config-path]
  (let [res (forge-config/load-and-validate config-path)]
    (if (result/failure? res)
      (do
        (println (str "Config error: " (get-in res [:error :message])))
        [nil res])
      [(:result res) nil])))


(defn up-from-config
  "Converge forge to desired state from a pre-loaded config map.
  Uses DAG-based execution for maximum parallelism with explicit dependencies.
  Includes reconciliation to clean up orphaned resources.
  Idempotent. Returns result/success or result/failure."
  [cfg]
  (let [dag (dag-plan/build-dag cfg)
        validation (dag/validate-dag dag)]
    (if (result/failure? validation)
      validation
      (let [final-state (dag/execute dag)
            summary (dag/summarize final-state)]
        (dag/print-summary summary)
        (if (seq (:failed summary))
          (result/failure :dag-execution
                          (str "forge up failed: "
                               (count (:failed summary)) " node(s) failed")
                          {:summary summary})
          (result/success {:action :forge-up-ok :summary summary}))))))


(defn up
  "Converge forge to desired state. Loads config from path, then delegates to up-from-config.
  Idempotent. Returns result/success or result/failure."
  [config-path]
  (let [[cfg err] (load-cfg config-path)]
    (or err (up-from-config cfg))))


(defn- try-load-kubeconfig-dir
  "Try to read kubeconfig_dir from config file. Falls back to default-kubeconfig-dir."
  [config-path]
  (let [res (forge-config/load-config (forge-config/resolve-config-path config-path))]
    (if (result/success? res)
      (forge-config/expand-kubeconfig-dir (:result res))
      (do
        (println (str "Could not load config for kubeconfig dir, using default: "
                      forge-config/default-kubeconfig-dir))
        (str (fs/expand-home forge-config/default-kubeconfig-dir))))))


(defn down
  "Discover and delete all forge-owned clusters; stop mirror containers but preserve data volumes.
  Config is consulted best-effort for kubeconfig directory only.
  Returns result/success or result/failure."
  [config-path]
  (let [cluster-names (discovery/discover-clusters)
        mirror-names (discovery/discover-mirror-containers)
        kubeconfig-dir (try-load-kubeconfig-dir config-path)]
    (run-steps
      [["Deleting clusters" #(cluster/delete-all-clusters cluster-names)]
       ["Deleting kubeconfigs" #(kubeconfig/delete-all-kubeconfigs cluster-names kubeconfig-dir)]
       ["Stopping mirrors" #(mirrors/stop-all-mirrors-by-name mirror-names)]
       ["Stopping forge-dns" #(cluster-dns/stop-dnsmasq)]])))


(defn nuke
  "Discover and delete all forge-owned resources: clusters, kubeconfigs, mirrors, volumes, network.
  Config is consulted best-effort for kubeconfig directory only.
  Returns result/success or result/failure."
  [config-path]
  (let [cluster-names (discovery/discover-clusters)
        mirror-names (discovery/discover-mirror-containers)
        volume-names (discovery/discover-mirror-volumes)
        network-name (discovery/discover-network)
        kubeconfig-dir (try-load-kubeconfig-dir config-path)]
    (run-steps
      (cond-> [["Deleting clusters" #(cluster/delete-all-clusters cluster-names)]
               ["Deleting kubeconfigs" #(kubeconfig/delete-all-kubeconfigs cluster-names kubeconfig-dir)]
               ["Deleting mirrors" #(mirrors/delete-all-mirrors-by-name mirror-names volume-names)]
               ["Deleting forge-dns" #(cluster-dns/delete-dnsmasq)]]
        network-name
        (conj ["Deleting network" #(network/delete-network network-name)])))))
