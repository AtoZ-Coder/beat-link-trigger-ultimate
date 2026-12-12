(ns beat-link-trigger.network-log
  "A live view of what the app is doing on the network: the computer's
  network ports and addresses, the DJ Link devices we hear and their
  addresses, the address we use to talk to them, and a running log.
  Also keeps a list of player addresses typed in by the user, and
  explains for each one whether this computer can reach it.

  Pro DJ Link finds players by broadcast, so a player can only be used
  when one of this computer's network ports has an address on the
  same subnet as the player. Any subnet works (10.x.x.x, 2.x.x.x,
  169.254.x.x, 192.168.x.x and so on). Typing a player's address in
  does not connect to it directly: it tells you what is in the way."
  (:require [beat-link-trigger.ui-scale :as ui-scale]
            [beat-link-trigger.connection :as connection]
            [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.util :as util]
            [clojure.string :as str]
            [beat-link-trigger.tabs :as tabs]
            [seesaw.core :as seesaw]
            [seesaw.mig :as mig]
            [taoensso.timbre :as timbre])
  (:import [java.awt Font]
           [java.net Inet4Address InetAddress InterfaceAddress NetworkInterface]
           [java.time ZoneId]
           [java.time.format DateTimeFormatter]
           [javax.swing JFrame JTextArea]
           [org.deepsymmetry.beatlink DeviceAnnouncement DeviceFinder Util VirtualCdj]))

;;; The log buffer, fed by a timbre appender.

(def ^:private max-lines
  "How many log lines we keep and show."
  2000)

