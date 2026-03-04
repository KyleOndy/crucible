(ns lib.forge.ingress
  "Wait for ingress-nginx to become healthy via ArgoCD Application status"
  (:require
    [cheshire.core :as json]
    [lib.forge.shell :as shell]
    [lib.result :as result]))


(defn ingress-installed?
  "Return true if the ingress-nginx ArgoCD Application reports Healthy status."
  [kubeconfig]
  (let [res (shell/kubectl-get-json "application/ingress-nginx" "argocd" kubeconfig)]
    (and (result/success? res)
         (= "Healthy"
            (get-in (json/parse-string (:stdout (:result res)) true)
                    [:status :health :status])))))


(defn wait-for-ingress
  "Poll ingress-installed? every 5s, up to ~3 minutes.
  Prints a dot per poll attempt.
  Returns result/success or result/failure on timeout."
  [kubeconfig]
  (print "  Waiting for ingress-nginx")
  (flush)
  (loop [remaining 36]
    (cond
      (ingress-installed? kubeconfig)
      (do
        (println " ready")
        (result/success {:action :ingress-ready}))

      (zero? remaining)
      (do
        (println " timed out")
        (result/failure :timeout "ingress-nginx did not become healthy within 3 minutes" {}))

      :else
      (do
        (print ".")
        (flush)
        (Thread/sleep 5000)
        (recur (dec remaining))))))
