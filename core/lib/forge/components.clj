(ns lib.forge.components
  "Component registry and deployment for forge-managed clusters"
  (:require
    [babashka.fs :as fs]
    [lib.forge.config :as forge-config]
    [lib.forge.shell :as shell]
    [lib.forge.template :as template]
    [lib.result :as result])
  (:import
    (java.net
      InetSocketAddress
      Socket)))


(def ^:private prometheus-crds
  ["alertmanagerconfigs.monitoring.coreos.com"
   "alertmanagers.monitoring.coreos.com"
   "podmonitors.monitoring.coreos.com"
   "probes.monitoring.coreos.com"
   "prometheusagents.monitoring.coreos.com"
   "prometheuses.monitoring.coreos.com"
   "prometheusrules.monitoring.coreos.com"
   "scrapeconfigs.monitoring.coreos.com"
   "servicemonitors.monitoring.coreos.com"
   "thanosrulers.monitoring.coreos.com"])


(def component-registry
  {"ingress-nginx"
   {:namespace       "ingress-nginx"
    :manifest        "manifests/components/ingress-nginx/vendor/ingress-nginx-4.12.0.yaml"
    :order           10
    :wait-for        [{:resource "deployment/ingress-nginx-controller"
                       :condition "available"
                       :timeout 120}]
    :metallb-service {:name "ingress-nginx-controller"
                      :namespace "ingress-nginx"}
    :post-wait       [{:type :lb-ready :service "ingress-nginx-controller"
                       :namespace "ingress-nginx" :port 80}]}

   "kube-prometheus-stack"
   {:namespace         "monitoring"
    :crds-manifest     "manifests/components/kube-prometheus-stack/base/vendor/kube-prometheus-stack-82.10.3-crds.yaml"
    :crds              prometheus-crds
    :kustomize-dir     "manifests/components/kube-prometheus-stack/overlays/full"
    :wait-for          [{:resource "deployment/kube-prometheus-stack-operator" :condition "available" :timeout 180}
                        {:resource "deployment/kube-prometheus-stack-grafana" :condition "available" :timeout 120}]
    :ingress           [{:name "grafana" :host "grafana" :service-name "kube-prometheus-stack-grafana" :service-port 80}
                        {:name "prometheus" :host "prometheus" :service-name "kube-prometheus-stack-prometheus" :service-port 9090
                         :annotations {"nginx.ingress.kubernetes.io/proxy-body-size" "50m"}}]}

   "kube-prometheus-stack-agent"
   {:namespace         "monitoring"
    :crds-manifest     "manifests/components/kube-prometheus-stack/base/vendor/kube-prometheus-stack-82.10.3-crds.yaml"
    :crds              prometheus-crds
    :kustomize-dir     "manifests/components/kube-prometheus-stack/overlays/agent"
    :wait-for          [{:resource "deployment/kube-prometheus-stack-operator" :condition "available" :timeout 180}]}})


(defn- apply-component-ingress
  "Render and apply the generic ingress template for one ingress entry."
  [ingress-entry namespace kubeconfig]
  (let [{:keys [name host service-name service-port annotations]} ingress-entry
        annotations-yaml (when annotations
                           (str "  annotations:\n"
                                (apply str (map (fn [[k v]] (str "    " k ": \"" v "\"\n")) annotations))))
        manifest (template/render "component-ingress.yaml"
                                  {:ingress-name   name
                                   :namespace      namespace
                                   :host           host
                                   :service-name   service-name
                                   :service-port   (str service-port)
                                   :annotations    (or annotations-yaml "")})]
    (shell/kubectl-apply-stdin manifest kubeconfig)))


(defn- apply-patches
  "Apply each patch file via server-side apply. Returns result/success or result/failure."
  [patches kubeconfig]
  (reduce (fn [_ patch-file]
            (println (str "  Applying patch: " patch-file))
            (let [res (shell/kubectl-patch patch-file kubeconfig)]
              (if (result/failure? res)
                (reduced res)
                res)))
          (result/success {:action :no-patches})
          patches))


(defn- apply-post-apply-templates
  "Apply each post-apply template entry. Returns result/success or result/failure."
  [post-apply kubeconfig]
  (reduce (fn [_ {:keys [template]}]
            (println (str "  Applying post-apply template: " template))
            (let [rendered (template/render template {})
                  res (shell/kubectl-apply-stdin rendered kubeconfig)]
              (if (result/failure? res)
                (reduced res)
                res)))
          (result/success {:action :no-post-apply})
          post-apply))


