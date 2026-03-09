(ns lib.forge.claude-info
  "Print architectural info useful for AI assistants and humans working with forge."
  (:require
    [babashka.fs :as fs]
    [lib.forge.config :as config]
    [lib.result :as result]))


(defn- kubeconfig-path
  [kubeconfig-dir cluster-name]
  (str kubeconfig-dir "/" cluster-name ".yaml"))


(defn claude-info-command
  "Print key paths, DNS conventions, and cluster info from forge.yaml."
  ([] (claude-info-command nil))
  ([config-path]
   (let [res (config/load-and-validate config-path)]
     (if (result/failure? res)
       (do
         (println "Warning: could not load forge.yaml -" (get-in res [:error :message]))
         (println "(Showing static info only)\n"))
       (let [cfg              (:result res)
             kubeconfig-dir   (config/expand-kubeconfig-dir cfg)
             workload-clusters (:clusters cfg)
             mgmt-name        (get-in cfg [:management :name])
             network          (:network cfg)
             cluster-names    (map :name workload-clusters)
             mgmt-ip          (config/ingress-ip-for-cluster cfg mgmt-name)]

         (println "=== Forge Architecture Info ===\n")

         (println "Config file:     forge.yaml")
         (println (str "Network:         " network))
         (println "")

         (println "--- Clusters ---")
         (println (str "Management:      " mgmt-name))
         (doseq [c workload-clusters]
           (println (str "Workload:        " (:name c))))
         (println "")

         (println "--- Kubeconfigs ---")
         (println (str "Directory:       " kubeconfig-dir))
         (println (str "Management:      " (kubeconfig-path kubeconfig-dir mgmt-name)))
         (doseq [c workload-clusters]
           (println (str "Workload:        " (kubeconfig-path kubeconfig-dir (:name c)))))
         (println "")

         (println "--- DNS Convention ---")
         (println "  <service>.<cluster>.forge.test")
         (println "")
         (println "  Routing: dnsmasq -> MetalLB IP -> ingress controller -> K8s Service")
         (println (str "  dnsmasq:  *.forge.test           -> " mgmt-ip " (mgmt)"))
         (doseq [n cluster-names]
           (println (str "  dnsmasq:  *." n ".forge.test -> " (config/ingress-ip-for-cluster cfg n))))
         (println "")
         (println "  Prerequisite: docker-mac-net-connect must be running on the Mac host.")
         (println ""))))

   (println "--- Key Docs ---")
   (println "  docs/workload-dns-guide.md  - DNS routing + ingress controller setup")
   (println "  docs/setup-guide.md         - Initial forge setup and configuration")
   (println "")

   (println "--- Key Source Files ---")
   (let [cwd (str (fs/cwd))]
     (println (str "  " cwd "/forge.yaml"))
     (println (str "  " cwd "/core/lib/forge/config.clj"))
     (println (str "  " cwd "/core/lib/forge/connectivity.clj"))
     (println (str "  " cwd "/core/lib/forge/orchestrator.clj")))

   {:success true :result :info-displayed}))
