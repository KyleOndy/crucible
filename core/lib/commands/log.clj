(ns lib.commands.log
  "Log command dispatcher and subcommand routing"
  (:require [lib.commands.pipe :as pipe]
            [lib.daily-log :as daily-log]))

(defn log-help
  "Display help text for log subcommands"
  []
  (str "Crucible Log Commands\n\n"
         "Usage: crucible log [subcommand] [options]\n\n"
       "Subcommands:\n" "  open [date]       Open daily log (default: today)\n"
       "  start-day         Start day with enhanced context\n"
         "  pipe [command]    Pipe stdin to daily log\n"
       "  help              Show this help\n\n" "Date Format (for 'open'):\n"
       "  today, yesterday, -1, -2, etc.\n"
         "  If no date provided, opens today's log\n\n"
       "Default Behavior:\n"
         "  'crucible log' with no subcommand opens today's log\n\n"
       "Examples:\n" "  crucible log                  # Open today's log\n"
       "  crucible log open             # Same as above\n"
         "  crucible log open -1          # Open yesterday's log\n"
       "  crucible log start-day        # Enhanced start-of-day log\n"
         "  echo 'note' | crucible log pipe\n"))

(defn dispatch-log-command
  "Dispatch log subcommands to appropriate handlers.
   Returns result or structured error."
  [subcommand args]
  (case subcommand
    ("help" "-h" "--help") {:success true,
                            :result :help-displayed,
                            :side-effect (println (log-help))}
    ;; Default behavior: no subcommand or explicit "open"
    (nil "open") (let [date-arg (first args)
                       result (cond
                                ;; No date arg - open today
                                (nil? date-arg) (daily-log/open-daily-log)
                                ;; Date arg provided - open relative date
                                :else (daily-log/open-log-for-relative-date
                                        date-arg))]
                   (if (:error result) result {:success true, :result result}))
    "start-day" (try {:success true, :result (daily-log/start-day-command)}
                     (catch Exception e
                       {:error :command-failed,
                        :message (str "Start day command failed: "
                                      (.getMessage e)),
                        :context {:command "log start-day"}}))
    "pipe" (try {:success true, :result (apply pipe/pipe-command args)}
                (catch Exception e
                  {:error :command-failed,
                   :message (str "Pipe command failed: " (.getMessage e)),
                   :context {:command "log pipe", :args args}}))
    ;; Unknown subcommand
    {:error :unknown-subcommand,
     :message (str "Unknown log subcommand: " subcommand),
     :context {:available-subcommands ["open" "start-day" "pipe" "help"],
               :action :show-help}}))

(defn log-command
  "Main entry point for log command group"
  [args]
  (let [subcommand (first args)
        remaining-args (rest args)
        result (dispatch-log-command subcommand remaining-args)]
    ;; Handle errors by showing help
    (when (= :show-help (get-in result [:context :action]))
      (println (log-help)))
    result))
