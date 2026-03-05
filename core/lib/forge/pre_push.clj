(ns lib.forge.pre-push
  "Pre-push locally cached Docker images into Zot mirrors."
  (:require
    [lib.forge.config :as forge-config]
    [lib.forge.shell :as shell]
    [lib.result :as result]))


(defn- push-one
  "Attempt to tag and push a single cached image into the appropriate mirror.
  Skips if the target tag already exists locally (already pushed in a prior run).
  Returns a map with :image and :status (:skipped/:ok/:error)."
  [image mirrors-cfg]
  (let [inspect-res (shell/docker-image-inspect image)]
    (if (result/failure? inspect-res)
      (do
        (println (str "  [skip] " image " — not in local cache"))
        {:image image :status :skipped})
      (let [{:keys [registry path tag]} (forge-config/parse-image-ref image)
            mirror (forge-config/find-mirror-for-registry mirrors-cfg registry)]
        (if-not mirror
          (do
            (println (str "  [skip] " image " — no mirror configured for " registry))
            {:image image :status :skipped})
          (let [target (str "localhost:" (:host_port mirror) "/" path ":" tag)]
            (if (result/success? (shell/docker-image-inspect target))
              (do
                (println (str "  [skip] " image " — already tagged as " target))
                {:image image :status :skipped})
              (let [tag-res (shell/docker-tag image target)]
                (if (result/failure? tag-res)
                  (do
                    (println (str "  [warn] " image " — tag failed: "
                                  (get-in tag-res [:error :message])))
                    {:image image :status :error})
                  (let [push-res (shell/docker-push target)]
                    (if (result/failure? push-res)
                      (do
                        (println (str "  [warn] " image " — push failed: "
                                      (get-in push-res [:error :message])))
                        {:image image :status :error})
                      (do
                        (println (str "  [ok]   " image " → " target))
                        {:image image :status :ok}))))))))))))


(defn pre-push-images
  "For each image in `images`, if it exists in the local Docker cache,
  tag and push it into the matching Zot mirror. Best-effort — always returns
  result/success so that forge up continues regardless."
  [images mirrors-cfg]
  (if (empty? images)
    (do
      (println "  (no pre_push images configured)")
      (result/success {:action :pre-push-ok :results []}))
    (let [results (mapv #(push-one % mirrors-cfg) images)]
      (result/success {:action :pre-push-ok :results results}))))
