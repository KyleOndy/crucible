(ns lib.learning
  "Learning operations: append, list, and search learnings.

  Learnings are facts discovered from failed assumptions during
  replanning. Each ticket has a single learnings.md file with
  sequentially numbered entries."
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [lib.result :as result]
    [lib.work :as work]))


(defn- next-learning-id
  "Determine the next sequential learning ID (L001, L002, etc.)."
  [ticket-id]
  (let [filepath (work/learnings-file ticket-id)
        file (io/file filepath)]
    (if (.exists file)
      (let [content (slurp file)
            ids (->> (re-seq #"## L(\d+)" content)
                     (map #(Integer/parseInt (second %))))]
        (if (seq ids)
          (format "L%03d" (inc (apply max ids)))
          "L001"))
      "L001")))


(defn- timestamp-today
  "Date string for today."
  []
  (.format (java.time.LocalDate/now)
           (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd")))


(defn add
  "Append a structured learning entry to learnings.md."
  [{:keys [ticket-id assumption reality evidence impact plan]}]
  (cond
    (str/blank? assumption)
    (result/failure :validation "Assumption is required")

    (str/blank? reality)
    (result/failure :validation "Reality is required")

    :else
    (let [ticket (or ticket-id
                     (let [res (work/detect-ticket-id)]
                       (when (result/success? res) (:result res))))
          _ (when-not ticket
              (throw (ex-info "Cannot determine ticket ID"
                              {:type :validation})))
          filepath (work/learnings-file ticket)
          file (io/file filepath)
          ;; Ensure file exists with header
          _ (when-not (.exists file)
              (.mkdirs (.getParentFile file))
              (spit filepath "# Learnings\n"))
          id (next-learning-id ticket)
          ;; Build a short title from the assumption
          title (let [t (subs assumption 0 (min 60 (count assumption)))]
                  (if (< (count t) (count assumption))
                    (str t "...")
                    t))
          entry (str "\n\n## " id ": " title "\n"
                     "- **Date:** " (timestamp-today) "\n"
                     (when plan
                       (str "- **Plan:** " plan "\n"))
                     "- **Assumption:** \"" assumption "\"\n"
                     "- **Reality:** " reality "\n"
                     (when evidence
                       (str "- **Evidence:** " evidence "\n"))
                     (when impact
                       (str "- **Impact:** " impact "\n"))
                     "- **Promoted:** \n")]
      (spit filepath entry :append true)
      (result/success {:id id
                       :ticket-id ticket
                       :path filepath}))))
