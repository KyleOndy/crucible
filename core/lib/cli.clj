(ns lib.cli
  "CLI infrastructure for command parsing, help text, and dispatch"
  (:require
    [clojure.string :as str]
    [lib.commands.ai-tooling :as ai-tooling-commands]
    [lib.commands.claim :as claim-commands]
    [lib.commands.completion :as completion-commands]
    [lib.commands.learning :as learning-commands]
    [lib.commands.plan-cmd :as plan-commands]
    [lib.commands.seed :as seed-commands]
    [lib.commands.ticket :as ticket-commands]
    [lib.commands.config :as config-commands]
    [lib.commands.forge :as forge-commands]
    [lib.commands.jira :as jira-commands]
    [lib.commands.log :as log-commands]
    [lib.config :as config]
    [lib.result :as result]))


(def cli-spec {:help {:desc "Show help", :alias :h}})


(defn doctor-help
  []
  (str "Crucible Doctor\n\n"
       "Usage: crucible doctor\n\n"
       "Runs system health checks:\n"
       "  - Required tools available (kubectl, kind, helm, etc.)\n"
       "  - Jira credentials configured and reachable\n"
       "  - Configuration file present and valid\n"))


(defn help-text
  []
  (str "Crucible - SRE productivity system\n\n"
       "Commands:\n"
       "  help              Show this help\n"
       "  doctor            System health check\n"
       "  config            Configuration (use 'crucible config help')\n"
       "  jira              Jira operations (use 'crucible jira help')\n"
       "  log               Daily logging (use 'crucible log help')\n"
       "  forge             Local Kind cluster manager (use 'crucible forge help')\n"
       "  ticket            Manage ticket directories (use 'crucible ticket help')\n"
       "  seed              Capture and manage observation seeds (use 'crucible seed help')\n"
       "  plan              Create timestamped plan files (use 'crucible plan help')\n"
       "  learning          Record failed assumptions (use 'crucible learning help')\n"
       "  claim             Reauthor Pi Agent's commits (use 'crucible claim help')\n"
       "  ai-tooling        Plumbing for Pi coding agent (use 'crucible ai-tooling help')\n"
       "  completion        Generate shell completions (use 'crucible completion help')\n\n"
       "Debug Options:\n"
       "  --debug           Enable all debug modes\n"
       "  --debug-ai        Debug AI API calls\n"
       "  --debug-jira      Debug Jira API calls\n"
       "  --debug-sprint    Debug sprint detection\n"))


