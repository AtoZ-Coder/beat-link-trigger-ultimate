(ns beat-link-trigger.simulator
  "Provides shallow playback simulation when BLT is offline."
  (:require [beat-link-trigger.sim-feed :as sim-feed]
            [beat-link-trigger.ui-scale :as ui-scale]
            [beat-link-trigger.util :as util]
            [clojure.set :as set]
            [seesaw.core :as seesaw]
            [seesaw.mig :as mig]
            [taoensso.timbre :as timbre])
  (:import [beat_link_trigger.waveform SharpWaveformPreviewComponent]
           [org.deepsymmetry.beatlink BeatListener DeviceUpdateListener]
           [org.deepsymmetry.beatlink.data BeatGrid CueList CueList$Entry SignatureUpdate TrackPositionUpdate
            WaveformPreviewComponent]
           [org.deepsymmetry.electro Metronome]
           [java.awt Dimension Font Graphics2D GraphicsEnvironment]
           [java.awt.event MouseEvent]
           [javax.swing JButton JCheckBox JComponent JFrame UIManager]))

(defonce ^{:private true
           :doc "The open simulator windows, keyed by their UUID."}
  simulators
  (atom {}))

(defonce ^{:private true
           :doc "The single Playback Simulator window, which stacks one deck
  panel per simulated player. Holds a map with the `:frame`, the
  `:decks` panel, and the `:packed-size` the window had after it was
  last packed, or `nil` when no simulators are open. Each simulator's
  `:frame` entry is its deck panel within this window."}
  host-window
  (atom nil))

(def ^:dynamic *closing-all*
  "Used during the process of closing all simulator windows due to going
  online to let them know not to worry about handing off Master status."
  false)

(defn simulating?
  "Checks whether there are currently any simulator windows open."
  []
  (not-empty @simulators))

(defn for-player
  "Returns the simulator window with the specified player number, if one
  is open."
  [player]
  (->> (vals @simulators)
       (filter #(= (:player %) player))
       first))

(defn- build-beat
  "Creates the CDJ beat object to represent our current simulation state."
  [{:keys [pitch player time track]}]
  (let [{:keys [^BeatGrid grid]} track
        chosen-beat              (.findBeatAtTime grid time)]
    (util/simulate-beat {:beat          (if (pos? chosen-beat)
                                          (.getBeatWithinBar grid chosen-beat)
                                          0)
                         :device-number player
                         :bpm           (* pitch (.getBpm grid (if (pos? chosen-beat) chosen-beat 1)))
                         :pitch         (Math/round (* pitch 1048576.0))})))

(defn- build-cdj-status
  "Creates the CDJ status object to represent our current simulation state."
  [{:keys [master on-air pitch player playing sync time track]}]
  (let [{:keys [^BeatGrid grid]} track
        chosen-beat              (.findBeatAtTime grid time)]
    (util/simulate-player-status {:bb            (if (pos? chosen-beat)
                                                   (.getBeatWithinBar grid chosen-beat)
                                                   0)
                                  :beat          (if (pos? chosen-beat) chosen-beat 0)
                                  :device-number player
                                  :bpm           (* pitch (.getBpm grid (if (pos? chosen-beat) chosen-beat 1)))
                                  :pitch         (Math/round (* pitch 1048576.0))
                                  :d-r           player
                                  :s-r           2
                                  :t-r           1
                                  :rekordbox     (or (get-in track [:metadata :id]) 42)
                                  :f             (unchecked-byte (apply + (filter identity [0x84
                                                                                            (when playing 0x40)
                                                                                            (when master 0x20)
                                                                                            (when sync 0x10)
                                                                                            (when on-air 0x8)])))})))

(defn- player-menu-model
  "Returns the available player numbers this simulator can choose."
  [uuid]
  (let [state     @simulators
        simulator (get state uuid)
        used      (set (map :player (vals state)))]
    (sort (set/union (set (remove used (map inc (range 6)))) #{(:player simulator)}))))

(defn- recompute-player-models
  "Updates the player combo-boxes of all open windows to reflect the
  current state of the other windows."
  []
  (doseq [simulator (vals @simulators)]
    (let [combo   (seesaw/select (:frame simulator) [:#player])
          current (seesaw/selection combo)]
      (swap! simulators assoc-in [(:uuid simulator) :adjusting] true)
      (seesaw/config! combo :model (player-menu-model (:uuid simulator)))
      (seesaw/selection! combo current)
      (swap! simulators update (:uuid simulator) dissoc :adjusting))))

(defn- update-tempo
  "Compute the current effective tempo and display it in the simulator
  window."
  [uuid]
  (when-let [simulator (get @simulators uuid)]  ; Don't crash if the window has been closed.
    (when-not (or (:closing simulator) (:partial simulator))  ; Or if window is in a weird state.
      (let [{:keys [frame pitch time track]} simulator
            ^BeatGrid grid                   (:grid track)
            beat                             (.findBeatAtTime grid time)
            track-tempo                      (/ (.getBpm grid (if (pos? beat) beat 1)) 100.0)
            display-tempo                    (format "%.1f" (* pitch track-tempo))]
        (when (not= display-tempo (:last-tempo-displayed simulator))
          (swap! simulators assoc-in [uuid :last-tempo-displayed] display-tempo)
          (seesaw/invoke-later
            (seesaw/text! (seesaw/select frame [:#bpm]) display-tempo)))))))

(defonce ^:private stopping-for-online (atom false))

(defn- publish-players!
  "Tells `sim-feed` what each simulated player is doing now."
  []
  (reset! sim-feed/players
          (into {} (for [{:keys [player partial closing] :as sim} (vals @simulators)
                         :when (and player (not partial) (not closing))]
                     [(long player) (assoc (select-keys sim [:playing :on-air :master :pitch :time :track])
                                           :status (:latest-status sim))]))))

(defn- simulator-tick
  "Send shallow simulation events when appropriate. Called frequently by
  `simulator-loop`, below. A separate function so it can be redefined
  without having to kill and recreate the thread for changes to take
  effect during development."
  []
  (doseq [simulator (vals @simulators)]
    (when (and (:playing simulator) (not (:partial simulator)))
      (let [new-time (Metronome/.getBeat (:metronome simulator))]
        (if (> (.toSeconds java.util.concurrent.TimeUnit/MILLISECONDS new-time)
                 (get-in simulator [:track :metadata :duration]))
          (when-not *closing-all* (seesaw/invoke-now (JButton/.doClick (seesaw/select (:frame simulator) [:#play]))))
          (swap! simulators assoc-in [(:uuid simulator) :time] new-time))))
    (update-tempo (:uuid simulator))
    (let [{:keys [last-status last-repaint player playing
                  ^WaveformPreviewComponent preview time
                  track uuid]}     (get @simulators (:uuid simulator))
          {:keys [^BeatGrid grid]} track
          now                      (System/nanoTime)]
      (when (and player (not (:partial simulator)))
        (let [elapsed (.toMillis java.util.concurrent.TimeUnit/NANOSECONDS (- now (or last-repaint 0)))]
          (when (>= elapsed 33)  ; Update the time displays thirty times per second, like player windows.
            (swap! simulators assoc-in [uuid :last-repaint] now)
            (seesaw/invoke-later
              (.setPlaybackState preview player time playing)
              (seesaw/repaint! (:time-canvases simulator)))))
        (let [elapsed (.toMillis java.util.concurrent.TimeUnit/NANOSECONDS (- now (or last-status 0)))]
          (let [target-beat (.findBeatAtTime grid time)]
            (when (and playing (pos? target-beat) (not= (:sent-beat simulator) target-beat)
                       (< (- time (.getTimeWithinTrack grid target-beat)) 10))
              ;; It is time to send a simulated beat packet for this player.
              (binding [util/*simulating* (assoc track :time time :beat target-beat)]
                (let [beat (build-beat simulator)
                      tpu  (TrackPositionUpdate. (System/nanoTime) time target-beat true playing
                                                 (:pitch simulator) false grid)]
                  (swap! simulators update (:uuid simulator)
                         (fn [sim] (assoc sim :sent-beat target-beat :latest-beat beat :latest-tpu tpu)))
                  (let [^BeatListener listener @(requiring-resolve 'beat-link-trigger.triggers/beat-listener)]
                  (try
                    (.newBeat listener beat)
                    (catch Throwable t
                      (timbre/error t "Problem delivering simulated beat to Triggers."))))
                  (sim-feed/publish! :beat beat)))))
          (when (or (>= elapsed 50) (:closing simulator))
            ;; It's time to send another simulated status packet for this player.
            (binding [util/*simulating* (assoc track :time time)]
              (let [status (build-cdj-status simulator)
                    tpu    (TrackPositionUpdate. (System/nanoTime) time (.findBeatAtTime grid time)
                                                 false playing (:pitch simulator) false grid)]
                (swap! simulators update (:uuid simulator)
                       (fn [sim]
                         (assoc sim :latest-status status
                                :latest-tpu tpu)))
                (let [^DeviceUpdateListener listener @(requiring-resolve 'beat-link-trigger.triggers/status-listener)]
                  (try
                    (.received listener status)
                    (catch Throwable t
                      (timbre/error t "Problem delivering simulated status to Triggers."))))
                (sim-feed/publish! :status status)))
            (swap! simulators assoc-in [uuid :last-status] now))))
      (when (:closing simulator)
        (seesaw/invoke-now
         (swap! simulators dissoc uuid)
         (recompute-player-models)
         ((requiring-resolve 'beat-link-trigger.triggers/rebuild-all-device-status))
         ((requiring-resolve 'beat-link-trigger.simulator/remove-deck!) (:frame simulator))))))
  (publish-players!)
  (when (and (simulating?) (util/online?) (not @stopping-for-online))
    ;; Real players showed up and we went online: Test Mode must never mix with a live show.
    (reset! stopping-for-online true)
    (timbre/warn "Went online with real players, ending Test Mode.")
    (sim-feed/publish! :note "Real players found, Test Mode ended")
    (seesaw/invoke-later
     (try ((requiring-resolve 'beat-link-trigger.simulator/close-all-simulators))
          (finally (reset! stopping-for-online false))))))

(defn- simulator-loop
  "The main loop of the daemon thread that sends shallow playback
  simulation events when appropriate."
  []
  (loop []
    (try
      (simulator-tick)
      (catch Throwable t
        (timbre/error t "Problem during shallow playback simulation.")))
    (Thread/sleep (if (simulating?) 1 250))
    (recur)))

(defonce ^{:private true
           :doc "Holds the thread which generates shallow playback simulation events."}
  simulator-thread
  (atom nil))

;; Used to represent one of the sample tracks available for simulation
(defrecord SampleChoice [number signature]
  Object
  (toString [_]
    (let [samples @@(requiring-resolve 'beat-link-trigger.sim-data/sample-track-data)]
      (get-in samples [number :metadata :title]))))

(defn- choose-simulator-player
  "Finds the first player number that has not yet been used by a
  simulator."
  []
  (let [used (set (map :player (vals @simulators)))]
    (first (remove used (map inc (range 6))))))

(defn track-menu-model
  "Returns the available tracks this simulator can choose: the sample
  tracks embedded in the app."
  []
  (mapv (fn [[n data]]
          (SampleChoice. n (:signature data)))
        @@(requiring-resolve 'beat-link-trigger.sim-data/sample-track-data)))

(defn- jump!
  "Moves simulator `uuid` to `target-time` ms into its track."
  [uuid target-time]
  (when-let [simulator (get @simulators uuid)]
    (let [limit       (* 1000 (long (or (get-in simulator [:track :metadata :duration]) 0)))
          target-time (long (max 0 (min target-time (max 0 (- limit 1000)))))]
      (Metronome/.jumpToBeat (:metronome simulator) target-time)
      (swap! simulators update uuid assoc :time target-time :sent-beat nil))))

(defn- jump-bars!
  "Moves simulator `uuid` by `bars` bars (negative goes back), landing
  on a beat of the grid."
  [uuid bars]
  (when-let [{:keys [time track]} (get @simulators uuid)]
    (let [^BeatGrid grid (:grid track)
          beat           (max 1 (.findBeatAtTime grid time))
          target         (max 1 (min (.-beatCount grid) (+ beat (* 4 bars))))]
      (jump! uuid (.getTimeWithinTrack grid (int target))))))

(defn- hot-cue-buttons
  "One button per hot cue of the track (A, B, C...), each jumping to its cue."
  [uuid ^CueList cue-list]
  (if-let [entries (seq (sort-by #(.hotCueNumber ^CueList$Entry %)
                                 (filter #(pos? (.hotCueNumber ^CueList$Entry %))
                                         (some-> cue-list .entries))))]
    (for [^CueList$Entry e entries]
      (let [letter (str (char (+ 64 (.hotCueNumber e))))
            secs   (quot (.cueTime e) 1000)]
        (seesaw/button :text letter :tip (format "Jump to hot cue %s (%d:%02d)" letter (quot secs 60) (mod secs 60))
                       :listen [:action-performed (fn [_] (jump! uuid (.cueTime e)))])))
    [(seesaw/label :text "This track has no hot cues.")]))

(defn- handle-preview-press
  "Processes a mouse press over the waveform preview in a simulator
  window. Updates our current position to that point in the track."
  [uuid ^WaveformPreviewComponent component ^MouseEvent e]
  (let [point       (.getPoint e)
        target-time (.getTimeForX component (.-x point))]
    (jump! uuid target-time)))

(defn- set-simulation-data
  "Given the track menu choice, finds and records the appropriate data
  for simulation of that track."
  [uuid choice]
  (let [data (util/data-for-simulation :entry (:number choice))
        old  (get-in @simulators [uuid :preview])]
    (swap! simulators update uuid (fn [simulator]
                                    (-> simulator
                                        (assoc :track (merge data (select-keys choice [:signature])))
                                        (assoc :time 0))))
    (let [preview                  (seesaw/select (get-in @simulators [uuid :frame]) [:#preview])
          component                (SharpWaveformPreviewComponent. (:preview data) (get-in data [:metadata :duration])
                                                              (:cue-list data))
          {:keys [song-structure]} data]
      (.setSongStructure component song-structure)
      (.setBeatGrid component (:grid data))
      (seesaw/listen component
                     :mouse-pressed (fn [e] (handle-preview-press uuid component e)))
      (if old
        (seesaw/replace! preview old component)
        (seesaw/config! preview :center component))
      (when-let [^CueList cue-list (:cue-list data)]
        (when-let [^CueList$Entry first-cue (first (.-entries cue-list))]
          (swap! simulators assoc-in [uuid :time] (.-cueTime first-cue))))
      (let [cues (seesaw/select (get-in @simulators [uuid :frame]) [:#cues])]
        (seesaw/config! cues :items (hot-cue-buttons uuid (:cue-list data)))
        (.revalidate ^JComponent cues))
      (sim-feed/publish! :track {:player (get-in @simulators [uuid :player])
                                 :title  (get-in data [:metadata :title])
                                 :artist (get-in data [:metadata :artist])})
      (swap! simulators update uuid (fn [simulator] (-> simulator
                                                        (assoc :preview component)
                                                        (dissoc :partial)))))
    (update-tempo uuid)))

(defn- handle-play-toggle
  "Respond to someone clicking the Play button."
  [uuid]
  (let [simulator (get @simulators uuid)
        playing?  (not (:playing simulator))]
    (seesaw/config! (seesaw/select (:frame simulator) [:#track]) :enabled? (not playing?))
    (seesaw/text! (seesaw/select (:frame simulator) [:#play]) (if playing? "Pause" "Play"))
    (when-not *closing-all*
      (if playing?
        (do
          (Metronome/.jumpToBeat (:metronome simulator) (:time simulator))  ; Pick up our metronome at the current time.
          ;; If there isn't another tempo master, we are now it.
          (when (empty? (filter (fn [candidate] (and (:playing candidate) (:master candidate)
                                                     (not= uuid (:uuid candidate))))
                                (vals @simulators)))
            (when-not (:master simulator)
              (JCheckBox/.doClick (seesaw/select (:frame simulator) [:#master])))))
        (when (:master simulator)  ; See if there is another playing simulator to hand master status over to.
          (when-let [other (first (filter (fn [candidate] (and (:playing candidate) (not= uuid (:uuid candidate))))
                                          (vals @simulators)))]
            (JCheckBox/.doClick (seesaw/select (:frame other) [:#master]))))))
    (swap! simulators assoc-in [uuid :playing] playing?)))

(defn- paint-time
  "Draws time information for a simulator. Arguments are the simulator
  uuid, a boolean flag indicating we are drawing remaining time, the
  component being drawn, and the graphics context in which drawing is
  taking place."
  [uuid remain c ^Graphics2D g]
  (when-let [player (get-in @simulators [uuid :player])]
    (let [s              (double (get-in @simulators [uuid :scale] 1.0))
          ^Graphics2D g2 (.create g)]
      (try
        (.scale g2 s s)
        ((requiring-resolve 'beat-link-trigger.players/paint-time) player remain true c g2)
        (finally
          (.dispose g2))))))

(defn build-simulator-panel
  "Creates the UI of the simulator window, once its basic configuration
  has been set up."
  [uuid time-canvas remain-canvas]
  (let [simulator (get @simulators uuid)]
    (mig/mig-panel
     :items [["Player:"]
             [(seesaw/combobox :id :player :model (player-menu-model uuid)
                               :selected-item (:player simulator)
                               :listen [:item-state-changed
                                        (fn [e]
                                          (let [chosen (seesaw/selection e)]
                                            (swap! simulators assoc-in [uuid :player] chosen)
                                            (when-not (get-in @simulators [uuid :adjusting])
                                              (recompute-player-models))))])]
             [(seesaw/checkbox :id :on-air :text "On-Air" :selected? true
                               :listen [:action-performed #(swap! simulators assoc-in [uuid :on-air]
                                                                  (seesaw/value %))])]
             [(seesaw/checkbox :id :master :text "Master"
                               :listen [:action-performed
                                        (fn [e]
                                          (let [master? (seesaw/value e)]
                                            (swap! simulators assoc-in [uuid :master] master?)
                                            (when master?
                                              (doseq [simulator (vals @simulators)]
                                                (when (and (:master simulator) (not= uuid (:uuid simulator)))
                                                  (JCheckBox/.doClick
                                                   (seesaw/select (:frame simulator) [:#master])))))))])]
             [(seesaw/button :id :play :text "Play"
                             :listen [:action-performed (fn [_] (handle-play-toggle uuid))])]
             ["Pitch:" "gap 20"]
             [(seesaw/slider :id :pitch :orientation :horizontal :value 0 :min -50 :max 50
                             :listen [:state-changed
                                      (fn [e]
                                        (let [pitch                (+ 1.0 (/ (seesaw/value e) 100.0))
                                              ^Metronome metronome (get-in @simulators [uuid :metronome])]
                                          (swap! simulators assoc-in [uuid :pitch] pitch)
                                          (.setTempo metronome
                                                     (* pitch (.toMillis java.util.concurrent.TimeUnit/MINUTES 1)))
                                          (update-tempo uuid)))])
              "width 150"]
             ["BPM:"]
             [(seesaw/label :id :bpm :text "128.0")]
             [(seesaw/button :id :close :text "Close"
                             :tip "Stop simulating this player and remove it from the window."
                             :listen [:action-performed (fn [_]
                                                          (when-let [f (get-in @simulators [uuid :close-fn])]
                                                            (f)))])
              "gapleft push, wrap"]

             ["Track:"]
             [(seesaw/combobox :id :track :model (track-menu-model)
                               :listen [:item-state-changed
                                        (fn [e]
                                          (let [chosen (seesaw/selection e)]
                                            (set-simulation-data uuid chosen)))])
              "spanx, wrap"]

             ["Hot cues:"]
             [(seesaw/flow-panel :id :cues :align :left :hgap 4 :vgap 0) "spanx, split 4"]
             [(seesaw/button :text "◀ 4 bars" :tip "Jump back 4 bars."
                             :listen [:action-performed (fn [_] (jump-bars! uuid -4))]) "gapleft push"]
             [(seesaw/button :text "4 bars ▶" :tip "Jump ahead 4 bars."
                             :listen [:action-performed (fn [_] (jump-bars! uuid 4))]) "wrap"]

             [time-canvas "spanx, split 3"]
             [" " "growx"]
             [remain-canvas "wrap"]

             [(seesaw/border-panel :id :preview) "spanx, grow, push, wmin 400, width 640, hmin 80, wrap"]])))

;; The Playback Simulator window. Every simulated player is a deck
;; stacked in one resizable window. The decks share its height
;; equally, so maximizing the window or adding and removing players
;; makes each deck fill its share: the waveform stretches, and the
;; time and tempo displays scale up to match.

(def ^:private max-deck-scale
  "The largest scale at which deck time and tempo displays are drawn."
  3.0)

(defn- scale-decks!
  "Scales the time displays and tempo label of each deck to suit the
  space it has been given, relative to its natural size."
  []
  (doseq [simulator (vals @simulators)]
    (let [^JComponent panel (:frame simulator)
          [nat-w nat-h]     (:natural simulator)]
      (when (and panel nat-w (pos? (.getHeight panel)))
        (let [fit (min (/ (.getWidth panel) (double nat-w)) (/ (.getHeight panel) (double nat-h)))
              s   (max 1.0 (min max-deck-scale (/ (Math/floor (* 10.0 fit)) 10.0)))]
          (when (not= s (:scale simulator))
            (swap! simulators assoc-in [(:uuid simulator) :scale] s)
            (doseq [^JComponent c (:time-canvases simulator)]
              (.setPreferredSize c (Dimension. (int (Math/round (* 140.0 s))) (int (Math/round (* 40.0 s))))))
            (let [^Font base (UIManager/getFont "Label.font")]
              (seesaw/config! (seesaw/select panel [:#bpm])
                              :font (.deriveFont base Font/BOLD (float (* (.getSize2D base) s)))))
            (.revalidate panel)
            (.repaint panel)))))))

(defn- host-user-sized?
  "Checks whether the user has maximized or resized the simulator
  window away from the size we last packed it to."
  [^JFrame frame]
  (or (ui-scale/maximized? frame)
      (let [packed (:packed-size @host-window)]
        (and packed (not= packed (.getSize frame))))))

(defn- fit-host!
  "Lays the simulator window out again after a deck was added or
  removed. Unless the user has sized the window themselves, it is
  resized to hold the decks at their natural height, at least as wide
  as a good share of the screen, and no larger than the screen."
  []
  (when-let [{:keys [^JFrame frame]} @host-window]
    (.revalidate (.getContentPane frame))
    (when-not (host-user-sized? frame)
      (seesaw/pack! frame)
      (let [bounds (.getMaximumWindowBounds (GraphicsEnvironment/getLocalGraphicsEnvironment))
            width  (min (.width bounds) (max (.getWidth frame) (int (* 0.6 (.width bounds)))))
            height (min (.height bounds) (.getHeight frame))]
        (.setSize frame (int width) (int height))
        (swap! host-window assoc :packed-size (.getSize frame))))
    (.repaint frame)
    (scale-decks!)))

(defn- ensure-host!
  "Returns the Playback Simulator window, creating it if needed."
  ^JFrame []
  (if-let [{:keys [frame]} @host-window]
    frame
    (let [^JFrame frame (seesaw/frame :title "TEST MODE — Simulated Players (not live)" :on-close :nothing)
          decks         (seesaw/grid-panel :columns 1 :vgap 4)
          banner        (doto (seesaw/label :halign :center
                                            :text (str "<html><b>TEST MODE</b> · these players are simulated. "
                                                       "Triggers, rules and Tempo Out send for real.</html>")
                                            :foreground java.awt.Color/BLACK
                                            :background (java.awt.Color. 0xffb000)
                                            :border (javax.swing.BorderFactory/createEmptyBorder 6 10 6 10))
                          (.setOpaque true))
          timer         (doto (javax.swing.Timer. 120 (reify java.awt.event.ActionListener
                                                        (actionPerformed [_this _] (scale-decks!))))
                          (.setRepeats false))]
      (seesaw/config! frame :content (seesaw/border-panel :north banner :center decks))
      (.setMinimumSize frame (Dimension. 480 200))
      (seesaw/listen frame :window-closing (fn [_]
                                             (doseq [simulator (vals @simulators)]
                                               ((:close-fn simulator)))))
      (seesaw/listen frame :component-resized (fn [_] (.restart timer)))
      (.addWindowStateListener frame (reify java.awt.event.WindowStateListener
                                       (windowStateChanged [_this _] (.restart timer))))
      (reset! host-window {:frame frame :decks decks})
      (sim-feed/publish! :note "Test Mode started")
      (fit-host!)
      ;; Open on the display it was last on, maximized if it was, and keep track of later moves.
      (ui-scale/restore-window frame :playback-simulator
                               @@(requiring-resolve 'beat-link-trigger.triggers/trigger-frame))
      (ui-scale/remember-window frame :playback-simulator false)
      frame)))

(defn- add-deck!
  "Adds a simulator deck panel to the Playback Simulator window and
  shows it."
  [deck]
  (let [frame (ensure-host!)]
    (seesaw/add! (:decks @host-window) deck)
    (fit-host!)
    (seesaw/show! frame)))

(defn remove-deck!
  "Removes a closed simulator's deck panel from the Playback Simulator
  window, closing the window when no decks are left."
  [deck]
  (when-let [{:keys [^JFrame frame decks]} @host-window]
    (seesaw/remove! decks deck)
    (if (empty? @simulators)
      (do
        (reset! host-window nil)
        (sim-feed/publish! :note "Test Mode ended")
        (.dispose frame))
      (fit-host!))))

(defn- create-simulator
  "Creates a new shallow playback simulator. Takes a reference to the
  menu item which invokes this, so it can be disabled when all
  possible device numbers already have simulators created for them."
  ([simulate-item] (create-simulator simulate-item {}))
  ([simulate-item {:keys [track-index on-air?] :or {on-air? true}}]
  (let [uuid          (java.util.UUID/randomUUID)
        root          (atom nil)  ; Will hold the deck panel once it has been built.
        player        (choose-simulator-player)
        close-fn      (fn []
                        (when (get-in @simulators [uuid :playing])
                          (seesaw/invoke-now (JButton/.doClick (seesaw/select @root [:#play]))))
                        (swap! simulators assoc-in [uuid :closing] true)
                        (when simulate-item (seesaw/config! simulate-item :enabled? true))
                        false)
        metronome     (Metronome.)
        time-canvas   (seesaw/canvas :id :time :size [140 :by 40] :opaque? false
                                     :paint (partial paint-time uuid false))
        remain-canvas (seesaw/canvas :id :remain :size [140 :by 40] :opaque? false
                                     :paint (partial paint-time uuid true))
        created       (swap! simulators assoc uuid
                             {:uuid          uuid
                              :partial       true
                              :player        player
                              :sync          false
                              :master        false
                              :on-air        (boolean on-air?)
                              :playing       false
                              :pitch         1.0
                              :scale         1.0
                              :time          0
                              :time-canvases [time-canvas remain-canvas]
                              :metronome     metronome
                              :close-fn      close-fn})]
    (.setTempo metronome (double (.toMillis java.util.concurrent.TimeUnit/MINUTES 1)))
    (let [^JComponent deck (build-simulator-panel uuid time-canvas remain-canvas)
          ^Dimension size  (.getPreferredSize deck)]
      (reset! root deck)
      (swap! simulators update uuid assoc :frame deck :natural [(.getWidth size) (.getHeight size)]))
    (recompute-player-models)
    (seesaw/selection! (seesaw/select @root [:#on-air]) (boolean on-air?))
    (let [combo (seesaw/select @root [:#track])
          model (track-menu-model)]
      (when (and track-index (seq model))
        (seesaw/selection! combo (nth model (mod track-index (count model)))))
      (set-simulation-data uuid (seesaw/selection combo)))
    (add-deck! @root)
    ((requiring-resolve 'beat-link-trigger.triggers/rebuild-all-device-status))
    (when (= (count created) 1)
      ;; Start up our event-sending thread if it doesn't already exist.
      (swap! simulator-thread (fn [existing]
                                (or existing
                                    (let [thread (Thread. #(simulator-loop) "Shallow Playback Simulator")]
                                      (.setDaemon thread true)
                                      (.start thread)
                                      thread)))))
    (when (and simulate-item (>= (count created) 6))
      ;; We have simulators for all six legal player numbers, so disable the menu that crates new ones.
      (seesaw/config! simulate-item :enabled? false))
    uuid)))

(defn start-test-session!
  "Test Mode: opens `n` simulated players (2 to 4), alternating the
  built-in test tracks. With `play?`, Player 1 starts playing as tempo
  master and on air, and the others wait paused and off air, like the
  start of a set. Call on the Swing thread, while offline."
  [n play?]
  (let [n (max 2 (min 4 (long n)))]
    (dotimes [i n]
      (when (choose-simulator-player)
        (let [uuid (create-simulator nil {:track-index i :on-air? (or (not play?) (zero? i))})]
          (when (and play? (zero? i))
            (when-let [deck (get-in @simulators [uuid :frame])]
              (JButton/.doClick (seesaw/select deck [:#play])))))))))


(defn build-simulator-action
  "Creates the menu action to open a shallow playback simulator window.
   Takes a reference to the menu item which invokes it, so that can be
  disabled when all possible device numbers already have simulators
  created for them."
  [simulate-item]
  (seesaw/action :handler (fn [_] (create-simulator simulate-item))
                 :name "New Playback Simulator"
                 :tip "Open a window that offers a shallow simulation of a CDJ playing a track."))

(defn close-all-simulators
  "Close any open simulator windows. Invoked when Beat Link Trigger is
  going online."
  []
  (binding [*closing-all* true]
    (doseq [simulator (vals @simulators)]
      (try
        ((:close-fn simulator))
        (catch Throwable t
          (timbre/error t "Problem focre closing simulator while going online"))))))
