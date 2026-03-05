(ns lib.commands.completion
  "Shell completion generator for Crucible CLI"
  (:require
    [clojure.string :as str]
    [lib.result :as result]))


(def command-spec
  "Command structure specification for completion generation"
  {:commands
   [{:name "help"
     :description "Show help"}
    {:name "doctor"
     :description "System health check"}
    {:name "config"
     :description "Configuration commands"
     :subcommands [{:name "init-prompt"
                    :description "Initialize AI prompt templates"}
                   {:name "help"
                    :description "Show config help"}]}
    {:name "jira"
     :description "Jira operations"
     :subcommands [{:name "create"
                    :description "Create a new Jira story"
                    :flags [{:short "-e" :long "--editor"
                             :description "Open editor"}
                            {:short "-f" :long "--file"
                             :description "Create from file" :has-value true}
                            {:short "-d" :long "--desc"
                             :description "Provide description" :has-value true}
                            {:long "--dry-run"
                             :description "Preview only"}
                            {:long "--iterate"
                             :description "Iterative AI enhancement loop"}
                            {:long "--ai"
                             :description "Enable AI enhancement"}
                            {:long "--no-ai"
                             :description "Disable AI"}
                            {:long "--ai-only"
                             :description "AI-only mode"}
                            {:long "--no-review"
                             :description "Skip AI review editor"}
                            {:long "--list-drafts"
                             :description "Show saved drafts"}
                            {:long "--recover"
                             :description "Recover a draft" :has-value true}
                            {:long "--clean-drafts"
                             :description "Clean old drafts"}]}
                   {:name "inspect"
                    :description "View detailed ticket fields"}
                   {:name "take"
                    :description "Assign ticket to self and add to sprint"}
                   {:name "help"
                    :description "Show jira help"}]}
    {:name "log"
     :description "Daily logging"
     :subcommands [{:name "open"
                    :description "Open daily log (default: today)"}
                   {:name "start-day"
                    :description "Start day with enhanced context"}
                   {:name "pipe"
                    :description "Pipe stdin to daily log"}
                   {:name "help"
                    :description "Show log help"}]}
    {:name "forge"
     :description "Local Kind cluster manager"
     :subcommands [{:name "up"
                    :description "Converge to desired state (idempotent)"}
                   {:name "down"
                    :description "Delete clusters; preserve mirrors and volumes"}
                   {:name "status"
                    :description "Show current state of all resources"}
                   {:name "nuke"
                    :description "Delete everything: mirrors, volumes, network"}
                   {:name "help"
                    :description "Show forge help"}]}
    {:name "completion"
     :description "Generate shell completions"
     :subcommands [{:name "zsh"
                    :description "Generate zsh completion script"}]}]
   :global-flags [{:long "--debug"
                   :description "Enable all debug modes"}
                  {:long "--debug-ai"
                   :description "Debug AI API calls"}
                  {:long "--debug-jira"
                   :description "Debug Jira API calls"}
                  {:long "--debug-sprint"
                   :description "Debug sprint detection"}]})


