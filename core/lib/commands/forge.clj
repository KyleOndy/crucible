(ns lib.commands.forge
  "Forge subcommand dispatcher — declarative local Kind cluster manager"
  (:require
    [lib.forge.claude-info :as claude-info]
    [lib.forge.look :as look]
    [lib.forge.orchestrator :as orchestrator]
    [lib.forge.ralph :as ralph]
    [lib.forge.status :as status]
    [lib.result :as result]))


(defn forge-help
  "Return help text for forge subcommands."
  []
  (str "Forge — Declarative local Kind cluster manager\n\n"
       "Usage: crucible forge [--config <path>] <subcommand>\n\n"
       "Subcommands:\n"
       "  up           Converge to desired state (idempotent)\n"
       "  down         Delete clusters; preserve mirrors and volumes\n"
       "  status       Show current state of all resources\n"
       "  look         Show Kubernetes resource dashboard (pods, deployments, services, events)\n"
       "  nuke         Delete everything: mirrors, volumes, network\n"
       "  ralph        RALPH loop — run Claude Code iteratively against checks\n"
       "  claude-info  Print paths, DNS conventions, and cluster info (useful for AI assistants)\n"
       "  help         Show this help\n\n"
       "Config flags:\n"
       "  --config <path>   Explicit path to forge.yaml\n\n"
       "Config environment variables:\n"
       "  FORGE_CONFIG      Explicit path to forge.yaml (overrides CWD lookup)\n\n"
       "Config precedence (first match wins):\n"
       "  1. --config <path> flag\n"
       "  2. FORGE_CONFIG env var\n"
       "  3. forge.yaml in CRUCIBLE_USER_DIR (directory c was invoked from)\n"
       "  4. forge.yaml in current directory (repo default)\n\n"
       "Examples:\n"
       "  crucible forge up\n"
       "  crucible forge status\n"
       "  crucible forge look\n"
       "  crucible forge look --all\n"
       "  crucible forge nuke\n"
       "  crucible forge claude-info\n"
       "  crucible forge --config ~/work/tickets/CLIN-742/forge.yaml up\n"
       "  FORGE_CONFIG=~/work/tickets/CLIN-742/forge.yaml crucible forge up\n"
       "  cd ~/work/tickets/CLIN-742 && c forge up  # auto-picks up forge.yaml in CWD\n"))


(defn- extract-config-flag
  "Extract --config <path> from args. Returns [config-path remaining-args]."
  [args]
  (loop [remaining args
         config-path nil
         result []]
    (cond
      (empty? remaining)
      [config-path result]

      (= "--config" (first remaining))
      (if (second remaining)
        (recur (drop 2 remaining) (second remaining) result)
        [config-path result])

      :else
      (recur (rest remaining) config-path (conj result (first remaining))))))


(defn dispatch-forge-command
  "Dispatch forge subcommands to appropriate handlers.
  Returns result or structured error."
  [subcommand args config-path]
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
        (status/status-command config-path)
        (catch Exception e
          {:error :command-failed
           :message (str "Status command failed: " (.getMessage e))
           :context {:command "forge status"}}))

      "look"
      (try
        (look/look-command (boolean (some #{"--all"} args)) config-path)
        (catch Exception e
          {:error :command-failed
           :message (str "Look command failed: " (.getMessage e))
           :context {:command "forge look"}}))

      "up"
      (try
        (let [res (orchestrator/up config-path)]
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
        (let [res (orchestrator/down config-path)]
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
        (let [res (orchestrator/nuke config-path)]
          (if (result/failure? res)
            {:error :command-failed
             :message (get-in res [:error :message] "forge nuke failed")
             :context {:command "forge nuke"}}
            res))
        (catch Exception e
          {:error :command-failed
           :message (str "Nuke command failed: " (.getMessage e))
           :context {:command "forge nuke"}}))

      "ralph"
      (try
        (ralph/ralph-command args config-path)
        (catch Exception e
          {:error :command-failed
           :message (str "Ralph command failed: " (.getMessage e))
           :context {:command "forge ralph"}}))

      "claude-info"
      (try
        (claude-info/claude-info-command config-path)
        (catch Exception e
          {:error :command-failed
           :message (str "Claude-info command failed: " (.getMessage e))
           :context {:command "forge claude-info"}}))

      ;; Unknown subcommand
      {:error :unknown-subcommand
       :message (str "Unknown forge subcommand: " subcommand)
       :context {:available-subcommands ["up" "down" "status" "look" "nuke" "ralph" "claude-info" "help"]
                 :action :show-help}})))


(defn forge-command
  "Main entry point for forge command group."
  [args]
  (let [[config-path filtered-args] (extract-config-flag args)
        subcommand (first filtered-args)
        remaining-args (rest filtered-args)
        result (dispatch-forge-command subcommand remaining-args config-path)]
    (when (= :show-help (get-in result [:context :action]))
      (println (forge-help)))
    result))
