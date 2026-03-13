(ns lib.forge.ralph-test
  "Functional tests for the RALPH loop mechanics.
  Stubs invoke-claude and run-checks to test iteration logic in isolation."
  (:require
    [babashka.fs :as fs]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [lib.forge.ralph :as ralph]
    [lib.result :as result]))


;; --- Test fixtures ---

(def ^:dynamic *scratch-dir* nil)


(defn with-temp-dir
  [f]
  (let [dir (fs/create-temp-dir)]
    (binding [*scratch-dir* (str dir)]
      (try
        (f)
        (finally
          (fs/delete-tree dir))))))


(use-fixtures :each with-temp-dir)


;; --- Helpers ---

(defn scratchpad-path
  []
  (str *scratch-dir* "/RALPH_SCRATCHPAD.md"))


(defn base-opts
  []
  {:task "Test task"
   :checks ["echo ok"]
   :scratchpad (scratchpad-path)
   :kubeconfig "/dev/null"
   :cluster-name "test-cluster"
   :max-iterations 5
   :timeout 30
   :sandbox false})


;; --- Tests ---

(deftest test-all-checks-pass-on-first-iteration
  (testing "Loop returns success with :iterations 1 when checks pass immediately"
    (with-redefs [ralph/invoke-claude (fn [_prompt _opts] {:exit 0})
                  ralph/run-checks (fn [_checks _kubeconfig] {:passed true :results []})]
      (let [result (#'ralph/run-loop (base-opts))]
        (is (result/success? result))
        (is (= 1 (get-in result [:result :iterations])))
        (is (true? (get-in result [:result :passed])))))))


(deftest test-checks-fail-then-pass
  (testing "Loop iterates until checks pass, returning correct iteration count"
    (let [call-count (atom 0)]
      (with-redefs [ralph/invoke-claude (fn [_prompt _opts] {:exit 0})
                    ralph/run-checks (fn [_checks _kubeconfig]
                                       (let [n (swap! call-count inc)]
                                         (if (< n 3)
                                           {:passed false
                                            :results [{:cmd "echo ok" :exit 1 :output "fail"}]}
                                           {:passed true
                                            :results [{:cmd "echo ok" :exit 0 :output "ok"}]})))]
        (let [result (#'ralph/run-loop (base-opts))]
          (is (result/success? result))
          (is (= 3 (get-in result [:result :iterations])))
          (is (= 3 @call-count)))))))


(deftest test-max-iterations-reached
  (testing "Loop returns failure after max-iterations when checks always fail"
    (with-redefs [ralph/invoke-claude (fn [_prompt _opts] {:exit 0})
                  ralph/run-checks (fn [_checks _kubeconfig]
                                     {:passed false
                                      :results [{:cmd "false" :exit 1 :output ""}]})]
      (let [opts (assoc (base-opts) :max-iterations 3)
            result (#'ralph/run-loop opts)]
        (is (result/failure? result))
        (is (= :max-iterations (get-in result [:error :type])))
        (is (= 3 (get-in result [:error :context :iterations])))))))


(deftest test-scratchpad-is-written
  (testing "Loop writes scratchpad file with task and check entries"
    (with-redefs [ralph/invoke-claude (fn [_prompt _opts] {:exit 0})
                  ralph/run-checks (fn [_checks _kubeconfig] {:passed true :results []})]
      (#'ralph/run-loop (base-opts))
      (let [contents (slurp (scratchpad-path))]
        (is (.contains contents "Test task"))
        (is (.contains contents "Iteration 1"))))))
