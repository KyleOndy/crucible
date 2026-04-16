(ns lib.seed
  "Seed operations: create, read, water, and manage seed files.

  Seeds are observations or questions noticed during work that might
  grow into tickets, investigations, or dead ends. Each seed is a
  markdown file in ~/work/tickets/<id>/seeds/."
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [lib.result :as result]
    [lib.work :as work]))


(defn- slugify
  "Convert a title to a filesystem-safe slug."
  [title]
  (-> title
      str/lower-case
      str/trim
      (str/replace #"[^a-z0-9\s-]" "")
      (str/replace #"\s+" "-")
      (str/replace #"-+" "-")
      (str/replace #"^-|-$" "")))


(defn- next-seed-id
  "Determine the next sequential seed ID (S001, S002, etc.) for a ticket."
  [ticket-id]
  (let [dir (io/file (work/seeds-dir ticket-id))]
    (if (.isDirectory dir)
      (let [existing (->> (.listFiles dir)
                          (map #(.getName %))
                          (keep #(re-find #"^S(\d+)" %))
                          (map #(Integer/parseInt (second %))))]
        (if (seq existing)
          (format "S%03d" (inc (apply max existing)))
          "S001"))
      "S001")))


(defn- timestamp-now
  "ISO 8601 timestamp for the current moment."
  []
  (.format (java.time.OffsetDateTime/now)
           (java.time.format.DateTimeFormatter/ofPattern
             "yyyy-MM-dd'T'HH:mm:ss")))


(defn- build-seed-content
  "Build the markdown content for a new seed file."
  [{:keys [id title ticket-id branch sha context]}]
  (str "---\n"
       "id: " id "\n"
       "title: " title "\n"
       "status: open\n"
       "origin-ticket: " ticket-id "\n"
       "origin-branch: " (or branch "unknown") "\n"
       "origin-sha: " (or sha "unknown") "\n"
       "created: " (timestamp-now) "\n"
       "---\n\n"
       "## Observation\n\n"
       (or context "(no context provided)") "\n\n"
       "## Water Log\n"))


(defn plant
  "Create a new seed file. Returns result with seed ID and path."
  [{:keys [title context ticket-id branch sha]}]
  (if (str/blank? title)
    (result/failure :validation "Seed title is required")
    (let [ticket (or ticket-id
                     (let [res (work/detect-ticket-id)]
                       (when (result/success? res) (:result res))))
          _ (when-not ticket
              (throw (ex-info "Cannot determine ticket ID"
                              {:type :validation})))
          id (next-seed-id ticket)
          slug (slugify title)
          filename (str id "-" slug ".md")
          seeds-path (work/seeds-dir ticket)
          filepath (str seeds-path "/" filename)
          branch (or branch (work/current-branch))
          sha (or sha (work/current-sha))
          content (build-seed-content {:id id
                                       :title title
                                       :ticket-id ticket
                                       :branch branch
                                       :sha sha
                                       :context context})]
      ;; Ensure seeds directory exists
      (.mkdirs (io/file seeds-path))
      ;; Write the file
      (spit filepath content)
      (result/success {:id id
                       :slug slug
                       :filename filename
                       :path filepath
                       :ticket-id ticket}))))


(defn find-seed-file
  "Find a seed file by ID (e.g., S001) in a ticket's seeds directory.
  Returns the File object or nil."
  [ticket-id seed-id]
  (let [dir (io/file (work/seeds-dir ticket-id))
        ;; Normalize: accept both S001 and s001
        normalized (str/upper-case seed-id)
        pattern (re-pattern (str "^" (java.util.regex.Pattern/quote normalized) "-"))]
    (when (.isDirectory dir)
      (->> (.listFiles dir)
           (filter #(re-find pattern (.getName %)))
           first))))


(defn list-seeds
  "List all seeds for a ticket. Returns seq of maps with :id, :title, :status, :path."
  [ticket-id]
  (let [dir (io/file (work/seeds-dir ticket-id))]
    (if (.isDirectory dir)
      (->> (.listFiles dir)
           (filter #(str/ends-with? (.getName %) ".md"))
           (sort-by #(.getName %))
           (map (fn [f]
                  (let [content (slurp f)
                        id (second (re-find #"(?m)^id:\s*(.+)$" content))
                        title (second (re-find #"(?m)^title:\s*(.+)$" content))
                        status (second (re-find #"(?m)^status:\s*(.+)$" content))]
                    {:id id
                     :title title
                     :status (or status "open")
                     :path (.getAbsolutePath f)
                     :filename (.getName f)}))))
      [])))


(defn- fuzzy-match
  "Find seeds whose ID or title is close to the query.
  Returns matching seeds sorted by relevance."
  [ticket-id query]
  (let [seeds (list-seeds ticket-id)
        q (str/lower-case query)]
    (->> seeds
         (filter (fn [{:keys [id title]}]
                   (or (str/starts-with? (str/lower-case (or id "")) q)
                       (str/includes? (str/lower-case (or title "")) q))))
         (take 5))))


(defn water
  "Append context to an existing seed's water log.
  Returns result with seed info or failure with suggestions."
  [{:keys [seed-id context ticket-id]}]
  (cond
    (str/blank? seed-id)
    (result/failure :validation "Seed ID is required (e.g., S001)")

    (str/blank? context)
    (result/failure :validation "Context is required for watering")

    :else
    (let [ticket (or ticket-id
                     (let [res (work/detect-ticket-id)]
                       (when (result/success? res) (:result res))))
          _ (when-not ticket
              (throw (ex-info "Cannot determine ticket ID"
                              {:type :validation})))
          seed-file (find-seed-file ticket seed-id)]
      (if seed-file
        ;; Append to water log
        (let [entry (str "\n### " (timestamp-now) "\n\n"
                         context "\n")
              filepath (.getAbsolutePath seed-file)]
          (spit filepath entry :append true)
          (result/success {:id seed-id
                           :path filepath
                           :ticket-id ticket
                           :watered true}))
        ;; Not found - check for fuzzy matches
        (let [suggestions (fuzzy-match ticket seed-id)]
          (result/failure :not-found
                          (str "No seed found matching: " seed-id)
                          {:ticket-id ticket
                           :suggestions (mapv (fn [{:keys [id title]}]
                                                (str id ": " title))
                                              suggestions)}))))))
