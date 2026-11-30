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
            [taoensso.timbre :as timbre])
  (:import [java.util.concurrent.locks LockSupport]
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

(defn configure!
  "Merges `changes` into the configuration, starting the sender if it
  is now enabled. The sender stops on its own when disabled."
  [changes]
  (swap! config merge changes)
  (start!))
