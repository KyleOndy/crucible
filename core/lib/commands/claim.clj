(ns lib.commands.claim
  "Claim command — review and reauthor Pi Agent's git commits.

  Finds commits authored by Pi Agent, lets the user review them,
  then reauthors with the human's identity and GPG signature."
  (:require
    [babashka.process :as process]
    [clojure.string :as str]
    [lib.result :as result]))


(def ^:private pi-email "pi@noreply.local")


(defn claim-help
  "Return help text for claim command."
  []
  (str "Claim — Review and reauthor Pi Agent's git commits\n\n"
       "Usage: crucible claim [options]\n\n"
       "Finds commits by Pi Agent between base..HEAD, reauthors them\n"
       "with your identity and GPG signature.\n\n"
       "Options:\n"
       "  --base <ref>       Base ref (default: main)\n"
       "  --dry-run          Show what would change without doing it\n"
       "  --interactive      Interactive rebase first, then reauthor\n"
       "  --force            Allow rewriting pushed commits\n"
       "  --help             Show this help\n\n"
       "Examples:\n"
       "  crucible claim                    # Reauthor Pi commits main..HEAD\n"
       "  crucible claim --base develop     # Custom base\n"
       "  crucible claim --dry-run          # Preview changes\n"
       "  crucible claim --interactive      # Squash/reword first\n"))


(defn- extract-flag
  "Extract a --flag value from args. Returns [value remaining-args]."
  [args flag]
  (loop [remaining args
         value nil
         result-args []]
    (cond
      (empty? remaining) [value result-args]
      (= flag (first remaining))
      (if (second remaining)
        (recur (drop 2 remaining) (second remaining) result-args)
        [value result-args])
      :else (recur (rest remaining) value (conj result-args (first remaining))))))


(defn- has-flag?
  "Check if a flag is present in args."
  [args flag]
  (boolean (some #{flag} args)))


(defn- shell-ok
  "Run a shell command, return trimmed stdout or nil on failure."
  [& cmd]
  (let [res (apply process/shell {:out :string, :err :string} cmd)]
    (when (zero? (:exit res))
      (str/trim (:out res)))))


(defn- find-pi-commits
  "Find Pi Agent commits in the given range. Returns seq of {:sha :subject}."
  [base]
  (let [range-spec (str base "..HEAD")
        output (shell-ok "git" "log" "--author" pi-email
                         "--format=%H %s" range-spec)]
    (when (and output (not (str/blank? output)))
      (->> (str/split-lines output)
           (map (fn [line]
                  (let [[sha & rest] (str/split line #" " 2)]
                    {:sha sha, :subject (str/join " " rest)})))))))


(defn- commits-pushed?
  "Check if HEAD is an ancestor of the upstream tracking branch."
  []
  (let [res (process/shell {:out :string, :err :string}
                           "git" "rev-parse" "--abbrev-ref" "--symbolic-full-name" "@{upstream}")]
    (when (zero? (:exit res))
      (let [upstream (str/trim (:out res))
            merge-base (shell-ok "git" "merge-base" "HEAD" upstream)]
        (= merge-base (shell-ok "git" "rev-parse" "HEAD"))))))


(defn- gpg-available?
  "Check if GPG signing is possible."
  []
  (let [res (process/shell {:out :string, :err :string}
                           "git" "config" "user.signingkey")]
    (and (zero? (:exit res))
         (not (str/blank? (:out res))))))


(defn claim-command
  "Main entry point for claim command."
  [args]
  (if (or (result/help-requested? args)
          (some #{"help"} args))
    (do (println (claim-help))
        {:success true, :result :help-displayed})
    (let [[base-ref remaining] (extract-flag args "--base")
          base (or base-ref "main")
          dry-run? (has-flag? remaining "--dry-run")
          interactive? (has-flag? remaining "--interactive")
          force? (has-flag? remaining "--force")
          ;; Verify base ref exists
          base-exists? (shell-ok "git" "rev-parse" "--verify" base)]
      (cond
        (not base-exists?)
        {:error :validation,
         :message (str "Base ref does not exist: " base),
         :context {:action :exit-with-error}}

        :else
        (let [pi-commits (find-pi-commits base)]
          (cond
            (empty? pi-commits)
            (do (println "No Pi Agent commits found.")
                (result/success {:reauthored 0}))

            :else
            (do
              ;; Display commits
              (println (str (count pi-commits) " Pi Agent commit(s) in "
                            base "..HEAD:"))
              (println)
              (doseq [{:keys [sha subject]} pi-commits]
                (println (str "  " (subs sha 0 (min 8 (count sha)))
                              " " subject)))
              (println)

              (cond
                ;; Dry run - just show
                dry-run?
                (do (println "Dry run - no changes made.")
                    (result/success {:reauthored 0,
                                     :dry-run true,
                                     :commits (count pi-commits)}))

                ;; Check if pushed
                (and (commits-pushed?) (not force?))
                {:error :validation,
                 :message "These commits are already pushed. Use --force to rewrite.",
                 :context {:action :exit-with-error}}

                ;; Check GPG
                (not (gpg-available?))
                {:error :validation,
                 :message "No GPG signing key configured. Set git config user.signingkey.",
                 :context {:action :exit-with-error}}

                ;; Interactive mode
                interactive?
                (do (println "Starting interactive rebase...")
                    (println "After rebase, run 'crucible claim' again to reauthor.")
                    (let [res (process/shell {:inherit true}
                                             "git" "rebase" "-i" base)]
                      (if (zero? (:exit res))
                        (result/success {:action :interactive-rebase-started})
                        {:error :command-failed,
                         :message "Interactive rebase failed or was aborted.",
                         :context {:action :exit-with-error}})))

                ;; Execute: create backup, rebase --exec to reauthor
                :else
                (let [backup-branch (str "backup/pre-claim-"
                                         (.format (java.time.LocalDateTime/now)
                                                  (java.time.format.DateTimeFormatter/ofPattern
                                                    "yyyyMMdd-HHmmss")))
                      _ (process/shell "git" "branch" backup-branch)
                      _ (println (str "Backup branch: " backup-branch))
                      reauthor-script
                      (str "if [ \"$(git log -1 --format=%ae)\" = \""
                           pi-email "\" ]; then "
                           "git commit --amend --no-edit --reset-author -S; "
                           "fi")
                      res (process/shell {:inherit true}
                                         "git" "rebase" "--exec"
                                         reauthor-script base)]
                  (if (zero? (:exit res))
                    (do (println)
                        (println (str "Reauthored " (count pi-commits)
                                      " commit(s). Backup: " backup-branch))
                        (result/success {:reauthored (count pi-commits),
                                         :backup-branch backup-branch}))
                    {:error :command-failed,
                     :message "Rebase failed. Backup branch preserved.",
                     :context {:backup-branch backup-branch,
                               :action :exit-with-error}}))))))))))
