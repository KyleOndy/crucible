(ns lib.forge.connectivity
  "Check docker-mac-net-connect and MetalLB IP reachability."
  (:require
    [lib.forge.config :as forge-config]
    [lib.forge.shell :as shell]
    [lib.result :as result]))


(defn- docker-mac-net-connect-running?
  "Returns true if the docker-mac-net-connect process is running."
  []
  (result/success? (shell/run-cmd "pgrep" "-f" "docker-mac-net-connect")))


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


(defn check-connectivity
  "Check docker-mac-net-connect is running and mgmt ingress IP is reachable.
  Only checks the management cluster — workload ingress controllers are user-deployed.
  Returns result/success or result/failure."
  [cfg]
  (if-not (docker-mac-net-connect-running?)
    (result/failure :connectivity-missing
                    "docker-mac-net-connect not running — install and start it"
                    {:hint "brew install chipmk/tap/docker-mac-net-connect && sudo brew services start chipmk/tap/docker-mac-net-connect"})
    (let [mgmt-name (get-in cfg [:management :name])
          mgmt-ip (forge-config/ingress-ip-for-cluster cfg mgmt-name)]
      (if (and mgmt-ip (tcp-reachable? mgmt-ip 80 2000))
        (result/success {:action :connectivity-ok})
        (result/success {:action :connectivity-partial
                         :warnings [(str "Mgmt ingress not yet reachable: " mgmt-name " -> " mgmt-ip ":80")]})))))


(defn connectivity-status
  "Return a status map for docker-mac-net-connect and IP reachability.
  Returns {:level :ok/:absent/:error :category :message}."
  [cfg]
  (if-not (docker-mac-net-connect-running?)
    {:level :absent :category "Connectivity"
     :message "docker-mac-net-connect not running"}
    (let [mgmt-name (get-in cfg [:management :name])
          mgmt-ip (forge-config/ingress-ip-for-cluster cfg mgmt-name)]
      (if (and mgmt-ip (tcp-reachable? mgmt-ip 80 2000))
        {:level :ok :category "Connectivity"
         :message (str "docker-mac-net-connect running; argocd.forge.test -> " mgmt-ip)}
        {:level :absent :category "Connectivity"
         :message (str "docker-mac-net-connect running; " mgmt-ip ":80 not yet reachable")}))))
