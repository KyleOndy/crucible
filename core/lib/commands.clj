(ns lib.commands
  "Individual command implementations for Crucible CLI"
  (:require
    [babashka.fs :as fs]
    [clojure.string :as str]
    [lib.commands.doctor :as doctor]
    [lib.commands.logging :as logging]
    [lib.commands.pipe :as pipe]
    [lib.config :as config]
    [lib.daily-log :as daily-log]
    [lib.jira :as jira]))


(defn log-command
  [subcommand & args]
  (case subcommand
    "daily" (if (seq args)
              (daily-log/open-log-for-relative-date (first args))
              (daily-log/open-daily-log))
    (println (str "Unknown log subcommand: " subcommand))))


;; Re-exported from logging namespace
(def process-stdin-input logging/process-stdin-input)


;; Re-exported from logging namespace
(def detect-command-info logging/detect-command-info)


;; Re-exported from logging namespace
(def format-log-entry logging/format-log-entry)


;; Re-exported from logging namespace
(def insert-log-content logging/insert-log-content)


;; =============================================================================
;; Pipe Command Components
;; =============================================================================

;; =============================================================================
;; Pipe Command Components (Re-exported from logging namespace)
;; =============================================================================

;; Re-exported from logging namespace
(def process-pipe-input logging/process-pipe-input)


;; Re-export from pipe namespace for backward compatibility
(def pipe-command pipe/pipe-command)


