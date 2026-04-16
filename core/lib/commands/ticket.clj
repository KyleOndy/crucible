(ns lib.commands.ticket
  "Ticket subcommand dispatcher — manage ticket directories in ~/work/tickets/."
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [lib.result :as result]
    [lib.work :as work]))


(defn ticket-help
  "Return help text for ticket subcommands."
  []
  (str "Ticket — Manage ticket directories in ~/work/tickets/\n\n"
       "Usage: crucible ticket <subcommand> [options]\n\n"
       "Subcommands:\n"
       "  new <ticket-id>    Scaffold a new ticket directory\n"
       "  list               List existing ticket directories\n"
       "  path <ticket-id>   Print path to ticket directory\n"
       "  help               Show this help\n\n"
       "Examples:\n"
       "  crucible ticket new CLIN-1050\n"
       "  crucible ticket list\n"
       "  crucible ticket path CLIN-1050\n"))


(defn new-command
  "Scaffold a new ticket directory with template files."
  [args]
  (let [ticket-id (first args)]
    (cond
      (str/blank? ticket-id)
      (result/failure :validation "Ticket ID required. Use: crucible ticket new CLIN-1050")

      (not (work/valid-ticket-id? ticket-id))
      (result/failure :validation
                      (str "Invalid ticket ID format: " ticket-id
                           ". Expected: PROJ-123"))

      (work/ticket-exists? (str/upper-case ticket-id))
      (result/failure :validation
                      (str "Ticket directory already exists: "
                           (work/ticket-dir (str/upper-case ticket-id))))

      :else
      (let [ticket (str/upper-case ticket-id)
            dir (work/ticket-dir ticket)]
        ;; Create directories
        (.mkdirs (io/file (work/plans-dir ticket)))
        (.mkdirs (io/file (work/seeds-dir ticket)))
        ;; Create template files
        (spit (work/learnings-file ticket) "# Learnings\n")
        (spit (work/notes-file ticket) "# Notes\n")
        (spit (work/status-file ticket) "# Status\n")
        (println (str "Created " dir))
        (result/success {:ticket-id ticket, :path dir})))))


(defn list-command
  "List existing ticket directories."
  []
  (let [dir (io/file (work/tickets-dir))]
    (if (.isDirectory dir)
      (let [tickets (->> (.listFiles dir)
                         (filter #(.isDirectory %))
                         (map #(.getName %))
                         sort)]
        (if (empty? tickets)
          (do (println "No tickets found.")
              (result/success {:tickets []}))
          (do (doseq [t tickets]
                (println (str "  " t)))
              (result/success {:tickets tickets}))))
      (do (println "No tickets directory found.")
          (result/success {:tickets []})))))


(defn path-command
  "Print path to a ticket directory."
  [args]
  (let [ticket-id (first args)]
    (if (str/blank? ticket-id)
      (result/failure :validation "Ticket ID required.")
      (let [ticket (str/upper-case ticket-id)
            path (work/ticket-dir ticket)]
        (println path)
        (result/success {:ticket-id ticket, :path path})))))


(defn- normalize-result
  "Convert result/failure to flat error format for cli.clj."
  [res]
  (if (result/failure? res)
    {:error (get-in res [:error :type])
     :message (get-in res [:error :message])
     :context (merge (get-in res [:error :context])
                     {:action :exit-with-error})}
    res))


(defn dispatch-ticket-command
  "Dispatch ticket subcommands."
  [subcommand args]
  (if (result/help-requested? args)
    {:success true,
     :result :help-displayed,
     :side-effect (println (ticket-help))}
    (case subcommand
      ("help" "-h" "--help" nil)
      {:success true,
       :result :help-displayed,
       :side-effect (println (ticket-help))}

      "new"
      (try (new-command args)
           (catch Exception e
             (result/failure :internal
                             (str "ticket new failed: " (.getMessage e)))))

      "list"
      (try (list-command)
           (catch Exception e
             (result/failure :internal
                             (str "ticket list failed: " (.getMessage e)))))

      "path"
      (try (path-command args)
           (catch Exception e
             (result/failure :internal
                             (str "ticket path failed: " (.getMessage e)))))

      ;; Unknown
      {:error :unknown-subcommand,
       :message (str "Unknown ticket subcommand: " subcommand),
       :context {:available-subcommands ["new" "list" "path" "help"],
                 :action :show-help}})))


(defn ticket-command
  "Main entry point for ticket command group."
  [args]
  (let [subcommand (first args)
        remaining-args (rest args)
        res (dispatch-ticket-command subcommand remaining-args)
        res (normalize-result res)]
    (when (= :show-help (get-in res [:context :action]))
      (println (ticket-help)))
    res))
