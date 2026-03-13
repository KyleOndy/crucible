(ns lib.forge.shell
  "Shell execution helpers for docker, kind, kubectl, and helm"
  (:require
    [babashka.process :as process]
    [clojure.string :as str]
    [lib.result :as result]))


(defn run-cmd-combined
  "Run a shell command, merging stderr into stdout.
  Returns result/success or result/failure with combined output in :stdout."
  [& cmd]
  (try
    (let [res (apply process/shell
                     {:out :string :err :out :continue true :encoding "UTF-8"}
                     cmd)]
      (if (zero? (:exit res))
        (result/success {:stdout (str/trim (:out res)) :exit (:exit res)})
        (result/failure :external
                        (str "Command failed: " (str/join " " cmd))
                        {:stdout (str/trim (:out res))
                         :exit (:exit res)
                         :cmd cmd})))
    (catch Exception e
      (result/failure :external
                      (str "Command error: " (.getMessage e))
                      {:cmd cmd}))))


(defn run-cmd
  "Run a shell command. Returns result/success or result/failure.
  On success, :result is {:stdout ... :exit 0}.
  On failure, :error context includes :stdout :stderr :exit."
  [& cmd]
  (try
    (let [res (apply process/shell
                     {:out :string :err :string :continue true :encoding "UTF-8"}
                     cmd)]
      (if (zero? (:exit res))
        (result/success {:stdout (str/trim (:out res)) :exit (:exit res)})
        (result/failure :external
                        (str "Command failed: " (str/join " " cmd))
                        {:stdout (str/trim (:out res))
                         :stderr (str/trim (:err res))
                         :exit (:exit res)
                         :cmd cmd})))
    (catch Exception e
      (result/failure :external
                      (str "Command error: " (.getMessage e))
                      {:cmd cmd}))))


(defn cmd-exists?
  "Return true if the given command is available in PATH."
  [cmd]
  (try
    (let [res (process/shell {:out :string :err :string :continue true}
                             "which" cmd)]
      (zero? (:exit res)))
    (catch Exception _ false)))


(defn check-prerequisites
  "Check that docker, kind, and kubectl are in PATH.
  Returns result/success or result/failure listing missing tools."
  []
  (let [tools ["docker" "kind" "kubectl"]
        missing (remove cmd-exists? tools)]
    (if (seq missing)
      (result/failure :config
                      (str "Missing required tools: " (str/join ", " missing))
                      {:missing missing})
      (result/success {:tools tools}))))


;; --- Docker helpers ---

(defn docker
  "Run a docker command with the given args."
  [& args]
  (apply run-cmd "docker" args))


(defn docker-network-inspect
  "Inspect a Docker network by name. Returns result."
  [name]
  (docker "network" "inspect" name))


(defn docker-network-create
  "Create a Docker bridge network. Returns result."
  [name]
  (docker "network" "create" "--driver" "bridge" name))


(defn docker-network-create-with-subnet
  "Create a Docker bridge network with a fixed subnet. Returns result."
  [name subnet]
  (docker "network" "create" "--driver" "bridge" "--subnet" subnet name))


(defn docker-network-rm
  "Remove a Docker network. Returns result."
  [name]
  (docker "network" "rm" name))


(defn docker-inspect
  "Inspect a Docker container. Returns result."
  [name]
  (docker "container" "inspect" name))


(defn docker-container-start
  "Start a Docker container. Returns result."
  [name]
  (docker "start" name))


(defn docker-volume-create
  "Create a Docker volume. Returns result."
  [name]
  (docker "volume" "create" name))


(defn docker-rm
  "Remove a Docker container (force). Returns result."
  [name]
  (docker "rm" "-f" name))


(defn docker-tag
  "Tag a Docker image. Returns result."
  [source target]
  (docker "tag" source target))


(defn docker-push
  "Push a Docker image. Returns result."
  [image]
  (docker "push" image))


(defn docker-image-inspect
  "Inspect a Docker image. Returns result/success if found, result/failure if not."
  [image]
  (docker "image" "inspect" image))


(defn docker-build
  "Build a Docker image from a Dockerfile directory. Returns result."
  [tag context-dir]
  (docker "build" "-t" tag context-dir))


(defn docker-volume-rm
  "Remove a Docker volume. Returns result."
  [name]
  (docker "volume" "rm" name))


(defn docker-list-containers
  "List container names matching the given name filter (prefix match).
  Returns result with :stdout as newline-separated names, or empty string."
  [name-filter]
  (run-cmd "docker" "ps" "-a" "--filter" (str "name=" name-filter) "--format" "{{.Names}}"))


(defn docker-list-volumes
  "List volume names matching the given name filter (prefix match).
  Returns result with :stdout as newline-separated names, or empty string."
  [name-filter]
  (run-cmd "docker" "volume" "ls" "--filter" (str "name=" name-filter) "--format" "{{.Name}}"))


