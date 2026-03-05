(ns lib.commands.forge
  "Forge subcommand dispatcher — declarative local Kind cluster manager"
  (:require
    [lib.forge.claude-info :as claude-info]
    [lib.forge.look :as look]
    [lib.forge.orchestrator :as orchestrator]
    [lib.forge.status :as status]
    [lib.result :as result]))


(defn forge-help
  "Return help text for forge subcommands."
  []
  (str "Forge — Declarative local Kind cluster manager\n\n"
       "Usage: crucible forge <subcommand>\n\n"
       "Subcommands:\n"
       "  up           Converge to desired state (idempotent)\n"
       "  down         Delete clusters; preserve mirrors and volumes\n"
       "  status       Show current state of all resources\n"
       "  look         Show Kubernetes resource dashboard (pods, deployments, services, events)\n"
       "  nuke         Delete everything: mirrors, volumes, network\n"
       "  claude-info  Print paths, DNS conventions, and cluster info (useful for AI assistants)\n"
       "  help         Show this help\n\n"
       "Configuration:\n"
       "  Reads forge.yaml in the current directory\n\n"
       "Examples:\n"
       "  crucible forge up\n"
       "  crucible forge status\n"
       "  crucible forge look\n"
       "  crucible forge look --all\n"
       "  crucible forge nuke\n"
       "  crucible forge claude-info\n"))


(defn dispatch-forge-command
  "Dispatch forge subcommands to appropriate handlers.
  Returns result or structured error."
  [subcommand args]
  (if (result/help-requested? args)
    {:success true
     :result :help-displayed
     :side-effect (println (forge-help))}
    (case subcommand
      ("help" "-h" "--help" nil)
      {:success true
       :result :help-displayed
       :side-effect (println (forge-help))}

      "status"
      (try
        (status/status-command)
        (catch Exception e
          {:error :command-failed
           :message (str "Status command failed: " (.getMessage e))
           :context {:command "forge status"}}))

      "look"
      (try
        (look/look-command (boolean (some #{"--all"} args)))
        (catch Exception e
          {:error :command-failed
           :message (str "Look command failed: " (.getMessage e))
           :context {:command "forge look"}}))

      "up"
      (try
        (let [res (orchestrator/up)]
          (if (result/failure? res)
            {:error :command-failed
             :message (get-in res [:error :message] "forge up failed")
             :context {:command "forge up"}}
            res))
        (catch Exception e
          {:error :command-failed
           :message (str "Up command failed: " (.getMessage e))
           :context {:command "forge up"}}))

      "down"
      (try
        (let [res (orchestrator/down)]
          (if (result/failure? res)
            {:error :command-failed
             :message (get-in res [:error :message] "forge down failed")
             :context {:command "forge down"}}
            res))
        (catch Exception e
          {:error :command-failed
           :message (str "Down command failed: " (.getMessage e))
           :context {:command "forge down"}}))

      "nuke"
      (try
        (let [res (orchestrator/nuke)]
          (if (result/failure? res)
            {:error :command-failed
             :message (get-in res [:error :message] "forge nuke failed")
             :context {:command "forge nuke"}}
            res))
        (catch Exception e
          {:error :command-failed
           :message (str "Nuke command failed: " (.getMessage e))
           :context {:command "forge nuke"}}))

      "claude-info"
      (try
        (claude-info/claude-info-command)
        (catch Exception e
          {:error :command-failed
           :message (str "Claude-info command failed: " (.getMessage e))
           :context {:command "forge claude-info"}}))

      ;; Unknown subcommand
      {:error :unknown-subcommand
       :message (str "Unknown forge subcommand: " subcommand)
       :context {:available-subcommands ["up" "down" "status" "look" "nuke" "claude-info" "help"]
                 :action :show-help}})))


(defn forge-command
  "Main entry point for forge command group."
  [args]
  (let [subcommand (first args)
        remaining-args (rest args)
        result (dispatch-forge-command subcommand remaining-args)]
    (when (= :show-help (get-in result [:context :action]))
      (println (forge-help)))
    result))
