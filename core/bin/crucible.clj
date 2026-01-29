#!/usr/bin/env bb

(ns bin.crucible
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]
            [lib.ai :as ai]
            [lib.cli :as cli]
            [lib.commands :as commands]
            [lib.config :as config]
            [lib.daily-log :as daily-log]
            [lib.process-detection :as process-detection]))

;; Command registry for CLI dispatch
(def command-registry {:doctor commands/doctor-command})

;; For bb execution
(apply cli/-main command-registry *command-line-args*)