(defonce ^{:private true
           :doc "The most recent log lines, oldest first. Each is a map
  with `:text` and `:network?`, which is true for lines that come from
  the networking code."}
  lines
  (atom clojure.lang.PersistentQueue/EMPTY))

(defonce ^{:private true
           :doc "Functions called with each new log line, used by the
  open window."}
  line-listeners
  (atom #{}))

(def ^:private ^DateTimeFormatter time-format
  (.withZone (DateTimeFormatter/ofPattern "HH:mm:ss.SSS") (ZoneId/systemDefault)))

(defn network-source?
  "Checks whether a log line from the named namespace or logger is
  about the network, for the Network only filter."
  [^String ns-str]
  (boolean
   (when ns-str
     (or (str/starts-with? ns-str "org.deepsymmetry.beatlink")
         (#{"beat-link-trigger.network-log" "beat-link-trigger.triggers"
            "beat-link-trigger.connection"} ns-str)))))

(defn- short-source
  "Shortens a namespace or logger name for display."
  [^String ns-str]
  (cond
    (nil? ns-str)                                        "?"
    (str/starts-with? ns-str "org.deepsymmetry.beatlink.") (str "beat-link/" (last (str/split ns-str #"\.")))
    (str/starts-with? ns-str "beat-link-trigger.")         (subs ns-str (count "beat-link-trigger."))
    :else                                                ns-str))

(defn- format-entry
  "Turns a timbre log event into one of our log lines."
  [{:keys [level ?ns-str instant msg_ ?err]}]
  (let [when-text (if (instance? java.util.Date instant)
                    (.format time-format (.toInstant ^java.util.Date instant))
                    "")
        message   (str (force msg_)
                       (when-let [^Throwable e ?err]
                         (str " [" (.getSimpleName (class e)) ": " (.getMessage e) "]")))]
    {:text     (str when-text " " (str/upper-case (name level)) " " (short-source ?ns-str) "  " message)
     :network? (network-source? ?ns-str)}))

(defn- add-line!
  "Stores a log line and tells the open window about it."
  [line]
  (swap! lines (fn [q]
                 (let [q (conj q line)]
                   (if (> (count q) max-lines) (pop q) q))))
  (doseq [f @line-listeners]
    (try (f line) (catch Throwable _))))

(defn install-appender
  "Adds a timbre appender that feeds the Network Activity window. Call
  once, after logging is set up."
  []
  (timbre/merge-config!
   {:appenders {:network-log {:enabled?  true
                              :async?    false
                              :min-level :info
                              :fn        (fn [data]
                                           (try (add-line! (format-entry data))
                                                (catch Throwable _)))}}}))

;;; Network facts.

(defn local-addresses
  "Returns a map for each IPv4 address on this computer's network ports
  that are up, other than loopback: `:port` (the system name, like
  en0), `:display` (a friendlier name), `:address`, `:prefix` (the
  subnet prefix length) and `:broadcast`."
  []
  (try
    (if-let [ifaces (NetworkInterface/getNetworkInterfaces)]
      (vec (for [^NetworkInterface iface (enumeration-seq ifaces)
                 :when (try (and (.isUp iface) (not (.isLoopback iface)))
                            (catch Exception _ false))
                 ^InterfaceAddress addr (.getInterfaceAddresses iface)
                 :when (and addr (.getBroadcast addr) (instance? Inet4Address (.getAddress addr)))]
             {:port      (.getName iface)
              :display   (.getDisplayName iface)
              :address   (.getAddress addr)
              :prefix    (.getNetworkPrefixLength addr)
              :broadcast (.getBroadcast addr)}))
      [])
    (catch Exception e
      (timbre/warn e "Unable to list network ports")
      [])))

(defn prefix->mask
  "Turns a subnet prefix length like 24 into a mask like 255.255.255.0."
  [prefix]
  (let [p    (max 0 (min 32 (int prefix)))
        bits (bit-and 0xffffffff (bit-shift-left 0xffffffff (- 32 p)))]
    (str/join "." (map #(bit-and 0xff (bit-shift-right bits %)) [24 16 8 0]))))

(defn describe-local-address
  "Describes one of the maps returned by `local-addresses`."
  [{:keys [port display ^InetAddress address prefix]}]
  (str (.getHostAddress address) "/" prefix " (mask " (prefix->mask prefix) ") on " port
       (when (and display (not= display port)) (str " (" display ")"))))

(defn matching-local-address
  "Returns the first of `addresses` (maps from `local-addresses`) whose
  subnet contains `target`, or `nil` if this computer has no address
  on that subnet."
  [^InetAddress target addresses]
  (first (filter (fn [{:keys [^InetAddress address prefix]}]
                   (Util/sameNetwork (int prefix) address target))
                 addresses)))

(defn parse-ipv4
  "Parses a typed IPv4 address like 10.0.0.5 without any name lookup
  (we may be offline). Returns an `InetAddress`, or `nil` if the text
  is not a valid address."
  ^InetAddress [text]
  (when-let [[_ & parts] (re-matches #"\s*(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\s*" (str text))]
    (let [octets (map #(Long/parseLong %) parts)]
      (when (every? #(<= 0 % 255) octets)
        (InetAddress/getByAddress (byte-array (map unchecked-byte octets)))))))

(defn suggest-computer-address
  "Suggests an address for this computer on the same /24 as a player."
  [^InetAddress player]
  (let [[a b c d] (map #(bit-and 0xff %) (.getAddress player))
        mine      (if (= d 200) 201 200)]
    (str a "." b "." c "." mine)))

(defn- current-devices
  "Returns the DJ Link devices we hear, or an empty list if we are not
  listening."
  []
  (let [finder (DeviceFinder/getInstance)]
    (try
      (if (.isRunning finder)
        (sort-by #(.getDeviceNumber ^DeviceAnnouncement %) (.getCurrentDevices finder))
        [])
      (catch Exception _ []))))

(defn describe-device
  "Describes a DJ Link device we hear, and which of the computer's
  addresses can talk to it."
  [^DeviceAnnouncement device addresses]
  (let [address (.getAddress device)
        match   (matching-local-address address addresses)]
    (str (.getDeviceName device) " #" (.getDeviceNumber device) " at " (.getHostAddress address)
         (if match
           (str ", reached through " (:port match) " (" (.getHostAddress ^InetAddress (:address match)) ")")
           (str ", NOT on a subnet this computer uses. Give this computer an address like "
                (suggest-computer-address address) " with the player's subnet mask.")))))

;;; Player addresses typed in by the user.

(defn manual-addresses
  "Returns the player addresses the user typed in, as strings."
  []
  (vec (:manual-player-addresses (prefs/get-preferences))))

(defn- save-manual-addresses!
  [addresses]
  (prefs/update-preferences assoc :manual-player-addresses (vec (distinct addresses))))

(defonce ^{:private true
           :doc "Results of the last reachability check of each typed
  address: a map from address string to true or false."}
  reachability
  (atom {}))

(defonce ^{:private true
           :doc "Set while a reachability check is running."}
  checking?
  (atom false))

(defn- check-reachability!
  "In the background, checks whether each typed address answers on the
  network, logging changes."
  []
  (when (compare-and-set! checking? false true)
    (future
      (try
        (doseq [text (manual-addresses)]
          (when-let [addr (parse-ipv4 text)]
            (let [up?  (try (.isReachable ^InetAddress addr 1500) (catch Exception _ false))
                  was  (get @reachability text ::unknown)]
              (swap! reachability assoc text up?)
              (when (not= was up?)
                (timbre/info "Player address you entered" text (if up? "answers on the network." "gives no ping reply (many players never do)."))))))
        (finally
          (reset! checking? false))))))

(defn diagnose-manual-address
  "Explains in one line whether a typed player address can be used,
  given the computer's `addresses` (from `local-addresses`), the
  `devices` we hear, and the result of the last reachability check
  (`nil` if not checked yet)."
  [text addresses devices reachable?]
  (if-let [addr (parse-ipv4 text)]
    (let [seen  (first (filter #(= addr (.getAddress ^DeviceAnnouncement %)) devices))
          match (matching-local-address addr addresses)]
      (cond
        (and seen match)
        (str "OK. Heard " (.getDeviceName ^DeviceAnnouncement seen) " #" (.getDeviceNumber ^DeviceAnnouncement seen)
             ", reached through " (:port match) ".")

        seen
        (str "Heard " (.getDeviceName ^DeviceAnnouncement seen) " but this computer has no address on its subnet. "
             "Give this computer an address like " (suggest-computer-address addr) " with the player's subnet mask.")

        (nil? match)
        (str "No network port on this computer is on this player's subnet. Give this computer an address like "
             (suggest-computer-address addr) " with the player's subnet mask, on the port cabled to the players.")

        (true? reachable?)
        (str "Answers on the network through " (:port match) ", but sends no DJ Link announcements. "
             "Check the player is switched on, on the same switch (not behind a router), and its LINK is active.")

        (false? reachable?)
        (str "Same subnet as " (:port match) ", but no reply to a ping. Players often ignore pings, so this only "
             "matters if the player is also missing from the list above. Then check the cable and its network settings.")

        :else
        (str "Same subnet as " (:port match) ". Checking...")))
    "Not a valid IPv4 address."))

;;; The status summary.

(defn- connection-line
  []
  (let [vcdj (VirtualCdj/getInstance)]
    (case @connection/state
      :online       (str "Online as device " (try (.getDeviceNumber vcdj) (catch Exception _ "?")) ".")
      :reconnecting "Players offline. Looking for players, will connect as soon as one appears."
      :offline      "Offline (Online is unchecked in the Network menu)."
      (str @connection/state))))

(defn- talking-line
  []
  (let [vcdj (VirtualCdj/getInstance)]
    (try
      (if (.isRunning vcdj)
        (let [port (first (map #(.getName ^NetworkInterface %) (.getMatchingInterfaces vcdj)))]
          (str "Talking to players from " (.getHostAddress (.getLocalAddress vcdj))
               (when port (str " on " port))
               ", announcing to broadcast address " (.getHostAddress (.getBroadcastAddress vcdj)) "."))
        "Not talking to players yet. We pick the network port whose subnet matches the first player we hear.")
      (catch Exception _ "Not talking to players yet."))))

(defn status-text
  "Builds the status summary shown at the top of the window."
  [reach]
  (let [addresses (local-addresses)
        devices   (current-devices)
        manual    (manual-addresses)
        listening (.isRunning (DeviceFinder/getInstance))]
    (str/join
     "\n"
     (concat
      ["CONNECTION"
       (str "  " (connection-line))
       (str "  " (if listening
                   "Listening for player announcements on UDP port 50000, on every network port."
                   "Not listening for player announcements right now."))
       (str "  " (talking-line))
       ""
       "THIS COMPUTER (any subnet works, the player must share one with this computer)"]
      (if (seq addresses)
        (map #(str "  " (describe-local-address %)) addresses)
        ["  No network ports with an IPv4 address are up. Check the cable or adapter."])
      ["" (str "DJ LINK DEVICES HEARD (" (count devices) ")")]
      (if (seq devices)
        (map #(str "  " (describe-device % addresses)) devices)
        [(if listening "  None yet." "  Not listening.")])
      ["" "PLAYER ADDRESSES YOU ENTERED"]
      (if (seq manual)
        (map #(str "  " % ": " (diagnose-manual-address % addresses devices (get reach %))) manual)
        ["  None. Type a player's IP address below to check why it is or is not found."])))))

(defn log-network-summary
  "Writes the computer's network addresses to the log. Called when we
  start looking for players."
  []
  (let [addresses (local-addresses)]
    (timbre/info "Looking for DJ Link players on UDP port 50000. This computer's addresses:"
                 (if (seq addresses)
                   (str/join ", " (map describe-local-address addresses))
                   "none (no network port is up)"))))

;;; The window.

(defonce ^{:private true
           :doc "The open Network Activity window, if any."}
  window
  (atom nil))

(defn- visible-text
  [network-only?]
  (str/join "\n" (map :text (if network-only? (filter :network? @lines) @lines))))

(defn- create-window
  [trigger-frame]
  (let [^JFrame root        (seesaw/frame :title "Network Activity" :on-close :dispose)
        mono                (Font. Font/MONOSPACED Font/PLAIN 12)
        ^JTextArea status   (seesaw/text :multi-line? true :editable? false :font mono :rows 14)
        ^JTextArea log-area (seesaw/text :multi-line? true :editable? false :font mono)
        network-only        (seesaw/checkbox :text "Network only" :selected? true)
        follow              (seesaw/checkbox :text "Follow newest" :selected? true)
        address-field       (seesaw/text :columns 16)
        address-list        (seesaw/listbox :model (manual-addresses))
        refresh-list!       #(seesaw/config! address-list :model (manual-addresses))
        add-address!        (fn [_]
                              (let [text (str/trim (seesaw/text address-field))]
                                (if (parse-ipv4 text)
                                  (do (save-manual-addresses! (conj (manual-addresses) (.getHostAddress (parse-ipv4 text))))
                                      (timbre/info "Watching for player at address" text)
                                      (seesaw/text! address-field "")
                                      (refresh-list!)
                                      (check-reachability!))
                                  (seesaw/alert root (str "\"" text "\" is not an IPv4 address like 10.0.0.5.")
                                                :title "Invalid Address" :type :error))))
        remove-address!     (fn [_]
                              (when-let [chosen (seq (seesaw/selection address-list {:multi? true}))]
                                (save-manual-addresses! (remove (set chosen) (manual-addresses)))
                                (refresh-list!)))
        ;; The start of the last line, not the end of the text, so a long last line does not scroll the view right.
        scroll-to-end!      #(when (seesaw/value follow)
                               (.setCaretPosition log-area (.getLineStartOffset log-area (dec (.getLineCount log-area)))))
        reload-log!         (fn []
                              (seesaw/text! log-area (visible-text (seesaw/value network-only)))
                              (scroll-to-end!))
        on-line             (fn [line]
                              (seesaw/invoke-later
                               (when (or (:network? line) (not (seesaw/value network-only)))
                                 (.append log-area (str (when (pos? (.getLength (.getDocument log-area))) "\n")
                                                        (:text line)))
                                 (let [extra (- (.getLineCount log-area) max-lines)]
                                   (when (pos? extra)
                                     (.replaceRange log-area "" 0 (.getLineEndOffset log-area (dec extra)))))
                                 (scroll-to-end!))))
        ticks               (atom 0)
        timer               (javax.swing.Timer. 1000 (reify java.awt.event.ActionListener
                                                       (actionPerformed [_this _]
                                                         (try
                                                           (when (zero? (mod (swap! ticks inc) 5))
                                                             (check-reachability!))
                                                           (let [caret (.getCaretPosition status)]
                                                             (seesaw/text! status (status-text @reachability))
                                                             (.setCaretPosition status (min caret (.getLength (.getDocument status)))))
                                                           (catch Throwable t
                                                             (timbre/error t "Problem updating Network Activity window"))))))
        entry-panel         (mig/mig-panel
                             :items [["Player IP address:"]
                                     [address-field]
                                     [(seesaw/button :text "Add" :listen [:action add-address!])]
                                     [(seesaw/scrollable address-list) "w 160!, h 48!"]
                                     [(seesaw/button :text "Remove" :listen [:action remove-address!]) "wrap"]])
        top                 (seesaw/border-panel :center (seesaw/scrollable status) :south entry-panel)
        log-tools           (seesaw/horizontal-panel
                             :items [network-only follow
                                     (seesaw/button :text "Clear"
                                                    :listen [:action (fn [_]
                                                                       (reset! lines clojure.lang.PersistentQueue/EMPTY)
                                                                       (seesaw/text! log-area ""))])
                                     (seesaw/button :text "Copy All"
                                                    :listen [:action (fn [_]
                                                                       (.setContents
                                                                        (.getSystemClipboard (java.awt.Toolkit/getDefaultToolkit))
                                                                        (java.awt.datatransfer.StringSelection. (str (seesaw/text status) "\n\n" (seesaw/text log-area)))
                                                                        nil))])])
        bottom              (seesaw/border-panel :center (seesaw/scrollable log-area) :south log-tools)
        split               (seesaw/top-bottom-split top bottom :divider-location 0.45 :resize-weight 0.3)]
    (seesaw/listen address-field :action add-address!)
    (seesaw/listen network-only :action (fn [_] (reload-log!)))
    (seesaw/listen follow :action (fn [_] (scroll-to-end!)))
    (seesaw/config! root :content split)
    (seesaw/text! status (status-text @reachability))
    (reload-log!)
    (swap! line-listeners conj on-line)
    (seesaw/listen root :window-closed (fn [_]
                                         (.stop timer)
                                         (swap! line-listeners disj on-line)
                                         (reset! window nil)))
    (ui-scale/fit-window! root :network-activity {:min-w 480 :min-h 320 :default-w 900 :default-h 640
                                                  :parent trigger-frame})
    (check-reachability!)
    (.start timer)
    (reset! window root)
    root))

(defn create-tab!
  "Builds the Network part of the Log tab, once. Call on the Swing thread."
  [trigger-frame]
  (or @window (tabs/adopt! "Log" (create-window trigger-frame))))

(defn show-window
  "Shows the Log tab, creating it the first time."
  [trigger-frame]
  (seesaw/invoke-later
   (try
     (create-tab! trigger-frame)
     (tabs/select! "Log")
     (catch Throwable t
       (timbre/error t "Problem opening Network Activity window")))))
