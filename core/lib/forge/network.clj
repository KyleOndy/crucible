(ns lib.forge.network
  "Docker bridge network lifecycle for forge"
  (:require
    [lib.forge.shell :as shell]
    [lib.result :as result]))


(defn network-exists?
  "Return true if the named Docker network already exists."
  [name]
  (result/success? (shell/docker-network-inspect name)))


(defn ensure-network
  "Create the Docker bridge network if it does not already exist.
  When subnet is provided, passes --subnet to docker network create.
  Idempotent — safe to call when the network already exists.
  Returns result/success or result/failure."
  ([name] (ensure-network name nil))
  ([name subnet]
   (if (network-exists? name)
     (do
       (println (str "Network " name " already exists, skipping"))
       (result/success {:action :already-exists :name name}))
     (let [res (if subnet
                 (shell/docker-network-create-with-subnet name subnet)
                 (shell/docker-network-create name))]
       (if (result/success? res)
         (do
           (println (str "Created network " name))
           (result/success {:action :created :name name}))
         (do
           (println (str "Failed to create network " name ": "
                         (get-in res [:error :message])))
           res))))))


(defn delete-network
  "Delete the Docker bridge network.
  Returns result/success or result/failure."
  [name]
  (if-not (network-exists? name)
    (do
      (println (str "Network " name " does not exist, skipping"))
      (result/success {:action :already-absent :name name}))
    (let [res (shell/docker-network-rm name)]
      (if (result/success? res)
        (do
          (println (str "Deleted network " name))
          (result/success {:action :deleted :name name}))
        (do
          (println (str "Failed to delete network " name ": "
                        (get-in res [:error :message])))
          res)))))
