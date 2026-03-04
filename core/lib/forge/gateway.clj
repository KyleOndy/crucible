(ns lib.forge.gateway
  "Caddy reverse-proxy container (forge-gateway) for *.forge.test routing"
  (:require
    [babashka.fs :as fs]
    [clojure.string :as str]
    [lib.forge.shell :as shell]
    [lib.forge.template :as tmpl]
    [lib.result :as result]))


(def ^:private container-name "forge-gateway")
(def ^:private caddyfile-path ".forge/gateway/Caddyfile")


(defn- container-running?
  [name]
  (result/success? (shell/docker-inspect name)))


(defn- argocd-block
  "Return a Caddyfile block routing argocd.forge.test to the mgmt control-plane."
  [mgmt-name]
  (tmpl/render "caddyfile-argocd.txt" {:mgmt-name mgmt-name}))


(defn- generate-caddyfile
  "Generate Caddyfile content for the given config."
  [cfg]
  (let [mgmt-name (get-in cfg [:management :name])
        workload-clusters (:clusters cfg)
        argocd (argocd-block mgmt-name)
        workload-blocks (map #(tmpl/render "caddyfile-workload.txt" {:cluster-name (:name %)})
                             workload-clusters)]
    (str/join "\n" (cons argocd workload-blocks))))


(defn ensure-gateway
  "Write Caddyfile and start forge-gateway container. Idempotent.
  Returns result/success or result/failure."
  [cfg]
  (let [caddyfile (generate-caddyfile cfg)
        dir (fs/parent caddyfile-path)]
    (fs/create-dirs dir)
    (spit caddyfile-path caddyfile)
    (if (container-running? container-name)
      (do
        (println (str "Gateway " container-name " already running, skipping"))
        (result/success {:action :already-running :name container-name}))
      (let [abs-path (str (fs/absolutize caddyfile-path))
            run-res (shell/docker-run
                      {:name container-name
                       :network (:network cfg)
                       :volumes [(str abs-path ":/etc/caddy/Caddyfile:ro")]
                       :ports ["80:80"]
                       :detach true}
                      "caddy:2")]
        (if (result/success? run-res)
          (do
            (println (str "Created gateway " container-name))
            (result/success {:action :created :name container-name}))
          (do
            (println (str "Failed to create gateway: "
                          (get-in run-res [:error :message])))
            run-res))))))


(defn delete-gateway
  "Remove the forge-gateway container. Idempotent.
  Returns result/success or result/failure."
  []
  (if-not (container-running? container-name)
    (do
      (println (str "Gateway " container-name " not found, skipping"))
      (result/success {:action :already-absent :name container-name}))
    (let [rm-res (shell/docker-rm container-name)]
      (if (result/success? rm-res)
        (do
          (println (str "Deleted gateway " container-name))
          (result/success {:action :deleted :name container-name}))
        (do
          (println (str "Failed to remove gateway: "
                        (get-in rm-res [:error :message])))
          rm-res)))))
