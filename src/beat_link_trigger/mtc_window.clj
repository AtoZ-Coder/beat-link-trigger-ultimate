(ns beat-link-trigger.mtc-window
  "The window that configures MIDI Time Code output: which MIDI port to
  send to, the frame rate, the starting hour, and whether to follow the
  active player or one chosen player. Settings are saved in the
  preferences and restored at startup."
  (:require [beat-link-trigger.ui-scale :as ui-scale]
            [beat-link-trigger.mtc :as mtc]
            [beat-link-trigger.palette :as palette]
            [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.util :as util]
            [beat-link-trigger.tabs :as tabs]
            [seesaw.core :as seesaw]
            [seesaw.mig :as mig]
            [taoensso.timbre :as timbre])
  (:import [beat_link_trigger.util MidiChoice]
           [javax.swing JFrame]))

(defonce ^{:private true :doc "The window, once created."} window (atom nil))

(defonce ^{:private true
           :doc "Applies settings changes one at a time, in the order they were made."}
  apply-agent
  (agent nil :error-mode :continue
         :error-handler (fn [_ t] (timbre/error t "Problem applying MIDI timecode settings"))))

(defn- save-settings
  "Stores the user-facing MTC settings in the preferences."
  []
  (prefs/update-preferences assoc :mtc
                            (select-keys @mtc/config [:enabled? :output-name :fps :offset-ms :follow-active? :player])))

(defn apply-settings!
  "Applies a map of MTC settings (as saved in the preferences), opening
  the MIDI output if needed, and starts sending if enabled."
  [settings]
  (let [{:keys [output-name]} settings
        current               @mtc/config
        ;; Reuse the open output when only the frame rate, hour or player changed, so we
        ;; don't open a new receiver (and leak the old one) on every click.
        reuse?                (and (:receiver current) (= output-name (:output-name current)))
        receiver              (when (and (:enabled? settings) output-name)
                                (if reuse? (:receiver current) (mtc/open-receiver output-name)))]
    ;; Close the output we replaced only after the sender has switched away from it. Take it from
    ;; the swap itself: the watchdog may have reopened the output since we read `current`.
    (when-let [^javax.sound.midi.Receiver old (:receiver (mtc/configure!
                                                          (assoc (select-keys settings [:enabled? :output-name :fps
                                                                                        :offset-ms :follow-active? :player])
                                                                 :receiver receiver)))]
      (when-not (identical? old receiver)
        (try (.close old) (catch Throwable t (timbre/debug t "Problem closing old MTC output")))))))

(defn restore-from-preferences
  "Called at startup: restores saved MTC settings and starts sending if
  they were enabled."
  []
  (when-let [settings (:mtc (prefs/get-preferences))]
    (try
      (apply-settings! settings)
      (catch Throwable t
        (timbre/error t "Problem restoring MIDI timecode settings")))))

(defn- format-timecode
  [{:keys [hours minutes seconds frames]}]
  (format "%02d:%02d:%02d:%02d" hours minutes seconds frames))

(defn- create-window
  []
  (let [cfg        @mtc/config
        outputs    (util/get-midi-outputs)
        current    (first (filter #(= (:output-name cfg) (.full_name ^MidiChoice %)) outputs))
        enabled    (seesaw/checkbox :id :enabled :text "Send MIDI timecode" :selected? (:enabled? cfg))
        output     (seesaw/combobox :id :output :model outputs)
        fps        (seesaw/combobox :id :fps :model [24 25 30])
        hour       (seesaw/spinner :id :hour
                                   :model (seesaw/spinner-model (long (quot (or (:offset-ms cfg) 0) 3600000))
                                                                :from 0 :to 23))
        follow     (seesaw/checkbox :id :follow :text "Follow active player"
                                    :tip "Follow the tempo master while it plays, otherwise the lowest-numbered playing player."
                                    :selected? (:follow-active? cfg))
        player     (seesaw/combobox :id :player :model (range 1 7))
        status     (seesaw/label :id :status :text "Not sending.")
        apply!     (fn [_]
                     (let [^MidiChoice choice (seesaw/selection output)
                           settings           {:enabled?       (seesaw/value enabled)
                                               :output-name    (when choice (.full_name choice))
                                               :fps            (seesaw/selection fps)
                                               :offset-ms      (* 3600000 (long (seesaw/value hour)))
                                               :follow-active? (seesaw/value follow)
                                               :player         (seesaw/selection player)}]
                       (seesaw/config! player :enabled? (not (:follow-active? settings)))
                       (send-off apply-agent (fn [_]
                                               (apply-settings! settings)
                                               (save-settings)
                                               nil))))
        ^JFrame root (seesaw/frame :title "MIDI Timecode Output" :on-close :hide
                                   :content (mig/mig-panel
                                             :constraints ["insets 16 20 16 20, fillx" "[right]8[grow, fill]"]
                                             :items [[enabled "skip 1, wrap"]
                                                     ["MIDI output:" "align right"] [output "wrap"]
                                                     ["Frame rate:" "align right"] [fps "split 2"] ["fps" "wrap"]
                                                     ["Start hour:" "align right"] [hour "wrap"]
                                                     [follow "skip 1, wrap"]
                                                     ["Or follow player:" "align right"] [player "wrap"]
                                                     [status "skip 1, wmin 0, gaptop unrelated"]]))
        _          (util/set-window-icon! root)
        timer      (seesaw/timer (fn [_]
                                   (let [{:keys [source timecode]} @mtc/status
                                         [text color]
                                         (cond
                                           (not (:enabled? @mtc/config)) ["Not sending." palette/muted]
                                           (nil? (:receiver @mtc/config)) ["MIDI output not available." palette/red]
                                           (nil? source) ["Waiting for a playing player." palette/amber]
                                           :else [(str "Player " source "  "
                                                       (if timecode (format-timecode timecode) ""))
                                                  palette/green])]
                                     (seesaw/config! status :text text :foreground color))
                                   nil)
                                 :delay 100)]
    (when current (seesaw/selection! output current))
    (seesaw/selection! fps (if (#{24 25 30} (:fps cfg)) (:fps cfg) 25))
    (seesaw/selection! player (or (:player cfg) 1))
    (seesaw/config! player :enabled? (not (:follow-active? cfg)))
    (doseq [w [enabled follow]] (seesaw/listen w :item-state-changed apply!))
    (doseq [w [output fps player]] (seesaw/listen w :action-performed apply!))
    (seesaw/listen hour :state-changed apply!)
    (seesaw/listen root :window-closed (fn [_] (.stop ^javax.swing.Timer timer)))
    (ui-scale/fit-window! root :mtc-window {:min-w 360 :min-h 260})
    root))

(defn create-tab!
  "Builds the Timecode tab, once. Call on the Swing thread."
  []
  (or @window (reset! window (tabs/adopt! "Timecode" (create-window)))))

(defn show-window
  "Shows the Timecode tab, creating it the first time."
  []
  (seesaw/invoke-later
   (try
     (create-tab!)
     (tabs/select! "Timecode")
     (catch Throwable t
       (timbre/error t "Problem opening MIDI Timecode window")))))
