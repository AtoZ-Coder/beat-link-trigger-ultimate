(ns beat-link-trigger.test-mode
  "Test Mode: simulated players for checking the app without CDJs. It
  is always off when the app starts, runs only while no real players
  are online, and ends by itself if real players show up. While it
  runs, the main window shows an amber TEST MODE bar."
  (:require [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.simulator :as simulator]
            [beat-link-trigger.util :as util]
            [seesaw.core :as seesaw]
            [seesaw.mig :as mig]
            [taoensso.timbre :as timbre]))

(defn running?
  "True while Test Mode is simulating players."
  []
  (boolean (simulator/simulating?)))

(defn start!
  "Opens the simulated players chosen in Settings. Call on the Swing
  thread. Refuses while real players are online."
  [parent]
  (cond
    (util/online?)
    (seesaw/alert parent (str "<html>Real players are connected, so Test Mode stays off.<br>"
                              "Test Mode only runs while no players are online.</html>")
                  :title "Test Mode" :type :warning)

    (running?) nil

    :else
    (let [{:keys [test-mode-players test-mode-autoplay?]} (prefs/get-preferences)]
      (timbre/info "Starting Test Mode with" (or test-mode-players 2) "simulated players.")
      (simulator/start-test-session! (or test-mode-players 2) (not (false? test-mode-autoplay?)))
      (seesaw/invoke-later
       (try ((requiring-resolve 'beat-link-trigger.players/show-window) nil nil)
            (catch Throwable t (timbre/error t "Problem showing Waveforms for Test Mode")))))))

(defn stop!
  "Closes every simulated player. Call on the Swing thread."
  []
  (simulator/close-all-simulators))

(defn section
  "The Test Mode part of the Settings tab."
  []
  (let [prefs   (prefs/get-preferences)
        players (seesaw/spinner :model (seesaw/spinner-model (long (or (:test-mode-players prefs) 2))
                                                             :from 2 :to 4 :by 1)
                                :listen [:state-changed
                                         (fn [e] (prefs/update-preferences assoc :test-mode-players
                                                                           (long (seesaw/value e))))])
        play?   (seesaw/checkbox :text "Start with Player 1 playing (master, on air)"
                                 :selected? (not (false? (:test-mode-autoplay? prefs)))
                                 :listen [:action-performed
                                          (fn [e] (prefs/update-preferences assoc :test-mode-autoplay?
                                                                            (boolean (seesaw/value e))))])
        button  (seesaw/button :text "Start Test Mode")
        state   (seesaw/label)
        refresh (fn []
                  (let [on? (running?)]
                    (seesaw/config! button :text (if on? "Stop Test Mode" "Start Test Mode"))
                    (seesaw/config! state :text (cond on?               "<html><b><font color='#ffb000'>TEST MODE ON</font></b></html>"
                                                      (util/online?)    "Off. Real players are online."
                                                      :else             "Off."))
                    (seesaw/config! [players play?] :enabled? (not on?))))]
    (seesaw/listen button :action-performed
                   (fn [_]
                     (try
                       (if (running?) (stop!) (start! (seesaw/to-root button)))
                       (catch Throwable t (timbre/error t "Problem switching Test Mode")))
                     (refresh)))
    (refresh)
    (.start (seesaw/timer (fn [_] (refresh) nil) :delay 500))
    (mig/mig-panel
     :constraints ["insets 0, gap 8 6"]
     :items [[(seesaw/label :text "<html><b>Test Mode</b></html>") "span, wrap"]
             [(seesaw/label :text (str "<html>Simulates CDJs with built-in test tracks (BPM, waveform, beat grid,"
                                       " hot cues A–H) so you can check triggers, rules, Tempo Out and the"
                                       " session log without players.<br>Off at every launch. Ends by itself if"
                                       " real players connect. Outputs send for real.</html>"))
              "span, wmax 520, wrap"]
             [(seesaw/label :text "Simulated players:") "align right"] [players "wrap"]
             ["" ""] [play? "wrap"]
             ["" ""] [button "split 2"] [state "wrap"]])))
