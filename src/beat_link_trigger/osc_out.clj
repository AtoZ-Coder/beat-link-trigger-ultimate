(ns beat-link-trigger.osc-out
  "Sends OSC messages for triggers. Targets are written as `host:port`,
  for example `127.0.0.1:7000` or `lighting.local:8000`. Clients are
  opened on first use and reused, so sending never waits on a DNS
  lookup after the first message."
  (:require [clojure.string :as str]
            [taoensso.timbre :as timbre]))

(defn parse-target
  "Parses a `host:port` string. Returns `{:host h :port p}`, or `nil`
  when the text is blank or not a valid target."
  [text]
  (when-not (str/blank? text)
    (when-let [[_ host port] (re-matches #"\s*([^\s:]+):(\d{1,5})\s*" text)]
      (let [port (parse-long port)]
        (when (< 0 port 65536)
          {:host host :port port})))))

(defn valid-address?
  "Checks that an OSC address starts with a slash and has no spaces."
  [address]
  (boolean (and (string? address) (re-matches #"/[^\s#*,?\[\]{}]*" address))))

(defonce ^{:private true
           :doc "Open OSC clients, keyed by `[host port]`."}
  clients
  (atom {}))

(defn- client-for
  "Returns an open OSC client for the target, opening one if needed."
  [{:keys [host port]}]
  (let [k [host port]]
    (or (get @clients k)
        (let [client ((requiring-resolve 'overtone.osc/osc-client) host port)
              winner (get (swap! clients (fn [m] (if (contains? m k) m (assoc m k client)))) k)]
          (when-not (identical? winner client)  ; Another thread opened one first, so close ours.
            (try ((requiring-resolve 'overtone.osc/osc-close) client) (catch Throwable _)))
          winner))))

(defn send!
  "Sends an OSC message with `args` to `address` at the `host:port`
  `target-text`. Returns `true` if sent. Logs and returns `false` on
  any problem, never throws."
  [target-text address & args]
  (try
    (if-let [target (parse-target target-text)]
      (if (valid-address? address)
        (do
          (apply (requiring-resolve 'overtone.osc/osc-send) (client-for target) address args)
          true)
        (do (timbre/warn "Not sending OSC, invalid address:" address) false))
      (do (timbre/warn "Not sending OSC, invalid target:" target-text) false))
    (catch Throwable t
      (timbre/error t "Problem sending OSC to" target-text address)
      false)))
