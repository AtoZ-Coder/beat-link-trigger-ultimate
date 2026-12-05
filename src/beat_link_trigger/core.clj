(ns beat-link-trigger.core
  "Top level organization for starting up the interface, logging, and
  managing online presence."
  (:require [beat-link-trigger.keep-awake :as keep-awake]
            [beat-link-trigger.logs :as logs]
            [beat-link-trigger.menus :as menus]
            [beat-link-trigger.dj-chat-window :as dj-chat-window]
            [beat-link-trigger.mixer :as mixer]
            [beat-link-trigger.mtc-window :as mtc-window]
            [beat-link-trigger.tempo-out-window :as tempo-out-window]
            [beat-link-trigger.network-log :as network-log]
            [beat-link-trigger.metadata-guard :as metadata-guard]
            [beat-link-trigger.session-log :as session-log]
            [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.settings :as settings]
            [beat-link-trigger.triggers :as triggers]
            [beat-link-trigger.autosave :as autosave]
            [beat-link-trigger.ui-scale :as ui-scale]
            [beat-link-trigger.util :as util :refer [in-core-ns in-triggers-ns]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [seesaw.core :as seesaw]
            [taoensso.timbre :as timbre])
  (:import [org.deepsymmetry.beatlink DeviceFinder VirtualCdj]))

(def ^DeviceFinder device-finder
  "A convenient reference to the [Beat Link
  `DeviceFinder`](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/DeviceFinder.html)
  singleton."
  (DeviceFinder/getInstance))

(def ^VirtualCdj virtual-cdj
  "A convenient reference to the [Beat Link
  `VirtualCdj`](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/VirtualCdj.html)
  singleton."
  (VirtualCdj/getInstance))

(def dynamic-class-loader
  "The class loader that supports dynamic additions, for users to be
  able to pull in new dependencies. This gets initialized in `start`."
  (atom nil))

(defn finish-startup
  "Called at startup to set up the Triggers window."
  [_options]
  (autosave/restore-latest!)  ; Before anything reads the preferences.
  (session-log/restore-from-preferences)  ; Keep recording across a restart.
  (metadata-guard/start!)  ; Keeps track info loading for every player.
  (seesaw/invoke-now
   (.setContextClassLoader (Thread/currentThread) @dynamic-class-loader)  ; This is getting reset somewhere.
   (triggers/start))
  (mtc-window/restore-from-preferences)
  (tempo-out-window/restore-from-preferences)
  (mixer/start!)
  (dj-chat-window/restore-from-preferences)
  ;; Open Player Status right away, in front. It shows that players are offline until they appear.
  (when (triggers/player-status-on-launch?)
    (triggers/show-player-status)))

(defn start
  "Set up logging, set up our user interface look-and-feel, then make
  sure we can start the [[virtual-cdj]]. If all went well, present the
  Triggers interface. Called when jar startup has detected a
  recent-enough Java version to succcessfully load this namespace, and
  that passes the parsed command-line options."
  ([]
   (start {}))
  ([{:keys [offline reset config] :as options}]
   (logs/init-logging)
   (network-log/install-appender)  ; Feed the Network Activity window.
   (timbre/info "Beat Link Trigger starting.")
   (keep-awake/start!)  ; A sleeping Mac drops off the DJ Link network mid-show.

   ;; Set up a dynamic class loader so that users can add new jars or Maven dependencies for their
   ;; expression code at runtime.
   (let [cl (clojure.lang.DynamicClassLoader. (clojure.lang.RT/baseLoader))]
     (.bindRoot Compiler/LOADER cl)
     (reset! dynamic-class-loader cl)
     (.setContextClassLoader (Thread/currentThread) cl)

     ;; Set the actual application name for the macOS menu bar.
     ;; Sadly, this no longer works in current macOS versions, so we
     ;; need to continue to rely on the bundle descriptor, and lack
     ;; a valid name when running in development or as a loose jar.
     (System/setProperty "apple.awt.application.name" "Beat Link Trigger Ultimate")

     ;; Allow dark title bars. This is supposed to be back-ported to Java 11.0.8,
     ;; but it is not yet working either.
     (System/setProperty "apple.awt.application.appearance" "system")

     ;; Draw with Apple's Metal graphics pipeline on the Mac, which keeps the scrolling waveforms smooth.
     ;; This must be set before the first window is created.
     (when (nil? (System/getProperty "sun.java2d.metal"))
       (System/setProperty "sun.java2d.metal" "true"))

     ;; Switch to the Swing Event Dispatch Thread to configure the user interface.
     (seesaw/invoke-now
       (seesaw/native!) ; Adopt as native a look-and-feel as possible.
       (util/install-app-icon!)  ; Dock or taskbar icon when running from the jar or source.
       (System/setProperty "apple.laf.useScreenMenuBar" "false") ; Except put menus in frames.
       (ui-scale/apply-saved-zoom)  ; Restore the interface zoom before the look and feel is installed.
       (prefs/set-ui-theme)
       (ui-scale/install-global-keys)  ; Zoom and maximize shortcuts for windows without menu bars.

       ;; Use our dynamic class loader on the Swing thread too.
       (.setContextClassLoader (Thread/currentThread) cl))

     ;; If we are on a Mac, hook up our About and Settings handlers
     ;; where users expect to find them, and add a Quit handler that
     ;; saves the state, and gives users a chance to veto losing
     ;; unsaved editor windows.
     (menus/install-mac-about-handler)
     (menus/install-mac-settings-handler)
     (menus/install-mac-quit-handler)

     ;; If we were given instructions to reset our preferences, try to do so.
     (when-not (str/blank? reset)
       (let [file (io/file reset)]
         (if (= (util/file-type file) :configuration)
           (try
             (prefs/save-to-file file)
             (prefs/put-preferences {})  ; Wipe out the preferences we just backed up.
             (catch Throwable t
               (println "--reset: problem writing existing configuration to file" reset)
               (println "  cause:" t)
               (System/exit 1)))
           (do
             (println "--reset: file" reset "does not have required extension:"
                      (str "." (util/extension-for-file-type :configuration)))
             (System/exit 1)))))

     ;; If we were told to use a specific configuration file, try to do so.
     (when-not (str/blank? config)
       (let [file (io/file config)]
         (if (= (util/file-type file) :configuration)
           (seesaw/invoke-now
             (prefs/load-from-file file))
           (do
             (println "--config: file" config "does not have required extension:"
                      (str "." (util/extension-for-file-type :configuration)))
             (System/exit 1)))))

     (let [preferences (prefs/get-preferences)]

       ;; Restore saved window positions if they exist
       (when-let [saved (:window-positions preferences)]
         (reset! util/window-positions saved))

       ;; Set up to update the user interface theme if we should respect system light/dark settings.
       (.registerListener prefs/theme-detector
                          (reify java.util.function.Consumer
                            (accept [_this dark?]
                              (prefs/set-ui-theme dark?))))

       ;; Honor the user's preferred waveform style
       (let [selected-style (get settings/wave-styles (:waveform-style preferences "3-Band"))]
         (if selected-style
           (.setPreferredStyle (org.deepsymmetry.beatlink.data.WaveformFinder/getInstance) selected-style)
           (timbre/error "Unsupported :waveform-style found in preferences:" (:waveform-style preferences)))))

     ;; Open the Triggers window right away. Unless told to stay offline, look for players in
     ;; the background: the window stays open and shows when players are offline.
     (finish-startup options)
     (when-not offline
       (triggers/go-online)))))
