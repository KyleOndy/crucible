(ns lib.forge.look
  "Kubernetes resource dashboard for forge clusters"
  (:require
    [babashka.fs :as fs]
    [cheshire.core :as json]
    [clojure.string :as str]
    [lib.config :as config]
    [lib.forge.config :as forge-config]
    [lib.forge.discovery :as discovery]
    [lib.forge.mirror-stats :as mirror-stats]
    [lib.forge.shell :as shell]
    [lib.result :as result]))


(def ^:private system-namespaces
  #{"kube-system" "local-path-storage" "kube-node-lease" "kube-public"})


;; --- kubectl fetch helpers ---

(defn- kubectl-get-all-ns
  "Fetch all resources of given type across all namespaces as parsed JSON.
  Returns seq of item maps or empty seq on failure."
  [resource-type kubeconfig]
  (let [res (shell/run-cmd "kubectl" "get" resource-type "-A" "-o" "json"
                           "--kubeconfig" kubeconfig)]
    (if (result/success? res)
      (try
        (get (json/parse-string (:stdout (:result res)) true) :items [])
        (catch Exception _ []))
      [])))


(defn- kubectl-get-events
  "Fetch the most recent events across all namespaces, sorted newest-first.
  Returns seq of event maps or empty seq on failure."
  [kubeconfig]
  (let [res (shell/run-cmd "kubectl" "get" "events" "-A" "-o" "json"
                           "--kubeconfig" kubeconfig)]
    (if (result/success? res)
      (try
        (let [items (get (json/parse-string (:stdout (:result res)) true) :items [])
              ts->ms (fn [ts] (when ts (try (* 1000 (.getEpochSecond (java.time.Instant/parse ts))) (catch Exception _ nil))))]
          (->> items
               (sort-by (fn [item]
                          (or (ts->ms (:lastTimestamp item))
                              (ts->ms (get-in item [:metadata :creationTimestamp]))
                              0))
                        >)))
        (catch Exception _ []))
      [])))


;; --- Namespace filtering ---

(defn- filter-by-namespace
  "Remove items in system namespaces when not in --all mode."
  [items show-all?]
  (if show-all?
    items
    (remove #(contains? system-namespaces (get-in % [:metadata :namespace])) items)))


;; --- AGE calculation and sorting ---

(defn- item-epoch-ms
  "Parse ISO8601 timestamp to epoch milliseconds, or nil on failure."
  [ts]
  (when ts
    (try
      (* 1000 (.getEpochSecond (java.time.Instant/parse ts)))
      (catch Exception _ nil))))


(defn- sort-by-age
  "Sort items oldest-first (matching kubectl output) using ts-fn to extract a timestamp string."
  [items ts-fn]
  (sort-by #(or (item-epoch-ms (ts-fn %)) 0) items))


(defn- sort-by-name
  "Sort items by namespace descending then name descending for predictable output."
  [items]
  (sort-by (juxt #(get-in % [:metadata :namespace]) #(get-in % [:metadata :name]))
           #(compare %2 %1)
           items))


(defn- age-string
  "Format the duration from an ISO8601 timestamp to now as a human-readable string."
  [ts]
  (when ts
    (try
      (let [epoch-ms (* 1000 (.getEpochSecond (java.time.Instant/parse ts)))
            diff-s (quot (- (System/currentTimeMillis) epoch-ms) 1000)]
        (cond
          (< diff-s 60)    (str diff-s "s")
          (< diff-s 3600)  (str (quot diff-s 60) "m")
          (< diff-s 86400) (str (quot diff-s 3600) "h")
          :else            (str (quot diff-s 86400) "d")))
      (catch Exception _ "?"))))


;; --- Status colorization ---

(defn- colorize-status
  [status]
  (cond
    (= status "Running") (config/green status)
    (#{"Pending" "ContainerCreating"} status) (config/yellow status)
    (#{"CrashLoopBackOff" "Error" "Failed" "ImagePullBackOff"} status) (config/red status)
    :else status))


(defn- colorize-ready
  [ready-str]
  (try
    (let [[ready-s total-s] (str/split ready-str #"/")
          ready (Integer/parseInt (or ready-s "0"))
          total (Integer/parseInt (or total-s "0"))]
      (cond
        (= ready total) (config/green ready-str)
        (> ready 0) (config/yellow ready-str)
        :else (config/red ready-str)))
    (catch Exception _ ready-str)))


(defn- colorize-event-type
  [event-type]
  (if (= event-type "Warning")
    (config/yellow event-type)
    event-type))


(defn- condition-status
  "Extract status string for the first condition matching type from a conditions seq."
  [conditions condition-type]
  (->> conditions
       (filter #(= (:type %) condition-type))
       first
       :status))


(defn- colorize-condition
  [status]
  (cond
    (= status "True")  (config/green status)
    (= status "False") (config/red status)
    :else              (or status "Unknown")))


;; --- Row extraction (pure) ---

(defn- pod-row
  [item]
  (let [containers (get-in item [:status :containerStatuses] [])
        ready-count (count (filter :ready containers))
        total-count (count (get-in item [:spec :containers] []))
        restarts (reduce + (map #(get % :restartCount 0) containers))
        ts (or (get-in item [:status :startTime])
               (get-in item [:metadata :creationTimestamp]))]
    [(get-in item [:metadata :namespace])
     (get-in item [:metadata :name])
     (str ready-count "/" total-count)
     (colorize-status (get-in item [:status :phase] "Unknown"))
     (str restarts)
     (age-string ts)]))


(defn- deployment-row
  [item]
  [(get-in item [:metadata :namespace])
   (get-in item [:metadata :name])
   (colorize-ready (str (get-in item [:status :readyReplicas] 0) "/" (get-in item [:spec :replicas] 0)))
   (str (get-in item [:status :updatedReplicas] 0))
   (str (get-in item [:status :availableReplicas] 0))
   (age-string (get-in item [:metadata :creationTimestamp]))])


(defn- statefulset-row
  [item]
  [(get-in item [:metadata :namespace])
   (get-in item [:metadata :name])
   (colorize-ready (str (get-in item [:status :readyReplicas] 0) "/" (get-in item [:spec :replicas] 0)))
   (age-string (get-in item [:metadata :creationTimestamp]))])


(defn- service-row
  [item]
  (let [ports (->> (get-in item [:spec :ports] [])
                   (map #(str (:port %) "/" (get % :protocol "TCP")))
                   (str/join ","))]
    [(get-in item [:metadata :namespace])
     (get-in item [:metadata :name])
     (get-in item [:spec :type] "ClusterIP")
     (get-in item [:spec :clusterIP] "<none>")
     (if (str/blank? ports) "<none>" ports)]))


(defn- ingress-row
  [item]
  (let [class (or (get-in item [:spec :ingressClassName])
                  (get-in item [:metadata :annotations
                                (keyword "kubernetes.io/ingress.class")])
                  "<none>")
        hosts (->> (get-in item [:spec :rules] [])
                   (map :host)
                   (filter identity)
                   (str/join ","))]
    [(get-in item [:metadata :namespace])
     (get-in item [:metadata :name])
     class
     (if (str/blank? hosts) "*" hosts)]))


(defn- event-row
  [item]
  (let [obj-kind (get-in item [:involvedObject :kind] "")
        obj-name (get-in item [:involvedObject :name] "")
        message  (let [m (get item :message "")]
                   (if (> (count m) 60) (str (subs m 0 57) "...") m))
        ts (or (:lastTimestamp item) (get-in item [:metadata :creationTimestamp]))]
    [(get-in item [:metadata :namespace])
     (colorize-event-type (get item :type "Normal"))
     (get item :reason "")
     (str (str/lower-case obj-kind) "/" obj-name)
     message
     (age-string ts)]))


(defn- modelapplication-row
  [item]
  (let [conditions (get-in item [:status :conditions] [])
        ready      (condition-status conditions "Ready")
        ready-md   (get-in item [:status :readyModelDeployments] 0)
        total-md   (get-in item [:status :totalModelDeployments] 0)]
    [(get-in item [:metadata :namespace])
     (get-in item [:metadata :name])
     (colorize-ready (str ready-md "/" total-md))
     (colorize-condition ready)
     (age-string (get-in item [:metadata :creationTimestamp]))]))


(defn- modeldeployment-row
  [item]
  (let [conditions   (get-in item [:status :conditions] [])
        ready        (condition-status conditions "Ready")
        ready-rep    (get-in item [:status :readyReplicas] 0)
        total-rep    (get-in item [:status :replicas] 0)]
    [(get-in item [:metadata :namespace])
     (get-in item [:metadata :name])
     (colorize-ready (str ready-rep "/" total-rep))
     (colorize-condition ready)
     (age-string (get-in item [:metadata :creationTimestamp]))]))


(defn- aigatewayroute-row
  [item]
  (let [conditions (get-in item [:status :conditions] [])
        accepted   (condition-status conditions "Accepted")]
    [(get-in item [:metadata :namespace])
     (get-in item [:metadata :name])
     (colorize-condition accepted)
     (age-string (get-in item [:metadata :creationTimestamp]))]))


(defn- aiservicebackend-row
  [item]
  (let [conditions (get-in item [:status :conditions] [])
        accepted   (condition-status conditions "Accepted")]
    [(get-in item [:metadata :namespace])
     (get-in item [:metadata :name])
     (colorize-condition accepted)
     (age-string (get-in item [:metadata :creationTimestamp]))]))


(defn- gateway-row
  [item]
  (let [conditions  (get-in item [:status :conditions] [])
        accepted    (condition-status conditions "Accepted")
        programmed  (condition-status conditions "Programmed")]
    [(get-in item [:metadata :namespace])
     (get-in item [:metadata :name])
     (get-in item [:spec :gatewayClassName] "<none>")
     (colorize-condition accepted)
     (colorize-condition programmed)
     (age-string (get-in item [:metadata :creationTimestamp]))]))


(defn- httproute-row
  [item]
  (let [hostnames (->> (get-in item [:spec :hostnames] [])
                       (str/join ","))
        parents   (get-in item [:status :parents] [])
        accepted  (some #(condition-status (get % :conditions []) "Accepted") parents)]
    [(get-in item [:metadata :namespace])
     (get-in item [:metadata :name])
     (if (str/blank? hostnames) "*" hostnames)
     (colorize-condition accepted)
     (age-string (get-in item [:metadata :creationTimestamp]))]))


(defn- backendsecuritypolicy-row
  [item]
  (let [conditions (get-in item [:status :conditions] [])
        accepted   (condition-status conditions "Accepted")]
    [(get-in item [:metadata :namespace])
     (get-in item [:metadata :name])
     (colorize-condition accepted)
     (age-string (get-in item [:metadata :creationTimestamp]))]))


(defn- mcproute-row
  [item]
  (let [conditions (get-in item [:status :conditions] [])
        accepted   (condition-status conditions "Accepted")]
    [(get-in item [:metadata :namespace])
     (get-in item [:metadata :name])
     (colorize-condition accepted)
     (age-string (get-in item [:metadata :creationTimestamp]))]))


;; --- Parallel data fetching ---

(defn- clamp-events
  "Show up to 20 recent events when 5+ events are under 5 minutes old, otherwise show 5."
  [events show-all?]
  (let [now-ms      (System/currentTimeMillis)
        five-min-ms (* 5 60 1000)
        ts->ms      (fn [item]
                      (when-let [ts (or (:lastTimestamp item)
                                        (get-in item [:metadata :creationTimestamp]))]
                        (try (* 1000 (.getEpochSecond (java.time.Instant/parse ts)))
                             (catch Exception _ nil))))
        very-recent (filter #(when-let [ms (ts->ms %)]
                               (> ms (- now-ms five-min-ms)))
                            events)]
    (if (>= (count very-recent) 5)
      (take (if show-all? 40 20) very-recent)
      (take 5 events))))


(defn- fetch-cluster-data
  "Fetch all resource types for one cluster in parallel.
  Returns map of resource-key -> items seq."
  [kubeconfig show-all?]
  (let [futures {:pods                    (future (kubectl-get-all-ns "pods" kubeconfig))
                 :deployments             (future (kubectl-get-all-ns "deployments" kubeconfig))
                 :statefulsets            (future (kubectl-get-all-ns "statefulsets" kubeconfig))
                 :services                (future (kubectl-get-all-ns "services" kubeconfig))
                 :ingresses               (future (kubectl-get-all-ns "ingresses" kubeconfig))
                 :gateways                (future (kubectl-get-all-ns "gateways" kubeconfig))
                 :httproutes              (future (kubectl-get-all-ns "httproutes" kubeconfig))
                 :modelapplications       (future (kubectl-get-all-ns "modelapplications" kubeconfig))
                 :modeldeployments        (future (kubectl-get-all-ns "modeldeployments" kubeconfig))
                 :aigatewayroutes         (future (kubectl-get-all-ns "aigatewayroutes" kubeconfig))
                 :aiservicebackends       (future (kubectl-get-all-ns "aiservicebackends" kubeconfig))
                 :backendsecuritypolicies (future (kubectl-get-all-ns "backendsecuritypolicies" kubeconfig))
                 :mcproutes               (future (kubectl-get-all-ns "mcproutes" kubeconfig))
                 :events                  (future (kubectl-get-events kubeconfig))}]
    (into {}
          (map (fn [[k f]]
                 (let [items    (try @f (catch Exception _ []))
                       filtered (filter-by-namespace items show-all?)]
                   [k (if (= k :events) (clamp-events filtered show-all?) filtered)]))
               futures))))


(defn- fetch-all-clusters
  "Fetch data for all clusters in parallel.
  Returns map of cluster-name -> cluster-data map."
  [clusters kubeconfig-dir show-all?]
  (let [futures (into {}
                      (map (fn [{:keys [name]}]
                             [name (future (fetch-cluster-data
                                             (str kubeconfig-dir "/" name)
                                             show-all?))])
                           clusters))]
    (into {}
          (map (fn [[name f]]
                 [name (try @f (catch Exception _ {}))])
               futures))))


;; --- Table rendering ---

(defn- visible-length
  "Return the visible character count of s, ignoring ANSI escape codes."
  [s]
  (count (str/replace (str s) #"\033\[[0-9;]*m" "")))


(defn- col-widths
  "Compute max column widths across header and all rows, ignoring ANSI codes."
  [header rows]
  (map (fn [i]
         (apply max (map #(visible-length (nth % i "")) (cons header rows))))
       (range (count header))))


(defn- pad-right
  [s w]
  (let [s (str s)]
    (str s (str/join (repeat (max 0 (- w (visible-length s))) " ")))))


(defn- repeat-str
  [ch n]
  (str/join (repeat n ch)))


(def ^:private box-chars
  {:tl "╭" :tr "╮" :bl "╰" :br "╯" :h "─" :v "│" :dh "═"})


(def ^:private ascii-box-chars
  {:tl "+" :tr "+" :bl "+" :br "+" :h "-" :v "|" :dh "="})


(defn- box
  []
  (if (config/terminal-supports-color?) box-chars ascii-box-chars))


(defn- render-table
  "Render a column-aligned table. Returns map {:header-line :separator-line :data-lines :inner-width} or nil if no rows."
  [header rows]
  (when (seq rows)
    (let [widths      (col-widths header rows)
          fmt-row     (fn [row] (str/join "  " (map pad-right row widths)))
          sep-line    (str/join "  " (map #(repeat-str (:h (box)) %) widths))
          header-line (if (config/terminal-supports-color?)
                        (config/blue (fmt-row header))
                        (fmt-row header))
          data-lines  (map fmt-row rows)
          inner-width (apply max (map visible-length
                                      (concat [header-line sep-line] data-lines)))]
      {:header-line    header-line
       :separator-line sep-line
       :data-lines     (vec data-lines)
       :inner-width    inner-width})))


(defn- wrap-in-box
  "Wrap a table map in box-drawing borders.
  Returns {:lines :data-row-count :max-visible-width}."
  [label {:keys [header-line separator-line data-lines inner-width]}]
  (let [b          (box)
        label-str  (if (config/terminal-supports-color?)
                     (config/yellow label)
                     label)
        label-vis  (visible-length label-str)
        fill-count (max 0 (- inner-width 1 label-vis))
        top-border (str "  " (:tl b) (:h b) " " label-str " "
                        (repeat-str (:h b) fill-count) (:tr b))
        bot-border (str "  " (:bl b) (repeat-str (:h b) (+ inner-width 2)) (:br b))
        wrap-line  #(str "  " (:v b) " " (pad-right % inner-width) " " (:v b))
        content    (map wrap-line (concat [header-line separator-line] data-lines))
        all-lines  (vec (concat [top-border] content [bot-border]))]
    {:lines             all-lines
     :data-row-count    (count data-lines)
     :max-visible-width (+ 6 inner-width)
     :inner-width       inner-width}))


(def ^:private side-by-side-gap 0)


(defn- terminal-width
  "Return the current terminal column width.
  Checks $COLUMNS env var first, then tput cols, defaulting to 200."
  []
  (try
    (let [env-cols (System/getenv "COLUMNS")]
      (if (and env-cols (not (str/blank? env-cols)))
        (let [n (Integer/parseInt (str/trim env-cols))]
          (if (pos? n) n 200))
        (let [res (shell/run-cmd "tput" "cols")]
          (if (result/success? res)
            (let [n (Integer/parseInt (str/trim (:stdout (:result res))))]
              (if (pos? n) n 200))
            200))))
    (catch Exception _ 200)))


;; --- Resource type definitions ---

(def ^:private resource-specs
  [{:key :pods
    :label "PODS"
    :header ["NAMESPACE" "NAME" "READY" "STATUS" "RESTARTS" "AGE"]
    :row-fn pod-row
    :sort-fn #(sort-by-age % (fn [item] (or (get-in item [:status :startTime]) (get-in item [:metadata :creationTimestamp]))))}
   {:key :deployments
    :label "DEPLOYMENTS"
    :header ["NAMESPACE" "NAME" "READY" "UP-TO-DATE" "AVAILABLE" "AGE"]
    :row-fn deployment-row
    :sort-fn #(sort-by-age % (fn [item] (get-in item [:metadata :creationTimestamp])))}
   {:key :statefulsets
    :label "STATEFULSETS"
    :header ["NAMESPACE" "NAME" "READY" "AGE"]
    :row-fn statefulset-row
    :sort-fn #(sort-by-age % (fn [item] (get-in item [:metadata :creationTimestamp])))}
   {:key :services
    :label "SERVICES"
    :header ["NAMESPACE" "NAME" "TYPE" "CLUSTER-IP" "PORTS"]
    :row-fn service-row
    :sort-fn sort-by-name}
   {:key :ingresses
    :label "INGRESSES"
    :header ["NAMESPACE" "NAME" "CLASS" "HOSTS"]
    :row-fn ingress-row
    :sort-fn sort-by-name}
   {:key :gateways
    :label "GATEWAYS"
    :header ["NAMESPACE" "NAME" "CLASS" "ACCEPTED" "PROGRAMMED" "AGE"]
    :row-fn gateway-row
    :sort-fn sort-by-name}
   {:key :httproutes
    :label "HTTP ROUTES"
    :header ["NAMESPACE" "NAME" "HOSTNAMES" "ACCEPTED" "AGE"]
    :row-fn httproute-row
    :sort-fn sort-by-name}
   {:key :modelapplications
    :label "MODEL APPLICATIONS"
    :header ["NAMESPACE" "NAME" "READY" "STATUS" "AGE"]
    :row-fn modelapplication-row
    :sort-fn sort-by-name}
   {:key :modeldeployments
    :label "MODEL DEPLOYMENTS"
    :header ["NAMESPACE" "NAME" "READY" "STATUS" "AGE"]
    :row-fn modeldeployment-row
    :sort-fn sort-by-name}
   {:key :aigatewayroutes
    :label "AI GATEWAY ROUTES"
    :header ["NAMESPACE" "NAME" "ACCEPTED" "AGE"]
    :row-fn aigatewayroute-row
    :sort-fn sort-by-name}
   {:key :aiservicebackends
    :label "AI SERVICE BACKENDS"
    :header ["NAMESPACE" "NAME" "ACCEPTED" "AGE"]
    :row-fn aiservicebackend-row
    :sort-fn sort-by-name}
   {:key :backendsecuritypolicies
    :label "BACKEND SECURITY POLICIES"
    :header ["NAMESPACE" "NAME" "ACCEPTED" "AGE"]
    :row-fn backendsecuritypolicy-row
    :sort-fn sort-by-name}
   {:key :mcproutes
    :label "MCP ROUTES"
    :header ["NAMESPACE" "NAME" "ACCEPTED" "AGE"]
    :row-fn mcproute-row
    :sort-fn sort-by-name}
   {:key :events
    :label "EVENTS"
    :header ["NAMESPACE" "TYPE" "REASON" "OBJECT" "MESSAGE" "AGE"]
    :row-fn event-row
    :sort-fn #(sort-by-age % (fn [item] (or (:lastTimestamp item) (get-in item [:metadata :creationTimestamp]))))}])


(defn- render-section
  "Render one resource section.
  Returns {:lines [...] :data-row-count N :max-visible-width W} or nil if empty."
  [cluster-data {:keys [key label header row-fn sort-fn]}]
  (let [items (sort-fn (get cluster-data key []))
        rows  (map row-fn items)
        table (render-table header rows)]
    (when table
      (wrap-in-box label table))))


(defn- pad-box-lines
  "Pad a box's lines to target-height by inserting blank content rows before the bottom border."
  [lines inner-width target-height]
  (let [b         (box)
        blank-row (str "  " (:v b) " " (pad-right "" inner-width) " " (:v b))
        padding   (repeat (- target-height (count lines)) blank-row)]
    (vec (concat (butlast lines) padding [(last lines)]))))


(defn- merge-row
  "Merge a seq of blocks horizontally with gaps. Returns a seq of merged lines."
  [blocks]
  (let [target-h (apply max (map #(count (:lines %)) blocks))
        padded   (mapv (fn [block]
                         (let [lines (:lines block)
                               iw    (:inner-width block)]
                           (if (and iw (< (count lines) target-h))
                             (pad-box-lines lines iw target-h)
                             lines)))
                       blocks)
        widths   (mapv :max-visible-width blocks)
        gap      (str/join (repeat side-by-side-gap " "))
        n        (count blocks)]
    (map (fn [i]
           (str/join gap
                     (map-indexed (fn [j block-lines]
                                    (let [line (nth block-lines i "")]
                                      (if (< j (dec n))
                                        (pad-right line (nth widths j))
                                        line)))
                                  padded)))
         (range target-h))))


(defn- group-and-layout
  "Greedy linear pass: fill each row with as many sections as fit width-wise.
  Returns a seq of line seqs."
  [term-width blocks]
  (loop [remaining blocks
         result    []]
    (if (empty? remaining)
      result
      (let [[row rest-blocks]
            (loop [row      [(first remaining)]
                   rest-blk (rest remaining)]
              (let [next-blk  (first rest-blk)
                    row-width (+ (reduce + (map :max-visible-width row))
                                 (* side-by-side-gap (dec (count row))))]
                (if (and next-blk
                         (<= (+ row-width side-by-side-gap (:max-visible-width next-blk))
                             term-width))
                  (recur (conj row next-blk) (rest rest-blk))
                  [row rest-blk])))
            merged (if (= 1 (count row))
                     (:lines (first row))
                     (merge-row row))]
        (recur rest-blocks (conj result merged))))))


(defn- render-cluster
  "Render all non-empty sections for a cluster. Returns seq of lines or nil."
  [cluster-name cluster-data]
  (let [term-w  (terminal-width)
        dh      (:dh (box))
        prefix  (str (repeat-str dh 3) " " cluster-name " ")
        fill    (repeat-str dh (max 0 (- (min 60 term-w) (count prefix))))
        heading (if (config/terminal-supports-color?)
                  (config/green (str prefix fill))
                  (str prefix fill))
        blocks  (->> resource-specs
                     (map (partial render-section cluster-data))
                     (remove nil?))
        sections (when (seq blocks)
                   (->> blocks
                        (group-and-layout term-w)
                        (mapcat identity)))]
    (when (seq sections)
      (concat [heading] sections [""]))))


;; --- Mirror section ---

(defn- mirror-row
  [{:keys [name status repos syncing? upstream]}]
  [(str name)
   (cond
     (= "running" status) (config/green status)
     (= "absent" status)  (config/red status)
     :else                status)
   (if repos (str repos) "—")
   (cond
     (nil? upstream) "—"
     syncing?        (config/yellow "active")
     :else           "idle")])


(defn- render-mirrors-section
  "Render mirror stats as a boxed table only when at least one mirror is actively syncing.
  Returns seq of lines or nil."
  [stats]
  (let [active (remove nil? stats)]
    (when (some :syncing? active)
      (let [rows   (map mirror-row active)
            header ["NAME" "STATUS" "REPOS" "SYNCING"]
            table  (render-table header rows)]
        (when table
          (:lines (wrap-in-box "MIRRORS" table)))))))


;; --- Top-level entry point ---

(defn look-command
  "Print a Kubernetes resource dashboard for forge clusters.
  Discovers clusters via kind rather than requiring a valid config file.
  Config is consulted best-effort for kubeconfig directory and mirrors.
  show-all? true includes system namespaces."
  ([show-all?] (look-command show-all? nil))
  ([show-all? config-path]
   (let [cfg-result     (forge-config/load-and-validate config-path)
         kubeconfig-dir (if (result/success? cfg-result)
                          (forge-config/expand-kubeconfig-dir (:result cfg-result))
                          (str (fs/expand-home forge-config/default-kubeconfig-dir)))
         mirrors        (when (result/success? cfg-result)
                          (:mirrors (:result cfg-result)))
         cluster-names  (discovery/discover-clusters)
         clusters       (map (fn [n] {:name n}) cluster-names)]
     (if (empty? clusters)
       (do (println "No forge clusters found.")
           (result/success {:clusters []}))
       (let [mirror-future (future (mirror-stats/fetch-mirror-stats mirrors))
             cluster-data  (fetch-all-clusters clusters kubeconfig-dir show-all?)
             mirror-data   (try @mirror-future (catch Exception _ []))]
         (doseq [line (render-mirrors-section mirror-data)]
           (println line))
         (doseq [{:keys [name]} clusters]
           (doseq [line (render-cluster name (get cluster-data name {}))]
             (println line)))
         (result/success {:clusters cluster-names}))))))