(defn- component-order
  "Return the deployment order for a component (lower = first, default 100)."
  [component-name]
  (get-in component-registry [component-name :order] 100))


(defn- tcp-reachable?
  "Returns true if host:port accepts a TCP connection within timeout-ms."
  [host port timeout-ms]
  (try
    (let [sock (Socket.)]
      (.connect sock (InetSocketAddress. host (int port)) timeout-ms)
      (.close sock)
      true)
    (catch Exception _ false)))


(defn- annotate-metallb-service
  "Annotate a Service with the MetalLB loadBalancerIPs annotation.
  Returns result/success or result/failure."
  [service-name service-namespace ip kubeconfig]
  (println (str "  Annotating " service-name " with MetalLB IP " ip))
  (shell/run-cmd "kubectl" "annotate" "service" service-name
                 "-n" service-namespace
                 "--overwrite"
                 (str "metallb.universe.tf/loadBalancerIPs=" ip)
                 "--kubeconfig" kubeconfig))


(defn- wait-for-lb-ready
  "Wait for a LoadBalancer service to get an external IP and be TCP-reachable.
  Returns result/success or result/failure."
  [service-name service-namespace port kubeconfig]
  (println (str "  Waiting for " service-name " LoadBalancer IP"))
  (loop [n 30]
    (let [res (shell/run-cmd "kubectl" "get" "svc" service-name
                             "-n" service-namespace
                             "--kubeconfig" kubeconfig
                             "-o" "jsonpath={.status.loadBalancer.ingress[0].ip}")]
      (cond
        (and (result/success? res) (seq (:stdout (:result res))))
        (let [ip (:stdout (:result res))]
          (println (str "  LB IP assigned: " ip))
          (println (str "  Waiting for TCP port " port " on " ip))
          (loop [t 30]
            (cond
              (tcp-reachable? ip port 2000)
              (do (println (str "  TCP port " port " reachable on " ip))
                  (result/success {:action :lb-ready :ip ip}))

              (zero? t)
              (do (println (str "  TCP port " port " not yet reachable on " ip " (may need more time)"))
                  (result/success {:action :lb-ready :ip ip}))

              :else
              (do (Thread/sleep 2000)
                  (recur (dec t))))))

        (zero? n)
        (result/failure :timeout
                        (str "Timed out waiting for " service-name " LoadBalancer IP")
                        {:service service-name :namespace service-namespace})

        :else
        (do (Thread/sleep 2000)
            (recur (dec n)))))))


(defn deploy-component
  "Deploy a single component by name to the given cluster.
  Looks up registry, creates namespace, applies manifest or kustomize dir,
  applies patches, annotates MetalLB service, renders ingresses, applies
  post-apply templates. Returns result/success or result/failure."
  [component-name kubeconfig cfg cluster-name]
  (let [spec (get component-registry component-name)]
    (if-not spec
      (result/failure :unknown-component
                      (str "Unknown component: " component-name)
                      {:component component-name})
      (let [{:keys [namespace manifest kustomize-dir crds-manifest crds patches post-apply ingress]} spec
            _ (println (str "  Creating namespace: " namespace))
            ns-res (shell/kubectl-create-namespace namespace kubeconfig)]
        (if (result/failure? ns-res)
          ns-res
          (let [crds-res (if crds-manifest
                           (do (println (str "  Applying CRDs: " crds-manifest))
                               (let [r (shell/kubectl-apply-server-side crds-manifest kubeconfig)]
                                 (if (result/failure? r)
                                   r
                                   (if crds
                                     (do (println "  Waiting for CRDs to be established")
                                         (shell/kubectl-wait-for-crds crds 120 kubeconfig))
                                     r))))
                           (result/success {:action :no-crds}))]
            (if (result/failure? crds-res)
              crds-res
              (let [_ (println (str "  Applying " (if kustomize-dir (str "kustomize: " kustomize-dir) (str "manifest: " manifest))))
                    apply-res (if kustomize-dir
                                (shell/kubectl-apply-kustomize kustomize-dir kubeconfig)
                                (shell/kubectl-apply manifest kubeconfig))]
                (if (result/failure? apply-res)
                  apply-res
                  (let [patch-res (apply-patches (or patches []) kubeconfig)]
                    (if (result/failure? patch-res)
                      patch-res
                      (let [metallb-svc (:metallb-service spec)
                            metallb-res (if metallb-svc
                                          (let [ip (forge-config/ingress-ip-for-cluster cfg cluster-name)]
                                            (if ip
                                              (annotate-metallb-service (:name metallb-svc) (:namespace metallb-svc) ip kubeconfig)
                                              (result/success {:action :no-metallb-ip})))
                                          (result/success {:action :no-metallb-service}))]
                        (if (result/failure? metallb-res)
                          metallb-res
                          (let [ingresses (cond
                                            (nil? ingress)    []
                                            (map? ingress)    [ingress]
                                            (vector? ingress) ingress)
                                ingress-res (reduce (fn [_ ing]
                                                      (println (str "  Applying ingress: " (:host ing)))
                                                      (let [r (apply-component-ingress ing namespace kubeconfig)]
                                                        (if (result/failure? r) (reduced r) r)))
                                                    (result/success {:action :no-ingress})
                                                    ingresses)]
                            (if (result/failure? ingress-res)
                              ingress-res
                              (apply-post-apply-templates (or post-apply []) kubeconfig))))))))))))))))


