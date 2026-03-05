(ns lib.forge.dns
  "Host DNS configuration checks for *.forge.test resolution"
  (:require
    [babashka.fs :as fs]
    [lib.forge.config :as forge-config]))


(def ^:private resolver-file "/etc/resolver/forge.test")
(def ^:private dnsmasq-plist "/Library/LaunchDaemons/org.nixos.dnsmasq.plist")


(defn- resolves-to?
  "Returns true if hostname resolves to expected-ip."
  [hostname expected-ip]
  (try
    (let [addr (java.net.InetAddress/getByName hostname)]
      (= expected-ip (.getHostAddress addr)))
    (catch Exception _
      false)))


(defn dns-status
  "Check whether host DNS is configured for *.forge.test → MetalLB ingress IPs.
  Returns {:level :ok/:absent/:error :category :message}."
  [cfg]
  (cond
    (not (fs/exists? resolver-file))
    {:level :absent :category "DNS"
     :message (str resolver-file " missing — run darwin-rebuild switch")}

    (not (fs/exists? dnsmasq-plist))
    {:level :absent :category "DNS"
     :message (str dnsmasq-plist " missing — run darwin-rebuild switch")}

    :else
    (let [mgmt-name (get-in cfg [:management :name])
          expected-ip (forge-config/ingress-ip-for-cluster cfg mgmt-name)]
      (if (and expected-ip (resolves-to? "argocd.forge.test" expected-ip))
        {:level :ok :category "DNS" :message (str "argocd.forge.test → " expected-ip)}
        {:level :error :category "DNS"
         :message "argocd.forge.test does not resolve correctly — sudo launchctl kickstart system/org.nixos.dnsmasq"}))))
