(ns lib.forge.dag
  "DAG-based execution engine for forge orchestration.

  Each operation is a node with explicit dependencies. The executor launches
  nodes as soon as their dependencies resolve, maximizing parallelism.

  Node schema:
    {:id     :keyword       ;; unique identifier
     :deps   #{:keywords}   ;; set of node IDs that must succeed first
     :fn     (fn [] ...)    ;; zero-arg thunk returning result/success or result/failure
     :label  \"string\"     ;; human-readable label for logging
     :policy :required}     ;; :required | :best-effort | :advisory"
  (:require
    [clojure.string :as str]
    [lib.config :as config]
    [lib.result :as result]))


(defn validate-dag
  "Validate DAG: check for duplicate IDs, missing deps, and cycles (Kahn's algorithm).
  Returns result/success or result/failure."
  [nodes]
  (let [ids (mapv :id nodes)
        id-set (set ids)
        dupes (into [] (comp (filter #(> (val %) 1)) (map key)) (frequencies ids))
        missing (vec (for [node nodes
                           dep (:deps node)
                           :when (not (id-set dep))]
                       [(:id node) dep]))]
    (cond
      (seq dupes)
      (result/failure :validation (str "Duplicate node IDs: " dupes))

      (seq missing)
      (result/failure :validation (str "Missing dependencies: " missing))

      :else
      (let [;; Build adjacency: dep -> set of dependents
            adj (reduce (fn [m node]
                          (reduce #(update %1 %2 (fnil conj #{}) (:id node))
                                  m (:deps node)))
                        {} nodes)
            in-degree (into {} (map (fn [n] [(:id n) (count (:deps n))])) nodes)
            sorted-count
            (loop [queue (filterv #(zero? (in-degree %)) ids)
                   cnt 0
                   in-deg in-degree]
              (if (empty? queue)
                cnt
                (let [n (first queue)
                      dependents (get adj n #{})
                      in-deg' (reduce #(update %1 %2 dec) in-deg dependents)
                      newly-ready (filterv #(zero? (in-deg' %)) dependents)]
                  (recur (into (subvec queue 1) newly-ready)
                         (inc cnt) in-deg'))))]
        (if (< sorted-count (count nodes))
          (result/failure :validation "DAG contains a cycle")
          (result/success {:action :dag-valid}))))))


(defn- prefix
  []
  (if (config/terminal-supports-color?)
    (config/blue "==>")
    "==>"))


(defn- format-status
  [status]
  (let [tag (case status
              :running "[running]"
              :ok "[ok]"
              :failed "[failed]"
              :skipped "[skipped]"
              :warning "[warning]"
              (str "[" (name status) "]"))]
    (if (config/terminal-supports-color?)
      (case status
        :running (config/blue tag)
        :ok (config/green tag)
        :failed (config/red tag)
        (:skipped :warning) (config/yellow tag)
        tag)
      tag)))


(defn- log-transition
  [status label & [detail]]
  (println (str (prefix) " " (format-status status) " " label
                (when detail (str " -- " detail)))))


(defn- node-policy
  [node]
  (:policy node :required))


(defn- deps-satisfied?
  "True when all deps are in a state that allows this node to proceed."
  [node state]
  (every? (fn [dep-id]
            (let [{:keys [status policy]} (get state dep-id)]
              (or (= :success status)
                  (and (#{:failed :skipped} status)
                       (#{:best-effort :advisory} policy)))))
          (:deps node)))


(defn- failed-required-dep
  "Return the ID of the first failed/skipped :required dep, or nil."
  [node state]
  (some (fn [dep-id]
          (let [{:keys [status policy]} (get state dep-id)]
            (when (and (#{:failed :skipped} status) (= :required policy))
              dep-id)))
        (:deps node)))


(defn execute
  "Execute a DAG. Returns map of {node-id {:status :success/:failed/:skipped ...}}."
  [nodes]
  (let [node-map (into {} (map (juxt :id identity)) nodes)
        state (atom (into {} (map (fn [n]
                                    [(:id n) {:status :pending
                                              :policy (node-policy n)}]))
                          nodes))
        running-futures (atom {})]
    (loop []
      ;; 1. Skip pending nodes with failed required deps
      (doseq [n nodes
              :when (= :pending (:status (get @state (:id n))))
              :let [bad (failed-required-dep n @state)]
              :when bad]
        (swap! state assoc (:id n)
               {:status :skipped :policy (node-policy n)
                :reason (str "dep " (name bad) " failed")})
        (log-transition :skipped (:label n) (str "dep " (name bad) " failed")))

      ;; 2. Launch pending nodes whose deps are satisfied
      (doseq [n nodes
              :when (= :pending (:status (get @state (:id n))))
              :when (deps-satisfied? n @state)]
        (swap! state assoc-in [(:id n) :status] :running)
        (log-transition :running (:label n))
        (let [start (System/currentTimeMillis)
              f (future
                  (try
                    {:res ((:fn n))
                     :ms (- (System/currentTimeMillis) start)}
                    (catch Exception e
                      {:res (result/failure :exception (.getMessage e))
                       :ms (- (System/currentTimeMillis) start)})))]
          (swap! running-futures assoc (:id n) f)))

      ;; 3. Collect completed futures
      (doseq [[id f] @running-futures :when (future-done? f)]
        (let [{:keys [res ms]} @f
              node (node-map id)
              pol (node-policy node)]
          (swap! running-futures dissoc id)
          (if (result/success? res)
            (do (swap! state assoc id {:status :success :policy pol
                                       :result res :elapsed-ms ms})
                (log-transition :ok (:label node) (format "%.1fs" (/ ms 1000.0))))
            (let [msg (get-in res [:error :message] "unknown")
                  stderr (get-in res [:error :context :stderr])
                  detail (if (and stderr (not (str/blank? stderr)))
                           (str msg "\n" stderr)
                           msg)]
              (swap! state assoc id {:status :failed :policy pol
                                     :result res :elapsed-ms ms})
              (log-transition (if (#{:best-effort :advisory} pol) :warning :failed)
                              (:label node) detail)))))

      ;; 4. Terminal check
      (if (every? #(#{:success :failed :skipped} (:status (val %))) @state)
        @state
        (do (Thread/sleep 50) (recur))))))


(defn summarize
  "Summarize DAG execution state into categories."
  [state]
  (let [entries (mapv (fn [[id v]] (assoc v :id id)) state)]
    {:ok (filterv #(= :success (:status %)) entries)
     :failed (filterv #(and (= :failed (:status %)) (= :required (:policy %))) entries)
     :skipped (filterv #(= :skipped (:status %)) entries)
     :warnings (filterv #(and (= :failed (:status %))
                              (#{:best-effort :advisory} (:policy %))) entries)}))


(defn print-summary
  "Print a summary of DAG execution."
  [summary]
  (println)
  (println (str (prefix) " Summary: "
                (count (:ok summary)) " ok, "
                (count (:failed summary)) " failed, "
                (count (:skipped summary)) " skipped, "
                (count (:warnings summary)) " warnings"))
  (when (seq (:failed summary))
    (println)
    (doseq [f (:failed summary)]
      (let [msg (get-in f [:result :error :message] "unknown")
            stderr (get-in f [:result :error :context :stderr])
            detail (if (and stderr (not (str/blank? stderr)))
                     (str msg "\n    " stderr)
                     msg)]
        (println (str (prefix) " " (format-status :failed) " " (:id f) ": " detail))))))
