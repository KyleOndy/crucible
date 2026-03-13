(ns lib.forge.cluster-dns
  "Dnsmasq container lifecycle for in-cluster DNS resolution of *.forge.test"
  (:require
    [babashka.fs :as fs]
    [clojure.string :as str]
    [lib.forge.config :as forge-config]
    [lib.forge.shell :as shell]
    [lib.result :as result]))


(defn- container-state
  "Return container state string (running/exited/etc) or nil if not found."
  [name]
  (let [res (shell/run-cmd "docker" "inspect"
                           "--format" "{{.State.Status}}" name)]
    (when (result/success? res)
      (str/trim (:stdout (:result res))))))


(defn generate-dnsmasq-config
  "Build a dnsmasq.conf string from forge config.
  Maps each cluster name to its ingress IP via address= entries.
  Adds a catch-all for forge.test pointing to the management ingress IP."
  [config]
  (let [clusters (forge-config/all-clusters config)
        mgmt-name (get-in config [:management :name])
        mgmt-ip (forge-config/ingress-ip-for-cluster config mgmt-name)
        cluster-lines (for [cluster clusters
                            :let [cname (:name cluster)
                                  ip (forge-config/ingress-ip-for-cluster config cname)]
                            :when ip]
                        (str "address=/" cname ".forge.test/" ip))]
    (str/join "\n"
              (concat ["# forge-dns: in-cluster DNS for *.forge.test"
                       "no-resolv"
                       "domain-needed"
                       ""]
                      cluster-lines
                      [(str "address=/forge.test/" mgmt-ip)
                       ""]))))


(defn write-dnsmasq-config
  "Write dnsmasq.conf to .forge/dns/dnsmasq.conf.
  Returns absolute path string."
  [config]
  (let [config-path ".forge/dns/dnsmasq.conf"
        dir (fs/parent config-path)]
    (fs/create-dirs dir)
    (spit config-path (generate-dnsmasq-config config))
    (str (fs/absolutize config-path))))


(defn- wait-for-ready
  "Poll the dnsmasq container until it answers DNS queries or retries are exhausted.
  Returns result/success or result/failure."
  []
  (println "  Waiting for forge-dns to be ready...")
  (let [cname forge-config/dns-container-name]
    (loop [retries 30]
      (let [res (shell/run-cmd "timeout" "2" "docker" "exec" cname
                               "nslookup" "-type=a" "forge.test" "127.0.0.1")]
        (cond
          (result/success? res)
          (do
            (println "  forge-dns ready")
            (result/success {:action :ready :name cname}))

          (zero? retries)
          (result/failure :timeout
                          "Timed out waiting for forge-dns to be ready"
                          {:name cname})

          :else
          (do
            (Thread/sleep 1000)
            (recur (dec retries))))))))


(defn- ensure-image
  "Build the forge-dns Docker image if it doesn't already exist.
  Returns result/success or result/failure."
  []
  (let [image forge-config/dns-image-name]
    (if (result/success? (shell/docker-image-inspect image))
      (result/success {:action :already-exists :image image})
      (let [res (shell/docker-build image "docker/dnsmasq")]
        (if (result/success? res)
          (do (println (str "Built " image))
              res)
          (do (println (str "Failed to build " image))
              res))))))


(defn ensure-dnsmasq
  "Idempotent: ensure the forge-dns dnsmasq container is running.
  Creates with static IP on the forge network if absent; starts if stopped.
  Returns result/success or result/failure."
  [config]
  (let [cname forge-config/dns-container-name
        state (container-state cname)]
    (cond
      (= "running" state)
      (do
        (println (str "forge-dns already running, skipping"))
        (result/success {:action :already-running :name cname}))

      (some? state)
      ;; Container exists but stopped — start it
      (let [start-res (shell/docker-container-start cname)]
        (if (result/success? start-res)
          (do
            (println "Started forge-dns")
            (wait-for-ready))
          start-res))

      :else
      ;; Container absent — build image, write config, and create
      (let [img-res (ensure-image)]
        (if-not (result/success? img-res)
          img-res
          (let [config-path (write-dnsmasq-config config)
                dns-ip (forge-config/dns-ip config)
                network-name (:network config)
                run-res (shell/run-cmd
                          "docker" "run" "-d"
                          "--name" cname
                          "--network" network-name
                          "--ip" dns-ip
                          "-v" (str config-path ":/etc/dnsmasq.conf:ro")
                          "--restart" "unless-stopped"
                          forge-config/dns-image-name)]
            (if (result/success? run-res)
              (do
                (println (str "Created forge-dns at " dns-ip))
                (wait-for-ready))
              (do
                (println (str "Failed to create forge-dns: "
                              (get-in run-res [:error :message])))
                run-res))))))))


(defn stop-dnsmasq
  "Stop and remove the forge-dns container, preserving config files.
  Idempotent — skips if absent.
  Returns result/success or result/failure."
  []
  (let [cname forge-config/dns-container-name
        state (container-state cname)]
    (if (nil? state)
      (do
        (println "forge-dns not found, skipping")
        (result/success {:action :already-absent :name cname}))
      (let [rm-res (shell/docker-rm cname)]
        (if (result/success? rm-res)
          (do
            (println "Stopped forge-dns")
            (result/success {:action :stopped :name cname}))
          (do
            (println (str "Failed to remove forge-dns: "
                          (get-in rm-res [:error :message])))
            rm-res))))))


(defn delete-dnsmasq
  "Stop and remove the forge-dns container and its config directory.
  Idempotent — skips container removal if absent.
  Returns result/success or result/failure."
  []
  (let [rm-res (stop-dnsmasq)]
    (when (fs/exists? ".forge/dns")
      (fs/delete-tree ".forge/dns"))
    (if (result/success? rm-res)
      (do
        (println "Deleted forge-dns and config")
        (result/success {:action :deleted :name forge-config/dns-container-name}))
      rm-res)))
