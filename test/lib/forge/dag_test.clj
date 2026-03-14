(ns lib.forge.dag-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [lib.forge.dag :as dag]
    [lib.result :as result]))


;; --- Validation tests ---

(deftest test-validate-empty-dag
  (testing "empty DAG is valid"
    (is (result/success? (dag/validate-dag [])))))


(deftest test-validate-single-node
  (testing "single node with no deps is valid"
    (is (result/success? (dag/validate-dag [{:id :a :deps #{} :fn identity :label "A"}])))))


(deftest test-validate-duplicate-ids
  (testing "duplicate IDs are rejected"
    (is (result/failure? (dag/validate-dag [{:id :a :deps #{} :fn identity :label "A"}
                                            {:id :a :deps #{} :fn identity :label "A2"}])))))


(deftest test-validate-missing-dep
  (testing "missing dependency is rejected"
    (is (result/failure? (dag/validate-dag [{:id :a :deps #{:missing} :fn identity :label "A"}])))))


(deftest test-validate-cycle
  (testing "cycle is rejected"
    (is (result/failure? (dag/validate-dag [{:id :a :deps #{:b} :fn identity :label "A"}
                                            {:id :b :deps #{:a} :fn identity :label "B"}])))))


(deftest test-validate-diamond
  (testing "diamond DAG is valid"
    (is (result/success? (dag/validate-dag [{:id :a :deps #{} :fn identity :label "A"}
                                            {:id :b :deps #{:a} :fn identity :label "B"}
                                            {:id :c :deps #{:a} :fn identity :label "C"}
                                            {:id :d :deps #{:b :c} :fn identity :label "D"}])))))


(deftest test-validate-linear-chain
  (testing "linear chain is valid"
    (is (result/success? (dag/validate-dag [{:id :a :deps #{} :fn identity :label "A"}
                                            {:id :b :deps #{:a} :fn identity :label "B"}
                                            {:id :c :deps #{:b} :fn identity :label "C"}])))))


;; --- Execution tests ---

(deftest test-execute-single-success
  (testing "single successful node"
    (let [state (dag/execute [{:id :a :deps #{} :fn #(result/success {:v 1}) :label "A"}])]
      (is (= :success (:status (get state :a)))))))


(deftest test-execute-single-failure
  (testing "single failed node"
    (let [state (dag/execute [{:id :a :deps #{} :fn #(result/failure :test "boom") :label "A"}])]
      (is (= :failed (:status (get state :a)))))))


(deftest test-execute-skips-on-required-dep-failure
  (testing "dependent node is skipped when required dep fails"
    (let [state (dag/execute [{:id :a :deps #{} :fn #(result/failure :test "boom") :label "A"}
                              {:id :b :deps #{:a} :fn #(result/success {:v 2}) :label "B"}])]
      (is (= :failed (:status (get state :a))))
      (is (= :skipped (:status (get state :b)))))))


(deftest test-execute-cascading-skip
  (testing "skip cascades through dependency chain"
    (let [state (dag/execute [{:id :a :deps #{} :fn #(result/failure :test "boom") :label "A"}
                              {:id :b :deps #{:a} :fn #(result/success {:v 2}) :label "B"}
                              {:id :c :deps #{:b} :fn #(result/success {:v 3}) :label "C"}])]
      (is (= :failed (:status (get state :a))))
      (is (= :skipped (:status (get state :b))))
      (is (= :skipped (:status (get state :c)))))))


(deftest test-execute-best-effort-dep-allows-dependents
  (testing "best-effort failure does not skip dependents"
    (let [state (dag/execute [{:id :a :deps #{} :fn #(result/failure :test "warn")
                               :label "A" :policy :best-effort}
                              {:id :b :deps #{:a} :fn #(result/success {:v 2}) :label "B"}])]
      (is (= :failed (:status (get state :a))))
      (is (= :success (:status (get state :b)))))))


(deftest test-execute-advisory-dep-allows-dependents
  (testing "advisory failure does not skip dependents"
    (let [state (dag/execute [{:id :a :deps #{} :fn #(result/failure :test "info")
                               :label "A" :policy :advisory}
                              {:id :b :deps #{:a} :fn #(result/success {:v 2}) :label "B"}])]
      (is (= :failed (:status (get state :a))))
      (is (= :success (:status (get state :b)))))))


(deftest test-execute-parallel-independence
  (testing "independent nodes execute in parallel"
    (let [order (atom [])
          state (dag/execute [{:id :a :deps #{}
                               :fn #(do (Thread/sleep 100)
                                        (swap! order conj :a)
                                        (result/success {:v 1}))
                               :label "A"}
                              {:id :b :deps #{}
                               :fn #(do (Thread/sleep 100)
                                        (swap! order conj :b)
                                        (result/success {:v 2}))
                               :label "B"}])]
      (is (= :success (:status (get state :a))))
      (is (= :success (:status (get state :b))))
      (is (= 2 (count @order))))))


(deftest test-execute-respects-dependencies
  (testing "dependent node runs after its dependency"
    (let [order (atom [])
          state (dag/execute [{:id :a :deps #{}
                               :fn #(do (swap! order conj :a)
                                        (result/success {:v 1}))
                               :label "A"}
                              {:id :b :deps #{:a}
                               :fn #(do (swap! order conj :b)
                                        (result/success {:v 2}))
                               :label "B"}])]
      (is (= :success (:status (get state :a))))
      (is (= :success (:status (get state :b))))
      (is (= [:a :b] @order)))))


(deftest test-execute-diamond
  (testing "diamond DAG executes correctly"
    (let [order (atom [])
          state (dag/execute [{:id :a :deps #{}
                               :fn #(do (swap! order conj :a) (result/success {:v 1}))
                               :label "A"}
                              {:id :b :deps #{:a}
                               :fn #(do (swap! order conj :b) (result/success {:v 2}))
                               :label "B"}
                              {:id :c :deps #{:a}
                               :fn #(do (swap! order conj :c) (result/success {:v 3}))
                               :label "C"}
                              {:id :d :deps #{:b :c}
                               :fn #(do (swap! order conj :d) (result/success {:v 4}))
                               :label "D"}])]
      (is (= :success (:status (get state :d))))
      (is (= :a (first @order)))
      (is (= :d (last @order))))))


(deftest test-execute-exception-handling
  (testing "exception in node fn is caught and reported as failure"
    (let [state (dag/execute [{:id :a :deps #{}
                               :fn #(throw (Exception. "kaboom"))
                               :label "A"}])]
      (is (= :failed (:status (get state :a)))))))


(deftest test-execute-records-elapsed-ms
  (testing "elapsed time is recorded"
    (let [state (dag/execute [{:id :a :deps #{}
                               :fn #(do (Thread/sleep 50) (result/success {:v 1}))
                               :label "A"}])]
      (is (pos? (:elapsed-ms (get state :a)))))))


(deftest test-execute-partial-failure-isolation
  (testing "failure in one branch does not affect independent branch"
    (let [state (dag/execute [{:id :root :deps #{} :fn #(result/success {:v 0}) :label "Root"}
                              {:id :fail-branch :deps #{:root}
                               :fn #(result/failure :test "fail") :label "Fail"}
                              {:id :ok-branch :deps #{:root}
                               :fn #(result/success {:v 1}) :label "OK"}
                              {:id :after-fail :deps #{:fail-branch}
                               :fn #(result/success {:v 2}) :label "After Fail"}
                              {:id :after-ok :deps #{:ok-branch}
                               :fn #(result/success {:v 3}) :label "After OK"}])]
      (is (= :success (:status (get state :root))))
      (is (= :failed (:status (get state :fail-branch))))
      (is (= :success (:status (get state :ok-branch))))
      (is (= :skipped (:status (get state :after-fail))))
      (is (= :success (:status (get state :after-ok)))))))


;; --- Summary tests ---

(deftest test-summarize
  (testing "summarize categorizes correctly"
    (let [state {:a {:status :success :policy :required}
                 :b {:status :failed :policy :required}
                 :c {:status :skipped :policy :required}
                 :d {:status :failed :policy :best-effort}
                 :e {:status :failed :policy :advisory}}
          summary (dag/summarize state)]
      (is (= 1 (count (:ok summary))))
      (is (= 1 (count (:failed summary))))
      (is (= 1 (count (:skipped summary))))
      (is (= 2 (count (:warnings summary)))))))
