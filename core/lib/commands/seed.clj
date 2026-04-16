(ns lib.commands.seed
  "Seed subcommand dispatcher — capture and manage observation seeds.

  Seeds are observations or questions noticed during work. They follow
  a gardening lifecycle: plant → water → sprout/harvest/prune."
  (:require
    [babashka.process :as process]
    [clojure.string :as str]
    [lib.result :as result]
    [lib.seed :as seed]
    [lib.work :as work]))


(defn seed-help
  "Return help text for seed subcommands."
  []
  (str "Seed — Capture and manage observation seeds\n\n"
       "Usage: crucible seed <subcommand> [options]\n\n"
       "Seeds are observations noticed during work that might grow into\n"
       "tickets, investigations, or dead ends.\n\n"
       "Subcommands:\n"
       "  plant --title \"...\" [--context \"...\"]   Plant a new seed\n"
       "  garden                                   List seeds for current ticket\n"
       "  water <id> --context \"...\"               Add context to existing seed\n"
       "  sprout <id>                              Create worktree to investigate\n"
       "  prune <id> [--reason \"...\"]              Close seed as dead end\n"
       "  help                                     Show this help\n\n"
       "Future:\n"
       "  harvest <id>      Promote seed to Linear ticket\n\n"
       "Examples:\n"
       "  crucible seed plant --title \"logging missing trace IDs\"\n"
       "  crucible seed plant --title \"auth timeout\" --context \"Seeing 30s timeouts in handler\"\n"
       "  crucible seed garden\n"
       "  crucible seed water S001 --context \"also in error handler\"\n"
       "  crucible seed prune S002 --reason \"not reproducible\"\n"))


(defn- extract-flag
  "Extract a --flag value from args. Returns [value remaining-args]."
  [args flag]
  (loop [remaining args
         value nil
         result []]
    (cond
      (empty? remaining) [value result]
      (= flag (first remaining))
      (if (second remaining)
        (recur (drop 2 remaining) (second remaining) result)
        [value result])
      :else (recur (rest remaining) value (conj result (first remaining))))))


(defn- extract-ticket-flag
  "Extract --ticket flag. Returns [ticket-id remaining-args]."
  [args]
  (extract-flag args "--ticket"))


(defn plant-command
  "Handle 'seed plant' subcommand."
  [args]
  (let [[title args1] (extract-flag args "--title")
        [context args2] (extract-flag args1 "--context")
        [ticket-id args3] (extract-ticket-flag args2)
        [sha _] (extract-flag args3 "--sha")
        [branch _] (extract-flag args3 "--branch")
        ;; If no --title flag, use first positional arg
        title (or title (first args3))]
    (if (str/blank? title)
      (result/failure :validation
                      "Seed title required. Use: crucible seed plant --title \"...\""
                      {:usage "crucible seed plant --title \"description\""})
      (let [res (seed/plant {:title title
                             :context context
                             :ticket-id ticket-id
                             :branch branch
                             :sha sha})]
        (when (result/success? res)
          (let [{:keys [id filename]} (:result res)]
            (println (str "Planted " id ": " filename))))
        res))))


(defn garden-command
  "Handle 'seed garden' subcommand. List seeds."
  [args]
  (let [[ticket-id _] (extract-ticket-flag args)
        ticket (or ticket-id
                   (let [res (work/detect-ticket-id)]
                     (when (result/success? res) (:result res))))]
    (if-not ticket
      (result/failure :not-found "Cannot determine ticket ID. Use --ticket <id>.")
      (let [seeds (seed/list-seeds ticket)]
        (if (empty? seeds)
          (do (println "No seeds found.")
              (result/success {:seeds [] :ticket-id ticket}))
          (do (doseq [{:keys [id title status]} seeds]
                (println (str "  " id "  [" status "]  " title)))
              (result/success {:seeds seeds :ticket-id ticket})))))))


(defn water-command
  "Handle 'seed water' subcommand. Add context to existing seed."
  [args]
  (let [seed-id (first args)
        remaining (rest args)
        [context _] (extract-flag remaining "--context")
        [ticket-id _] (extract-ticket-flag remaining)]
    (if (str/blank? seed-id)
      ;; TODO: fzf picker when no ID provided
      (result/failure :validation
                      "Seed ID required. Use: crucible seed water S001 --context \"...\""
                      {:usage "crucible seed water <id> --context \"...\""})
      (let [res (seed/water {:seed-id seed-id
                             :context context
                             :ticket-id ticket-id})]
        (if (result/success? res)
          (do (println (str "Watered " seed-id))
              res)
          ;; Show suggestions on not-found
          (do (when-let [suggestions (get-in res [:error :context :suggestions])]
                (when (seq suggestions)
                  (println "Did you mean:")
                  (doseq [s suggestions]
                    (println (str "  " s)))))
              res))))))


