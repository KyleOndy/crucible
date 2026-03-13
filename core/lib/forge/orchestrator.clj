(ns lib.forge.orchestrator
  "Sequenced up/down/nuke operations for forge"
  (:require
    [babashka.fs :as fs]
    [lib.config :as config]
    [lib.forge.cluster :as cluster]
    [lib.forge.cluster-dns :as cluster-dns]
    [lib.forge.components :as components]
    [lib.forge.config :as forge-config]
    [lib.forge.connectivity :as connectivity]
    [lib.forge.coredns :as coredns]
    [lib.forge.discovery :as discovery]
    [lib.forge.dns :as dns]
    [lib.forge.ingress :as ingress]
    [lib.forge.kubeconfig :as kubeconfig]
    [lib.forge.metallb :as metallb]
    [lib.forge.mirrors :as mirrors]
    [lib.forge.network :as network]
    [lib.forge.pre-push :as pre-push]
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


(defn- run-parallel
  "Execute [[label thunk] ...] pairs concurrently via futures.
  Prints each label as tasks start. Waits for ALL to complete before returning.
  Returns first failure encountered or success if all succeed."
  [steps]
  (let [labeled-futures (mapv (fn [[label thunk]]
                                (println (str "\n" (step-prefix) " " label))
                                [label (future (thunk))])
                              steps)
        results (mapv (fn [[label f]] [label @f]) labeled-futures)
        failures (filter (fn [[_ r]] (result/failure? r)) results)]
    (if (seq failures)
      (do
        (doseq [[label _] failures]
          (when (config/terminal-supports-color?)
            (println (config/red (str "  Failed: " label)))))
        (second (first failures)))
      (result/success {:action :all-parallel-ok}))))


(defn- run-phases
  "Execute a sequence of phase thunks sequentially, stopping on first failure.
  Each thunk takes no arguments and returns a result."
  [phase-thunks]
  (reduce (fn [_ thunk]
            (let [r (thunk)]
              (if (result/failure? r)
                (reduced r)
                r)))
          nil
          phase-thunks))


(defn- load-cfg
  "Load and validate config, returning [cfg nil] or [nil error-result]."
  [config-path]
  (let [res (forge-config/load-and-validate config-path)]
    (if (result/failure? res)
      (do
        (println (str "Config error: " (get-in res [:error :message])))
        [nil res])
      [(:result res) nil])))


(defn- metallb-pipeline-for-cluster
  "Run the full MetalLB setup pipeline for a single cluster sequentially:
  install → wait → CRDs → configure → smoke (workload clusters only).
  Returns result/success or result/failure."
  [cluster cfg kubeconfig-dir]
  (let [cluster-name (:name cluster)
        kubeconfig (str kubeconfig-dir "/" cluster-name)
        pool (forge-config/metallb-pool-for-cluster cfg cluster-name)
        workload? (not (:management? cluster))]
    (run-steps
      (cond-> [[(str "[" cluster-name "] Apply MetalLB manifest")
                #(metallb/install-metallb-on-workload kubeconfig)]
               [(str "[" cluster-name "] Wait for controller")
                #(metallb/wait-for-metallb kubeconfig)]
               [(str "[" cluster-name "] Wait for CRDs")
                #(metallb/wait-for-metallb-crds kubeconfig)]
               [(str "[" cluster-name "] Configure MetalLB pools")
                #(if pool
                   (metallb/configure-metallb pool kubeconfig)
                   (result/success {:action :no-pool}))]]
        workload?
        (conj [(str "[" cluster-name "] Smoke test MetalLB")
               #(if pool
                  (metallb/smoke-test-metallb kubeconfig pool)
                  (do (println (str "  [" cluster-name "] No pool configured, skipping"))
                      (result/success {:action :no-pool})))])))))


(defn up-from-config
  "Converge forge to desired state from a pre-loaded config map.
  Allows callers to override config values (e.g. kubeconfig_dir for ralph).
  Idempotent. Returns result/success or result/failure."
  [cfg]
  (let [network-name (:network cfg)
        mirrors-cfg (or (:mirrors cfg) [])
        clusters (forge-config/all-clusters cfg)
        kubeconfig-dir (forge-config/expand-kubeconfig-dir cfg)
        mgmt-name (get-in cfg [:management :name])
        mgmt-kubeconfig (str kubeconfig-dir "/" mgmt-name)]
    (run-phases
      [;; Phase 1: DNS + Network
       (fn []
         (run-steps
           [["Checking DNS" #(let [{:keys [level] :as s} (dns/dns-status cfg)]
                               (if (not= :ok level)
                                 (result/success {:dns-status s :warnings [(str (:message s))]})
                                 (result/success {:dns-status s})))]
            ["Ensuring network" #(network/ensure-network network-name (forge-config/subnet cfg))]
            ["Ensuring forge-dns" #(cluster-dns/ensure-dnsmasq cfg)]
            ["Checking docker-mac-net-connect" #(connectivity/check-docker-mac-net-connect (forge-config/subnet cfg))]]))
       ;; Phase 2: Mirrors
       (fn [] (run-steps [["Ensuring mirrors" #(mirrors/ensure-all-mirrors mirrors-cfg network-name)]]))
       ;; Phase 3: Pre-push and cluster creation concurrently (both depend only on mirrors)
       (fn []
         (run-parallel
           [["Pre-pushing cached images" #(pre-push/pre-push-images (or (:pre_push cfg) []) mirrors-cfg)]
            ["Ensuring clusters" #(cluster/ensure-all-clusters clusters network-name mirrors-cfg kubeconfig-dir)]]))
       ;; Phase 4: Per-cluster MetalLB pipelines + ingress apply, all concurrent
       (fn []
         (run-parallel
           (into (mapv (fn [cluster]
                         [(str "MetalLB pipeline [" (:name cluster) "]")
                          (fn [] (metallb-pipeline-for-cluster cluster cfg kubeconfig-dir))])
                       clusters)
                 [["Applying ingress-nginx" #(ingress/apply-ingress cfg mgmt-kubeconfig)]])))
       ;; Phase 4b: Wait for ingress-nginx deployment + LB IP + TCP (after MetalLB is configured)
       (fn [] (run-steps [["Waiting for ingress readiness" #(ingress/wait-for-ingress-ready mgmt-kubeconfig)]]))
       ;; Phase 4c: Patch CoreDNS and smoke-test in all clusters (concurrent per cluster)
       (fn []
         (let [dns-ip (forge-config/dns-ip cfg)
               mgmt-ingress-ip (forge-config/ingress-ip-for-cluster cfg mgmt-name)]
           (run-parallel
             (mapv (fn [cluster]
                     (let [cluster-name (:name cluster)
                           kubeconfig (str kubeconfig-dir "/" cluster-name)]
                       [(str "CoreDNS [" cluster-name "]")
                        #(run-steps
                           [[(str "[" cluster-name "] Patch CoreDNS")
                             (fn [] (coredns/patch-coredns dns-ip kubeconfig))]
                            [(str "[" cluster-name "] DNS smoke test")
                             (fn [] (coredns/smoke-test-coredns mgmt-ingress-ip kubeconfig))]])]))
                   clusters))))
       ;; Phase 5: Deploy components (parallel across clusters, sequential within)
       (fn []
         (let [clusters-with-components (filter #(seq (forge-config/components-for-cluster %)) clusters)]
           (if (empty? clusters-with-components)
             (result/success {:action :no-components})
             (run-parallel
               (mapv (fn [cluster]
                       [(str "Components [" (:name cluster) "]")
                        #(components/deploy-cluster-components cluster cfg kubeconfig-dir)])
                     clusters-with-components)))))
       ;; Phase 6: Connectivity check
       (fn [] (run-steps [["Checking connectivity" #(connectivity/check-connectivity cfg)]]))])))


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
  (let [cluster-names  (discovery/discover-clusters)
        mirror-names   (discovery/discover-mirror-containers)
        kubeconfig-dir (try-load-kubeconfig-dir config-path)]
    (run-steps
      [["Deleting clusters"    #(cluster/delete-all-clusters cluster-names)]
       ["Deleting kubeconfigs" #(kubeconfig/delete-all-kubeconfigs cluster-names kubeconfig-dir)]
       ["Stopping mirrors"     #(mirrors/stop-all-mirrors-by-name mirror-names)]
       ["Stopping forge-dns"   #(cluster-dns/stop-dnsmasq)]])))


(defn nuke
  "Discover and delete all forge-owned resources: clusters, kubeconfigs, mirrors, volumes, network.
  Config is consulted best-effort for kubeconfig directory only.
  Returns result/success or result/failure."
  [config-path]
  (let [cluster-names  (discovery/discover-clusters)
        mirror-names   (discovery/discover-mirror-containers)
        volume-names   (discovery/discover-mirror-volumes)
        network-name   (discovery/discover-network)
        kubeconfig-dir (try-load-kubeconfig-dir config-path)]
    (run-steps
      (cond-> [["Deleting clusters"    #(cluster/delete-all-clusters cluster-names)]
               ["Deleting kubeconfigs" #(kubeconfig/delete-all-kubeconfigs cluster-names kubeconfig-dir)]
               ["Deleting mirrors"     #(mirrors/delete-all-mirrors-by-name mirror-names volume-names)]
               ["Deleting forge-dns"   #(cluster-dns/delete-dnsmasq)]]
        network-name
        (conj ["Deleting network" #(network/delete-network network-name)])))))
