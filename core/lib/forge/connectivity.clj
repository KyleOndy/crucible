(ns lib.forge.connectivity
  "Check docker-mac-net-connect and MetalLB IP reachability."
  (:require
    [clojure.string :as str]
    [lib.forge.config :as forge-config]
    [lib.forge.shell :as shell]
    [lib.result :as result]))


(defn- docker-mac-net-connect-running?
  "Returns true if the docker-mac-net-connect process is running."
  []
  (result/success? (shell/run-cmd "pgrep" "-f" "docker-mac-net-connect")))


(defn- subnet-routed-via-utun?
  "Returns true if the given subnet prefix has a route via a utun interface.
  subnet-prefix e.g. \"172.20\""
  [subnet-prefix]
  (let [res (shell/run-cmd "netstat" "-rn" "-f" "inet")]
    (when (result/success? res)
      (some #(and (re-find (re-pattern (str "^" subnet-prefix)) %)
                  (re-find #"utun" %))
            (str/split-lines (:stdout (:result res)))))))


(defn- tcp-reachable?
  "Returns true if host:port accepts a TCP connection within timeout-ms."
  [host port timeout-ms]
  (try
    (let [addr (java.net.InetSocketAddress. host (int port))
          sock (java.net.Socket.)]
      (.connect sock addr timeout-ms)
      (.close sock)
      true)
    (catch Exception _
      false)))


(defn- wait-tcp-reachable
  "Poll tcp-reachable? every interval-ms, up to max-attempts times."
  [host port timeout-ms interval-ms max-attempts]
  (loop [remaining max-attempts]
    (cond
      (tcp-reachable? host port timeout-ms) true
      (zero? remaining) false
      :else (do (Thread/sleep interval-ms)
                (recur (dec remaining))))))


(defn check-docker-mac-net-connect
  "Check that docker-mac-net-connect is running and has routed the forge network subnet.
  Returns result/failure if not running, result/success with :warnings if route is missing,
  result/success if all good. No-ops if subnet is nil."
  [subnet]
  (if-not (docker-mac-net-connect-running?)
    (result/failure :connectivity-missing
                    "docker-mac-net-connect not running — install and start it"
                    {:hint "brew install chipmk/tap/docker-mac-net-connect && sudo brew services start chipmk/tap/docker-mac-net-connect"})
    (if-not subnet
      (result/success {:action :no-subnet})
      (let [octets (clojure.string/split (first (clojure.string/split subnet #"/")) #"\.")
            prefix (str (first octets) "\\." (second octets))]
        (if (subnet-routed-via-utun? prefix)
          (result/success {:action :routed})
          (result/success {:action :route-missing
                           :warnings [(str "docker-mac-net-connect has no route for " subnet
                                           " — run: sudo brew services restart chipmk/tap/docker-mac-net-connect")]}))))))


(defn check-connectivity
  "Check docker-mac-net-connect is running and ingress IPs are reachable
  for all clusters that have ingress-nginx in their components list.
  Returns result/success or result/failure."
  [cfg]
  (if-not (docker-mac-net-connect-running?)
    (result/failure :connectivity-missing
                    "docker-mac-net-connect not running — install and start it"
                    {:hint "brew install chipmk/tap/docker-mac-net-connect && sudo brew services start chipmk/tap/docker-mac-net-connect"})
    (let [clusters (forge-config/all-clusters cfg)
          ingress-clusters (filter #(some #{"ingress-nginx"} (forge-config/components-for-cluster %)) clusters)
          results (mapv (fn [cluster]
                          (let [cluster-name (:name cluster)
                                ip (forge-config/ingress-ip-for-cluster cfg cluster-name)]
                            (if (and ip (wait-tcp-reachable ip 80 2000 5000 6))
                              (do (println (str "  " cluster-name " -> " ip ":80 reachable"))
                                  nil)
                              (str cluster-name " -> " ip ":80 not reachable"))))
                        ingress-clusters)
          warnings (filterv some? results)]
      (if (empty? warnings)
        (result/success {:action :connectivity-ok})
        (result/success {:action :connectivity-partial
                         :warnings warnings})))))


(defn connectivity-status
  "Return a status map for docker-mac-net-connect and IP reachability.
  Checks all clusters that have ingress-nginx in their components list.
  Returns {:level :ok/:absent/:error :category :message}."
  [cfg]
  (if-not (docker-mac-net-connect-running?)
    {:level :absent :category "Connectivity"
     :message "docker-mac-net-connect not running"}
    (let [clusters (forge-config/all-clusters cfg)
          ingress-clusters (filter #(some #{"ingress-nginx"} (forge-config/components-for-cluster %)) clusters)
          reachable (filterv (fn [cluster]
                               (let [ip (forge-config/ingress-ip-for-cluster cfg (:name cluster))]
                                 (and ip (tcp-reachable? ip 80 2000))))
                             ingress-clusters)
          unreachable (remove (set reachable) ingress-clusters)]
      (cond
        (empty? ingress-clusters)
        {:level :ok :category "Connectivity"
         :message "docker-mac-net-connect running; no ingress clusters configured"}

        (empty? unreachable)
        {:level :ok :category "Connectivity"
         :message (str "docker-mac-net-connect running; all ingress IPs reachable")}

        :else
        {:level :absent :category "Connectivity"
         :message (str "docker-mac-net-connect running; "
                       (str/join ", " (map #(str (:name %) ":80") unreachable))
                       " not yet reachable")}))))
