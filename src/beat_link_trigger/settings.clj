(ns beat-link-trigger.settings
  "Provides the user interface for configuring some Beat Link Trigger
  preferences."
  (:require [beat-link-trigger.ui-scale :as ui-scale]
            [beat-link-trigger.prefs :as prefs]
            [clojure.set :as set]
            [clojure.string :as str]
            [beat-link-trigger.tabs :as tabs]
            [beat-link-trigger.test-mode :as test-mode]
            [seesaw.core :as seesaw]
            [seesaw.mig :as mig]
            [taoensso.timbre :as timbre])
  (:import [java.awt.event ItemEvent]
           [javax.swing JFrame]
           [org.deepsymmetry.beatlink.data WaveformFinder WaveformFinder$WaveformStyle]))

(defonce ^{:private true
           :doc "Holds the frame allowing the user to adjust preferences."}
  settings-window
  (atom nil))

(def ^WaveformFinder waveform-finder
  "A convenient reference to the [Beat Link
  `WaveformFinder`](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/data/WaveformFinder.html)
  singleton."
  (WaveformFinder/getInstance))

(def wave-names
  "A map from the supported waveform styles to their descriptive
  names."
  {WaveformFinder$WaveformStyle/RGB        "RGB"
   WaveformFinder$WaveformStyle/THREE_BAND "3-Band"
   WaveformFinder$WaveformStyle/BLUE       "Blue"})

(def wave-styles
  "A map from descriptive name to the corresponding waveform style."
  (set/map-invert wave-names))

(defn- create-window
  "Builds an interface in which the user can adjust preferences."
  []
  (let [^JFrame root   (seesaw/frame :title "Beat Link Trigger Settings" :on-close :dispose :resizable? true)
          defaults       (prefs/get-preferences)
          settings-panel (mig/mig-panel
                          :constraints ["insets 16 20 16 20"]
                          :items [[(seesaw/label :text "User Interface Theme:") "align right"]
                                  [(seesaw/combobox :id :theme
                                                    :model (sort (keys prefs/ui-themes))
                                                    :selected-item (prefs/ui-names
                                                                    (:ui-theme defaults :ultimate))
                                                    :listen [:item-state-changed
                                                             (fn [^ItemEvent e]
                                                               (when (= (.getStateChange e) ItemEvent/SELECTED)
                                                                 (prefs/update-preferences assoc :ui-theme (prefs/ui-themes (seesaw/value e)))
                                                                 (prefs/set-ui-theme)))])
                                   "wrap"]
                                  [(seesaw/label :text "User Interface Mode:") "align right"]
                                  [(seesaw/combobox :model ["Light" "Dark" "System"]
                                                    :selected-item (str/capitalize (name (:ui-mode defaults :dark)))
                                                    :listen [:item-state-changed
                                                             (fn [^ItemEvent e]
                                                               (when (= (.getStateChange e) ItemEvent/SELECTED)
                                                                 (prefs/update-preferences assoc :ui-mode (keyword (str/lower-case (seesaw/value e))))
                                                                 (prefs/set-ui-theme)))])
                                   "wrap unrelated"]
                                  [(seesaw/label :text "Waveform Style:") "align right"]
                                  [(seesaw/combobox :id :waveform-style
                                                    :model ["RGB" "3-Band" "Blue"]
                                                    :selected-item (:waveform-style defaults "3-Band")
                                                    :listen [:item-state-changed
                                                             (fn [^ItemEvent e]
                                                               (when (= (.getStateChange e) ItemEvent/SELECTED)
                                                                 (let [style (get wave-styles (seesaw/value e))]
                                                                   (prefs/update-preferences assoc :waveform-style (seesaw/value e))
                                                                   (.setPreferredStyle waveform-finder style))))])
                                   "wrap unrelated"]
                                  [(seesaw/separator) "span, growx, wrap unrelated"]
                                  [(test-mode/section) "span, wrap"]])]
      (reset! settings-window root)
      (seesaw/listen root :window-closed (fn [_] (reset! settings-window nil)))
      (seesaw/config! root :content settings-panel)
      (ui-scale/fit-window! root :settings {:min-w 320 :min-h 200})
      root))

(defn create-tab!
  "Builds the Settings tab, once. Call on the Swing thread."
  []
  (locking settings-window
    (when-not @settings-window
      (tabs/adopt! "Settings" (create-window)))))

(defn show-dialog
  "Shows the Settings tab, creating it the first time."
  []
  (seesaw/invoke-later
   (create-tab!)
   (tabs/select! "Settings")))
