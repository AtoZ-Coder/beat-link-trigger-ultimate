(ns beat-link-trigger.mtc
  "Sends MIDI Time Code (MTC) that follows the playback position of a
  CDJ, so lighting desks, video servers and DAWs can lock to the
  track. Follows either one chosen player or whichever player is
  active (the tempo master when it is playing, otherwise the
  lowest-numbered playing player).

  While the source player plays, we send quarter-frame messages. When
  playback starts, or the position jumps (a cue, a loop, a needle
  drop), we first send a full-frame message so receivers relocate at
  once. While paused, moving the position sends a full-frame message
  and nothing else, so receivers hold still.

  The message building is pure (see `beat-link-trigger.mtc-codec`) so
  it can be tested without MIDI hardware or players."
  (:require [beat-link-trigger.mtc-codec :as codec :refer [frame-rates initial-state step active-player]]
            [beat-link-trigger.problems :as problems]
            [beat-link-trigger.session-log :as session-log]
            [beat-link-trigger.util :as util]
            [overtone.midi :as midi]
            [taoensso.timbre :as timbre])
  (:import [beat_link_trigger.util MidiChoice]
           [java.util.concurrent.locks LockSupport]
           [javax.sound.midi MidiMessage Receiver ShortMessage SysexMessage]
           [org.deepsymmetry.beatlink DeviceUpdate VirtualCdj]
           [org.deepsymmetry.beatlink.data TimeFinder TrackPositionUpdate]))

(defn- ->midi-message
  "Builds a Java MIDI message from a byte vector built by `step`."
  ^MidiMessage [bytes]
  (if (= 0xf0 (first bytes))
    (SysexMessage. (byte-array (map unchecked-byte bytes)) (count bytes))
    (ShortMessage. (int (first bytes)) (int (second bytes)) 0)))

;; Configuration and running state.