(defn docker-logs
  "Fetch logs from a Docker container, combining stdout and stderr.
  Accepts extra args (e.g. \"--since\" \"10s\"). Returns result."
  [name & args]
  (apply run-cmd-combined "docker" "logs" name args))


(defn docker-run
  "Run a Docker container with given options map and args.
  opts keys: :name :network :env :volumes :ports :detach
  :ports is a seq of \"host:container\" strings.
  Returns result."
  [{:keys [name network env volumes ports detach]} image & cmd-args]
  (let [base ["docker" "run"]
        name-args (when name ["--name" name])
        net-args (when network ["--network" network])
        env-args (mapcat (fn [[k v]] ["--env" (str k "=" v)]) (or env {}))
        vol-args (mapcat (fn [v] ["-v" v]) (or volumes []))
        port-args (mapcat (fn [p] ["-p" p]) (or ports []))
        detach-args (when detach ["-d"])
        restart-args ["--restart" "unless-stopped"]
        all-args (concat base name-args net-args env-args vol-args
                         port-args detach-args restart-args [image] cmd-args)]
    (apply run-cmd all-args)))


;; --- Kind helpers ---

(defn run-cmd-in
  "Run a shell command with string input on stdin.
  Returns result/success or result/failure."
  [input & cmd]
  (try
    (let [res (apply process/shell
                     {:out :string :err :string :continue true :in input :encoding "UTF-8"}
                     cmd)]
      (if (zero? (:exit res))
        (result/success {:stdout (str/trim (:out res)) :exit (:exit res)})
        (result/failure :external
                        (str "Command failed: " (str/join " " cmd))
                        {:stdout (str/trim (:out res))
                         :stderr (str/trim (:err res))
                         :exit (:exit res)
                         :cmd cmd})))
    (catch Exception e
      (result/failure :external
                      (str "Command error: " (.getMessage e))
                      {:cmd cmd}))))


(defn kind-get-clusters
  "List existing Kind clusters. Returns result with :stdout as newline-separated names."
  []
  (run-cmd "kind" "get" "clusters"))


(defn kind-cluster-exists?
  "Return true if a Kind cluster with the given name exists."
  [name]
  (let [res (kind-get-clusters)]
    (and (result/success? res)
         (some #(= % name)
               (str/split-lines (:stdout (:result res)))))))


(defn kind-create-cluster
  "Create a Kind cluster with the given name, config file path, and kubeconfig path.
  Writes kubeconfig to kubeconfig-path instead of the default ~/.kube/config. Returns result."
  [name config-path kubeconfig-path]
  (run-cmd "kind" "create" "cluster" "--name" name "--config" config-path "--kubeconfig" kubeconfig-path))


(defn kind-delete-cluster
  "Delete a Kind cluster by name. Returns result."
  [name]
  (run-cmd "kind" "delete" "cluster" "--name" name))


(defn kind-get-kubeconfig
  "Get kubeconfig for a Kind cluster. Returns result with :stdout as kubeconfig YAML."
  [name]
  (run-cmd "kind" "get" "kubeconfig" "--name" name))


(defn kind-get-nodes
  "List nodes for a Kind cluster. Returns result with :stdout as newline-separated node names."
  [name]
  (run-cmd "kind" "get" "nodes" "--name" name))


(defn docker-network-connect
  "Connect a container to a Docker network. Returns result."
  [network container]
  (docker "network" "connect" network container))


(defn docker-exec
  "Run a command inside a Docker container. Returns result."
  [container & cmd]
  (apply run-cmd "docker" "exec" container cmd))


(defn docker-exec-in
  "Run a command inside a Docker container with stdin input. Returns result."
  [input container & cmd]
  (apply run-cmd-in input "docker" "exec" "-i" container cmd))


;; --- kubectl helpers ---

(defn kubectl-apply-stdin
  "Apply a manifest from stdin. Returns result."
  [manifest kubeconfig]
  (run-cmd-in manifest "kubectl" "apply" "-f" "-" "--kubeconfig" kubeconfig))


(defn kubectl-get-json
  "Get a resource as JSON. Returns result with :stdout as JSON string."
  [resource namespace kubeconfig]
  (run-cmd "kubectl" "get" resource "-n" namespace "--kubeconfig" kubeconfig "-o" "json"))


(defn kubectl-apply
  "Apply a manifest from a file path with kubeconfig. Returns result."
  [file-path kubeconfig]
  (run-cmd "kubectl" "apply" "-f" file-path "--kubeconfig" kubeconfig))


(defn kubectl-apply-server-side
  "Apply a manifest from a file path with server-side apply. Returns result."
  [file-path kubeconfig]
  (run-cmd "kubectl" "apply" "--server-side" "--force-conflicts" "-f" file-path
           "--kubeconfig" kubeconfig))


(defn kubectl-apply-kustomize
  "Apply a kustomization directory with server-side apply. Returns result."
  [dir-path kubeconfig]
  (run-cmd "kubectl" "apply" "--server-side" "--force-conflicts" "-k" dir-path
           "--kubeconfig" kubeconfig))


(defn kubectl-create-namespace
  "Create a namespace, succeeding even if it already exists. Returns result."
  [namespace kubeconfig]
  (let [res (run-cmd "kubectl" "create" "namespace" namespace "--kubeconfig" kubeconfig)]
    (if (result/success? res)
      res
      (if (str/includes? (get-in res [:error :context :stderr] "") "AlreadyExists")
        (result/success {:stdout "" :exit 0})
        res))))


(defn kubectl-patch
  "Apply a strategic merge patch file to a resource. Returns result."
  [patch-file kubeconfig]
  (run-cmd "kubectl" "apply" "--server-side" "--force-conflicts"
           "-f" patch-file "--kubeconfig" kubeconfig))


(defn kubectl-wait
  "Wait for a condition on a resource with timeout. Returns result."
  [resource condition namespace timeout-seconds kubeconfig]
  (run-cmd "kubectl" "wait" (str "--for=condition=" condition)
           resource "-n" namespace
           (str "--timeout=" timeout-seconds "s")
           "--kubeconfig" kubeconfig))


(defn kubectl-wait-for-crds
  "Wait for CRDs to be established. Returns result/success or result/failure."
  [crd-names timeout-seconds kubeconfig]
  (let [results (map #(run-cmd "kubectl" "wait"
                               "--for=condition=established"
                               (str "crd/" %)
                               (str "--timeout=" timeout-seconds "s")
                               "--kubeconfig" kubeconfig)
                     crd-names)]
    (or (first (filter result/failure? results))
        (result/success {:action :crds-established}))))
