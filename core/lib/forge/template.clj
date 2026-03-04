(ns lib.forge.template
  (:require
    [clojure.string :as str]))


(defn render
  "Load a template from core/templates/forge/ and replace {{key}} placeholders."
  [template-name substitutions]
  (let [path (str "core/templates/forge/" template-name)
        tmpl (slurp path)]
    (reduce-kv
      (fn [s k v] (str/replace s (str "{{" (name k) "}}") v))
      tmpl
      substitutions)))
