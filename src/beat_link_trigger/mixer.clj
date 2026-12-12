(ns beat-link-trigger.mixer
  "Optional live mixer data from a Pioneer DJM-A9. Pro DJ Link only
  tells us which channels are on air and the mixer's BPM, so fader, EQ
  and crossfader positions come from the mixer's MIDI output instead,
  through either of two sources:

  - USB: the A9 plugged straight into this computer. We look for a MIDI
    input whose name contains DJM, open it when it appears, and close it
    when it goes away.
  - OSC: a small bridge on a router or other box with the A9 plugged
    into its USB port (see `bridge/openwrt`). It sends `/djm/cc`,
    `/djm/note` and a once-a-second `/djm/status` heartbeat to our port.

  Everything here is optional. With no A9 the rest of the app works as
  before and the Mixer window shows \"MIDI info not available\". No
  problem in this namespace ever throws to callers."
  (:require [beat-link-trigger.djm-codec :as codec]
            [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.util :as util]
            [overtone.midi :as midi]
            [taoensso.timbre :as timbre])
  (:import [javax.sound.midi MidiDevice MidiMessage Receiver ShortMessage]
           [org.deepsymmetry.beatlink CdjStatus DeviceUpdate MixerStatus VirtualCdj]))

(def heartbeat-timeout-ms
  "How long the bridge can stay silent before we treat it as gone."
  3500)

(def default-config
  "Settings used until the user changes them."
  {:usb-enabled?  true
   :osc-enabled?  true
   :osc-port      9100
   :midi-channel  nil    ; nil listens on every MIDI channel
   :router-host   nil    ; where the bridge was installed, for Set Up Router
   :router-user   "root"})

(defonce ^{:doc "Mixer data settings, saved in the preferences under `:mixer`."}
  config
  (atom default-config))

