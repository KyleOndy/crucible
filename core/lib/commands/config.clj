(ns lib.commands.config "Config command dispatcher and subcommand routing")

(defn config-help
  "Display help text for config subcommands"
  []
  (str "Crucible Config Commands\n\n"
         "Usage: crucible config <subcommand> [options]\n\n"
       "Subcommands:\n" "  help              Show this help\n\n"
       "Examples:\n" "  crucible config help\n"))

(defn dispatch-config-command
  "Dispatch config subcommands to appropriate handlers"
  [subcommand args]
  (case subcommand
    ("help" "-h" "--help" nil) {:success true,
                                :result :help-displayed,
                                :side-effect (println (config-help))}
    ;; Unknown subcommand
    {:error :unknown-subcommand,
     :message (str "Unknown config subcommand: " subcommand),
     :context {:available-subcommands ["help"], :action :show-help}}))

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
