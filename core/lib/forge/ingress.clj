(ns lib.forge.ingress
  "Install and wait for ingress-nginx via vendored manifest + kubectl apply"
  (:require
    [lib.forge.config :as forge-config]
    [lib.forge.shell :as shell]
    [lib.result :as result]))


(def ^:private vendored-manifest
  "manifests/mgmt/ingress-nginx/vendor/ingress-nginx-4.12.0.yaml")


(defn apply-ingress
  "Install ingress-nginx from vendored manifest and annotate the Service with
  the MetalLB LoadBalancer IP from config. Fast — no waiting.
  Returns result/success or result/failure."
  [cfg kubeconfig]
  (println "  Creating namespace: ingress-nginx")
  (let [ns-res (shell/kubectl-create-namespace "ingress-nginx" kubeconfig)]
    (if (result/failure? ns-res)
      ns-res
      (do
        (println "  Applying vendored ingress-nginx manifest")
        (let [apply-res (shell/kubectl-apply vendored-manifest kubeconfig)]
          (if (result/failure? apply-res)
            apply-res
            (let [mgmt-name (get-in cfg [:management :name])
                  ip (forge-config/ingress-ip-for-cluster cfg mgmt-name)]
              (println (str "  Annotating ingress-nginx-controller Service with IP " ip))
              (shell/run-cmd "kubectl" "annotate" "service" "ingress-nginx-controller"
                             "-n" "ingress-nginx"
                             "--overwrite"
                             (str "metallb.universe.tf/loadBalancerIPs=" ip)
                             "--kubeconfig" kubeconfig))))))))


(defn ingress-installed?
  "Return true if the ingress-nginx-controller deployment exists."
  [kubeconfig]
  (result/success?
    (shell/run-cmd "kubectl" "get" "deployment/ingress-nginx-controller"
                   "-n" "ingress-nginx" "--kubeconfig" kubeconfig)))


(defn wait-for-ingress-ready
  "Wait for ingress-nginx-controller deployment to be available and its
  LoadBalancer service to receive an external IP from MetalLB.
  Call after MetalLB is configured."
  [kubeconfig]
  (println "  Waiting for ingress-nginx-controller deployment")
  (let [dep-res (shell/kubectl-wait "deployment/ingress-nginx-controller"
                                    "available" "ingress-nginx" 120 kubeconfig)]
    (if (result/failure? dep-res)
      dep-res
      (do
        (println "  Waiting for ingress-nginx LoadBalancer IP")
        (loop [n 30]
          (let [res (shell/run-cmd "kubectl" "get" "svc" "ingress-nginx-controller"
                                   "-n" "ingress-nginx"
                                   "--kubeconfig" kubeconfig
                                   "-o" "jsonpath={.status.loadBalancer.ingress[0].ip}")]
            (cond
              (and (result/success? res) (seq (:stdout (:result res))))
              (let [ip (:stdout (:result res))]
                (println (str "  Ingress IP assigned: " ip))
                (println (str "  Waiting for TCP port 80 on " ip))
                (loop [t 30]
                  (let [reachable? (try
                                     (let [sock (java.net.Socket.)]
                                       (.connect sock (java.net.InetSocketAddress. ip 80) 2000)
                                       (.close sock)
                                       true)
                                     (catch Exception _ false))]
                    (cond
                      reachable?
                      (do (println (str "  TCP port 80 reachable on " ip))
                          (result/success {:action :ingress-ready :ip ip}))

                      (zero? t)
                      (do (println (str "  TCP port 80 not yet reachable on " ip " (docker-mac-net-connect may need more time)"))
                          (result/success {:action :ingress-ready :ip ip}))

                      :else
                      (do (Thread/sleep 2000)
                          (recur (dec t)))))))

              (zero? n)
              (result/failure :timeout
                              "Timed out waiting for ingress-nginx LoadBalancer IP"
                              {})

              :else
              (do (Thread/sleep 2000)
                  (recur (dec n))))))))))