(defn parse-flags
  "Simple flag parsing for commands. Returns {:args [...] :flags {...}} or {:error ...}"
  [args]
  (when-not (sequential? args)
    (throw (ex-info "Args must be sequential"
                    {:type :invalid-input, :value args})))
  (let [process-flag
        (fn [{:keys [remaining], :as acc} arg]
          (cond
            ;; Boolean flags without values
            (#{"-e" "--editor"} arg) (-> acc
                                         (assoc-in [:flags :editor] true)
                                         (update :remaining rest))
            (= arg "--dry-run") (-> acc
                                    (assoc-in [:flags :dry-run] true)
                                    (update :remaining rest))
            (= arg "--iterate") (-> acc
                                    (assoc-in [:flags :iterate] true)
                                    (update :remaining rest))
            (= arg "--ai") (-> acc
                               (assoc-in [:flags :ai] true)
                               (update :remaining rest))
            (= arg "--no-ai") (-> acc
                                  (assoc-in [:flags :no-ai] true)
                                  (update :remaining rest))
            (= arg "--ai-only") (-> acc
                                    (assoc-in [:flags :ai-only] true)
                                    (update :remaining rest))
            (= arg "--debug") (-> acc
                                  (assoc-in [:flags :debug] true)
                                  (update :remaining rest))
            (= arg "--debug-ai") (-> acc
                                     (assoc-in [:flags :debug-ai] true)
                                     (update :remaining rest))
            (= arg "--debug-jira") (-> acc
                                       (assoc-in [:flags :debug-jira] true)
                                       (update :remaining rest))
            (= arg "--debug-sprint") (-> acc
                                         (assoc-in [:flags :debug-sprint]
                                                   true)
                                         (update :remaining rest))
            (= arg "--list-drafts") (-> acc
                                        (assoc-in [:flags :list-drafts] true)
                                        (update :remaining rest))
            (= arg "--clean-drafts") (-> acc
                                         (assoc-in [:flags :clean-drafts]
                                                   true)
                                         (update :remaining rest))
            (= arg "--no-review") (-> acc
                                      (assoc-in [:flags :no-review] true)
                                      (update :remaining rest))
            ;; Flags that require values
            (#{"-f" "--file"} arg)
            (if-let [value (second remaining)]
              (-> acc
                  (assoc-in [:flags :file] value)
                  (update :remaining #(drop 2 %)))
              (assoc acc
                     :error {:type :missing-flag-value,
                             :flag arg,
                             :message (str "Flag " arg " requires a value")}))
            (#{"-d" "--desc"} arg)
            (if-let [value (second remaining)]
              (-> acc
                  (assoc-in [:flags :desc] value)
                  (update :remaining #(drop 2 %)))
              (assoc acc
                     :error {:type :missing-flag-value,
                             :flag arg,
                             :message (str "Flag " arg " requires a value")}))
            (= arg "--recover")
            (if-let [value (second remaining)]
              (-> acc
                  (assoc-in [:flags :recover] value)
                  (update :remaining #(drop 2 %)))
              (assoc acc
                     :error {:type :missing-flag-value,
                             :flag arg,
                             :message "Flag --recover requires a value"}))
            ;; Unknown flags (skip them)
            (str/starts-with? arg "-") (update acc :remaining rest)
            ;; Regular arguments
            :else (-> acc
                      (update :args conj arg)
                      (update :remaining rest))))
        initial-state {:args [], :flags {}, :remaining args, :error nil}
        final-state (reduce (fn [acc _]
                              (if (or (:error acc) (empty? (:remaining acc)))
                                acc
                                (let [current-arg (first (:remaining acc))]
                                  (process-flag acc current-arg))))
                            initial-state
                            (range (count args)))]
    (if (:error final-state)
      final-state
      {:args (:args final-state), :flags (:flags final-state)})))


(defn dispatch-command
  "Dispatch command to appropriate handler. Returns result or structured error."
  [command args command-registry]
  (when-not (string? command)
    (throw (ex-info "Command must be a string"
                    {:type :invalid-input, :value command})))
  (when-not (sequential? args)
    (throw (ex-info "Args must be sequential"
                    {:type :invalid-input, :value args})))
  (when-not (map? command-registry)
    (throw (ex-info "Command registry must be a map"
                    {:type :invalid-input, :value command-registry})))
  (case command
    "help" {:success true,
            :result :help-displayed,
            :side-effect (println (help-text))}
    "log"
    (try (log-commands/log-command args)
         (catch Exception e
           {:error :command-failed,
            :message (str "Log command failed: " (.getMessage e)),
            :context {:command "log", :args args}}))
    "config"
    (try (config-commands/config-command args)
         (catch Exception e
           {:error :command-failed,
            :message (str "Config command failed: " (.getMessage e)),
            :context {:command "config", :args args}}))
    "jira"
    (try (jira-commands/jira-command args (:quick-story command-registry))
         (catch Exception e
           {:error :command-failed,
            :message (str "Jira command failed: " (.getMessage e)),
            :context {:command "jira", :args args}}))
    "forge"
    (try (forge-commands/forge-command args)
         (catch Exception e
           {:error :command-failed,
            :message (str "Forge command failed: " (.getMessage e)),
            :context {:command "forge", :args args}}))
    "ticket"
    (try (ticket-commands/ticket-command args)
         (catch Exception e
           {:error :command-failed,
            :message (str "Ticket command failed: " (.getMessage e)),
            :context {:command "ticket", :args args}}))
    "seed"
    (try (seed-commands/seed-command args)
         (catch Exception e
           {:error :command-failed,
            :message (str "Seed command failed: " (.getMessage e)),
            :context {:command "seed", :args args}}))
    "plan"
    (try (plan-commands/plan-command args)
         (catch Exception e
           {:error :command-failed,
            :message (str "Plan command failed: " (.getMessage e)),
            :context {:command "plan", :args args}}))
    "learning"
    (try (learning-commands/learning-command args)
         (catch Exception e
           {:error :command-failed,
            :message (str "Learning command failed: " (.getMessage e)),
            :context {:command "learning", :args args}}))
    "claim"
    (try (claim-commands/claim-command args)
         (catch Exception e
           {:error :command-failed,
            :message (str "Claim command failed: " (.getMessage e)),
            :context {:command "claim", :args args}}))
    "ai-tooling"
    (try (ai-tooling-commands/ai-tooling-command args)
         (catch Exception e
           {:error :command-failed,
            :message (str "AI tooling command failed: " (.getMessage e)),
            :context {:command "ai-tooling", :args args}}))
    "completion"
    (try (completion-commands/completion-command args)
         (catch Exception e
           {:error :command-failed,
            :message (str "Completion command failed: " (.getMessage e)),
            :context {:command "completion", :args args}}))
    "doctor" (if (result/help-requested? args)
               {:success true,
                :result :help-displayed,
                :side-effect (println (doctor-help))}
               (try {:success true, :result ((:doctor command-registry))}
                    (catch Exception e
                      {:error :command-failed,
                       :message (str "Doctor command failed: " (.getMessage e)),
                       :context {:command "doctor"}})))
    ;; Unknown command
    {:error :unknown-command,
     :message (str "Unknown command: " command),
     :context {:available-commands ["help" "config" "jira" "log" "forge" "ticket" "seed" "plan" "learning" "claim" "ai-tooling" "completion" "doctor"],
               :action :show-help}}))


(defn -main
  "Main CLI entry point with structured error handling"
  [command-registry & args]
  (when-not (map? command-registry)
    (throw (ex-info "Command registry must be a map"
                    {:type :invalid-input, :value command-registry})))
  (let [command (first args)
        remaining-args (rest args)]
    (cond
      (or (= command "help") (= command "-h") (= command "--help"))
      (do (println (help-text)) {:success true, :result :help-displayed})
      (or (empty? args) (nil? command))
      (do (println (help-text)) {:success true, :result :help-displayed})
      :else
      (let [result (dispatch-command command remaining-args command-registry)]
        ;; Handle side effects and errors appropriately
        (cond
          ;; Success case with side effects
          (and (:success result) (:side-effect result))
          (let [side-effect (:side-effect result)]
            (case (:type side-effect)
              :creation-success
              (let [issue-key (:issue-key side-effect)
                    sprint-info (:sprint-info side-effect)
                    sprint-result (:sprint-result side-effect)
                    jira-config (-> (config/load-config)
                                    :jira)
                    base-url (:base-url jira-config)]
                ;; Display sprint info before creation if found
                (when sprint-info
                  (println (str "Found 1 active sprint: "
                                (get-in sprint-info [:sprint :name]))))
                (println "Creating story...")
                (println (str "Created ticket: " issue-key))
                (when base-url
                  (println (str "URL: " base-url "/browse/" issue-key)))
                ;; Display sprint assignment result
                (when (and sprint-result (:success sprint-result))
                  (case (get-in sprint-result [:result :action])
                    :added-to-sprint
                    (println (str "Added to sprint: "
                                  (get-in sprint-info [:sprint :name])))
                    :no-sprint (println "No active sprint found")
                    nil)))
              ;; Default - no side effect handling needed
              nil)
            result)
          ;; Success case without side effects
          (:success result) result
          ;; Error cases
          (:error result)
          (do (println (:message result))
              ;; Show help for unknown commands
              (when (= :show-help (get-in result [:context :action]))
                (println)
                (println (help-text)))
              ;; Exit with appropriate code
              (let [action
                    (get-in result [:context :action] :exit-with-error)]
                (System/exit (if (= action :exit-gracefully) 0 1))))
          ;; Fallback
          :else result)))))
