(ns lib.cli
  "CLI infrastructure for command parsing, help text, and dispatch"
  (:require [clojure.string :as str]
            [lib.commands.completion :as completion-commands]
            [lib.commands.config :as config-commands]
            [lib.commands.log :as log-commands]
            [lib.config :as config]
            [lib.daily-log :as daily-log]))

(def cli-spec {:help {:desc "Show help", :alias :h}})

(defn help-text
  []
  (str
    "Crucible - SRE productivity system\n\n"
    "Commands:\n" "  help              Show this help\n"
    "  l                 Open today's daily log (shortcut)\n"
      "  doctor            System health check\n"
    "  config            Configuration (use 'crucible config help')\n"
      "  log               Daily logging (use 'crucible log help')\n"
    "  completion        Generate shell completions (use 'crucible completion help')\n\n"
      "Debug Options:\n"
    "  --debug           Enable all debug modes\n"
      "  --debug-ai        Debug AI API calls\n"))

(defn parse-flags
  "Simple flag parsing for commands. Returns {:args [...] :flags {...}} or {:error ...}"
  [args]
  (when-not (sequential? args)
    (throw (ex-info "Args must be sequential"
                    {:type :invalid-input, :value args})))
  (let [process-flag
          (fn [{:keys [args flags remaining], :as acc} arg]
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
    "l" (try (daily-log/open-daily-log)
             {:success true, :result :log-opened}
             (catch Exception e
               {:error :command-failed,
                :message (str "Log command failed: " (.getMessage e)),
                :context {:command "l"}}))
    "log" (try (log-commands/log-command args)
               (catch Exception e
                 {:error :command-failed,
                  :message (str "Log command failed: " (.getMessage e)),
                  :context {:command "log", :args args}}))
    "config" (try (config-commands/config-command args)
                  (catch Exception e
                    {:error :command-failed,
                     :message (str "Config command failed: " (.getMessage e)),
                     :context {:command "config", :args args}}))
    "completion" (try (completion-commands/completion-command args)
                      (catch Exception e
                        {:error :command-failed,
                         :message (str "Completion command failed: "
                                       (.getMessage e)),
                         :context {:command "completion", :args args}}))
    "doctor" (try {:success true, :result ((:doctor command-registry))}
                  (catch Exception e
                    {:error :command-failed,
                     :message (str "Doctor command failed: " (.getMessage e)),
                     :context {:command "doctor"}}))
    ;; Unknown command
    {:error :unknown-command,
     :message (str "Unknown command: " command),
     :context {:available-commands ["help" "l" "config" "log" "completion"
                                    "doctor"],
               :action :show-help}}))

(defn -main
  "Main CLI entry point with structured error handling"
  [command-registry & args]
  (when-not (map? command-registry)
    (throw (ex-info "Command registry must be a map"
                    {:type :invalid-input, :value command-registry})))
  (let [command (first args)
        remaining-args (rest args)]
    (cond (or (= command "help") (= command "-h") (= command "--help"))
            (do (println (help-text)) {:success true, :result :help-displayed})
          (or (empty? args) (nil? command))
            (do (println (help-text)) {:success true, :result :help-displayed})
          :else
            (let [result
                    (dispatch-command command remaining-args command-registry)]
              ;; Handle side effects and errors appropriately
              (cond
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
                      (let [action (get-in result
                                           [:context :action]
                                           :exit-with-error)]
                        (System/exit (if (= action :exit-gracefully) 0 1))))
                ;; Fallback
                :else result)))))
