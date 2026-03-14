(ns lib.forge.components-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [lib.forge.components :as components]
    [lib.forge.config :as forge-config]
    [lib.forge.shell :as shell]
    [lib.forge.template :as template]))


;; --- Registry tests ---

(deftest test-registry-lookup-known
  (testing "component-registry contains known components"
    (is (some? (get components/component-registry "ingress-nginx")))
    (is (some? (get components/component-registry "kube-prometheus-stack")))
    (is (some? (get components/component-registry "kube-prometheus-stack-agent")))))


(deftest test-registry-lookup-unknown
  (testing "component-registry returns nil for unknown components"
    (is (nil? (get components/component-registry "does-not-exist")))
    (is (nil? (get components/component-registry "")))))


(deftest test-registry-ingress-nginx-spec
  (testing "ingress-nginx spec has required keys and low order"
    (let [spec (get components/component-registry "ingress-nginx")]
      (is (= "ingress-nginx" (:namespace spec)))
      (is (string? (:manifest spec)))
      (is (seq (:wait-for spec)))
      (is (= 10 (:order spec)))
      (is (some? (:metallb-service spec)))
      (is (seq (:post-wait spec))))))


(deftest test-registry-kube-prometheus-stack-spec
  (testing "kube-prometheus-stack spec has required keys"
    (let [spec (get components/component-registry "kube-prometheus-stack")]
      (is (= "monitoring" (:namespace spec)))
      (is (string? (:kustomize-dir spec)))
      (is (seq (:wait-for spec)))
      (is (vector? (:ingress spec)))
      (is (= "grafana" (get-in spec [:ingress 0 :host]))))))


;; --- Config helper tests ---

(deftest test-components-for-cluster-default
  (testing "returns empty vector when :components not set"
    (is (= [] (forge-config/components-for-cluster {:name "forge-mgmt"})))))


(deftest test-components-for-cluster-with-components
  (testing "returns component list when :components is set"
    (let [cluster {:name "forge-mgmt" :components ["ingress-nginx" "kube-prometheus-stack"]}]
      (is (= ["ingress-nginx" "kube-prometheus-stack"] (forge-config/components-for-cluster cluster))))))


(deftest test-all-cluster-components
  (testing "returns flat seq of cluster+component entries"
    (let [cfg {:management {:name "forge-mgmt"
                            :components ["ingress-nginx"]}
               :clusters [{:name "forge-1" :components ["ingress-nginx"]}]
               :kubeconfig_dir "/tmp/kube"}
          entries (vec (forge-config/all-cluster-components cfg))]
      (is (= 2 (count entries)))
      (is (some #(and (= "forge-mgmt" (:cluster-name %))
                      (= "ingress-nginx" (:component %)))
                entries))
      (is (some #(and (= "forge-1" (:cluster-name %))
                      (= "ingress-nginx" (:component %)))
                entries)))))


;; --- deploy-component tests ---

(def ^:private ok-result {:type :success :result {:stdout "" :exit 0}})


(deftest test-deploy-unknown-component
  (testing "deploy-component returns failure for unknown component"
    (let [res (components/deploy-component "does-not-exist" "/tmp/kc" {} "forge-mgmt")]
      (is (= :unknown-component (get-in res [:error :type]))))))


(deftest test-deploy-component-renders-ingress
  (testing "deploy-component renders ingress with correct host"
    (let [rendered-manifests (atom [])]
      (with-redefs [shell/kubectl-create-namespace (fn [_ _] ok-result)
                    shell/kubectl-apply-server-side (fn [_ _] ok-result)
                    shell/kubectl-apply-kustomize (fn [_ _] ok-result)
                    shell/kubectl-wait-for-crds (fn [_ _ _] ok-result)
                    shell/kubectl-apply-stdin (fn [manifest _]
                                                (swap! rendered-manifests conj manifest)
                                                ok-result)
                    template/render (fn [tmpl-name subs]
                                      (if (= tmpl-name "component-ingress.yaml")
                                        (str "host: " (:host subs) ".forge.test")
                                        ""))]
        (components/deploy-component "kube-prometheus-stack" "/tmp/kc" {} "forge-mgmt")
        (is (pos? (count @rendered-manifests)))
        (is (str/includes? (first @rendered-manifests) "grafana.forge.test"))))))