(defn- escape-zsh-string
  "Escape special characters for zsh strings"
  [s]
  (-> s
      (str/replace #"\[" "\\[")
      (str/replace #"\]" "\\]")
      (str/replace #"'" "''")
      (str/replace #"\"" "\\\"")))


(defn- generate-flag-completion
  "Generate zsh flag completion for a command"
  [flags]
  (when (seq flags)
    (let [flag-specs
          (for [flag flags]
            (let [short (:short flag)
                  long (:long flag)
                  desc (escape-zsh-string (:description flag))
                  has-value (:has-value flag)
                  flag-part (if (and short long)
                              (str "{" short "," long "}")
                              (or long short))
                  value-part (if has-value ":filename:_files" "")]
              (str "'" flag-part "[" desc "]" value-part "'")))]
      (str/join " \\\n            " flag-specs))))


(defn- generate-subcommand-function
  "Generate zsh completion function for a command with subcommands"
  [command]
  (let [cmd-name (:name command)
        subcommands (:subcommands command)
        func-name (str "_crucible_" cmd-name)]
    (str func-name "() {\n"
         "    local line state\n"
         "    _arguments -C \\\n"
         "        \"1: :->cmds\" \\\n"
         "        \"*::arg:->args\"\n"
         "    case \"$state\" in\n"
         "        cmds)\n"
         "            _values \"" cmd-name " subcommand\" \\\n"
         (str/join " \\\n"
                   (for [sub subcommands]
                     (str "                \""
                          (:name sub)
                          "["
                          (escape-zsh-string (:description sub))
                          "]\"")))
         "\n"
         "            ;;\n"
         "        args)\n"
         "            case $line[1] in\n"
         (str/join "\n"
                   (for [sub subcommands
                         :when (seq (:flags sub))]
                     (str "                " (:name sub) ")\n"
                          "                    _arguments \\\n"
                          "                        "
                          (generate-flag-completion (:flags sub))
                          "\n"
                          "                    ;;")))
         (when (some #(seq (:flags %)) subcommands) "\n")
         "            esac\n"
         "            ;;\n"
         "    esac\n"
         "}\n")))


(defn- generate-main-function
  "Generate main zsh completion function"
  [spec]
  (let [commands (:commands spec)]
    (str "_crucible() {\n"
         "    local line state\n"
         "    _arguments -C \\\n"
         "        \"1: :->cmds\" \\\n"
         "        \"*::arg:->args\"\n"
         "    case \"$state\" in\n"
         "        cmds)\n"
         "            _values \"command\" \\\n"
         (str/join " \\\n"
                   (for [cmd commands]
                     (str "                \""
                          (:name cmd)
                          "["
                          (escape-zsh-string (:description cmd))
                          "]\"")))
         "\n"
         "            ;;\n"
         "        args)\n"
         "            case $line[1] in\n"
         (str/join "\n"
                   (for [cmd commands
                         :when (seq (:subcommands cmd))]
                     (str "                " (:name cmd)
                          ") _crucible_" (:name cmd) " ;;")))
         "\n"
         "            esac\n"
         "            ;;\n"
         "    esac\n"
         "}\n")))


(defn generate-zsh-completion
  "Generate complete zsh completion script from command spec"
  []
  (let [header "#compdef c crucible\n\n"
        subcommand-funcs (str/join "\n"
                                   (for [cmd (:commands command-spec)
                                         :when (seq (:subcommands cmd))]
                                     (generate-subcommand-function cmd)))
        main-func (generate-main-function command-spec)
        footer "\n# Enable completion for both 'c' and 'crucible' commands\ncompdef _crucible crucible\ncompdef _crucible c\n"]
    (str header subcommand-funcs "\n" main-func footer)))


(defn completion-help
  "Display help text for completion subcommands"
  []
  (str "Crucible Completion Commands\n\n"
       "Usage: crucible completion <shell>\n\n"
       "Shells:\n"
       "  zsh               Generate zsh completion script\n\n"
       "Installation:\n"
       "  The setup.sh script automatically installs completions.\n"
       "  To manually install, add this to your ~/.zshrc:\n"
       "    source <(crucible completion zsh)\n\n"
       "Examples:\n"
       "  crucible completion zsh > ~/.zsh/completions/_crucible\n"
       "  source <(crucible completion zsh)\n"))


(defn dispatch-completion-command
  "Dispatch completion subcommands to appropriate handlers"
  [subcommand args]
  (if (result/help-requested? args)
    {:success true
     :result :help-displayed
     :side-effect (println (completion-help))}
    (case subcommand
      ("help" "-h" "--help" nil)
      {:success true
       :result :help-displayed
       :side-effect (println (completion-help))}

      "zsh"
      (try
        (println (generate-zsh-completion))
        {:success true
         :result :completion-generated}
        (catch Exception e
          {:error :command-failed
           :message (str "Completion generation failed: " (.getMessage e))
           :context {:command "completion zsh"}}))

      ;; Unknown subcommand
      {:error :unknown-subcommand
       :message (str "Unknown completion subcommand: " subcommand)
       :context {:available-subcommands ["zsh" "help"]
                 :action :show-help}})))


(defn completion-command
  "Main entry point for completion command group"
  [args]
  (let [subcommand (first args)
        remaining-args (rest args)
        result (dispatch-completion-command subcommand remaining-args)]
    ;; Handle errors by showing help
    (when (= :show-help (get-in result [:context :action]))
      (println (completion-help)))
    result))
