(ns lib.commands.ai-tooling
  "AI tooling subcommand dispatcher — plumbing for Pi coding agent.

  These commands are not designed for human use. They encapsulate
  deterministic operations that Pi would otherwise improvise each time:
  git identity, ticket ID detection, structured file appends."
  (:require
    [babashka.process :as process]
    [clojure.string :as str]
    [lib.result :as result]
    [lib.work :as work]))


(def ^:private pi-name "Pi Agent")
(def ^:private pi-email "pi@noreply.local")


(defn ai-tooling-help
  "Return help text for ai-tooling subcommands."
  []
  (str "AI Tooling — Plumbing for Pi coding agent\n\n"
       "Usage: crucible ai-tooling <subcommand> [options]\n\n"
       "These commands are for Pi to call, not for human use.\n\n"
       "Subcommands:\n"
       "  ticket-id              Detect ticket ID from current branch\n"
       "  commit -m \"msg\"        Commit with Pi Agent identity (no GPG)\n"
       "  commit --all -m \"msg\"  Stage all + commit\n"
       "  help                   Show this help\n\n"
       "Examples:\n"
       "  crucible ai-tooling ticket-id\n"
       "  crucible ai-tooling commit -m \"implement auth handler\"\n"
       "  crucible ai-tooling commit --all -m \"wip: state before replan\"\n"))


(defn ticket-id-command
  "Detect ticket ID from current git branch, print to stdout.
  Exit non-zero if no ticket pattern found."
  []
  (let [res (work/detect-ticket-id)]
    (if (result/success? res)
      (do (println (:result res))
          res)
      res)))


(defn- extract-commit-args
  "Parse commit subcommand args. Returns {:message str :all? bool} or failure."
  [args]
  (loop [remaining args
         message nil
         stage-all false]
    (cond
      (empty? remaining)
      (if message
        (result/success {:message message, :all? stage-all})
        (result/failure :validation
                        "Commit requires -m \"message\""
                        {:usage "crucible ai-tooling commit -m \"message\""}))

      (= "-m" (first remaining))
      (if (second remaining)
        (recur (drop 2 remaining) (second remaining) stage-all)
        (result/failure :validation "Flag -m requires a value"))

      (= "--all" (first remaining))
      (recur (rest remaining) message true)

      :else
      (recur (rest remaining) message stage-all))))


(defn commit-command
  "Commit with Pi Agent identity. No GPG signing.
  Encapsulates: git -c user.name=... -c user.email=... commit --no-gpg-sign"
  [args]
  (let [parsed (extract-commit-args args)]
    (if (result/failure? parsed)
      parsed
      (let [{:keys [message all?]} (:result parsed)
            ;; Stage all if requested
            _ (when all?
                (process/shell "git" "add" "-A"))
            ;; Check if there's anything to commit
            staged (process/shell {:out :string, :err :string}
                                  "git" "diff" "--cached" "--quiet")]
        (if (and (zero? (:exit staged))
                 (not all?))
          (result/failure :validation
                          "Nothing staged to commit. Use --all to stage everything.")
          (let [commit-result (process/shell
                                {:out :string, :err :string}
                                "git"
                                "-c" (str "user.name=" pi-name)
                                "-c" (str "user.email=" pi-email)
                                "commit"
                                "--no-gpg-sign"
                                "-m" message)]
            (if (zero? (:exit commit-result))
              (do (println (str/trim (:out commit-result)))
                  (result/success {:committed true, :message message}))
              (result/failure :external-api
                              (str "git commit failed: "
                                   (str/trim (:err commit-result)))
                              {:exit-code (:exit commit-result)}))))))))


(defn dispatch-ai-tooling-command
  "Dispatch ai-tooling subcommands."
  [subcommand args]
  (if (result/help-requested? args)
    {:success true,
     :result :help-displayed,
     :side-effect (println (ai-tooling-help))}
    (case subcommand
      ("help" "-h" "--help" nil)
      {:success true,
       :result :help-displayed,
       :side-effect (println (ai-tooling-help))}

      "ticket-id"
      (try (ticket-id-command)
           (catch Exception e
             (result/failure :internal
                             (str "ticket-id failed: " (.getMessage e)))))

      "commit"
      (try (commit-command args)
           (catch Exception e
             (result/failure :internal
                             (str "commit failed: " (.getMessage e)))))

      ;; Unknown
      {:error :unknown-subcommand,
       :message (str "Unknown ai-tooling subcommand: " subcommand),
       :context {:available-subcommands ["ticket-id" "commit" "help"],
                 :action :show-help}})))


(defn- normalize-result
  "Convert result/failure format to the flat error format cli.clj expects.
  result/failure returns {:success false :error {:type ... :message ...}}
  cli.clj expects {:error :keyword :message \"...\" :context {...}}"
  [res]
  (if (result/failure? res)
    {:error (get-in res [:error :type])
     :message (get-in res [:error :message])
     :context (merge (get-in res [:error :context])
                     {:action :exit-with-error})}
    res))


(defn ai-tooling-command
  "Main entry point for ai-tooling command group."
  [args]
  (let [subcommand (first args)
        remaining-args (rest args)
        res (dispatch-ai-tooling-command subcommand remaining-args)
        res (normalize-result res)]
    (when (= :show-help (get-in res [:context :action]))
      (println (ai-tooling-help)))
    res))
