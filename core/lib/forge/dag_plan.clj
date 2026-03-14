(ns lib.forge.dag-plan
  "Build a DAG of execution nodes from forge configuration."
  (:require
    [lib.forge.cluster :as cluster]
    [lib.forge.cluster-dns :as cluster-dns]
    [lib.forge.components :as components]
    [lib.forge.config :as forge-config]
    [lib.forge.connectivity :as connectivity]
    [lib.forge.coredns :as coredns]
    [lib.forge.dns :as dns]
    [lib.forge.metallb :as metallb]
    [lib.forge.mirrors :as mirrors]
    [lib.forge.network :as network]
    [lib.forge.pre-push :as pre-push]
    [lib.forge.reconcile :as reconcile]
    [lib.result :as result]))


(defn- mirror-node-id
  [mirror]
  (keyword (str "mirror-" (:name mirror))))


(defn- cluster-node-id
  [cluster-name suffix]
  (keyword (str "cluster-" suffix "-" cluster-name)))


(defn- metallb-pipeline
  "Run the full MetalLB pipeline for a single cluster:
  install → wait → CRDs → configure → smoke (workload clusters only)."
  [cluster cfg kubeconfig-dir]
  (let [cluster-name (:name cluster)
        kubeconfig (str kubeconfig-dir "/" cluster-name)
        pool (forge-config/metallb-pool-for-cluster cfg cluster-name)
        workload? (not (:management? cluster))]
    (result/chain nil
                  (fn [_] (metallb/install-metallb-on-workload kubeconfig))
                  (fn [_] (metallb/wait-for-metallb kubeconfig))
                  (fn [_] (metallb/wait-for-metallb-crds kubeconfig))
                  (fn [_]
                    (if pool
                      (metallb/configure-metallb pool kubeconfig)
                      (result/success {:action :no-pool})))
                  (fn [_]
                    (if (and workload? pool)
                      (metallb/smoke-test-metallb kubeconfig pool)
                      (result/success {:action :smoke-skipped}))))))


(defn- mirror-nodes
  "Build DAG nodes for all mirrors."
  [mirrors-cfg network-name]
  (mapv (fn [mirror]
          {:id (mirror-node-id mirror)
           :deps #{:network :dns-container}
           :label (str "Mirror: " (:name mirror))
           :fn #(mirrors/ensure-mirror mirror network-name)})
        mirrors-cfg))


(defn- cluster-nodes
  "Build DAG nodes for a single cluster's full pipeline:
  create → connect → mirrors → metallb → coredns → components."
  [cluster cfg mirrors-cfg mirror-ids kubeconfig-dir dns-ip mgmt-ingress-ip]
  (let [cname (:name cluster)
        create-id (cluster-node-id cname "create")
        connect-id (cluster-node-id cname "connect")
        mirrors-id (cluster-node-id cname "mirrors")
        metallb-id (cluster-node-id cname "metallb")
        coredns-id (cluster-node-id cname "coredns")
        components-id (cluster-node-id cname "components")
        kubeconfig (str kubeconfig-dir "/" cname)]
    (cond->
      [{:id create-id
        :deps #{:network}
        :label (str "Create cluster " cname)
        :fn #(cluster/create-cluster cluster kubeconfig-dir)}
       {:id connect-id
        :deps #{create-id}
        :label (str "Connect cluster " cname)
        :fn #(cluster/connect-to-network cname (:network cfg))}
       {:id mirrors-id
        :deps (conj mirror-ids create-id)
        :label (str "Configure mirrors " cname)
        :fn #(cluster/configure-mirrors cname mirrors-cfg)}
       {:id metallb-id
        :deps #{connect-id mirrors-id}
        :label (str "MetalLB " cname)
        :fn #(metallb-pipeline cluster cfg kubeconfig-dir)}
       {:id coredns-id
        :deps #{metallb-id :dns-container}
        :label (str "CoreDNS " cname)
        :fn #(result/chain nil
                           (fn [_] (coredns/patch-coredns dns-ip kubeconfig))
                           (fn [_] (coredns/smoke-test-coredns mgmt-ingress-ip kubeconfig)))}]
      (seq (forge-config/components-for-cluster cluster))
      (conj {:id components-id
             :deps #{coredns-id}
             :label (str "Components " cname)
             :fn #(components/deploy-cluster-components cluster cfg kubeconfig-dir)}))))


(defn build-dag
  "Build a vector of DAG nodes from forge config."
  [cfg]
  (let [mirrors-cfg (or (:mirrors cfg) [])
        clusters (forge-config/all-clusters cfg)
        kubeconfig-dir (forge-config/expand-kubeconfig-dir cfg)
        dns-ip (forge-config/dns-ip cfg)
        mgmt-name (get-in cfg [:management :name])
        mgmt-ingress-ip (forge-config/ingress-ip-for-cluster cfg mgmt-name)
        mirror-ids (set (mapv mirror-node-id mirrors-cfg))
        component-ids (set (for [c clusters
                                 :when (seq (forge-config/components-for-cluster c))]
                             (cluster-node-id (:name c) "components")))]
    (into
      ;; Infrastructure nodes
      [{:id :reconcile :deps #{} :label "Reconciling state"
        :fn #(reconcile/reconcile! cfg)}
       {:id :dns-check :deps #{} :label "Checking DNS" :policy :advisory
        :fn #(let [{:keys [level] :as s} (dns/dns-status cfg)]
               (if (= :ok level)
                 (result/success {:dns-status s})
                 (result/failure :dns (:message s))))}
       {:id :network :deps #{:reconcile} :label "Ensuring network"
        :fn #(network/ensure-network (:network cfg) (forge-config/subnet cfg))}
       {:id :mac-connectivity :deps #{:network} :label "Checking docker-mac-net-connect"
        :policy :advisory
        :fn #(connectivity/check-docker-mac-net-connect (forge-config/subnet cfg))}
       {:id :dns-container :deps #{:network} :label "Ensuring forge-dns"
        :fn #(cluster-dns/ensure-dnsmasq cfg)}
       {:id :pre-push :deps mirror-ids :label "Pre-pushing cached images"
        :policy :best-effort
        :fn #(pre-push/pre-push-images (or (:pre_push cfg) []) mirrors-cfg)}
       {:id :connectivity-check :deps component-ids
        :label "Checking connectivity" :policy :advisory
        :fn #(connectivity/check-connectivity cfg)}]
      ;; Mirror + cluster nodes
      (concat
        (mirror-nodes mirrors-cfg (:network cfg))
        (mapcat #(cluster-nodes % cfg mirrors-cfg mirror-ids
                                kubeconfig-dir dns-ip mgmt-ingress-ip)
                clusters)))))
