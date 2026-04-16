(ns lib.commands.learning
  "Learning subcommand dispatcher — manage failed assumptions and discoveries."
  (:require
    [clojure.string :as str]
    [lib.learning :as learning]
    [lib.result :as result]))


(defn learning-help
  "Return help text for learning subcommands."
  []
  (str "Learning — Record and manage failed assumptions\n\n"
       "Usage: crucible learning <subcommand> [options]\n\n"
       "Learnings are facts discovered when plan assumptions fail.\n\n"
       "Subcommands:\n"
       "  add --assumption \"...\" --reality \"...\" [options]   Record a learning\n"
       "  help                                                Show this help\n\n"
       "Options for 'add':\n"
       "  --assumption \"...\"  The assumption that failed (required)\n"
       "  --reality \"...\"     What actually happened (required)\n"
       "  --evidence \"...\"    Link or reference to proof\n"
       "  --impact \"...\"      What this means for the approach\n"
       "  --plan \"...\"        Which plan file contained the assumption\n"
       "  --ticket <id>       Explicit ticket ID\n\n"
       "Future:\n"
       "  list                 List learnings for current ticket\n"
       "  search \"term\"        Search across all tickets\n"
       "  triage               Promote learnings to ~/work/knowledge/\n\n"
       "Examples:\n"
       "  crucible learning add \\\n"
       "    --assumption \"Envoy supports per-route idle_timeout\" \\\n"
       "    --reality \"idle_timeout is cluster-level, not route-level\" \\\n"
       "    --evidence \"https://envoyproxy.io/docs/...\" \\\n"
       "    --impact \"Need cluster config or filter chain instead\"\n"))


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


(defn add-command
  "Handle 'learning add' subcommand."
  [args]
  (let [[assumption args1] (extract-flag args "--assumption")
        [reality args2] (extract-flag args1 "--reality")
        [evidence args3] (extract-flag args2 "--evidence")
        [impact args4] (extract-flag args3 "--impact")
        [plan args5] (extract-flag args4 "--plan")
        [ticket-id _] (extract-flag args5 "--ticket")]
    (let [res (learning/add {:ticket-id ticket-id
                             :assumption assumption
                             :reality reality
                             :evidence evidence
                             :impact impact
                             :plan plan})]
      (when (result/success? res)
        (let [{:keys [id]} (:result res)]
          (println (str "Recorded " id))))
      res)))


(defn- normalize-result
  "Convert result/failure to flat error format for cli.clj."
  [res]
  (if (result/failure? res)
    {:error (get-in res [:error :type])
     :message (get-in res [:error :message])
     :context (merge (get-in res [:error :context])
                     {:action :exit-with-error})}
    res))


(defn dispatch-learning-command
  "Dispatch learning subcommands."
  [subcommand args]
  (if (result/help-requested? args)
    {:success true,
     :result :help-displayed,
     :side-effect (println (learning-help))}
    (case subcommand
      ("help" "-h" "--help" nil)
      {:success true,
       :result :help-displayed,
       :side-effect (println (learning-help))}

      "add"
      (try (add-command args)
           (catch Exception e
             (result/failure :internal
                             (str "learning add failed: " (.getMessage e)))))

      ;; Unknown
      {:error :unknown-subcommand,
       :message (str "Unknown learning subcommand: " subcommand),
       :context {:available-subcommands ["add" "help"],
                 :action :show-help}})))


(defn learning-command
  "Main entry point for learning command group."
  [args]
  (let [subcommand (first args)
        remaining-args (rest args)
        res (dispatch-learning-command subcommand remaining-args)
        res (normalize-result res)]
    (when (= :show-help (get-in res [:context :action]))
      (println (learning-help)))
    res))