(defn prune-command
  "Handle 'seed prune' subcommand. Close seed as dead end."
  [args]
  (let [seed-id (first args)
        remaining (rest args)
        [reason _] (extract-flag remaining "--reason")
        [ticket-id _] (extract-ticket-flag remaining)]
    (if (str/blank? seed-id)
      (result/failure :validation "Seed ID required.")
      (let [ticket (or ticket-id
                       (let [res (work/detect-ticket-id)]
                         (when (result/success? res) (:result res))))
            _ (when-not ticket
                (throw (ex-info "Cannot determine ticket ID"
                                {:type :validation})))
            seed-file (seed/find-seed-file ticket seed-id)]
        (if-not seed-file
          (result/failure :not-found (str "Seed not found: " seed-id))
          ;; Update status to pruned in the frontmatter
          (let [content (slurp seed-file)
                updated (str/replace content
                                     #"(?m)^status:\s*open$"
                                     "status: pruned")
                ;; Append prune note
                updated (str updated
                             "\n## Pruned\n\n"
                             "**Date:** " (.format
                                            (java.time.OffsetDateTime/now)
                                            (java.time.format.DateTimeFormatter/ofPattern
                                              "yyyy-MM-dd'T'HH:mm:ss")) "\n"
                             (when reason
                               (str "**Reason:** " reason "\n")))]
            (spit seed-file updated)
            (println (str "Pruned " seed-id))
            (result/success {:id seed-id
                             :status "pruned"
                             :ticket-id ticket})))))))


(defn sprout-command
  "Handle 'seed sprout' subcommand. Create worktree from seed's commit."
  [args]
  (let [seed-id (first args)
        remaining (rest args)
        [ticket-id _] (extract-ticket-flag remaining)]
    (if (str/blank? seed-id)
      (result/failure :validation "Seed ID required. Use: crucible seed sprout S001")
      (let [ticket (or ticket-id
                       (let [res (work/detect-ticket-id)]
                         (when (result/success? res) (:result res))))
            _ (when-not ticket
                (throw (ex-info "Cannot determine ticket ID"
                                {:type :validation})))
            seed-file (seed/find-seed-file ticket seed-id)]
        (if-not seed-file
          (result/failure :not-found (str "Seed not found: " seed-id))
          (let [content (slurp seed-file)
                sha (second (re-find #"(?m)^origin-sha:\s*(.+)$" content))
                title (second (re-find #"(?m)^title:\s*(.+)$" content))
                slug (-> (or title "investigate")
                         str/lower-case
                         (str/replace #"[^a-z0-9\s-]" "")
                         (str/replace #"\s+" "-")
                         (str/replace #"-+" "-"))
                wt-name (str "investigate-" slug)
                ;; Update seed status
                updated (str/replace content
                                     #"(?m)^status:\s*open$"
                                     "status: sprouting")
                _ (spit seed-file updated)]
            ;; Try to create worktree from the seed's commit
            (println (str "Creating worktree for " seed-id ": " title))
            (println (str "  Base SHA: " sha))
            (let [wt-result (process/shell
                              {:out :string, :err :string}
                              "git" "wt-feature-branch" ticket wt-name)]
              (if (zero? (:exit wt-result))
                (do
                  (println (str/trim (:out wt-result)))
                  (println)
                  (println "--- Resume Context ---")
                  (println)
                  ;; Print seed content as resume context
                  (println (slurp seed-file))
                  (result/success {:id seed-id
                                   :ticket-id ticket
                                   :worktree-name wt-name}))
                ;; Fallback: if git-wt-feature-branch not available, just print info
                (do
                  (println (str "Could not create worktree: "
                                (str/trim (:err wt-result))))
                  (println (str "Manual: git wt-feature-branch " ticket
                                " " wt-name))
                  (println)
                  (println "--- Resume Context ---")
                  (println)
                  (println (slurp seed-file))
                  (result/success {:id seed-id
                                   :ticket-id ticket
                                   :manual true}))))))))))


(defn- normalize-result
  "Convert result/failure to flat error format for cli.clj."
  [res]
  (if (result/failure? res)
    {:error (get-in res [:error :type])
     :message (get-in res [:error :message])
     :context (merge (get-in res [:error :context])
                     {:action :exit-with-error})}
    res))


(defn dispatch-seed-command
  "Dispatch seed subcommands."
  [subcommand args]
  (if (result/help-requested? args)
    {:success true,
     :result :help-displayed,
     :side-effect (println (seed-help))}
    (case subcommand
      ("help" "-h" "--help" nil)
      {:success true,
       :result :help-displayed,
       :side-effect (println (seed-help))}

      "plant"
      (try (plant-command args)
           (catch Exception e
             (result/failure :internal
                             (str "seed plant failed: " (.getMessage e)))))

      "garden"
      (try (garden-command args)
           (catch Exception e
             (result/failure :internal
                             (str "seed garden failed: " (.getMessage e)))))

      "water"
      (try (water-command args)
           (catch Exception e
             (result/failure :internal
                             (str "seed water failed: " (.getMessage e)))))

      "sprout"
      (try (sprout-command args)
           (catch Exception e
             (result/failure :internal
                             (str "seed sprout failed: " (.getMessage e)))))

      "prune"
      (try (prune-command args)
           (catch Exception e
             (result/failure :internal
                             (str "seed prune failed: " (.getMessage e)))))

      ;; Unknown
      {:error :unknown-subcommand,
       :message (str "Unknown seed subcommand: " subcommand),
       :context {:available-subcommands ["plant" "garden" "water" "prune" "sprout" "harvest" "help"],
                 :action :show-help}})))


(defn seed-command
  "Main entry point for seed command group."
  [args]
  (let [subcommand (first args)
        remaining-args (rest args)
        res (dispatch-seed-command subcommand remaining-args)
        res (normalize-result res)]
    (when (= :show-help (get-in res [:context :action]))
      (println (seed-help)))
    res))
