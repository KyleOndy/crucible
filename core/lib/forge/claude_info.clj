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
  []
  (let [res (config/load-and-validate)]
    (if (result/failure? res)
      (do
        (println "Warning: could not load forge.yaml —" (get-in res [:error :message]))
        (println "(Showing static info only)\n"))
      (let [cfg (:result res)
            kubeconfig-dir (config/expand-kubeconfig-dir cfg)
            workload-clusters (:clusters cfg)
            mgmt-name (get-in cfg [:management :name])
            network (:network cfg)
            cluster-names (map :name workload-clusters)
            caddyfile-path (str (fs/cwd) "/.forge/gateway/Caddyfile")]

        (println "=== Forge Architecture Info ===\n")

        (println "Config file:     forge.yaml")
        (println (str "Network:         " network))
        (println (str "Caddyfile:       " caddyfile-path))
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
        (println "  Routing: dnsmasq → Caddy → ingress controller → K8s Service")
        (println "  dnsmasq:  *.forge.test           → 127.0.0.1")
        (doseq [n cluster-names]
          (println (str "  Caddy:    *." n ".forge.test → " n "-control-plane:80")))
        (println "")
        (println "  NOTE: nothing listens on port 80 by default.")
        (println "  Deploy an ingress controller with hostPort 80 to receive traffic.")
        (println "")

        (println "--- Example URLs ---")
        (when (seq cluster-names)
          (let [first-cluster (first cluster-names)]
            (println (str "  http://myapp." first-cluster ".forge.test"))
            (println (str "  http://api."   first-cluster ".forge.test"))))
        (println (str "  http://argocd.forge.test  (management cluster)"))
        (println ""))))

  (println "--- Key Docs ---")
  (println "  docs/workload-dns-guide.md  — DNS routing + ingress controller setup")
  (println "  docs/setup-guide.md         — Initial forge setup and configuration")
  (println "")

  (println "--- Key Source Files ---")
  (let [cwd (str (fs/cwd))]
    (println (str "  " cwd "/forge.yaml"))
    (println (str "  " cwd "/core/lib/forge/config.clj"))
    (println (str "  " cwd "/core/lib/forge/gateway.clj"))
    (println (str "  " cwd "/core/lib/forge/orchestrator.clj"))
    (println (str "  " cwd "/core/templates/forge/caddyfile-workload.txt"))
    (println (str "  " cwd "/core/templates/forge/caddyfile-argocd.txt")))

  {:success true :result :info-displayed})
