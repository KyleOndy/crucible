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
  (testing "component-registry contains prometheus and grafana"
    (is (some? (get components/component-registry "prometheus")))
    (is (some? (get components/component-registry "grafana")))))


(deftest test-registry-lookup-unknown
  (testing "component-registry returns nil for unknown components"
    (is (nil? (get components/component-registry "does-not-exist")))
    (is (nil? (get components/component-registry "")))))


(deftest test-registry-prometheus-spec
  (testing "prometheus spec has required keys"
    (let [spec (get components/component-registry "prometheus")]
      (is (= "monitoring" (:namespace spec)))
      (is (string? (:manifest spec)))
      (is (seq (:wait-for spec)))
      (is (map? (:ingress spec)))
      (is (= "prometheus" (get-in spec [:ingress :host]))))))


(deftest test-registry-grafana-spec
  (testing "grafana spec has required keys including post-apply"
    (let [spec (get components/component-registry "grafana")]
      (is (= "monitoring" (:namespace spec)))
      (is (string? (:manifest spec)))
      (is (seq (:wait-for spec)))
      (is (map? (:ingress spec)))
      (is (= "grafana" (get-in spec [:ingress :host])))
      (is (seq (:post-apply spec))))))


;; --- Config helper tests ---

(deftest test-components-for-cluster-default
  (testing "returns empty vector when :components not set"
    (is (= [] (forge-config/components-for-cluster {:name "forge-mgmt"})))))


(deftest test-components-for-cluster-with-components
  (testing "returns component list when :components is set"
    (let [cluster {:name "forge-mgmt" :components ["prometheus" "grafana"]}]
      (is (= ["prometheus" "grafana"] (forge-config/components-for-cluster cluster))))))


(deftest test-all-cluster-components
  (testing "returns flat seq of cluster+component entries"
    (let [cfg {:management {:name "forge-mgmt"
                            :components ["prometheus"]}
               :clusters [{:name "forge-1" :components ["grafana"]}]
               :kubeconfig_dir "/tmp/kube"}
          entries (vec (forge-config/all-cluster-components cfg))]
      (is (= 2 (count entries)))
      (is (some #(and (= "forge-mgmt" (:cluster-name %))
                      (= "prometheus" (:component %)))
                entries))
      (is (some #(and (= "forge-1" (:cluster-name %))
                      (= "grafana" (:component %)))
                entries)))))


;; --- deploy-component tests ---

(def ^:private ok-result {:type :success :result {:stdout "" :exit 0}})


(deftest test-deploy-unknown-component
  (testing "deploy-component returns failure for unknown component"
    (let [res (components/deploy-component "does-not-exist" "/tmp/kc" {})]
      (is (= :unknown-component (get-in res [:error :type]))))))


(deftest test-deploy-component-renders-ingress
  (testing "deploy-component renders ingress with correct host"
    (let [rendered-manifests (atom [])]
      (with-redefs [shell/kubectl-create-namespace (fn [_ _] ok-result)
                    shell/kubectl-apply (fn [_ _] ok-result)
                    shell/kubectl-apply-stdin (fn [manifest _]
                                                (swap! rendered-manifests conj manifest)
                                                ok-result)
                    template/render (fn [tmpl-name subs]
                                      (if (= tmpl-name "component-ingress.yaml")
                                        (str "host: " (:host subs) ".forge.test")
                                        ""))]
        (components/deploy-component "prometheus" "/tmp/kc" {})
        (is (pos? (count @rendered-manifests)))
        (is (str/includes? (first @rendered-manifests) "prometheus.forge.test"))))))
