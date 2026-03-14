(ns lib.forge.reconcile-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [lib.forge.discovery :as discovery]
    [lib.forge.reconcile :as reconcile]))


(def sample-cfg
  {:management {:name "forge-mgmt" :nodes [{:role "control-plane"}]}
   :clusters [{:name "forge-1" :nodes [{:role "control-plane"} {:role "worker"}]}]
   :mirrors [{:name "dockerio" :registry "docker.io"}]
   :kubeconfig_dir "/tmp/test-kube"})


(deftest test-compute-drift-no-drift
  (testing "no drift when actual matches desired"
    (with-redefs [discovery/discover-clusters
                  (fn [] ["forge-mgmt" "forge-1"])
                  discovery/discover-mirror-containers
                  (fn [] ["forge-mirror-dockerio"])
                  discovery/discover-cluster-node-count
                  (fn [name]
                    (case name
                      "forge-mgmt" 1
                      "forge-1" 2
                      nil))]
      (let [drift (reconcile/compute-drift sample-cfg)]
        (is (empty? (:orphaned-clusters drift)))
        (is (empty? (:orphaned-mirrors drift)))
        (is (empty? (:stale-clusters drift)))))))


(deftest test-compute-drift-orphaned-cluster
  (testing "detects orphaned cluster"
    (with-redefs [discovery/discover-clusters
                  (fn [] ["forge-mgmt" "forge-1" "forge-2"])
                  discovery/discover-mirror-containers
                  (fn [] ["forge-mirror-dockerio"])
                  discovery/discover-cluster-node-count
                  (fn [name]
                    (case name
                      "forge-mgmt" 1
                      "forge-1" 2
                      nil))]
      (let [drift (reconcile/compute-drift sample-cfg)]
        (is (= ["forge-2"] (:orphaned-clusters drift)))))))


(deftest test-compute-drift-orphaned-mirror
  (testing "detects orphaned mirror"
    (with-redefs [discovery/discover-clusters
                  (fn [] ["forge-mgmt" "forge-1"])
                  discovery/discover-mirror-containers
                  (fn [] ["forge-mirror-dockerio" "forge-mirror-ecr"])
                  discovery/discover-cluster-node-count
                  (fn [_] nil)]
      (let [drift (reconcile/compute-drift sample-cfg)]
        (is (= ["forge-mirror-ecr"] (:orphaned-mirrors drift)))))))


(deftest test-compute-drift-stale-cluster
  (testing "detects stale cluster with wrong node count"
    (with-redefs [discovery/discover-clusters
                  (fn [] ["forge-mgmt" "forge-1"])
                  discovery/discover-mirror-containers
                  (fn [] ["forge-mirror-dockerio"])
                  discovery/discover-cluster-node-count
                  (fn [name]
                    (case name
                      "forge-mgmt" 1
                      "forge-1" 1
                      nil))]
      (let [drift (reconcile/compute-drift sample-cfg)]
        (is (= 1 (count (:stale-clusters drift))))
        (is (= "forge-1" (:name (first (:stale-clusters drift)))))
        (is (= 2 (:desired-nodes (first (:stale-clusters drift)))))
        (is (= 1 (:actual-nodes (first (:stale-clusters drift)))))))))


(deftest test-compute-drift-cluster-not-yet-created
  (testing "non-existent cluster (nil node count) is not flagged as stale"
    (with-redefs [discovery/discover-clusters
                  (fn [] [])
                  discovery/discover-mirror-containers
                  (fn [] [])
                  discovery/discover-cluster-node-count
                  (fn [_] nil)]
      (let [drift (reconcile/compute-drift sample-cfg)]
        (is (empty? (:stale-clusters drift)))))))


(deftest test-compute-drift-multiple-orphans
  (testing "detects multiple orphans of different types"
    (with-redefs [discovery/discover-clusters
                  (fn [] ["forge-mgmt" "forge-1" "forge-old" "forge-test"])
                  discovery/discover-mirror-containers
                  (fn [] ["forge-mirror-dockerio" "forge-mirror-old"])
                  discovery/discover-cluster-node-count
                  (fn [name]
                    (case name
                      "forge-mgmt" 1
                      "forge-1" 2
                      nil))]
      (let [drift (reconcile/compute-drift sample-cfg)]
        (is (= 2 (count (:orphaned-clusters drift))))
        (is (= 1 (count (:orphaned-mirrors drift))))))))
