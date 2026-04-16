(ns lib.commands.plan-cmd
  "Plan subcommand — create timestamped plan files in ticket directories."
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [lib.result :as result]
    [lib.work :as work]))


(defn plan-help
  "Return help text for plan command."
  []
  (str "Plan — Create timestamped plan files\n\n"
       "Usage: crucible plan \"plan name\" [options]\n\n"
       "Creates a timestamped plan file in ~/work/tickets/<id>/plans/\n\n"
       "Options:\n"
       "  --ticket <id>    Explicit ticket ID (default: detect from branch)\n\n"
       "Examples:\n"
       "  crucible plan \"initial approach\"\n"
       "  crucible plan \"replan auth timeout\" --ticket CLIN-1050\n"))


(defn- slugify
  "Convert a name to a filesystem-safe slug."
  [name]
  (-> name
      str/lower-case
      str/trim
      (str/replace #"[^a-z0-9\s-]" "")
      (str/replace #"\s+" "-")
      (str/replace #"-+" "-")
      (str/replace #"^-|-$" "")))


(defn- timestamp-for-filename
  "Generate a YYYY-MM-DD-HHMM timestamp for plan filenames."
  []
  (.format (java.time.LocalDateTime/now)
           (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd-HHmm")))


(def ^:private plan-template
  "# %s

## Goal

(what we're trying to accomplish)

## Assumptions

(load-bearing assumptions - if any of these are wrong, replan)

1.

## Risks

(what could go wrong)

-

## Tasks

(ordered steps)

1.

## Stop Conditions

(when to stop: success criteria, or abort triggers)

- **Done when:**
- **Abort if:**
")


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


(defn create-plan
  "Create a timestamped plan file. Returns result with path."
  [args]
  (let [[ticket-id remaining] (extract-flag args "--ticket")
        plan-name (first remaining)]
    (if (str/blank? plan-name)
      (result/failure :validation
                      "Plan name required. Use: crucible plan \"plan name\""
                      {:usage "crucible plan \"plan name\""})
      (let [ticket (or ticket-id
                       (let [res (work/detect-ticket-id)]
                         (when (result/success? res) (:result res))))
            _ (when-not ticket
                (throw (ex-info "Cannot determine ticket ID. Use --ticket <id>."
                                {:type :validation})))
            plans-path (work/plans-dir ticket)
            slug (slugify plan-name)
            filename (str (timestamp-for-filename) "-" slug ".md")
            filepath (str plans-path "/" filename)
            content (format plan-template plan-name)]
        ;; Ensure plans directory exists
        (.mkdirs (io/file plans-path))
        (spit filepath content)
        (println filepath)
        (result/success {:path filepath
                         :filename filename
                         :ticket-id ticket})))))


(defn- normalize-result
  "Convert result/failure to flat error format for cli.clj."
  [res]
  (if (result/failure? res)
    {:error (get-in res [:error :type])
     :message (get-in res [:error :message])
     :context (merge (get-in res [:error :context])
                     {:action :exit-with-error})}
    res))


(defn plan-command
  "Main entry point for plan command."
  [args]
  (if (or (result/help-requested? args)
          (some #{"help"} args)
          (empty? args))
    (do (println (plan-help))
        {:success true, :result :help-displayed})
    (let [res (try (create-plan args)
                   (catch Exception e
                     (result/failure :internal
                                     (str "plan failed: " (.getMessage e)))))
          res (normalize-result res)]
      res)))
