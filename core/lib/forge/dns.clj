(ns lib.forge.dns
  "Host DNS configuration checks for *.forge.test resolution"
  (:require
    [babashka.fs :as fs]))


(def ^:private resolver-file "/etc/resolver/forge.test")
(def ^:private dnsmasq-plist "/Library/LaunchDaemons/org.nixos.dnsmasq.plist")


(defn- resolves-to-localhost?
  "Returns true if argocd.forge.test resolves to 127.0.0.1."
  []
  (try
    (let [addr (java.net.InetAddress/getByName "argocd.forge.test")]
      (= "127.0.0.1" (.getHostAddress addr)))
    (catch Exception _
      false)))


(defn dns-status
  "Check whether host DNS is configured for *.forge.test → 127.0.0.1.
  Returns {:level :ok/:absent/:error :category :message}."
  []
  (cond
    (not (fs/exists? resolver-file))
    {:level :absent :category "DNS"
     :message (str resolver-file " missing — run darwin-rebuild switch")}

    (not (fs/exists? dnsmasq-plist))
    {:level :absent :category "DNS"
     :message (str dnsmasq-plist " missing — run darwin-rebuild switch")}

    (not (resolves-to-localhost?))
    {:level :error :category "DNS"
     :message "*.forge.test does not resolve — sudo launchctl kickstart system/org.nixos.dnsmasq"}

    :else
    {:level :ok :category "DNS" :message "*.forge.test → 127.0.0.1"}))