(defn inspect-ticket-command
  "Inspect a Jira ticket to see all its fields including custom fields"
  [args]
  (let [ticket-id (first args)]
    (when-not ticket-id
      (println "Error: ticket ID required")
      (println "Usage: crucible inspect-ticket TICKET-123")
      (System/exit 1))
    (let [config (config/load-config)
          jira-config (:jira config)]
      ;; Validate configuration
      (when-not (:base-url jira-config)
        (println "Error: Jira configuration missing")
        (println "Please set CRUCIBLE_JIRA_URL or configure in crucible.edn")
        (System/exit 1))
      (println (str "Fetching ticket: " ticket-id "..."))
      (let [result (jira/get-ticket-full jira-config ticket-id)]
        (if-not (:success result)
          (do (println (str "Error: " (:error result))) (System/exit 1))
          (let [data (:data result)
                fields (:fields data)
                ;; Separate standard and custom fields
                standard-fields #{:summary :description :issuetype :status
                                  :priority :assignee :reporter :created
                                  :updated :project :components :labels
                                  :fixVersions :versions}
                custom-fields (filter #(str/starts-with? (name %) "customfield")
                                      (keys fields))]
            (println (str "\n=== Ticket: " (:key data) " ==="))
            (println "\nStandard Fields:")
            (doseq [field-key standard-fields]
              (when-let [value (get fields field-key)]
                (let [display-value
                      (cond (map? value) (or (:displayName value)
                                             (:name value)
                                             (:value value)
                                             (str value))
                            (sequential? value)
                            (str/join ", "
                                      (map #(or (:name %) (str %)) value))
                            :else (str value))]
                  (when (and display-value (not= display-value ""))
                    (println (str "  " (name field-key) ": " display-value))))))
            (when (seq custom-fields)
              (println "\nCustom Fields:")
              (doseq [field-key (sort custom-fields)]
                (let [value (get fields field-key)
                      field-name (name field-key)]
                  (when value
                    (let [display-value
                          (cond (map? value) (or (:value value)
                                                 (:displayName value)
                                                 (str value))
                                (sequential? value)
                                (str/join ", "
                                          (map #(or (:value %) (str %))
                                               value))
                                :else (str value))]
                      (println (str "  " field-name ": " display-value)))))))
            (println "\n=== Configuration Helper ===")
            (println
              "To use these custom fields in your config, add to crucible.edn:")
            (println "```clojure")
            (println ":jira {:custom-fields {")
            (when (seq custom-fields)
              (doseq [field-key (take 3 (sort custom-fields))]
                (let [value (get fields field-key)
                      sample-value (cond (map? value) (or (:value value)
                                                          "\"Value Here\"")
                                         (number? value) value
                                         :else "\"Value Here\"")]
                  (println (str "  :" (name field-key) " " sample-value)))))
            (println "}}")
            (println "```")))))))


;; Re-export from doctor namespace for backward compatibility
(def doctor-command doctor/doctor-command)


(defn take-command
  "Take ownership of a Jira ticket: assign to self and add to current sprint"
  [args]
  (let [ticket-id (first args)]
    ;; Validate ticket-id argument
    (when-not ticket-id
      (println "Error: ticket ID required")
      (println "Usage: crucible take TICKET-123")
      (System/exit 1))
    ;; Load config
    (let [config (config/load-config)
          jira-config (:jira config)]
      ;; Validate Jira configuration
      (when-not (:base-url jira-config)
        (println "Error: Jira configuration missing")
        (println "Please set CRUCIBLE_JIRA_URL or configure in crucible.edn")
        (System/exit 1))
      (println (str "Taking ticket: " ticket-id "..."))
      ;; Get current user's accountId
      (let [user-info (jira/get-user-info jira-config)]
        (when-not user-info
          (println "Error: Failed to get current user information")
          (System/exit 1))
        (let [account-id (:accountId user-info)
              display-name (:displayName user-info)
              email (:emailAddress user-info)
              ;; Update ticket assignee
              update-result (jira/update-issue jira-config
                                               ticket-id
                                               {:assignee {:accountId account-id}})]
          (if-not (:success update-result)
            (do (println (str "Error: Failed to assign ticket - "
                              (:error update-result)))
                (System/exit 1))
            (println (str "✓ Assigned to: "
                          display-name
                          (when email (str " <" email ">")))))
          ;; Detect current sprint
          (let [sprint-info (jira/get-current-sprint-info jira-config)]
            (if sprint-info
              (let [sprint-id (:id sprint-info)
                    sprint-name (:name sprint-info)
                    add-result (jira/add-issue-to-sprint jira-config
                                                         sprint-id
                                                         ticket-id)]
                (if add-result
                  (println (str "✓ Added to sprint: " sprint-name))
                  (println (str "⚠ Warning: Failed to add ticket to sprint: "
                                sprint-name))))
              (println "⚠ No active sprint found - ticket not added to sprint")))
          ;; Print ticket URL
          (when-let [base-url (:base-url jira-config)]
            (println (str "URL: " base-url "/browse/" ticket-id))))))))


(defn init-prompt-command
  "Initialize AI prompts by copying default templates to user workspace"
  [_args]
  (let [config (config/load-config)
        ;; Get the expanded prompts directory path from config
        ;; This is already expanded by expand-workspace-paths to <root-dir>/prompts
        prompts-dir (get-in config [:workspace :prompts-dir])

        ;; Define prompt files and documentation
        files-to-copy [{:name "ticket-creation.txt"
                        :desc "Initial ticket creation and formatting"}
                       {:name "ticket-refinement.txt"
                        :desc "Iterative ticket refinement and polish"}
                       {:name "README.md"
                        :desc "Prompt system documentation"}]

        ;; Build source and target paths
        file-pairs (map (fn [{:keys [name]}]
                          {:name name
                           :source (fs/path "core" "prompts" name)
                           :target (fs/path prompts-dir name)})
                        files-to-copy)]
    (try
      ;; Validate configuration
      (when-not prompts-dir
        (println
          (config/format-error
            "Workspace prompts directory not configured. Check your config file."))
        (System/exit 1))

      ;; Check if all source templates exist
      (doseq [{:keys [name source]} file-pairs]
        (when-not (fs/exists? source)
          (println
            (config/format-error
              (str "Default prompt template '" name "' not found. This might be a development build issue.")))
          (System/exit 1)))

      ;; Ensure prompts directory exists
      (when-not (fs/exists? prompts-dir)
        (fs/create-dirs prompts-dir))

      ;; Check if any files already exist
      (let [existing-files (filter #(fs/exists? (:target %)) file-pairs)]
        (when (seq existing-files)
          (println "The following AI prompt files already exist:")
          (doseq [{:keys [target]} existing-files]
            (println (str "  " target)))
          (print "Overwrite? (y/N): ")
          (flush)
          (let [response (read-line)]
            (when-not (= "y" (str/lower-case (str/trim (or response ""))))
              (println "Operation cancelled.")
              (System/exit 0)))))

      ;; Copy all template files
      (doseq [{:keys [name source target]} file-pairs]
        (fs/copy source target {:replace-existing true})
        (println (str "✓ Copied " name)))

      ;; Success message
      (println)
      (println (config/format-success
                 "AI prompt templates initialized successfully!"))
      (println)
      (println "Templates copied to:")
      (println (str "  " prompts-dir "/"))
      (doseq [{:keys [name]} files-to-copy]
        (println (str "    - " name)))
      (println)
      (println "These prompts are used automatically by the ticket creation system.")
      (println "Edit them to customize AI enhancement behavior for:")
      (println "  • ticket-creation.txt: Initial formatting (iteration 1)")
      (println "  • ticket-refinement.txt: Polish and corrections (iterations 2+)")
      (println)
      (println "See README.md in the prompts directory for detailed documentation.")
      (println)
      (println "The prompts directory can be customized in your config:")
      (println (str "  {:workspace {:prompts-dir \"" prompts-dir "\"}}"))

      (catch Exception e
        (println (config/format-error (str "Failed to initialize AI prompts: "
                                           (.getMessage e))))
        (System/exit 1)))))
