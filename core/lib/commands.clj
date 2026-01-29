(ns lib.commands
  "Individual command implementations for Crucible CLI"
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]
            [lib.ai :as ai]
            [lib.commands.doctor :as doctor]
            [lib.commands.logging :as logging]
            [lib.commands.pipe :as pipe]
            [lib.config :as config]
            [lib.daily-log :as daily-log]
            [lib.process-detection :as process-detection])
  (:import (java.time LocalDateTime)
           (java.time.format DateTimeFormatter)))

(defn log-command
  [subcommand & args]
  (case subcommand
    "daily" (if (seq args)
              (daily-log/open-log-for-relative-date (first args))
              (daily-log/open-daily-log))
    (println (str "Unknown log subcommand: " subcommand))))

;; Re-exported from logging namespace
(def process-stdin-input logging/process-stdin-input)

;; Re-exported from logging namespace
(def detect-command-info logging/detect-command-info)

;; Re-exported from logging namespace
(def format-log-entry logging/format-log-entry)

;; Re-exported from logging namespace
(def insert-log-content logging/insert-log-content)

;; =============================================================================
;; Pipe Command Components
;; =============================================================================

;; =============================================================================
;; Pipe Command Components (Re-exported from logging namespace)
;; =============================================================================

;; Re-exported from logging namespace
(def process-pipe-input logging/process-pipe-input)

;; Re-export from pipe namespace for backward compatibility
(def pipe-command pipe/pipe-command)

(defn inspect-ticket-command
  "Check configuration file status and return status information.
   Returns a vector of maps with :level :category :message keys."
  [config-status]
  (when-not (map? config-status)
    (throw (ex-info "Config status must be a map"
                    {:type :invalid-input, :value config-status})))
  (let [{:keys [project-config xdg-config]} config-status
        make-status
          (fn [config config-type]
            (->
              {:category "Config"}
              (cond->
                (not (:exists config))
                  (assoc :level
                    :info :message
                    (str config-type " config " (:path config) " (not found)"))
                (not (:readable config)) (assoc :level
                                           :error :message
                                           (str config-type
                                                " config "
                                                (:path config)
                                                " (not readable)"))
                :else
                  (assoc :level
                    :ok :message
                    (str config-type " config " (:path config) " (loaded)")))))]
    [(make-status project-config "Project") (make-status xdg-config "User")]))

(defn- check-environment-variables
  "Check environment variables and return status information.
   Returns a vector of maps with :level :category :message keys."
  [env-status]
  (when-not (map? env-status)
    (throw (ex-info "Environment status must be a map"
                    {:type :invalid-input, :value env-status})))
  (let [env-vars ["CRUCIBLE_WORKSPACE_DIR" "EDITOR"]
        set-count (->> env-vars
                       (filter #(:set (get env-status %)))
                       count)
        total-count (count env-vars)]
    [{:level (if (= set-count total-count) :ok :warning),
      :category "Config",
      :message
        (str "Environment variables " set-count "/" total-count " set")}]))

(defn- check-password-manager
  "Check if password manager is available.
   Returns a vector of maps with :level :category :message keys."
  []
  (let [pass-available (try (let [result (process/shell {:out :string,
                                                         :err :string}
                                                        "which"
                                                        "pass")]
                              (= 0 (:exit result)))
                            (catch Exception _ false))]
    [{:level (if pass-available :ok :warning),
      :category "Config",
      :message (if pass-available
                 "Password manager pass available"
                 "Password manager pass not found")}]))

(defn- check-workspace-directories
  "Check workspace directories and return status information.
   Returns a vector of maps with :level :category :message keys."
  [workspace-config workspace-check]
  (when-not (map? workspace-config)
    (throw (ex-info "Workspace config must be a map"
                    {:type :invalid-input, :value workspace-config})))
  (when-not (map? workspace-check)
    (throw (ex-info "Workspace check must be a map"
                    {:type :invalid-input, :value workspace-check})))
  (let [base-statuses
          (->> [[:root-dir "Root"] [:logs-dir "Logs"] [:tickets-dir "Tickets"]
                [:docs-dir "Docs"]]
               (mapv (fn [[dir-key label]]
                       {:level :ok,
                        :category "Workspace",
                        :message
                          (str label " " (get workspace-config dir-key))})))
        missing-statuses (->> (:missing-list workspace-check)
                              (mapv (fn [missing]
                                      {:level :warning,
                                       :category "Workspace",
                                       :message (str (:description missing)
                                                     " "
                                                     (:path missing)
                                                     " (missing)")})))]
    (concat base-statuses missing-statuses)))

(defn- check-ai-configuration
  "Check AI configuration and connectivity.
   Returns a vector of maps with :level :category :message keys."
  [ai-config]
  (if (:enabled ai-config)
    (if (and (:gateway-url ai-config) (:api-key ai-config))
      (let [start-time (System/currentTimeMillis)
            test-result (ai/call-ai-model "What is a crucible?" ai-config)
            duration (- (System/currentTimeMillis) start-time)
            model (:model ai-config "unknown")]
        (if (:success test-result)
          [{:level :ok,
            :category "AI",
            :message
              (str "Authentication successful (" model ", " duration "ms)")}]
          (case (:error test-result)
            :unauthorized [{:level :error,
                            :category "AI",
                            :message "Authentication failed - check API key"}]
            :timeout
              [{:level :error, :category "AI", :message "Gateway timeout"}]
            :rate-limited [{:level :warning,
                            :category "AI",
                            :message "Rate limited but accessible"}]
            [{:level :error,
              :category "AI",
              :message (:message test-result)}])))
      [{:level :warning,
        :category "AI",
        :message "Enabled but missing gateway-url or api-key"}])
    [{:level :info, :category "AI", :message "Disabled in configuration"}]))

(defn- check-editor-configuration
  "Check editor configuration and availability.
   Returns a vector of maps with :level :category :message keys."
  [config]
  (if-let [editor (or (:editor config) (System/getenv "EDITOR"))]
    (let [editor-path
            (try (let [result (process/shell {:out :string, :err :string}
                                             "which"
                                             editor)]
                   (if (= 0 (:exit result)) (str/trim (:out result)) nil))
                 (catch Exception _ nil))]
      (if editor-path
        [{:level :ok,
          :category "Editor",
          :message (str editor " (" editor-path ")")}]
        [{:level :error,
          :category "Editor",
          :message (str editor " (not found in PATH)")}]))
    [{:level :warning,
      :category "Editor",
      :message "No editor configured (set EDITOR or :editor in config)"}]))

;; Re-export from doctor namespace for backward compatibility
(def doctor-command doctor/doctor-command)
