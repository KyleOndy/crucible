(ns lib.work
  "Shared utilities for ~/work directory conventions.

  The ~/work directory is the central hub for ticket artifacts:
  plans, seeds, learnings, notes, and status files. Code changes
  live in the primary repo; everything else lives here."
  (:require
    [babashka.process :as process]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [lib.result :as result]))


(def ^:private ticket-id-pattern
  "Matches ticket IDs like CLIN-1050, ENG-123, ONDY-002.
  Must match the pattern in dotfiles common.sh: ^[A-Z]+-[0-9]+$"
  #"^[A-Z]+-[0-9]+$")


(def ^:private branch-ticket-pattern
  "Extracts ticket ID from branch names like CLIN-1050/feature-name"
  #"^([A-Z]+-[0-9]+)[/\-]")


(defn work-dir
  "Return the ~/work base directory path."
  []
  (str (System/getProperty "user.home") "/work"))


(defn tickets-dir
  "Return the ~/work/tickets directory path."
  []
  (str (work-dir) "/tickets"))


(defn ticket-dir
  "Return the directory for a specific ticket."
  [ticket-id]
  (str (tickets-dir) "/" ticket-id))


(defn knowledge-dir
  "Return the ~/work/knowledge directory path."
  []
  (str (work-dir) "/knowledge"))


(defn valid-ticket-id?
  "Check if a string matches the ticket ID pattern (e.g., CLIN-1050)."
  [s]
  (boolean (and s (re-matches ticket-id-pattern (str/upper-case s)))))


(defn extract-ticket-from-branch
  "Extract ticket ID from a branch name.
  Handles formats like:
    CLIN-1050/feature-name -> CLIN-1050
    CLIN-1050-feature-name -> CLIN-1050
  Returns nil if no ticket ID found."
  [branch-name]
  (when branch-name
    (let [branch (str/upper-case branch-name)]
      (if (valid-ticket-id? branch)
        branch
        (when-let [match (re-find branch-ticket-pattern branch)]
          (second match))))))


(defn current-branch
  "Get the current git branch name. Returns nil if not in a git repo."
  []
  (try
    (let [result (process/shell {:out :string, :err :string}
                                "git" "rev-parse" "--abbrev-ref" "HEAD")]
      (when (zero? (:exit result))
        (str/trim (:out result))))
    (catch Exception _ nil)))


(defn current-sha
  "Get the current git HEAD SHA (short). Returns nil if not in a git repo."
  []
  (try
    (let [result (process/shell {:out :string, :err :string}
                                "git" "rev-parse" "--short" "HEAD")]
      (when (zero? (:exit result))
        (str/trim (:out result))))
    (catch Exception _ nil)))


(defn detect-ticket-id
  "Detect ticket ID from the current git branch.
  Returns a result with the ticket ID or a failure."
  []
  (if-let [branch (current-branch)]
    (if-let [ticket (extract-ticket-from-branch branch)]
      (result/success ticket)
      (result/failure :not-found
                      (str "No ticket ID found in branch: " branch)
                      {:branch branch}))
    (result/failure :not-found
                    "Not in a git repository")))


(defn ticket-exists?
  "Check if a ticket directory exists in ~/work/tickets/."
  [ticket-id]
  (.isDirectory (io/file (ticket-dir ticket-id))))


(defn seeds-dir
  "Return the seeds directory for a ticket."
  [ticket-id]
  (str (ticket-dir ticket-id) "/seeds"))


(defn plans-dir
  "Return the plans directory for a ticket."
  [ticket-id]
  (str (ticket-dir ticket-id) "/plans"))


(defn learnings-file
  "Return the learnings.md path for a ticket."
  [ticket-id]
  (str (ticket-dir ticket-id) "/learnings.md"))


(defn notes-file
  "Return the notes.md path for a ticket."
  [ticket-id]
  (str (ticket-dir ticket-id) "/notes.md"))


(defn status-file
  "Return the status.md path for a ticket."
  [ticket-id]
  (str (ticket-dir ticket-id) "/status.md"))