(defonce ^{:doc "Live mixer data. `:mixer` is the codec state, `:last-message-ms`
  when any control last moved, `:usb` the name of the open USB input
  (or `nil`), `:bridge` the latest bridge heartbeat as
  `{:at ms :state \"ok\" :device name}`, and `:osc-error` a message
  when the OSC port could not be opened."}
  state
  (atom {:mixer           codec/empty-state
         :last-message-ms nil
         :usb             nil
         :bridge          nil
         :osc-error       nil}))

(defn- now [] (System/currentTimeMillis))

(defn- handle-message
  "Applies one decoded MIDI channel message from either source."
  [source midi-channel number value type]
  (let [f (case type :cc codec/apply-cc :note codec/apply-note nil)]
    (when f
      (swap! state (fn [s]
                     (-> s
                         (update :mixer f (:midi-channel @config) midi-channel number value)
                         (assoc :last-message-ms (now) :last-source source)))))))

;; USB MIDI input.

(defonce ^{:private true :doc "The open USB MIDI device, if any."}
  usb-device
  (atom nil))

(defn- djm-source
  "Finds a MIDI input that looks like a DJM mixer, or `nil`."
  []
  (try
    (first (filter #(re-find #"(?i)DJM" (str (:name %)))
                   (filter util/usable-midi-device? (midi/midi-sources))))
    (catch Throwable t
      (timbre/debug t "Unable to list MIDI inputs")
      nil)))

(defn- close-usb!
  []
  (when-let [^MidiDevice device @usb-device]
    (try (.close device) (catch Throwable _))
    (reset! usb-device nil))
  (swap! state assoc :usb nil))

(defn- open-usb!
  [{:keys [name device]}]
  (try
    (let [^MidiDevice device device]
      (.open device)
      (.setReceiver (.getTransmitter device)
                    (reify Receiver
                      (send [_ message _]
                        (try
                          (when (and (instance? ShortMessage message) (= 0xF8 (.getStatus ^ShortMessage message)))
                            (swap! state assoc :last-clock-ms (now)))
                          (when (instance? ShortMessage message)
                            (let [^ShortMessage m message]
                              (when-let [{:keys [type channel number value]}
                                         (codec/parse-short-message (.getStatus m) (.getData1 m) (.getData2 m))]
                                (handle-message :usb channel number value type))))
                          (catch Throwable t
                            (timbre/debug t "Problem reading DJM MIDI message"))))
                      (close [_])))
      (reset! usb-device device)
      (swap! state assoc :usb name)
      (timbre/info "Reading mixer MIDI from" name))
    (catch Throwable t
      (timbre/warn t "Unable to open mixer MIDI input" name))))

(defn- check-usb!
  "Opens the mixer's USB MIDI input when it appears, closes it when it
  disappears or USB is turned off."
  []
  (locking usb-device  ; The watcher thread and a settings change can both call this.
    (let [found (when (:usb-enabled? @config) (djm-source))]
      (cond
        (and found (nil? @usb-device))              (open-usb! found)
        (and (nil? found) @usb-device)              (do (timbre/info "Mixer USB MIDI input went away") (close-usb!))
        (and found @usb-device
             (not= (:name found) (:usb @state)))    (do (close-usb!) (open-usb! found))))))

(defonce ^{:private true :doc "The background thread that watches for the USB mixer."}
  usb-watcher
  (atom nil))

(defn- start-usb-watcher!
  []
  (when-not @usb-watcher
    (reset! usb-watcher
            (doto (Thread. (fn []
                             (while true
                               (try (check-usb!) (catch Throwable t (timbre/debug t "USB mixer check failed")))
                               (Thread/sleep 2000)))
                           "Mixer USB watcher")
              (.setDaemon true)
              (.start)))))

;; OSC input from the bridge.

(defonce ^{:private true :doc "The OSC server listening for the bridge, and its port."}
  osc-server
  (atom nil))

(defn- int-arg [x] (when (number? x) (long x)))

(defonce ^{:private true :doc "Host names already turned into IP addresses."}
  ip-cache
  (atom {}))

(defn- source-ip
  "The IP address of the bridge that sent a message, for display."
  [host]
  (when host
    (or (get @ip-cache host)
        (let [ip (try (.getHostAddress (java.net.InetAddress/getByName host)) (catch Throwable _ host))]
          (swap! ip-cache assoc host ip)
          ip))))

(defn bridge-host
  "The IP address of the router bridge we hear from, or `nil` if none
  sent a heartbeat recently."
  []
  (let [{:keys [bridge]} @state]
    (when (and bridge (< (- (now) (:at bridge)) heartbeat-timeout-ms))
      (:host bridge))))

(defn- close-osc!
  []
  (when-let [{:keys [server]} @osc-server]
    (try ((requiring-resolve 'overtone.osc/osc-close) server) (catch Throwable _))
    (reset! osc-server nil)))

(defn- open-osc!
  [port]
  (try
    (let [server ((requiring-resolve 'overtone.osc/osc-server) port)
          handle (requiring-resolve 'overtone.osc/osc-handle)]
      (handle server "/djm/cc"
              (fn [{:keys [args]}]
                (let [[ch n v] (map int-arg args)]
                  (when (and ch n v) (handle-message :osc ch n v :cc)))))
      (handle server "/djm/note"
              (fn [{:keys [args]}]
                (let [[ch n v] (map int-arg args)]
                  (when (and ch n v) (handle-message :osc ch n v :note)))))
      (handle server "/djm/status"
              (fn [{:keys [args src-host]}]
                (swap! state (fn [s]
                               (cond-> (assoc s :bridge {:at     (now)
                                                         :state  (str (first args))
                                                         :device (some-> (second args) str)
                                                         :host   (source-ip src-host)})
                                 (= "clock" (some-> (nth args 2 nil) str)) (assoc :last-clock-ms (now)))))))
      (reset! osc-server {:server server :port port})
      (swap! state assoc :osc-error nil)
      (timbre/info "Listening for mixer bridge OSC on port" port))
    (catch Throwable t
      (timbre/warn t "Unable to listen for mixer bridge OSC on port" port)
      (swap! state assoc :osc-error (str "Port " port " is in use or blocked.")))))

(defn- sync-osc!
  []
  (let [{:keys [osc-enabled? osc-port]} @config
        current                         (:port @osc-server)]
    (cond
      (not osc-enabled?)        (do (close-osc!) (swap! state assoc :osc-error nil))
      (not= current osc-port)   (do (close-osc!) (open-osc! osc-port)))))

;; Pro DJ Link side: on-air flags and the mixer's own status.

(defn on-air
  "The mixer's on-air flag for a channel, as reported by the player with
  the same number, or `nil` when that player is not on the network.
  The DJM sends one flag per channel and each player shows the flag for
  its own number."
  [channel]
  (try
    (let [vcdj (VirtualCdj/getInstance)]
      (when (.isRunning vcdj)
        (when-let [^DeviceUpdate update (.getLatestStatusFor vcdj (int channel))]
          (when (instance? CdjStatus update)
            (.isOnAir ^CdjStatus update)))))
    (catch Throwable _ nil)))

(defn network-mixer
  "The latest status packet from a mixer on the network, as
  `{:name n :number d :bpm b :master? m}`, or `nil`."
  []
  (try
    (let [vcdj (VirtualCdj/getInstance)]
      (when (.isRunning vcdj)
        (when-let [^MixerStatus m (first (filter #(instance? MixerStatus %) (.getLatestStatus vcdj)))]
          {:name    (.getDeviceName m)
           :number  (.getDeviceNumber m)
           ;; The mixer only reports a BPM when a rekordbox-analyzed track is playing.
           :bpm     (let [raw (.getBpm m)] (when (< 0 raw 65535) (/ raw 100.0)))
           :master? (.isTempoMaster m)})))
    (catch Throwable _ nil)))

;; What the window shows.

(defonce ^{:private true :doc "Whether the MIDI ON/OFF hint has been logged, so it is logged once."}
  midi-hint-logged?
  (atom false))

(def midi-off-hint
  "What to check when the A9 is found but sends no knob data."
  "Is the MIDI ON/OFF button on the mixer lit? The A9 sends only MIDI clock until it is pressed.")

(defn- no-knob-data-text
  "The note shown while the mixer is connected but no control has moved.
  When MIDI clock is arriving the mixer is talking but its MIDI controls
  are off, the usual cause being the MIDI ON/OFF button. Logged once."
  [last-message-ms last-clock-ms]
  (if (and (nil? last-message-ms) last-clock-ms (< (- (now) last-clock-ms) 5000))
    (do (when (compare-and-set! midi-hint-logged? false true)
          (timbre/warn "A9 found, but it sends only MIDI clock and no knob data." midi-off-hint))
        (str "   \u00b7   A9 found, but no knob data. " midi-off-hint))
    (if last-message-ms
      (do (reset! midi-hint-logged? false)
          (str "   \u00b7   last move " (quot (- (now) last-message-ms) 1000) "s ago"))
      "   \u00b7   no knob or fader moves received yet. Move one; if nothing shows, is MIDI ON/OFF on the mixer lit?")))

(defn availability
  "Says whether MIDI mixer data is coming in. Returns
  `{:available? bool :source :usb|:osc|nil :text string}`."
  []
  (let [{:keys [usb bridge osc-error last-message-ms last-clock-ms]} @state
        bridge-fresh? (and bridge (< (- (now) (:at bridge)) heartbeat-timeout-ms))
        ;; The mixer only sends a control when it moves, so say whether any arrived yet.
        heard         (no-knob-data-text last-message-ms last-clock-ms)]
    (cond
      usb
      {:available? true :source :usb :text (str "MIDI info from USB: " usb heard)}

      (and bridge-fresh? (= "ok" (:state bridge)))
      {:available? true :source :osc :text (str "MIDI info from router " (:host bridge)
                                                (when (seq (:device bridge)) (str ": " (:device bridge)))
                                                heard)}

      bridge-fresh?
      {:available? false :source nil :text (str "MIDI info not available. Router " (:host bridge)
                                                " is running the bridge, but the mixer is unplugged.")}

      osc-error
      {:available? false :source nil :text (str "MIDI info not available. " osc-error)}

      :else
      {:available? false :source nil :text "MIDI info not available"})))

(defn snapshot
  "Everything the Mixer window needs in one map: availability, the
  network mixer, and per channel the knob positions, on-air flag and
  estimated audible level."
  []
  (let [{:keys [mixer]} @state
        crossfader      (get-in mixer [:global :crossfader])
        network         (network-mixer)]
    {:availability (availability)
     :network      network
     :global       (:global mixer)
     :channels     (into (sorted-map)
                         (for [ch codec/channels]
                           (let [controls (get-in mixer [:channels ch] {})
                                 flag     (on-air ch)
                                 ;; Players report on-air false when no mixer on the network sets the flag,
                                 ;; so only trust it while the mixer sends status packets.
                                 air      (when network flag)]
                             [ch (assoc controls
                                        :player? (some? flag)
                                        :on-air air
                                        :audible (codec/audible-level controls crossfader air))])))}))

;; Settings.

(defn- save-settings!
  []
  (prefs/update-preferences assoc :mixer (select-keys @config (keys default-config))))

(defn configure!
  "Merges new settings, applies them, and saves them in the preferences."
  [settings]
  (swap! config merge (select-keys settings (keys default-config)))
  (sync-osc!)
  (future (try (check-usb!) (catch Throwable _)))
  (save-settings!))

(defn start!
  "Called at startup. Restores saved settings and starts listening for
  the mixer on both sources. Never throws, so a missing mixer can not
  stop the app from starting."
  []
  (try
    (when-let [saved (:mixer (prefs/get-preferences))]
      (swap! config merge (select-keys saved (keys default-config))))
    (sync-osc!)
    (start-usb-watcher!)
    (catch Throwable t
      (timbre/error t "Problem starting mixer data input"))))
