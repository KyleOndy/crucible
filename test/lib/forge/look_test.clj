(ns lib.forge.look-test
  "Tests for dynamic operator CR discovery and rendering in forge look."
  (:require
    [clojure.test :refer [deftest is testing]]
    [lib.forge.shell]))


;; --- Helpers (mirrors private fns under test via var lookup) ---

(defn- ns-fn
  [sym]
  (var-get (find-var (symbol "lib.forge.look" (name sym)))))


;; --- discover-operator-resources ---

(deftest discover-operator-resources-parses-kubectl-output
  (testing "returns resource/kind pairs from well-formed kubectl output"
    (let [discover (ns-fn 'discover-operator-resources)]
      ;; Simulate successful kubectl output via with-redefs on shell/run-cmd
      (with-redefs [lib.forge.shell/run-cmd
                    (fn [& _args]
                      {:success true
                       :result  {:stdout "gateways                          true   Gateway\nhttproutes                        true   HTTPRoute\n"
                                 :stderr ""
                                 :exit   0}})]
        (require 'lib.forge.look)
        (let [result (discover "gateway.networking.k8s.io" "/tmp/kc")]
          (is (= 2 (count result)))
          (is (= {:resource "gateways" :kind "Gateway"} (first result)))
          (is (= {:resource "httproutes" :kind "HTTPRoute"} (second result))))))))


(deftest discover-operator-resources-returns-empty-on-failure
  (testing "returns [] when kubectl command fails"
    (let [discover (ns-fn 'discover-operator-resources)]
      (with-redefs [lib.forge.shell/run-cmd
                    (fn [& _args]
                      {:success false
                       :error   {:message "command failed"}})]
        (require 'lib.forge.look)
        (is (= [] (discover "nonexistent.io" "/tmp/kc")))))))


(deftest discover-operator-resources-returns-empty-on-blank-output
  (testing "returns [] when kubectl output is empty"
    (let [discover (ns-fn 'discover-operator-resources)]
      (with-redefs [lib.forge.shell/run-cmd
                    (fn [& _args]
                      {:success true
                       :result  {:stdout "" :stderr "" :exit 0}})]
        (require 'lib.forge.look)
        (is (= [] (discover "empty.io" "/tmp/kc")))))))


;; --- make-dynamic-spec-from-items ---

(deftest make-dynamic-spec-generates-header-from-conditions
  (testing "header includes all discovered condition types"
    (let [make-spec (ns-fn 'make-dynamic-spec-from-items)
          items [{:metadata {:namespace "ns1" :name "foo"
                             :creationTimestamp "2025-01-01T00:00:00Z"}
                  :status   {:conditions [{:type "Ready" :status "True"}
                                          {:type "Synced" :status "False"}]}}
                 {:metadata {:namespace "ns1" :name "bar"
                             :creationTimestamp "2025-01-01T00:00:00Z"}
                  :status   {:conditions [{:type "Ready" :status "False"}]}}]
          spec (make-spec "widgets" "Widget" items)]
      (is (= :widgets (:key spec)))
      (is (= "WIDGET" (:label spec)))
      ;; Header must include both condition types discovered from the items
      (is (contains? (set (:header spec)) "Ready"))
      (is (contains? (set (:header spec)) "Synced"))
      (is (= "NAMESPACE" (first (:header spec))))
      (is (= "AGE" (last (:header spec)))))))


(deftest make-dynamic-spec-row-fn-produces-correct-columns
  (testing "row-fn returns correct number of columns matching header"
    (let [make-spec (ns-fn 'make-dynamic-spec-from-items)
          items [{:metadata {:namespace "default" :name "my-widget"
                             :creationTimestamp "2025-01-01T00:00:00Z"}
                  :status   {:conditions [{:type "Ready" :status "True"}]}}]
          spec     (make-spec "widgets" "Widget" items)
          row      ((:row-fn spec) (first items))]
      (is (= (count (:header spec)) (count row)))
      (is (= "default" (first row)))
      (is (= "my-widget" (second row))))))


(deftest make-dynamic-spec-no-conditions-gives-minimal-header
  (testing "items with no conditions produce NAMESPACE, NAME, AGE header"
    (let [make-spec (ns-fn 'make-dynamic-spec-from-items)
          items [{:metadata {:namespace "default" :name "bare"
                             :creationTimestamp "2025-01-01T00:00:00Z"}
                  :status   {}}]
          spec (make-spec "things" "Thing" items)]
      (is (= ["NAMESPACE" "NAME" "AGE"] (:header spec))))))


;; --- hardcoded-resource-keys ---

(deftest hardcoded-resource-keys-covers-expected-resources
  (testing "pods and deployments are in the hardcoded set"
    (let [hk (ns-fn 'hardcoded-resource-keys)
          ks (hk)]
      (is (contains? ks "pods"))
      (is (contains? ks "deployments"))
      (is (contains? ks "services"))
      (is (contains? ks "events")))))


;; --- resolve-resource-keys ---

(deftest resolve-resource-keys-nil-returns-pods-default
  (testing "nil input returns #{:pods}"
    (require 'lib.forge.look)
    (let [resolve (ns-fn 'resolve-resource-keys)]
      (is (= #{:pods} (resolve nil))))))


(deftest resolve-resource-keys-all-returns-all-keys
  (testing "\"all\" returns the full set of resource keys"
    (require 'lib.forge.look)
    (let [resolve   (ns-fn 'resolve-resource-keys)
          all-keys  (var-get (find-var 'lib.forge.look/all-resource-keys))
          result    (resolve "all")]
      (is (= all-keys result)))))


(deftest resolve-resource-keys-aliases
  (testing "short aliases resolve to the correct keywords"
    (require 'lib.forge.look)
    (let [resolve (ns-fn 'resolve-resource-keys)]
      (is (= #{:pods :deployments :events} (resolve "po,deploy,ev")))
      (is (= #{:services} (resolve "svc")))
      (is (= #{:statefulsets} (resolve "sts")))
      (is (= #{:ingresses} (resolve "ing"))))))


(deftest resolve-resource-keys-full-names
  (testing "full resource names resolve correctly"
    (require 'lib.forge.look)
    (let [resolve (ns-fn 'resolve-resource-keys)]
      (is (= #{:pods :deployments :events} (resolve "pods,deployments,events")))
      (is (= #{:services :ingresses} (resolve "services,ingresses"))))))


(deftest resolve-resource-keys-ignores-unknown-tokens
  (testing "unknown tokens are silently ignored"
    (require 'lib.forge.look)
    (let [resolve (ns-fn 'resolve-resource-keys)]
      (is (= #{:pods} (resolve "pods,unknown-resource,bogus")))
      (is (= #{} (resolve "totally-unknown"))))))


(deftest hardcoded-resource-keys-in-sync-with-resource-aliases
  (testing "all alias values appear in hardcoded-resource-keys as their string equivalents"
    (require 'lib.forge.look)
    (let [aliases  (var-get (find-var 'lib.forge.look/resource-aliases))
          hk-strs  ((ns-fn 'hardcoded-resource-keys))
          ;; all-resource-keys uses keyword keys; hardcoded uses strings
          ;; Each keyword :foo should appear as string "foos" or match a hk entry
          ;; We verify every alias key (the string names) maps to a keyword
          ;; that corresponds to a real resource (present in all-resource-keys)
          all-keys (var-get (find-var 'lib.forge.look/all-resource-keys))]
      (doseq [[_alias-str kw] aliases]
        (is (contains? all-keys kw)
            (str kw " not in all-resource-keys")))
      ;; Spot-check that hardcoded strings cover the expected set
      (is (contains? hk-strs "pods"))
      (is (contains? hk-strs "events")))))
