(ns lib.commands.config
  "Config command dispatcher and subcommand routing"
  (:require
    [lib.commands :as commands]
    [lib.result :as result]))


(defn config-help
  "Display help text for config subcommands"
  []
  (str "Crucible Config Commands\n\n"
       "Usage: crucible config <subcommand> [options]\n\n"
       "Subcommands:\n"
       "  init-prompt       Initialize AI prompt templates\n"
       "  help              Show this help\n\n"
       "Examples:\n"
       "  crucible config init-prompt   # Copy default AI prompts to workspace\n"))


(defn dispatch-config-command
  "Dispatch config subcommands to appropriate handlers.
   Returns result or structured error."
  [subcommand args]
  (if (result/help-requested? args)
    {:success true,
     :result :help-displayed,
     :side-effect (println (config-help))}
    (case subcommand
      ("help" "-h" "--help" nil)
      {:success true,
       :result :help-displayed,
       :side-effect (println (config-help))}

      "init-prompt"
      (try {:success true, :result (commands/init-prompt-command args)}
           (catch Exception e
             {:error :command-failed,
              :message (str "Init prompt command failed: " (.getMessage e)),
              :context {:command "config init-prompt", :args args}}))

      ;; Unknown subcommand
      {:error :unknown-subcommand,
       :message (str "Unknown config subcommand: " subcommand),
       :context {:available-subcommands ["init-prompt" "help"],
                 :action :show-help}})))


(defn config-command
  "Main entry point for config command group"
  [args]
  (let [subcommand (first args)
        remaining-args (rest args)
        result (dispatch-config-command subcommand remaining-args)]
    ;; Handle errors by showing help
    (when (= :show-help (get-in result [:context :action]))
      (println (config-help)))
    result))