(defn wait-for-component
  "Wait for all :wait-for conditions and :post-wait conditions of a component.
  Returns result/success or result/failure."
  [component-name kubeconfig]
  (let [spec (get component-registry component-name)]
    (if-not spec
      (result/failure :unknown-component
                      (str "Unknown component: " component-name)
                      {:component component-name})
      (let [wait-res (reduce (fn [_ {:keys [resource condition timeout]}]
                               (println (str "  Waiting for " resource " (" condition ")"))
                               (let [res (shell/kubectl-wait resource condition (:namespace spec) timeout kubeconfig)]
                                 (if (result/failure? res)
                                   (reduced res)
                                   res)))
                             (result/success {:action :no-wait-conditions})
                             (:wait-for spec))]
        (if (result/failure? wait-res)
          wait-res
          (reduce (fn [_ {:keys [type service namespace port]}]
                    (case type
                      :lb-ready (wait-for-lb-ready service namespace port kubeconfig)
                      (result/failure :unknown-post-wait
                                      (str "Unknown post-wait type: " type)
                                      {:type type})))
                  wait-res
                  (:post-wait spec [])))))))


(defn deploy-cluster-components
  "Apply all component manifests (ordered by :order), then wait for all to become ready.
  Returns result/success or result/failure."
  [cluster cfg kubeconfig-dir]
  (let [cluster-name (:name cluster)
        kubeconfig (str kubeconfig-dir "/" cluster-name)
        component-names (sort-by component-order (forge-config/components-for-cluster cluster))
        apply-res (reduce (fn [_ cn]
                            (println (str "\n  [" cluster-name "] Applying component: " cn))
                            (let [r (deploy-component cn kubeconfig cfg cluster-name)]
                              (if (result/failure? r) (reduced r) r)))
                          (result/success {:action :no-components})
                          component-names)]
    (if (result/failure? apply-res)
      apply-res
      (reduce (fn [_ cn]
                (println (str "  [" cluster-name "] Waiting for component: " cn))
                (let [r (wait-for-component cn kubeconfig)]
                  (if (result/failure? r) (reduced r) r)))
              (result/success {:action :components-applied})
              component-names))))


(defn component-status
  "Check deployment health for a component on a cluster.
  Returns {:level :ok/:absent/:error :category :message}."
  [kubeconfig-dir cluster-name component-name]
  (let [spec (get component-registry component-name)
        kubeconfig (str kubeconfig-dir "/" cluster-name)]
    (cond
      (not spec)
      {:level :error :category "Component"
       :message (str cluster-name ": unknown component " component-name)}

      (not (fs/exists? kubeconfig))
      {:level :absent :category "Component"
       :message (str cluster-name ": " component-name " (kubeconfig not found)")}

      :else
      (let [namespace (:namespace spec)
            {:keys [resource]} (first (:wait-for spec))
            res (shell/run-cmd "kubectl" "get" resource
                               "-n" namespace
                               "--kubeconfig" kubeconfig)]
        (if (result/success? res)
          {:level :ok :category "Component"
           :message (str cluster-name ": " component-name " (" namespace "/" resource " healthy)")}
          {:level :absent :category "Component"
           :message (str cluster-name ": " component-name " (" namespace "/" resource " not found)")})))))
