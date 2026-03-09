(ns lib.forge.ralph
  "RALPH loop — Run And LoopPass Heuristics.
  Runs Claude Code iteratively against verification checks until all pass.
  Supports simple mode (--check flags) and phase mode (--phase-dir)."
  (:require
    [babashka.fs :as fs]
    [babashka.process :as process]
    [clojure.edn :as edn]
    [clojure.string :as str]
    [lib.forge.config :as forge-config]
    [lib.forge.orchestrator :as orchestrator]
    [lib.forge.shell :as shell]
    [lib.result :as result])
  (:import
    (java.time
      LocalDateTime)
    (java.time.format
      DateTimeFormatter)
    (java.util.concurrent
      TimeUnit)))


;; --- State for cleanup ---

(def ^:private claude-process (atom nil))


;; --- Support functions ---

(defn- timestamp
  []
  (.format (LocalDateTime/now) (DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss")))


(defn- init-scratchpad
  [path task checks]
  (spit path (str "# RALPH Scratchpad\n\n"
                  "## Task\n" task "\n\n"
                  "## Checks\n"
                  (str/join "\n" (map #(str "- `" % "`") checks))
                  "\n\n")))


(defn- append-to-scratchpad
  [path content]
  (spit path content :append true))


(defn run-checks
  "Execute each check command via sh -c. Returns {:passed bool :results [{:cmd :exit :output}]}.
  Optional kubeconfig path is set as KUBECONFIG env var so check commands can reference $KUBECONFIG."
  ([checks] (run-checks checks nil))
  ([checks kubeconfig]
   (let [env (cond-> (into {} (System/getenv))
               kubeconfig (assoc "KUBECONFIG" kubeconfig))
         results (mapv (fn [cmd]
                         (try
                           (let [res (process/shell {:out :string :err :out
                                                     :continue true :encoding "UTF-8"
                                                     :env env}
                                                    "sh" "-c" cmd)]
                             {:cmd cmd :exit (:exit res) :output (str/trim (:out res))})
                           (catch Exception e
                             {:cmd cmd :exit 1 :output (.getMessage e)})))
                       checks)]
     {:passed (every? #(zero? (:exit %)) results)
      :results results})))


(defn invoke-claude
  "Invoke claude CLI with prompt. Inherits stdout/stderr for streaming.
  Returns {:exit int}."
  [prompt {:keys [kubeconfig timeout sandbox]}]
  (let [sandbox-args (when sandbox ["--permission-mode" "bypassPermissions"])
        cmd (into ["claude" "--print" "--verbose"
                   "--output-format" "stream-json"
                   "--dangerously-skip-permissions"
                   "--allowedTools" "Bash,Edit,Read,Write,Glob,Grep"]
                  (concat sandbox-args ["--" prompt]))
        env (-> (into {} (System/getenv))
                (assoc "KUBECONFIG" kubeconfig
                       "NO_PROXY" "127.0.0.1,localhost")
                (dissoc "CLAUDECODE"))
        proc (process/process {:cmd cmd
                               :out :inherit
                               :err :inherit
                               :env env
                               :dir (System/getProperty "user.dir")})]
    (reset! claude-process (:proc proc))
    (try
      (let [exited (.waitFor (:proc proc) timeout TimeUnit/SECONDS)]
        (if exited
          {:exit (.exitValue (:proc proc))}
          (do
            (.destroyForcibly (:proc proc))
            (println "\nClaude timed out after" timeout "seconds")
            {:exit 124})))
      (finally
        (reset! claude-process nil)))))


(defn- build-prompt
  "Construct the prompt string for Claude."
  [{:keys [task context scratchpad iteration cluster-name kubeconfig checks]}]
  (str task "\n\n"
       (when context (str "Context: " context "\n\n"))
       "Cluster: " cluster-name "\n"
       "KUBECONFIG: " kubeconfig "\n"
       "Iteration: " iteration "\n\n"
       "Scratchpad file (read this first, append your notes): " scratchpad "\n\n"
       "Verification checks (all must exit 0):\n"
       (str/join "\n" (map #(str "  " %) checks))
       "\n\n"
       "Instructions:\n"
       "1. Read the scratchpad to understand prior iterations\n"
       "2. Make changes to pass the checks\n"
       "3. Run the checks yourself to verify before finishing\n"
       "4. Append your notes and findings to the scratchpad\n"))


(defn- load-phase-file
  "Read and validate an EDN phase file. Returns the parsed map or throws."
  [path]
  (let [content (slurp (str path))
        data (edn/read-string content)]
    (when-not (map? data)
      (throw (ex-info (str "Phase file must contain a map: " path) {:path (str path)})))
    (when-not (:checks data)
      (throw (ex-info (str "Phase file missing :checks key: " path) {:path (str path)})))
    (when-not (sequential? (:checks data))
      (throw (ex-info (str "Phase :checks must be a sequence: " path) {:path (str path)})))
    data))


;; --- Core RALPH loop ---

(defn- run-loop
  "Execute the RALPH loop: invoke Claude, run checks, repeat until pass or max iterations.
  Returns result/success or result/failure."
  [{:keys [task context checks scratchpad kubeconfig cluster-name
           max-iterations timeout sandbox]}]
  (when-not (fs/exists? scratchpad)
    (init-scratchpad scratchpad task checks))
  (loop [iteration 1]
    (println (str "\n=== RALPH Iteration " iteration "/" max-iterations " ==="))
    (append-to-scratchpad scratchpad (str "\n## Iteration " iteration "\n\n"))
    (let [prompt (build-prompt {:task task :context context :scratchpad scratchpad
                                :iteration iteration :cluster-name cluster-name
                                :kubeconfig kubeconfig :checks checks})
          _ (invoke-claude prompt {:kubeconfig kubeconfig :timeout timeout
                                   :sandbox sandbox})]
      (println (str "\n--- Running checks (iteration " iteration ") ---"))
      (let [{:keys [passed results]} (run-checks checks kubeconfig)
            check-summary (str/join "\n"
                                    (map (fn [{:keys [cmd exit output]}]
                                           (str (if (zero? exit) "PASS" "FAIL")
                                                " | " cmd
                                                (when-not (str/blank? output)
                                                  (str "\n  " (first (str/split-lines output))))))
                                         results))]
        (append-to-scratchpad scratchpad (str "\n### Check Results\n```\n" check-summary "\n```\n"))
        (println check-summary)
        (cond
          passed
          (do (println (str "\nAll checks passed on iteration " iteration))
              (result/success {:iterations iteration :passed true}))

          (>= iteration max-iterations)
          (do (println (str "\nMax iterations (" max-iterations ") reached. Checks still failing."))
              (result/failure :max-iterations
                              (str "RALPH failed after " max-iterations " iterations")
                              {:iterations iteration}))

          :else
          (recur (inc iteration)))))))


(defn- run-ralph-phases
  "Execute phases sequentially. Each phase is its own RALPH loop.
  Returns result/success or result/failure."
  [opts phase-files]
  (let [sorted-files (sort-by str phase-files)]
    (loop [remaining sorted-files
           phase-num 1]
      (if (empty? remaining)
        (do (println "\nAll phases completed successfully!")
            (result/success {:phases (count sorted-files) :passed true}))
        (let [phase-file (first remaining)
              phase-name (str/replace (fs/file-name phase-file) #"\.edn$" "")
              _ (println (str "\n=== Phase " phase-num "/" (count sorted-files) ": " phase-name " ==="))
              phase-data (load-phase-file phase-file)
              phase-log-dir (str (:log-dir opts) "/phase-" phase-name)
              phase-scratchpad (str (fs/parent (:scratchpad opts))
                                    "/RALPH_SCRATCHPAD_" phase-name ".md")
              phase-opts (merge opts
                                {:checks (:checks phase-data)
                                 :context (or (:context phase-data) (:context opts))
                                 :scratchpad phase-scratchpad
                                 :log-dir phase-log-dir})
              _ (fs/create-dirs phase-log-dir)
              phase-result (run-loop phase-opts)]
          (if (result/failure? phase-result)
            (do (println (str "\nPhase " phase-name " failed. Aborting."))
                phase-result)
            (recur (rest remaining) (inc phase-num))))))))


;; --- Flag parsing ---

(defn- parse-ralph-flags
  "Parse ralph run flags. Returns map of parsed options + remaining task string."
  [args]
  (loop [remaining args
         opts {:max-iterations 10 :timeout 300 :sandbox true :cleanup true
               :checks [] :task-file nil :phase-dir nil :cluster nil}]
    (if (empty? remaining)
      opts
      (let [flag (first remaining)
            rest-args (rest remaining)]
        (case flag
          "--check"
          (recur (rest rest-args)
                 (update opts :checks conj (first rest-args)))

          "--task-file"
          (recur (rest rest-args)
                 (assoc opts :task-file (first rest-args)))

          "--phase-dir"
          (recur (rest rest-args)
                 (assoc opts :phase-dir (first rest-args)))

          "--max-iterations"
          (recur (rest rest-args)
                 (assoc opts :max-iterations (Integer/parseInt (first rest-args))))

          "--timeout"
          (recur (rest rest-args)
                 (assoc opts :timeout (Integer/parseInt (first rest-args))))

          "--no-sandbox"
          (recur rest-args (assoc opts :sandbox false))

          "--cluster"
          (recur (rest rest-args)
                 (assoc opts :cluster (first rest-args)))

          "--no-cleanup"
          (recur rest-args (assoc opts :cleanup false))

          ;; Not a flag — treat as task description
          (assoc opts :task (str/join " " remaining)))))))


;; --- Subcommands ---

(defn- ralph-help
  []
  (println
    (str "Ralph — RALPH loop (Run And Loop Pass Heuristics)\n\n"
         "Runs Claude Code iteratively against verification checks until all pass.\n\n"
         "Usage:\n"
         "  crucible forge ralph run [flags] \"task description\"\n"
         "  crucible forge ralph init <name>\n"
         "  crucible forge ralph status\n"
         "  crucible forge ralph help\n\n"
         "Run flags:\n"
         "  --check <cmd>           Verification command (repeatable, all must exit 0)\n"
         "  --task-file <path>      EDN file with :checks and :context\n"
         "  --phase-dir <path>      Directory of numbered EDN phase files\n"
         "  --max-iterations <n>    Max iterations per phase (default: 10)\n"
         "  --timeout <secs>        Per-claude invocation timeout (default: 300)\n"
         "  --no-sandbox            Disable macOS Seatbelt sandbox\n"
         "  --cluster <name>        Target cluster (default: first workload cluster)\n"
         "  --no-cleanup            Skip forge down on completion\n\n"
         "Modes:\n"
         "  Simple: --check flags or --task-file (quick tasks)\n"
         "  Phases: --phase-dir for structured multi-step work\n\n"
         "Examples:\n"
         "  crucible forge ralph run --check \"kubectl get nodes\" \"Create nginx deployment\"\n"
         "  crucible forge ralph run --task-file task.edn \"Implement feature\"\n"
         "  crucible forge ralph run --phase-dir ./phases/clin-708/ \"Multi-step task\"\n"
         "  crucible forge ralph init clin-708\n"))
  (result/success {:action :help-displayed}))


(defn- ralph-status
  [config-path]
  (let [res (forge-config/load-and-validate config-path)]
    (if (result/failure? res)
      (do (println "No forge config found. Run 'forge up' first.")
          res)
      (let [cfg (:result res)
            kubeconfig-dir (forge-config/expand-kubeconfig-dir cfg)
            clusters (forge-config/all-clusters cfg)]
        (println "Ralph Status")
        (println (str "  Config: " (forge-config/resolve-config-path config-path)))
        (println (str "  Kubeconfig dir: " kubeconfig-dir))
        (println (str "  Clusters: " (str/join ", " (map :name clusters))))
        (doseq [c clusters]
          (let [kc (str kubeconfig-dir "/" (:name c))
                exists? (fs/exists? kc)]
            (println (str "    " (:name c) ": kubeconfig "
                          (if exists? "present" "missing")))))
        ;; Check for recent runs
        (let [runs-dir "./logs/ralph/runs"]
          (if (fs/exists? runs-dir)
            (let [runs (->> (fs/list-dir runs-dir)
                            (filter fs/directory?)
                            (sort-by str)
                            reverse
                            (take 5))]
              (when (seq runs)
                (println "\nRecent runs:")
                (doseq [r runs]
                  (println (str "  " (fs/file-name r))))))
            (println "\nNo ralph runs found.")))
        (result/success {:action :status-displayed})))))


(defn- ralph-init
  "Scaffold a phase directory with README and template EDN."
  [args]
  (let [name (first args)]
    (when-not name
      (println "Usage: crucible forge ralph init <name>")
      (throw (ex-info "Name required for ralph init" {})))
    (let [dir (str "phases/" name)]
      (fs/create-dirs dir)
      (spit (str dir "/README.md")
            (str "# Ralph Phases: " name "\n\n"
                 "## How phases work\n\n"
                 "Each `.edn` file defines one phase. Phases execute in alphabetical order.\n"
                 "Each phase is its own RALPH loop — may take multiple iterations to converge.\n\n"
                 "## Phase file format (EDN)\n\n"
                 "```clojure\n"
                 "{:context \"Description of what this phase does and what\n"
                 " state exists from previous phases.\"\n"
                 " :checks [\"command that must exit 0\"\n"
                 "          \"another check command\"]}\n"
                 "```\n\n"
                 "## Naming convention\n\n"
                 "Prefix with numbers: 01-setup.edn, 02-types.edn, etc.\n\n"
                 "## Running\n\n"
                 "```\n"
                 "bb crucible forge ralph run --phase-dir ./phases/" name "/ \"task description\"\n"
                 "```\n\n"
                 "## Per-phase artifacts\n\n"
                 "Each phase gets its own:\n"
                 "- Scratchpad: RALPH_SCRATCHPAD_<phase-name>.md\n"
                 "- Log dir: logs/ralph/runs/<timestamp>/phase-<phase-name>/\n\n"
                 "## Tips\n\n"
                 "- Keep phases focused — one concern per phase\n"
                 "- Earlier phases: fast checks (compile, lint)\n"
                 "- Later phases: slower checks (integration tests)\n"
                 "- Claude can modify forge.yaml and recreate the cluster within a phase\n"))
      (spit (str dir "/01-setup.edn")
            (str "{:context \"Phase 1: Initial setup.\n"
                 "Describe what this phase should accomplish and any relevant context.\"\n"
                 " :checks [\"echo 'Replace with real check commands'\"]}\n"))
      (println (str "Created phase directory: " dir "/"))
      (println (str "  " dir "/README.md"))
      (println (str "  " dir "/01-setup.edn"))
      (result/success {:action :init-complete :dir dir}))))


(defn- register-cleanup
  "Register JVM shutdown hook to kill claude and optionally tear down cluster."
  [config-path cleanup?]
  (.addShutdownHook
    (Runtime/getRuntime)
    (Thread.
      (fn []
        (when-let [p @claude-process]
          (println "\nKilling claude process...")
          (.destroyForcibly p))
        (when cleanup?
          (println "Running forge down for cleanup...")
          (orchestrator/down config-path))))))


(defn- ralph-run
  "Main ralph run entry point. Manages cluster lifecycle and RALPH loop."
  [args config-path]
  (let [opts (parse-ralph-flags args)]
    ;; Validate task is present
    (when-not (:task opts)
      (println "Error: task description required")
      (println "Usage: crucible forge ralph run [flags] \"task description\"")
      (throw (ex-info "Task description required" {})))

    ;; Validate mode exclusivity
    (when (and (:phase-dir opts)
               (or (seq (:checks opts)) (:task-file opts)))
      (throw (ex-info "--phase-dir is mutually exclusive with --check and --task-file" {})))

    ;; Verify claude is available
    (when-not (shell/cmd-exists? "claude")
      (throw (ex-info "claude CLI not found in PATH" {})))

    ;; Load forge config
    (let [cfg-result (forge-config/load-and-validate config-path)]
      (when (result/failure? cfg-result)
        (throw (ex-info (get-in cfg-result [:error :message]) {})))

      (let [cfg (:result cfg-result)
            run-id (timestamp)
            run-dir (str "./logs/ralph/runs/" run-id)
            _ (fs/create-dirs run-dir)

            ;; Resolve cluster name
            cluster-name (or (:cluster opts)
                             (-> cfg :clusters first :name))
            _ (when-not cluster-name
                (throw (ex-info "No cluster found in config" {})))

            ;; Override kubeconfig dir to write to run directory
            cfg-override (assoc cfg :kubeconfig_dir run-dir)

            ;; Load checks from task-file if specified
            task-file-data (when (:task-file opts)
                             (load-phase-file (:task-file opts)))
            checks (cond
                     (seq (:checks opts)) (:checks opts)
                     task-file-data (:checks task-file-data)
                     (:phase-dir opts) nil ; phases have their own checks
                     :else (throw (ex-info "No checks specified. Use --check, --task-file, or --phase-dir" {})))
            context (when task-file-data (:context task-file-data))]

        (println (str "Ralph run: " run-id))
        (println (str "  Task: " (:task opts)))
        (println (str "  Cluster: " cluster-name))
        (println (str "  Run dir: " run-dir))
        (println (str "  Max iterations: " (:max-iterations opts)))

        ;; Register cleanup hook
        (register-cleanup config-path (:cleanup opts))

        ;; Cluster lifecycle: down → up
        (println "\n--- Tearing down existing clusters ---")
        (orchestrator/down config-path)

        (println "\n--- Bringing up fresh cluster ---")
        (let [up-result (orchestrator/up-from-config cfg-override)]
          (when (result/failure? up-result)
            (throw (ex-info (str "forge up failed: "
                                 (get-in up-result [:error :message]))
                            {})))

          (let [kubeconfig (str run-dir "/" cluster-name)
                scratchpad (str run-dir "/RALPH_SCRATCHPAD.md")
                base-opts {:task (:task opts)
                           :kubeconfig kubeconfig
                           :cluster-name cluster-name
                           :max-iterations (:max-iterations opts)
                           :timeout (:timeout opts)
                           :sandbox (:sandbox opts)
                           :log-dir run-dir
                           :scratchpad scratchpad}
                loop-result (if (:phase-dir opts)
                              ;; Phase mode
                              (let [phase-dir (:phase-dir opts)
                                    phase-files (->> (fs/list-dir phase-dir)
                                                     (filter #(str/ends-with? (str %) ".edn"))
                                                     sort)]
                                (when (empty? phase-files)
                                  (throw (ex-info (str "No .edn files in " phase-dir) {})))
                                (println (str "  Phases: " (count phase-files)))
                                (run-ralph-phases base-opts phase-files))
                              ;; Simple mode
                              (run-loop (merge base-opts {:checks checks :context context})))]

            ;; Cleanup
            (when (:cleanup opts)
              (println "\n--- Tearing down cluster ---")
              (orchestrator/down config-path))

            loop-result))))))


;; --- Main dispatch ---

(defn ralph-command
  "Dispatch ralph subcommands."
  [args config-path]
  (let [subcmd (first args)
        remaining (rest args)]
    (case subcmd
      ("help" "-h" "--help" nil)
      (ralph-help)

      "run"
      (ralph-run remaining config-path)

      "init"
      (ralph-init remaining)

      "status"
      (ralph-status config-path)

      (do (println (str "Unknown ralph subcommand: " subcmd))
          (ralph-help)))))
