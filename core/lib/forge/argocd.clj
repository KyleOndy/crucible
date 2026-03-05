(ns lib.forge.argocd
  "ArgoCD installation and status via kubectl"
  (:require
    [lib.forge.shell :as shell]
    [lib.result :as result]))


(def ^:private argocd-namespace "argocd")
(def ^:private bootstrap-kustomize-dir "manifests/mgmt/argocd")
(def ^:private app-of-apps-manifest "manifests/mgmt/argocd/applicationset.yaml")
(def ^:private git-server-manifest "manifests/bootstrap/git-server.yaml")
(def ^:private git-image-name "forge-git")
(def ^:private git-dockerfile-dir "docker/gitserver")
(def ^:private dockerio-mirror-name "dockerio")


(defn ensure-argocd-namespace
  "Create the argocd namespace if it does not already exist. Returns result."
  [kubeconfig]
  (shell/kubectl-create-namespace argocd-namespace kubeconfig))


(defn argocd-installed?
  "Return true if the argocd-server deployment exists in the argocd namespace."
  [kubeconfig]
  (let [res (shell/run-cmd "kubectl" "get" "deployment/argocd-server"
                           "-n" argocd-namespace "--kubeconfig" kubeconfig)]
    (result/success? res)))


(defn ensure-argocd
  "Bootstrap ArgoCD via kubectl apply of the local install manifest.
  ArgoCD then manages itself via manifests/mgmt/argocd/.
  Returns result."
  [_argocd-cfg kubeconfig]
  (println (str "  Creating namespace: " argocd-namespace))
  (let [ns-res (ensure-argocd-namespace kubeconfig)]
    (if (result/failure? ns-res)
      ns-res
      (do
        (println (str "  Applying kustomization from " bootstrap-kustomize-dir))
        (let [apply-res (shell/kubectl-apply-kustomize bootstrap-kustomize-dir argocd-namespace kubeconfig)]
          (if (result/failure? apply-res)
            (do
              (println (str "  ERROR: " (get-in apply-res [:error :message])))
              (println (str "  STDERR: " (get-in apply-res [:error :context :stderr])))
              apply-res)
            (do
              (println "  Waiting for argocd-server to become available (300s)")
              (shell/kubectl-wait "deployment/argocd-server" "available"
                                  argocd-namespace 300 kubeconfig))))))))


(defn- find-dockerio-port
  "Return the host_port for the dockerio mirror, or nil if not configured."
  [mirrors-cfg]
  (->> mirrors-cfg
       (filter #(= dockerio-mirror-name (:name %)))
       first
       :host_port))


(defn ensure-git-server
  "Build git-server image, push to dockerio mirror, and apply Deployment + Service.
  Creates the argocd namespace if needed so this can run concurrently with ensure-argocd.
  Returns result."
  [_mgmt-name kubeconfig mirrors-cfg]
  (let [ns-res (ensure-argocd-namespace kubeconfig)]
    (if (result/failure? ns-res)
      ns-res
      (do
        (println "  Building git-server image")
        (let [build-res (shell/docker-build git-image-name git-dockerfile-dir)]
          (if (result/failure? build-res)
            build-res
            (let [host-port (find-dockerio-port mirrors-cfg)
                  mirror-ref (str "localhost:" host-port "/forge/forge-git:latest")]
              (println "  Tagging image for mirror")
              (let [tag-res (shell/docker-tag (str git-image-name ":latest") mirror-ref)]
                (if (result/failure? tag-res)
                  tag-res
                  (do
                    (println "  Pushing image to dockerio mirror")
                    (let [push-res (shell/docker-push mirror-ref)]
                      (if (result/failure? push-res)
                        push-res
                        (do
                          (println "  Applying git-server manifest")
                          (shell/kubectl-apply git-server-manifest kubeconfig))))))))))))))


(defn ensure-app-of-apps
  "Apply the ApplicationSet after ArgoCD CRDs and repo-server are ready. Returns result."
  [kubeconfig]
  (println "  Waiting for argocd-repo-server to become available")
  (let [wait-res (shell/kubectl-wait "deployment/argocd-repo-server" "available"
                                     argocd-namespace 300 kubeconfig)]
    (if (result/failure? wait-res)
      wait-res
      (do
        (println "  Applying ApplicationSet")
        (shell/kubectl-apply app-of-apps-manifest kubeconfig)))))
