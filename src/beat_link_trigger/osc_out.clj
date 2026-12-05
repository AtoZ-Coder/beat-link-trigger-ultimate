(ns beat-link-trigger.osc-out
  "Sends OSC messages for triggers. Targets are written as `host:port`,
  for example `127.0.0.1:7000` or `lighting.local:8000`. Clients are
  opened on first use and reused, so sending never waits on a DNS
  lookup after the first message. Host names are looked up again in
  the background every 15 seconds, so a target whose IP address
  changes keeps receiving without a restart."
  (:require [beat-link-trigger.log-limit :as log-limit]
            [beat-link-trigger.session-log :as session-log]
            [clojure.string :as str]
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
           :doc "Open OSC clients, keyed by `[host port]`. Each value is
  `{:client c :ip \"1.2.3.4\"}`: the client is opened to the resolved
  IP address, so sending never waits on name lookup."}
  clients
  (atom {}))

(defn- osc-client [ip port] ((requiring-resolve 'overtone.osc/osc-client) ip port))

(defn- close-client [client]
  (try ((requiring-resolve 'overtone.osc/osc-close) client) (catch Throwable _)))

(defn- resolve-ip
  "Looks up the IP address for a host name (or returns an IP as is)."
  ^String [host]
  (.getHostAddress (java.net.InetAddress/getByName host)))

(defn- client-for
  "Returns an open OSC client for the target, opening one if needed."
  [{:keys [host port]}]
  (let [k [host port]]
    (or (:client (get @clients k))
        (let [ip     (resolve-ip host)
              entry  {:client (osc-client ip port) :ip ip}
              winner (get (swap! clients (fn [m] (if (contains? m k) m (assoc m k entry)))) k)]
          (when-not (identical? winner entry)  ; Another thread opened one first, so close ours.
            (close-client (:client entry)))
          (:client winner)))))

(defn- ip-literal?
  [host]
  (boolean (re-matches #"[0-9.]+|.*:.*" host)))

(defn refresh-addresses!
  "Looks up every OSC target given by host name again. If a machine's
  IP address changed (for example a lighting computer that got a new
  address from DHCP), switches to the new address. Runs in the
  background so a slow lookup never delays sending. Never throws."
  []
  (doseq [[[host port :as k] {:keys [ip]}] @clients
          :when (not (ip-literal? host))]
    (try
      (let [new-ip (resolve-ip host)]
        (when (not= new-ip ip)
          (let [entry          {:client (osc-client new-ip port) :ip new-ip}
                [before after] (swap-vals! clients (fn [m] (if (= ip (get-in m [k :ip])) (assoc m k entry) m)))]
            (if (identical? entry (get after k))
              (do (close-client (:client (get before k)))
                  (timbre/info "OSC target" host "moved from" ip "to" new-ip))
              (close-client (:client entry))))))
      (catch Throwable t
        (log-limit/error! [::resolve host] t (str "Unable to look up OSC target " host ", still using " ip))))))

(def ^:private refresh-ms 15000)

(defonce ^{:private true :doc "Background thread that keeps host name targets current."}
  refresher
  (delay (doto (Thread. ^Runnable (fn []
                                    (while true
                                      (try (Thread/sleep (long refresh-ms)) (catch InterruptedException _))
                                      (refresh-addresses!)))
                        "OSC Address Refresher")
           (.setDaemon true)
           (.start))))

(defonce ^{:doc "The newest message [[send!]] tried, as `{:at millis
  :target t :address a :args args :ok? sent?}`, for the status bar."}
  last-sent
  (atom nil))

(defonce ^{:doc "Target text to whether the last message sent to it went out."}
  target-ok
  (atom {}))

(defn- send-now!
  "Does the work of [[send!]]."
  [target-text address args]
  (try
    (if-let [target (parse-target target-text)]
      (if (valid-address? address)
        (do
          (force refresher)
          (apply (requiring-resolve 'overtone.osc/osc-send) (client-for target) address args)
          true)
        (do (timbre/warn "Not sending OSC, invalid address:" address) false))
      (do (timbre/warn "Not sending OSC, invalid target:" target-text) false))
    (catch Throwable t
      (log-limit/error! [::send target-text address] t (str "Problem sending OSC to " target-text " " address))
      false)))

(defn send!
  "Sends an OSC message with `args` to `address` at the `host:port`
  `target-text`. Returns `true` if sent. Logs and returns `false` on
  any problem, never throws."
  [target-text address & args]
  (let [ok? (send-now! target-text address args)]
    (reset! last-sent {:at (System/currentTimeMillis) :target target-text :address address :args args :ok? ok?})
    (swap! target-ok assoc target-text ok?)
    (when (session-log/recording?)
      (session-log/event! "OSC" target-text address (pr-str (vec args)) (if ok? "sent" "FAILED")))
    ok?))