(defonce ^{:doc "The MTC configuration. `:enabled?` turns sending on,
  `:receiver` is the `javax.sound.midi.Receiver` to send to,
  `:output-name` describes it, `:fps` is the frame rate,
  `:offset-ms` is added to the track position (for example 3600000 to
  start at 01:00:00:00), `:follow-active?` follows the active player,
  and otherwise `:player` is the player number to follow."}
  config
  (atom {:enabled?       false
         :receiver       nil
         :output-name    nil
         :fps            25
         :offset-ms      0
         :follow-active? true
         :player         1}))

(defonce ^{:doc "Read-only status for display: `:source` is the player
  being followed (or `nil`), `:timecode` the last timecode sent."}
  status
  (atom {:source nil :timecode nil}))

(defn- observe-players
  "Returns a map of player number to `{:playing? bool}` from the
  `TimeFinder`'s latest positions."
  []
  (let [finder (TimeFinder/getInstance)]
    (if (.isRunning finder)
      (into {} (for [[n ^TrackPositionUpdate update] (.getLatestPositions finder)]
                 [(int n) {:playing? (.-playing update)}]))
      {})))

(defn- tempo-master-number
  "Returns the device number of the tempo master, if any."
  []
  (let [vcdj (VirtualCdj/getInstance)]
    (when (.isRunning vcdj)
      (when-let [^DeviceUpdate master (.getTempoMaster vcdj)]
        (.getDeviceNumber master)))))

(defn- source-player
  "Returns the player number we should follow right now, or `nil`."
  [{:keys [follow-active? player]}]
  (if follow-active?
    (active-player (observe-players) (tempo-master-number))
    player))

(defn- observe
  "Reads the current position and play state of player `n`."
  [n]
  (let [finder (TimeFinder/getInstance)]
    (if (and n (.isRunning finder))
      (let [^TrackPositionUpdate update (.getLatestPositionFor finder (int n))
            ms                          (.getTimeFor finder (int n))]
        {:playing? (boolean (and update (.-playing update)))
         :pos-ms   (when (and update (not (neg? ms))) ms)})
      {:playing? false :pos-ms nil})))

(defonce ^:private sender-thread (atom nil))

(defonce ^{:private true
           :doc "Set while sending to the MIDI output fails, so a
  missing or unplugged device is logged once, not on every tick."}
  send-failing?
  (atom false))

(defn- send-messages
  [^Receiver receiver messages]
  (doseq [m messages]
    (.send receiver (->midi-message m) -1)))

(declare start!)

(defn- sender-loop
  "Runs until `:enabled?` turns off, sending MTC on a fixed schedule of
  four quarter-frames per frame. Sleeps between ticks rather than
  spinning, and never lets an exception end the loop."
  []
  (timbre/info "MTC sender starting.")
  (loop [state    initial-state
         source   nil
         deadline (System/nanoTime)]
    (let [{:keys [enabled? receiver fps offset-ms] :as cfg} @config]
      (when enabled?
        (let [fps          (if (contains? frame-rates fps) fps 25)
              period-ns    (long (/ 1e9 (* 4 fps)))
              new-source   (try (source-player cfg) (catch Throwable t (timbre/error t "MTC source problem") nil))
              state        (if (= new-source source) state initial-state)  ; Relocate when the source changes.
              prev         state
              [state msgs] (try
                             (step state (observe new-source) fps (or offset-ms 0))
                             (catch Throwable t
                               (timbre/error t "Problem computing MTC")
                               [initial-state []]))]
          (when (and receiver (seq msgs))
            (try
              (send-messages receiver msgs)
              (when (compare-and-set! send-failing? true false)
                (timbre/info "Sending MTC again."))
              (catch Throwable t
                (when (compare-and-set! send-failing? false true)
                  (timbre/error t "Problem sending MTC, will keep trying quietly.")))))
          (when (not= new-source source)
            (session-log/event! "MTC" (if new-source (str "following player " new-source) "no player to follow")))
          (when (and (:playing? state) (some #(= 0xf0 (first %)) msgs))
            (session-log/event! "MTC" (str "player " new-source " playing from " (codec/format-timecode (:last-full state)))))
          (when (and (:playing? prev) (not (:playing? state)) (:last-full state))
            (session-log/event! "MTC" (str "player " new-source " stopped at " (codec/format-timecode (:last-full state)))))
          (when (seq msgs)
            (reset! status {:source new-source :timecode (or (:latched state) (:last-full state))}))
          (when (and (nil? new-source) (some? source))
            (reset! status {:source nil :timecode nil}))
          (let [next-deadline (+ deadline period-ns)
                now           (System/nanoTime)
                next-deadline (if (< next-deadline now) now next-deadline)]  ; Don't try to catch up after a stall.
            (LockSupport/parkNanos (- next-deadline now))
            (recur state new-source next-deadline))))))
  (reset! status {:source nil :timecode nil})
  (timbre/info "MTC sender stopped.")
  ;; If MTC was turned back on while we were stopping, `start!` saw this thread still alive and
  ;; did not start a new one. Clear it and start again so sending resumes.
  (locking sender-thread
    (when (identical? @sender-thread (Thread/currentThread))
      (reset! sender-thread nil)))
  (start!))

(defn start!
  "Starts sending MTC if the configuration enables it and the sender
  is not already running."
  []
  (when (:enabled? @config)
    (locking sender-thread  ; Not swap!, which could retry and start two threads.
      (let [^Thread existing @sender-thread]
        (when-not (and existing (.isAlive existing))
          (reset! sender-thread (doto (Thread. ^Runnable sender-loop "MTC Sender")
                                  (.setDaemon true)
                                  (.setPriority Thread/MAX_PRIORITY)
                                  (.start))))))))

(defn open-receiver
  "Opens the named MIDI output and returns its receiver, or `nil`."
  [device-name]
  (when device-name
    (try
      (:receiver (midi/midi-out (str "^" (java.util.regex.Pattern/quote device-name) "$")))
      (catch Throwable t
        (timbre/warn t "Unable to open MIDI output for timecode:" device-name)
        nil))))

(defn- output-present?
  "Checks whether a MIDI output with this name is plugged in right now."
  [output-name]
  (boolean (some #(= output-name (.full_name ^MidiChoice %)) (util/get-midi-outputs))))

(defn- close-quietly
  [^Receiver receiver]
  (when receiver
    (try (.close receiver) (catch Throwable t (timbre/debug t "Problem closing MTC output")))))

(defn- drop-receiver!
  "Stops sending to `receiver` (if it is still the configured one) and
  closes it."
  [receiver]
  (swap! config (fn [c] (if (identical? (:receiver c) receiver) (assoc c :receiver nil) c)))
  (close-quietly receiver))

(defn- check-output!
  "One watchdog pass. Notices when the MIDI output was unplugged, or is
  failing after a quick replug, and reopens it as soon as it is back,
  so timecode resumes without anyone touching the settings."
  []
  (let [{:keys [enabled? output-name receiver]} @config]
    (when (and enabled? output-name)
      (let [present? (output-present? output-name)]
        (cond
          (and receiver (not present?))
          (do (drop-receiver! receiver)
              (problems/record! (str "MIDI timecode output \"" output-name
                                     "\" was disconnected. Timecode resumes when it is plugged back in.")))

          (and receiver @send-failing?)  ; Listed again, but our old connection to it is dead.
          (do (drop-receiver! receiver)
              (timbre/info "MIDI timecode output is failing, reopening it."))

          (and (nil? receiver) present?)
          (when-let [new-receiver (open-receiver output-name)]
            (let [[_ now] (swap-vals! config (fn [c]
                                               (if (and (:enabled? c) (nil? (:receiver c))
                                                        (= output-name (:output-name c)))
                                                 (assoc c :receiver new-receiver)
                                                 c)))]
              (if (identical? new-receiver (:receiver now))
                (do (reset! send-failing? false)
                    (timbre/info "MIDI timecode output" output-name "is connected, sending timecode."))
                (close-quietly new-receiver)))))))))

(def ^:private watchdog-ms
  "How often the watchdog checks the MIDI output."
  2000)

(defonce ^:private watchdog-thread (atom nil))

(defn- watchdog-loop
  []
  (try
    (loop []
      (when (:enabled? @config)
        (try
          (check-output!)
          (catch Throwable t
            (timbre/warn t "Problem checking the MIDI timecode output")))
        (Thread/sleep (long watchdog-ms))
        (recur)))
    (catch InterruptedException _))
  (locking watchdog-thread
    (when (identical? @watchdog-thread (Thread/currentThread))
      (reset! watchdog-thread nil))))

(defn- start-watchdog!
  []
  (locking watchdog-thread
    (let [^Thread existing @watchdog-thread]
      (when-not (and existing (.isAlive existing))
        (reset! watchdog-thread (doto (Thread. ^Runnable watchdog-loop "MTC Output Watchdog")
                                  (.setDaemon true)
                                  (.start)))))))

(defn configure!
  "Merges `changes` into the configuration, starting the sender and the
  output watchdog if it is now enabled. Both stop on their own when
  disabled. Returns the configuration as it was just before the change."
  [changes]
  (let [[old _] (swap-vals! config merge changes)]
    (start!)
    (when (:enabled? @config)
      (start-watchdog!))
    old))
