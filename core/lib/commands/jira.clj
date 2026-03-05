(ns lib.commands.jira
  "Jira command dispatcher and subcommand routing"
  (:require
    [lib.commands :as commands]
    [lib.result :as result]))


(defn jira-help
  "Display help text for Jira subcommands"
  []
  (str "Crucible Jira Commands\n\n"
       "Usage: crucible jira <subcommand> [options]\n\n"
       "Subcommands:\n"
       "  create <summary>  Create a new Jira story\n"
       "  inspect <id>      View detailed ticket fields\n"
       "  take <id>         Assign ticket to self and add to sprint\n"
       "  help              Show this help\n\n"
       "Create Story Options:\n"
       "  -e, --editor      Open editor\n"
       "  -f, --file <file> From file\n"
       "  --dry-run         Preview only\n"
       "  --iterate         Iterative AI enhancement loop\n"
       "  --ai              Enable AI\n"
       "  --ai-only         AI-only mode\n"
       "  --no-review       Skip AI review editor\n"
       "  -d, --desc <text> Description\n"
       "  --list-drafts     Show drafts\n"
       "  --recover <file>  Recover draft\n"
       "  --clean-drafts    Clean old drafts\n\n"
       "Examples:\n"
       "  crucible jira create \"Fix authentication bug\"\n"
       "  crucible jira create --editor\n"
       "  crucible jira create \"Add feature\" --iterate\n"
       "  crucible jira inspect PROJ-123\n"
       "  crucible jira take PROJ-456\n"))


(defn dispatch-jira-command
  "Dispatch Jira subcommands to appropriate handlers.
   Returns result or structured error."
  [subcommand args create-story-fn]
  (if (result/help-requested? args)
    {:success true,
     :result :help-displayed,
     :side-effect (println (jira-help))}
    (case subcommand
      ("help" "-h" "--help" nil)
      {:success true,
       :result :help-displayed,
       :side-effect (println (jira-help))}

      "create"
      (try (create-story-fn args)
           (catch Exception e
             {:error :command-failed,
              :message (str "Create command failed: " (.getMessage e)),
              :context {:command "jira create", :args args}}))

      "inspect"
      (try {:success true, :result (commands/inspect-ticket-command args)}
           (catch Exception e
             {:error :command-failed,
              :message (str "Inspect command failed: " (.getMessage e)),
              :context {:command "jira inspect", :args args}}))

      "take"
      (try {:success true, :result (commands/take-command args)}
           (catch Exception e
             {:error :command-failed,
              :message (str "Take command failed: " (.getMessage e)),
              :context {:command "jira take", :args args}}))

      ;; Unknown subcommand
      {:error :unknown-subcommand,
       :message (str "Unknown jira subcommand: " subcommand),
       :context {:available-subcommands ["create" "inspect" "take" "help"],
                 :action :show-help}})))


(defn jira-command
  "Main entry point for jira command group"
  [args create-story-fn]
  (let [subcommand (first args)
        remaining-args (rest args)
        result (dispatch-jira-command subcommand remaining-args create-story-fn)]
    ;; Handle errors by showing help
    (when (= :show-help (get-in result [:context :action]))
      (println (jira-help)))
    result))
