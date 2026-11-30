(ns beat-link-trigger.players
  "Provides the user interface for seeing the status of active
  players."
  (:require [beat-link-trigger.a9-panel :as a9]
            [beat-link-trigger.connection :as connection]
            [beat-link-trigger.mixer :as mixer]
            [beat-link-trigger.palette :as palette]
            [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.simulator :as simulator]
            [beat-link-trigger.ui-scale :as ui-scale]
            [beat-link-trigger.util :as util]
            [clojure.core.async :as async :refer [<! >!!]]
            [clojure.java.io :as io]
            [clojure.string]
            [seesaw.chooser :as chooser]
            [seesaw.core :as seesaw]
            [seesaw.mig :as mig]
            [taoensso.timbre :as timbre])
  (:import [beat_link_trigger.waveform SharpWaveformDetailComponent SharpWaveformPreviewComponent]
           [java.awt Color Dimension Font Graphics2D RenderingHints]
           [java.awt.event MouseEvent WindowEvent]
           [javax.imageio ImageIO]
           [javax.swing JComponent JFrame JLabel UIManager]
           [org.deepsymmetry.beatlink CdjStatus CdjStatus$TrackSourceSlot CdjStatus$TrackType
            DeviceAnnouncement DeviceAnnouncementListener DeviceFinder DeviceUpdate
            LifecycleListener MediaDetailsListener VirtualCdj]
           [org.deepsymmetry.beatlink.data AlbumArt AlbumArtListener AnalysisTagFinder AnalysisTagListener
            ArtFinder MetadataFinder MountListener OpusProvider SearchableItem SlotReference TimeFinder TrackMetadata
            TrackMetadataListener TrackPositionUpdate WaveformDetail WaveformDetailComponent WaveformFinder
            WaveformPreviewComponent]
           [jiconfont.icons.font_awesome FontAwesome]
           [jiconfont.swing IconFontSwing]))

(defonce ^{:private true
           :doc "Holds the frame allowing the user to view player state."}
  player-window (atom nil))

(defonce ^{:private true
           :doc "Controls whether the window should show waveform
  details. Consulted at creation time."}
  should-show-details (atom true))

(defn show-details
  "Controls whether the window should show waveform details. Used when
  creating the window, so if you want to have a new value take effect,
  you will need to close and reopen the window after changing it."
  [show]
  (reset! should-show-details (boolean show)))

(defonce ^{:doc "Stores the top left corner of where the user moved
  the window the last time it was used, so it can be positioned in the
  same place the next time it is opened."}
  window-position (atom nil))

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

(def ^MetadataFinder metadata-finder
  "A convenient reference to the [Beat Link
  `MetadataFinder`](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/data/MetadataFinder.html)
  singleton."
  (MetadataFinder/getInstance))

(def ^TimeFinder time-finder
  "A convenient reference to the [Beat Link
  `TimeFinder`](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/data/TimeFinder.html)
  singleton."
  (TimeFinder/getInstance))

(def ^WaveformFinder waveform-finder
  "A convenient reference to the [Beat Link
  `WaveformFinder`](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/data/WaveformFinder.html)
  singleton."
  (WaveformFinder/getInstance))

(def ^AnalysisTagFinder analysis-finder
  "A convenient reference to the [Beat Link
  `AnalysisTagFinder`](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/data/AnalysisTagFinder.html)
  singleton."
  (AnalysisTagFinder/getInstance))

(def ^ArtFinder art-finder
  "A convenient reference to the [Beat Link
  `ArtFinder`](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/data/ArtFinder.html)
  singleton."
  (ArtFinder/getInstance))

(def ^OpusProvider opus-provider
  "A convenient reference to the [Beat Link
  `OpusProvider`](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/data/OpusProvider.html)
  singleton."
  (OpusProvider/getInstance))

(defn- sending-status?
  "Checks whether we are currently sending status packets, which is
  required to reliably obtain metadata for non-rekordbox tracks."
  []
  ((resolve 'beat-link-trigger.triggers/real-player?)))

(defn- opus-quad?
  "Checks whether we are operating in Opus Quad compatiblity
  mode rather than Pro DJ Link mode."
  []
  (.inOpusQuadCompatibilityMode virtual-cdj))

(def magnify-cursor
  "A custom cursor that indicates something can be magnified."
  (delay (.createCustomCursor (java.awt.Toolkit/getDefaultToolkit)
                              (.getImage ^javax.swing.ImageIcon (seesaw/icon "images/Magnify-cursor.png"))
                              (java.awt.Point. 6 6)
                              "Magnify")))

(defonce ^{:private true
           :doc "Keeps track of whether we have already warned about
  media we can't get without using a standard player number."}
  report-given (atom false))

(defn- report-limited-metadata
  "Displays a warning explaining that you must use a standard player
  number to get metadata for the kind of track loaded on a player. We
  only do this once per session per type of media to avoid annoying
  people."
  [parent player]
  (when (compare-and-set! report-given false true)
    (seesaw/invoke-later
     (seesaw/alert parent
                   (str "<html>We can't get Title and Aritst information for the non-rekordbox<br>"
                        "track in Player " player " unless you enable <strong>Use Real Player Number?</strong><br>"
                        "in the <strong>Network</strong> menu.</html>")
                   :title "Beat Link Trigger isn't using a real Player Number" :type :warning))))

(defn time-played
  "If possible, returns the number of milliseconds of track the
  specified player has played."
  [^Long n]
  (if-let [simulator (simulator/for-player n)]
    (:time simulator)
    (and (.isRunning time-finder) (.getTimeFor time-finder n))))

(defn precise?
  "Checks whether we are receving precise position packets for the
  specified player."
  [^Long n]
  (when-not (simulator/for-player n)
    (when (.isRunning time-finder)
      (when-let [position (.getLatestPositionFor time-finder n)]
        (.-precise position)))))

(defn- playing?
  "Returns `true` if the specified player can be determined to be
  playing right now."
  [n]
  (and (.isRunning virtual-cdj)
       (when-let [^CdjStatus status (.getLatestStatusFor virtual-cdj (int n))]
         (.isPlaying status))))

(defn- scaled
  "Scales a size in pixels by the factor `s`, rounding to an integer."
  [s n]
  (int (Math/round (* (double s) (double n)))))

(defn- canvas-scale
  "Returns the scale factor at which a canvas created by
  `scaled-canvas` draws, or 1.0 for any other component."
  ^double [^JComponent c]
  (double (or (.getClientProperty c ::scale) 1.0)))

(defn- scaled-canvas
  "Creates a canvas whose painting function was written for a component
  of `w` by `h` pixels, sized and drawn at scale factor `s` so it can
  grow and shrink with the Player Status window. The paint function
  sees the original coordinate system."
  [s w h paint-fn]
  (let [s      (double s)
        canvas (seesaw/canvas :size [(scaled s w) :by (scaled s h)] :opaque? false
                              :paint (fn [c ^Graphics2D g]
                                       (let [^Graphics2D g2 (.create g)]
                                         (try
                                           (.setRenderingHint g2 RenderingHints/KEY_INTERPOLATION
                                                              RenderingHints/VALUE_INTERPOLATION_BILINEAR)
                                           (.scale g2 s s)
                                           (paint-fn c g2)
                                           (finally
                                             (.dispose g2))))))]
    (.putClientProperty ^JComponent canvas ::scale s)
    canvas))

(defn- paint-player-number
  "Draws the player number being monitored by a row, updating the
  color to reflect its play state. Arguments are the player number,
  the component being drawn, and the graphics context in which drawing
  is taking place."
  [n c ^Graphics2D g]
  (let [w       (/ (double (seesaw/width c)) (canvas-scale c))
        center  (/ w 2.0)
        h       (/ (double (seesaw/height c)) (canvas-scale c))
        outline (java.awt.geom.RoundRectangle2D$Double. 1.0 1.0 (- w 2.0) (- h 2.0) 10.0 10.0)]
    (.setRenderingHint g RenderingHints/KEY_ANTIALIASING RenderingHints/VALUE_ANTIALIAS_ON)
    (.setStroke g (java.awt.BasicStroke. 2.0))
    (.setPaint g (if (playing? n)
                   palette/green palette/outline))
    (.draw g outline)
    (.setFont g (util/get-display-font :orbitron Font/PLAIN 12))
    (let [frc    (.getFontRenderContext g)
          bounds (.getStringBounds (.getFont g) "Player" frc)]
      (.drawString g "Player" (float (- center (/ (.getWidth bounds) 2.0))) (float (+ (.getHeight bounds) 2.0))))
    (.setFont g (util/get-display-font :orbitron Font/BOLD 42))
    (let [frc    (.getFontRenderContext g)
          num    (str n)
          bounds (.getStringBounds (.getFont g) num frc)]
      (.drawString g num (float (- center (/ (.getWidth bounds) 2.0))) (float (- h 5.0))))))

(defn- on-air?
  "Returns `true` if the specified player can be determined to be
  on the air right now."
  [n]
  (and (.isRunning virtual-cdj)
       (when-let [^CdjStatus status (.getLatestStatusFor virtual-cdj (int n))]
         (.isOnAir status))))

(def near-black
  "The idle outline color, from the Ultimate palette."
  palette/outline)

(defn- paint-on-air
  "Draws an indication of whether the player being monitored by a row
  has reported itself as being on the air. Arguments are the player
  number, the component being drawn, and the graphics context in which
  drawing is taking place."
  [n c ^Graphics2D g]
  (let [w       (/ (double (seesaw/width c)) (canvas-scale c))
        center  (/ w 2.0)
        h       (/ (double (seesaw/height c)) (canvas-scale c))
        outline (java.awt.geom.RoundRectangle2D$Double. 1.0 1.0 (- w 2.0) (- h 2.0) 10.0 10.0)]
    (.setRenderingHint g RenderingHints/KEY_ANTIALIASING RenderingHints/VALUE_ANTIALIAS_ON)
    (.setStroke g (java.awt.BasicStroke. 2.0))
    (.setPaint g (if (on-air? n) palette/red near-black))
    (.draw g outline)
    (.setFont g (util/get-display-font :teko Font/BOLD 18))
    (let [frc    (.getFontRenderContext g)
          bounds (.getStringBounds (.getFont g) "On Air" frc)]
      (.drawString g "On Air" (float (- center (/ (.getWidth bounds) 2.0))) (float (- h 4.0))))))

(defn- current-beat
  "Determine, if possible, the current beat within a musical bar which
  the specified player is playing or paused on."
  [n]
  (let [result (and (.isRunning time-finder)
                    (when-let [^TrackPositionUpdate update (.getLatestPositionFor time-finder (int n))]
                      (.getBeatWithinBar update)))
        coarse (when-let [^CdjStatus status (.getLatestStatusFor virtual-cdj (int n))]
                 (.getBeatWithinBar status))  ; CDJ-3000 sends precise position even with no beat grid.
        result (if (and result (pos? result)) result coarse)]
    (when (and result (<= 1 result 4))
      result)))

(defn- paint-beat
  "Draws a graphical representation of the current beat
  position (within a musical bar) of the specified player, if known.
  Arguments are the player number, the component being drawn, and the
  graphics context in which drawing is taking place."
  [n _ ^Graphics2D g]
  (try
    (let [image-data (io/resource (str "images/BeatMini-" (or (current-beat n) "blank") ".png"))
          image (javax.imageio.ImageIO/read image-data)]
      (.drawImage g image 0 0 nil))
    (catch Exception e
      (timbre/error e "Problem loading beat indicator image"))))

(defn- time-left
  "Figure out the number of milliseconds left to play for a given
  player, given the player number and time played so far."
  [^Long n played]
  (when-let [^WaveformDetail detail (or (get-in (simulator/for-player n) [:track :detail])
                                        (.getLatestDetailFor waveform-finder n))]
    (max 0 (- (.getTotalTime detail) played))))

(defn- format-time
  "Formats a number for display as a two-digit time value, or -- if it
  cannot be."
  ^String [t]
  (if t
    (let [t (int t)]
      (if (< t 100)
        (format "%02d" t)
        "--"))
    "--"))

(defn- pre-nexus
  "Checks whether the specified player number seems to be an older,
  pre-nexus player, for which we cannot obtain time information."
  [^Long n]
  (when-not (simulator/simulating?)
    (when-let [^CdjStatus u (try
                              (.getLatestStatusFor virtual-cdj n)
                              (catch Exception _))]  ; Absorb when virtual-cdj shuts down because we went offline.
      (.isPreNexusCdj u))))

(defn paint-time
  "Draws time information for a player. Arguments are player number, a
  boolean flag indicating we are drawing remaining time, another flag
  indicating we are drawing in the shallow playback simulator and so
  need to support a light-mode UI, the component being drawn (which we
  ignore, but needs to be passed to us because of the context in which
  we are called), and the graphics context in which drawing is taking
  place. Used both by this window and by playback simulators."
  [n remain? simulator? _component ^Graphics2D g]
  (let [played     (time-played n)
        ms         (when (and played (>= played 0)) (if remain? (time-left n played) played))
        min        (format-time (when ms (/ ms 60000)))
        sec        (format-time (when ms (/ (mod ms 60000) 1000)))
        half-frame (when ms (mod (org.deepsymmetry.beatlink.Util/timeToHalfFrame ms) 150))
        frame      (format-time (when half-frame (/ half-frame 2)))
        frac-frame (if half-frame (if (even? half-frame) "0" "5") "-")]
    (.setRenderingHint g RenderingHints/KEY_ANTIALIASING RenderingHints/VALUE_ANTIALIAS_ON)
    (.setPaint g (case [remain? (and simulator? (not (prefs/dark-mode?)))]
                   [true false]  palette/soft-red
                   [false false] palette/text
                   [true true]   Color/red
                   [false true]  Color/black))
    (.setFont g (util/get-display-font :teko Font/PLAIN 16))
    (.drawString g (if remain? "Remain" (if (precise? n) "Precise Time" "Time")) (int 4) (int 16))
    (if (and (not ms) (pre-nexus n))
        (do  ; Report that we can't display time information, as this is a pre-nexus device.
          (.setFont g (util/get-display-font :teko Font/PLAIN 19))
          (.drawString g "[Pre-nexus, no data.]" (int 2) (int 37)))
      (do ; Normal time display.
        (.setFont g (util/get-display-font :segment Font/PLAIN 20))
        (.drawString g min (int 2) (int 40))
        (.fill g (java.awt.geom.Rectangle2D$Double. 42.0 34.0 2.0 3.0))
        (.fill g (java.awt.geom.Rectangle2D$Double. 42.0 24.0 2.0 3.0))
        (.drawString g sec (int 45) (int 40))
        (.fill g (java.awt.geom.Rectangle2D$Double. 84.0 34.0 2.0 3.0))
        (.fill g (java.awt.geom.Rectangle2D$Double. 84.0 24.0 2.0 3.0))
        (.drawString g frame (int 87) (int 40))
        (.setFont g (util/get-display-font :teko Font/BOLD 10))
        (.drawString g "M" (int 34) (int 40))
        (.drawString g "S" (int 77) (int 40))
        (.drawString g "F" (int 135) (int 40))
        (.fill g (java.awt.geom.Rectangle2D$Double. 120.0 37.0 2.0 3.0))
        (.setFont g (util/get-display-font :segment Font/PLAIN 16))
        (.drawString g frac-frame (int 122) (int 40))))))

(defn- tempo-values
  "Look up the current playback pitch percentage and effective tempo for
  the specified player, returning them when available as a vector
  followed by boolean indications of whether the device is the current
  tempo master and whether it is synced, and if that sync has degraded
  to BPM-only."
  [^Long n]
  (when-let [^DeviceUpdate u (when (.isRunning time-finder) (.getLatestUpdateFor time-finder n))]
    (let [^CdjStatus cdj-status (.getLatestStatusFor virtual-cdj n)]
      [(org.deepsymmetry.beatlink.Util/pitchToPercentage (.getPitch u))
       (when (not= 65535 (.getBpm u)) (.getEffectiveTempo u))  ; Detect when tempo is not valid
       (.isTempoMaster u)
       (true? (when cdj-status (.isSynced cdj-status)))
       (true? (when cdj-status (.isBpmOnlySynced cdj-status)))])))

(defn- format-pitch
  "Formats a number for display as a pitch value, with one or two
  decimal places (and always using period as the decimal point, since
  that is the only separator available in the DSEG7 font)."
  [pitch]
  (let [format-string (if (< pitch 20.0) "%5.2f" "%5.1f")]
    (String/format java.util.Locale/ROOT format-string (to-array [pitch]))))

(defn format-tempo
  "Formats a tempo for display, showing an unloaded track as \"--.-\",
  and always using period as the decimal point, since that is the only
  separator available in the DSEG7 font."
  [tempo]
  (if (nil? tempo)
    " --.-"
    (String/format java.util.Locale/ROOT "%5.1f" (to-array [tempo]))))

(defn- paint-tempo
  "Draws tempo information for a player. Arguments are player number,
  the component being drawn, and the graphics context in which drawing
  is taking place."
  [n _ ^Graphics2D g]
  (when-let [[pitch tempo master synced bpm-only] (tempo-values n)]
    (let [abs-pitch       (Math/abs (double pitch))]
      (.setRenderingHint g RenderingHints/KEY_ANTIALIASING RenderingHints/VALUE_ANTIALIAS_ON)
      (.setPaint g palette/text)
      (.setFont g (util/get-display-font :teko Font/PLAIN 16))
      (.drawString g "Tempo" (int 4) (int 16))
      (.setFont g (util/get-display-font :teko Font/BOLD 20))
      (.drawString g (if (< abs-pitch 0.025) " " (if (neg? pitch) "-" "+")) (int 2) (int 38))
      (.setFont g (util/get-display-font :segment Font/PLAIN 16))
      (.drawString g (clojure.string/replace (format-pitch abs-pitch) " " "!") (int 4) (int 40))
      (.setFont g (util/get-display-font :teko Font/PLAIN 14))
      (.drawString g "%" (int 56) (int 40)))
    (when synced
      (when bpm-only (.setPaint g palette/amber))
      (let [frame (java.awt.geom.RoundRectangle2D$Double. 40.0 4.0 24.0 15.0 4.0 4.0)]
        (.fill g frame)
        (.setPaint g Color/BLACK)
        (.setFont g (util/get-display-font :teko Font/PLAIN (if bpm-only 15 14)))
        (.drawString g (if bpm-only "BPM" "SYNC") (int 42) (int 16))))
    (.setPaint g (if master palette/amber palette/text))
    (let [frame        (java.awt.geom.RoundRectangle2D$Double. 68.0 1.0 50.0 38.0 8.0 8.0)
          clip         (.getClip g)
          tempo-string (clojure.string/replace (format-tempo tempo) " " "!")]
      (.draw g frame)
      (.setFont g (util/get-display-font :teko Font/PLAIN 14))
      (if master
        (do (.setClip g frame)
            (.fill g (java.awt.geom.Rectangle2D$Double. 68.0 27.0 50.0 13.0))
            (.setColor g (Color/BLACK))
            (.drawString g "MASTER" (int 77) (int 38))
            (.setClip g clip))
        (.drawString g "BPM" (int 97) (int 36)))
      (.setFont g (util/get-display-font :segment Font/PLAIN 16))
      (.setColor g (if master palette/amber palette/text))
      (.drawString g (subs tempo-string 0 4) (int 68) (int 22))
      (.setFont g (util/get-display-font :segment Font/PLAIN 12))
      (.drawString g (subs tempo-string 4) (int 107) (int 22)))))

(defn- paint-big-tempo
  "Draws the dominant tempo display for a player row: the effective BPM
  in large digits (amber when this player is tempo master), the pitch
  percentage beneath it, and MASTER or SYNC badges. Designed for a
  component 200 by 80 pixels. Arguments are player number, the
  component being drawn, and the graphics context in which drawing is
  taking place."
  [n _ ^Graphics2D g]
  (.setRenderingHint g RenderingHints/KEY_ANTIALIASING RenderingHints/VALUE_ANTIALIAS_ON)
  (.setRenderingHint g RenderingHints/KEY_TEXT_ANTIALIASING RenderingHints/VALUE_TEXT_ANTIALIAS_ON)
  (let [[pitch tempo master synced bpm-only] (tempo-values n)
        tempo-color                          (if master palette/amber palette/text)
        tempo-string                         (clojure.string/replace (format-tempo tempo) " " "!")]
    ;; Label and badges along the top.
    (.setPaint g palette/muted)
    (.setFont g (util/get-display-font :teko Font/PLAIN 15))
    (.drawString g "BPM" (int 2) (int 13))
    (letfn [(badge [x text ^Color fill]
              (let [frame (java.awt.geom.RoundRectangle2D$Double. (double x) 1.0 46.0 15.0 5.0 5.0)]
                (.setPaint g fill)
                (.fill g frame)
                (.setPaint g Color/BLACK)
                (.setFont g (util/get-display-font :teko Font/BOLD 14))
                (let [bounds (.getStringBounds (.getFont g) ^String text (.getFontRenderContext g))]
                  (.drawString g ^String text (float (+ x (/ (- 46.0 (.getWidth bounds)) 2.0))) (float 13.0)))))]
      (when master (badge 150 "MASTER" palette/amber))
      (when synced (badge 100 (if bpm-only "BPM" "SYNC") (if bpm-only palette/amber palette/green))))
    ;; The tempo itself, as large as the space allows.
    (.setPaint g tempo-color)
    (.setFont g (util/get-display-font :segment Font/PLAIN 42))
    (let [whole (subs tempo-string 0 4)
          width (.stringWidth (.getFontMetrics g) whole)]
      (.drawString g whole (int 0) (int 60))
      ;; The tenths sit right after the decimal point, a little smaller.
      (.setFont g (util/get-display-font :segment Font/PLAIN 28))
      (.drawString g (subs tempo-string 4) (float (+ width 2.0)) (float 60.0)))
    ;; Pitch underneath, smaller.
    (when pitch
      (let [abs-pitch (Math/abs (double pitch))
            sign      (if (< abs-pitch 0.025) " " (if (neg? pitch) "-" "+"))]
        (.setPaint g palette/muted)
        (.setFont g (util/get-display-font :teko Font/PLAIN 18))
        (.drawString g (str sign (String/format java.util.Locale/ROOT "%.2f" (to-array [abs-pitch])) "%")
                     (int 2) (int 78))))))

(defn generic-media-image
  "Return an image that can be used as generic album artwork for the
  type of media being played in the specified player number."
  [^Long n]
  (let [resource (util/generic-media-resource n)]
    (ImageIO/read (io/resource resource))))

(defn- paint-art
  "Draws the album art for a player. Arguments are player number, the
  component being drawn, and the graphics context in which drawing is
  taking place."
  [n _ ^Graphics2D g]
  (if-let [^AlbumArt art (try (when (.isRunning art-finder) (.getLatestArtFor art-finder (int n)))
                              (catch Exception e
                                (timbre/error e "Problem requesting album art to draw player row, leaving blank.")))]
    (if-let [image (.getImage art)]
      (.drawImage g image 0 0 80 80 nil)
      (when-let [image (generic-media-image n)]  ; No image found, try drawing a generic substitute.
      (.drawImage g image 0 0 80 80 nil)))
    (when-let [image (generic-media-image n)]  ; No actual art found, try drawing a generic substitute.
      (.drawImage g image 0 0 80 80 nil))))

#_(defn- no-players-found
  "Returns true if there are no visible players for us to display."
  []
  (empty? (filter #(<= 1 (.getDeviceNumber %) 4) (.getCurrentDevices device-finder))))

(defn extract-label
  "Given a `SearchableItem` from track metadata, extracts the string
  label. If passed `nil` simply returns `nil`."
  [^SearchableItem item]
  (when item
    (.label item)))

(defonce ^{:private true
           :doc "Holds any waveform detail windows that the user has open,
  indexed by player number."}

  waveform-windows (atom {}))

(defn open-waveform-window
  "Creates a standalone, resizable window displaying a player waveform,
  given a player number."
  [n parent]
  (if-let [^JFrame existing (get @waveform-windows n)]
    (.toFront existing)  ; Already open, just bring to front.
    (let [key          (keyword (str "waveform-detail-" n)) ; Not open yet, so create.
          wave         (SharpWaveformDetailComponent. n)
          zoom-slider  (seesaw/slider :id :zoom :min 1 :max 32 :value 2
                                      :listen [:state-changed #(.setScale wave (seesaw/value %))])
          zoom-panel   (seesaw/border-panel :background Color/black
                                            :center zoom-slider :east (seesaw/label :text " Zoom "))
          panel        (seesaw/border-panel :background Color/black :north zoom-panel :center wave)
          ^JFrame root (seesaw/frame :title (str "Player " n " Waveform Detail")
                                     :on-close :dispose
                                     :width 600 :height 200
                                     :content panel)]
      (swap! waveform-windows assoc n root)
      (.setScale wave 2)
      (util/restore-window-position root key parent)
      (seesaw/listen root #{:component-moved :component-resized} (fn [_] (util/save-window-position root key)))
      (seesaw/listen root :window-closed (fn [_] (swap! waveform-windows dissoc n)))
      (seesaw/show! root)
      (.toFront root))))

(def artist-label-fn
  "Holds the function that returns the text to display on the artist
  line, so this can be customized when people want something else
  there. Takes two arguments, the track metadata and the player
  number."
  (atom (fn [metadata _player]
          (extract-label (.getArtist metadata)))))

(defn- update-metadata-labels
  "Updates the track title and artist name when the metadata has
  changed. Let the user know if they are not going to be able to get
  metadata without using a standard player number if this is the first
  time we have seen the kind of track for which that is an issue."
  [^TrackMetadata metadata player title-label artist-label]
  (seesaw/invoke-soon
   (if metadata
     (do (seesaw/config! title-label :text (or (util/remove-blanks (.getTitle metadata)) "[no title]"))
         (seesaw/config! artist-label :text (or (util/remove-blanks (@artist-label-fn metadata player))
                                                "[no artist]")))
     (let [^CdjStatus status (when (.isRunning virtual-cdj) (.getLatestStatusFor virtual-cdj (int player)))
           title             (if (= CdjStatus$TrackType/NO_TRACK (when status (.getTrackType status)))
                               "[no track loaded]"
                               "[no track metadata available]")]
       (seesaw/config! title-label :text title)
       (seesaw/config! artist-label :text "n/a")
       (when (and status
                  (not (#{"CDJ-3000" "XDJ-AZ"} (.getDeviceName status)))
                  (not (#{CdjStatus$TrackType/NO_TRACK CdjStatus$TrackType/REKORDBOX} (.getTrackType status)))
                  (not (sending-status?)))
         (report-limited-metadata @player-window player))))))

(defn update-phrase-labels
  "Updates the track mood and bank when the phrase analysis results have
  changed."
  [tag mood-label bank-label]
  (seesaw/invoke-soon
   (if tag
     (do
       (seesaw/config! mood-label :visible? true :text (util/track-mood-name tag))
       (seesaw/config! bank-label :visible? true :text (util/track-bank-name tag)))
     (seesaw/config! [mood-label bank-label] :visible? false))))

(def num-opus-usb-slots
  "The number of USB slots present on the Opus Quad."
  3)

(defn opus-slot-state
  "Returns a tuple of the label text and tooltip, if any, to describe
  the state of an Opus USB slot. Reclects whether there is even such a
  slot, and if so, whether it is empty, or if we have a metadata
  archive mounted for it."
  [slot-number]
  (if (> slot-number num-opus-usb-slots)
                         ["" nil]
                         (if-let [archive (.findArchive opus-provider slot-number)]
                           (let [path (str (.getFileSystem archive))
                                 file (io/file path)]
                             [(.getName file) path])
                           ["No metadata archive." nil])))

(defn update-opus-slot-label
  "Updates a JLabel to describes the metadata archive mounted for an Opus Quad slot, if any.
  If we have a pathname for a mounted archive, sets the label text to
  the filename part and the tooltip to the full path."
  [slot-number label]
  (let [[text tooltip] (opus-slot-state slot-number)]
    (seesaw/text! label text)
    (seesaw/config! label :tip tooltip)))

(defn- mount-media
  "Has the user choose a metadata archive, then attaches it for the
  specified Opus Quad slot."
  [slot-number label]
  (when-let [file (chooser/choose-file @player-window :type "Attach Metadata Archive"
                                       :all-files? false
                                       :filters [["Beat Link Metadata Archive"
                                                  [(util/extension-for-file-type :metadata-archive)]]])]
    (.attachMetadataArchive opus-provider file slot-number)
    (update-opus-slot-label slot-number label)))

(defn- slot-popup
  "Returns the actions that should be in a popup menu for a particular
  player media slot. Arguments are the player number, slot
  keyword (`:usb` or `:sd`), and the event triggering the popup."
  [n _slot label e]
  ;; Remotely loading tracks into players has been removed, so only the
  ;; Opus Quad metadata archive actions remain.
  (when (and (seesaw/config e :enabled?) (opus-quad?))
    (filter identity
            [(seesaw/action :handler (fn [_] (mount-media n label))
                            :name "Attach Metadata Archive")
             (when (.findArchive opus-provider n)
               (seesaw/action :handler (fn [_]
                                         (.attachMetadataArchive opus-provider nil n)
                                         (update-opus-slot-label n label))
                              :name "Remove Metadata Archive"))])))

(defn- handle-preview-move
  "Mouse movement listener for a wave preview component; shows a tool
  tip with a cue/loop description if the mouse is hovering over the
  marker for one. Will include the DJ-assigned comment if we have
  found one. Also identifies the phrase labels when hovering over
  a phrase analyis color bar (again, if we have one)."
  [^WaveformPreviewComponent preview ^MouseEvent e]
  (.setToolTipText preview (.toolTipText preview (.getPoint e))))

(defn- media-description
  "Builds a description with as much information as we have available
  about the media mounted in a slot."
  [slot-reference]
  (let [details     (.getMediaDetailsFor metadata-finder slot-reference)
        detail-name (when details (.name details))
        media-name  (or (and (not (clojure.string/blank? detail-name)) detail-name)
                        "Mounted")]
    (str media-name (util/media-contents details))))

(defn- layout-player-row
  "Arranges the components of a Player Status cell into one full-width
  row at scale factor `s`. A header line across the full width shows
  the player number, the whole track title and the artist. Below it, a
  narrow block on the left leads with the tempo, with the other details
  small beneath it. The scrolling waveform
  takes the rest of the row, with the play position fixed under a
  center needle, and the whole-track overview runs underneath. Returns
  the row and the information block."
  [s {:keys [player title-label artist-label big-tempo on-air beat time remain mood-label bank-label
             usb-gear usb-label usb-name sd-gear sd-label sd-name art detail preview n]}]
  (let [gap        (scaled s 3)
        info-width (scaled s 236)
        name-wmax  (str "wmax " (scaled s 70))
        ;; The player number, full track title and artist run across the whole row, so long titles are never cut.
        header     (mig/mig-panel
                    :background palette/black
                    :constraints [(str "insets " gap " " gap " 0 " gap ", gap " (scaled s 8)) "[][grow 0, shrink 0][grow]" ""]
                    :items [[player "aligny center"]
                            [title-label "aligny baseline"]
                            [artist-label "aligny baseline, wmin 0, growx"]])
        info       (mig/mig-panel
                    :background palette/black
                    :constraints [(str "insets " gap ", gap " gap " " (scaled s 1) ", width " info-width "!")
                                  "" ""]
                    :items [[big-tempo "span, wrap"]
                            [on-air "span, split 2"] [beat "aligny center, wrap"]
                            [time "span, split 2"] [remain "wrap"]
                            [mood-label "span, split 2, hidemode 3"] [bank-label "wrap, hidemode 3"]
                            [usb-gear "span, split 6, hidemode 3"] [usb-label ""] [usb-name name-wmax]
                            [sd-gear "hidemode 3"] [sd-label (str "gapleft " (scaled s 8))]
                            [sd-name name-wmax]])
        wave-panel (mig/mig-panel
                    :background palette/black
                    :constraints [(str "insets " gap ", gap 0, fill") "[grow]" ""]
                    :items (if detail
                             [[detail (str "grow, push, wmin " (scaled s 300) ", hmin " (scaled s 60) ", wrap")]
                              [preview (str "growx, wmin " (scaled s 300) ", height " (scaled s 40) "!")]]
                             [[preview (str "grow, push, wmin " (scaled s 300) ", hmin " (scaled s 56))]]))
        row        (seesaw/border-panel :id (keyword (str "player-" n))
                                        :background palette/black
                                        :north header
                                        :west info
                                        :center wave-panel)]
    (.setVisible ^JComponent art false)  ; Artwork is not shown in the compact rows.
    ;; Separate the stacked rows, and remember the information block so the window can tell how wide it is.
    (.setBorder ^JComponent row (javax.swing.BorderFactory/createMatteBorder 0 0 1 0 palette/outline))
    (.putClientProperty ^JComponent row ::info info)
    {:row row :info info}))

(defn- create-player-cell
  "Create a cell for a player, given the shutdown channel, the scale
  factor at which to draw the cell, an atom holding the waveform detail
  zoom chosen for each player (so it survives the cell being rebuilt
  at a new scale), and the player number this row is supposed to
  display."
  [shutdown-chan scale detail-zooms n]
  (let [s              (double scale)
        text-font      (let [^Font base (UIManager/getFont "Label.font")]
                         (.deriveFont base (float (* s 13.0))))
        art            (scaled-canvas (* s 0.7) 80 80 (partial paint-art n))  ; Drawn at 80 pixels, shown at 56.
        preview        (SharpWaveformPreviewComponent. (int n))
        on-air         (scaled-canvas s 55 20 (partial paint-on-air n))
        last-on-air    (atom nil)
        beat           (scaled-canvas s 55 5 (partial paint-beat n))
        last-beat      (atom nil)
        player         (scaled-canvas (* s 0.7) 56 56 (partial paint-player-number n))
        last-playing   (atom nil)
        time           (scaled-canvas (* s 0.7) 140 40 (partial paint-time n false false))
        last-time      (atom nil)
        remain         (scaled-canvas (* s 0.7) 140 40 (partial paint-time n true false))
        last-remain    (atom nil)
        tempo          (scaled-canvas s 200 80 (partial paint-big-tempo n))
        big-tempo      tempo
        last-tempo     (atom nil)
        small-font     (let [^Font base (UIManager/getFont "Label.font")]
                         (.deriveFont base (float (* s 10.5))))
        title-label    (seesaw/label :text "[track metadata not available]"
                                     :font (Font. "sansserif" Font/BOLD (scaled s 16)) :foreground palette/text)
        artist-label   (seesaw/label :text "" :font (Font. "sansserif" Font/PLAIN (scaled s 13))
                                     :foreground palette/light-blue)
        usb-name       (seesaw/label :id :usb-name :foreground palette/muted :font small-font
                                     :text (if (opus-quad?)
                                             (first (opus-slot-state n))
                                             "Empty"))
        usb-gear       (seesaw/button :id :usb-gear :icon (prefs/gear-icon false) :enabled? (opus-quad?)
                                      :popup (partial slot-popup n :usb usb-name)
                                      :visible? (and (opus-quad?) (<= n num-opus-usb-slots)))
        usb-label      (seesaw/label :id :usb-label :foreground palette/muted :font small-font
                                     :text (if (opus-quad?)
                                             (if (> n num-opus-usb-slots) "" (str "USB " n ":"))
                                             "USB:"))
        sd-name        (seesaw/label :id :sd-name :foreground palette/muted :font small-font
                                     :text (if (opus-quad?) "" "Empty"))
        sd-gear        (seesaw/button :id :sd-gear :icon (prefs/gear-icon false) :enabled? false
                                      :popup (partial slot-popup n :sd sd-name)
                                      :visible? false)
        sd-label       (seesaw/label :id :sd-label :foreground palette/muted :font small-font
                                     :text (if (opus-quad?) "" "SD:"))
        detail         (when @should-show-details (SharpWaveformDetailComponent. (int n)))
        mood-icon      (IconFontSwing/buildIcon FontAwesome/BOLT (float (* s 10.5)) palette/muted)
        mood-label     (seesaw/label :id :mood-label :text "High" :foreground palette/muted :font small-font
                                     :icon mood-icon :visible? false)
        bank-icon      (IconFontSwing/buildIcon FontAwesome/SLIDERS (float (* s 10.5)) palette/muted)
        bank-label     (seesaw/label :id :bank-label :text "Natural 2" :foreground palette/muted :font small-font
                                     :icon bank-icon :visible? false)
        {:keys [row info]} (layout-player-row s {:player player :title-label title-label
                                                 :artist-label artist-label :big-tempo big-tempo
                                                 :on-air on-air :beat beat :time time :remain remain
                                                 :mood-label mood-label :bank-label bank-label
                                                 :usb-gear usb-gear :usb-label usb-label :usb-name usb-name
                                                 :sd-gear sd-gear :sd-label sd-label :sd-name sd-name
                                                 :art art :detail detail :preview preview :n n})
        md-listener    (reify TrackMetadataListener
                         (metadataChanged [_this md-update]
                           (when (= n (.player md-update))
                             (update-metadata-labels (.metadata md-update) n title-label artist-label)
                             (seesaw/repaint! art))))  ; In case we still have no art but need a new generic image.
        ss-listener    (reify AnalysisTagListener
                         (analysisChanged [_this tag-update]
                           (when (= n (.player tag-update))
                             (let [wrapped (when-let [wrapper (.taggedSection tag-update)]
                                             (.body wrapper))]
                               (update-phrase-labels wrapped mood-label bank-label)))))
        art-listener   (reify AlbumArtListener
                         (albumArtChanged [_this art-update]
                           (when (= n (.player art-update))
                             (seesaw/repaint! art))))
        slot-elems     (fn [^SlotReference slot-reference]
                         (when (= n (.player slot-reference))
                           (util/case-enum (.slot slot-reference)
                             CdjStatus$TrackSourceSlot/USB_SLOT [usb-gear usb-name]
                             CdjStatus$TrackSourceSlot/SD_SLOT [sd-gear sd-name]
                             nil)))
        mount-listener (reify
                         MountListener
                         (mediaMounted [_this slot-reference]
                           (let [[button label] (slot-elems slot-reference)]
                             (when button
                               (seesaw/invoke-later
                                 (prefs/update-gear-button button true)
                                 (seesaw/config! button :enabled? (opus-quad?))
                                 (seesaw/config! label :text (media-description slot-reference))))))
                         (mediaUnmounted [_this slot-reference]
                           (let [[button label] (slot-elems slot-reference)]
                             (when button
                               (seesaw/invoke-soon
                                 (prefs/update-gear-button button false)
                                 (seesaw/config! button :enabled? false)
                                 (seesaw/config! label :text "Empty")))))

                         MediaDetailsListener
                         (detailsAvailable [_this details]
                           (let [slot-reference (.-slotReference details)
                                 [_ label]      (slot-elems slot-reference)]
                             (when label
                               (seesaw/invoke-later
                                 (seesaw/config! label :text (media-description slot-reference)))))))]

    ;; Display the magnify cursor over the waveform detail component,
    ;; and open a standalone window on the waveform when it is clicked.
    ;; The mouse wheel zooms the scrolling waveform in and out, remembered across rebuilds.
    (when detail
      (.setCursor detail @magnify-cursor)
      (seesaw/listen detail :mouse-clicked (fn [_] (open-waveform-window n detail)))
      (seesaw/listen detail :mouse-wheel-moved
                     (fn [^java.awt.event.MouseWheelEvent e]
                       (let [zoom (max 1 (min 32 (+ (.getScale ^SharpWaveformDetailComponent detail)
                                                    (Integer/signum (.getWheelRotation e)))))]
                         (swap! detail-zooms assoc n zoom)
                         (.setScale ^SharpWaveformDetailComponent detail (int zoom))))))

    ;; Show the slot track loading menus on ordinary mouse presses on the buttons too.
    (seesaw/listen usb-gear
                   :mouse-pressed (fn [e]
                                    (let [popup (seesaw/popup :items (slot-popup n :usb usb-name e))]
                                      (util/show-popup-from-button usb-gear popup e))))
    (prefs/register-gear-button usb-gear)
    (seesaw/listen sd-gear
                   :mouse-pressed (fn [e]
                                    (let [popup (seesaw/popup :items (slot-popup n :sd sd-name e))]
                                      (util/show-popup-from-button sd-gear popup e))))
    (prefs/register-gear-button sd-gear)

    ;; Add the tooltip if needed for the metadata archive mounted in our USB slot.
    (when (opus-quad?) (update-opus-slot-label n usb-name))

    ;; Show tooltips for cue/loop markers in the track preview.
    (seesaw/listen preview :mouse-moved (fn [e] (handle-preview-move preview e)))

    ;; Set up all our listeners to automatically update the interface when the environment changes.
    (.addTrackMetadataListener metadata-finder md-listener)  ; React to metadata changes.
    (.addAnalysisTagListener analysis-finder ss-listener ".EXT" "PSSI")  ; React to song structure changes.
    (.addAlbumArtListener art-finder art-listener)  ; React to artwork changes.
    (when-not (opus-quad?) (.addMountListener metadata-finder mount-listener))  ; React to media mounts and ejection.

    ;; Set the initial state of the interface.
    (when detail (.setScale ^SharpWaveformDetailComponent detail (int (get @detail-zooms n 3))))
    (update-metadata-labels (.getLatestMetadataFor metadata-finder (int n)) n title-label artist-label)
    (when-let [tag (.getLatestTrackAnalysisFor analysis-finder (int n) ".EXT" "PSSI")]
      (update-phrase-labels (.body tag) mood-label bank-label))
    (doseq [slot-reference (.getMountedMediaSlots metadata-finder)]
      (.mediaMounted mount-listener slot-reference))

    (async/go  ; Arrange to clean up when the window closes.
      (<! shutdown-chan)  ; Parks until the window is closed.
      (.removeTrackMetadataListener metadata-finder md-listener)
      (.removeAnalysisTagListener analysis-finder ss-listener ".EXT" "PSSI")
      (.removeAlbumArtListener art-finder art-listener)
      (.removeMountListener metadata-finder mount-listener)
      (.setMonitoredPlayer preview (int 0))
      (when detail (.setMonitoredPlayer detail (int 0))))
    (async/go  ; Animation loop
      (while (nil? (async/poll! shutdown-chan))
        (try
          (async/alt!
            shutdown-chan nil
            (async/timeout 20) (do
                                 (when (not= @last-playing (playing? n))
                                   (reset! last-playing (playing? n))
                                   (seesaw/repaint! player))
                                 (when (not= @last-time (time-played n))
                                   (reset! last-time (time-played n))
                                   (seesaw/repaint! [time]))
                                 (let [now-remaining (when-let [played (time-played n)] (time-left n played))]
                                   (when (not= @last-remain now-remaining)
                                     (reset! last-remain now-remaining)
                                     (seesaw/repaint! [remain])))
                                 (when (not= @last-beat (current-beat n))
                                   (reset! last-beat (current-beat n))
                                   (seesaw/repaint! beat))
                                 (when (not= @last-on-air (on-air? n))
                                   (reset! last-on-air (on-air? n))
                                   (seesaw/repaint! on-air))
                                 (when (not= @last-tempo (tempo-values n))
                                   (reset! last-tempo (tempo-values n))
                                   (seesaw/repaint! tempo))))
          (catch Exception e
            (timbre/error e "Problem updating player status row")))))
    row))

(defn- create-player-cells
  "Creates the cells for each possible player in the Player Status
  window, drawn at the specified scale factor. A value will be
  delivered to `shutdown-chan` when the window is closed, or the cells
  are replaced by a set at a different scale, telling the row to
  unregister any event listeners and exit any animation loops."
  [shutdown-chan scale detail-zooms]
  (mapv (partial create-player-cell shutdown-chan scale detail-zooms) (range 1 7)))

(defn- make-window-visible
  "Ensures that the Player Status window is in front, not too far off
  the screen, and shown."
  [trigger-frame globals]
  (let [^JFrame window @player-window]
    (ui-scale/restore-window window :player-status trigger-frame)  ; Same display as last time, if connected.
    (seesaw/show! window)
    (.toFront window)
    (.setAlwaysOnTop window (boolean (:player-status-always-on-top @globals)))))

(defn no-player-text
  "Returns the text that explains why no players are shown, based on
  our connection state."
  []
  (case @connection/state
    :reconnecting (str "<html><center>Players offline.<br>Looking for players, will connect automatically.<br>"
                       "<small>Network menu, Network Activity shows what we see.</small></center></html>")
    :offline      "<html><center>Offline.<br>Check Online in the Network menu to look for players.</center></html>"
    "No players are currently visible on the network."))

(defn build-no-player-indicator
  "Creates a label with a large border that reports the absence of any
  players on the network."
  []
  (let [^JLabel no-players (seesaw/label :text (no-player-text) :halign :center
                                         :font (util/get-display-font :orbitron Font/PLAIN 16))]
    (.setBorder no-players (javax.swing.border.EmptyBorder. 10 10 10 10))
    no-players))

(defn- update-slot-labels
  "Updates the USB/SD labels of a player cell in case the device is an
  XDJ-XZ or -AZ, which have two USB slots instead."
  [cell ^DeviceAnnouncement device]
  (seesaw/invoke-soon
    (if (or (= "XDJ-XZ" (.getDeviceName device)) (.isXdjAz device))
      (do
        (seesaw/value! (seesaw/select cell [:#sd-label]) (if (.isXdjAz device) "USB 2:" "USB 1:"))
        (seesaw/value! (seesaw/select cell [:#usb-label]) (if (.isXdjAz device) "USB 1:" "USB 2:")))
      (do
        (seesaw/value! (seesaw/select cell [:#sd-label]) "SD:")
        (seesaw/value! (seesaw/select cell [:#usb-label]) "USB:")))))

(defn- default-column-calculator
  "The function to use to calculate the number of columns the player
  status window should have if the user hasn't expressed their own
  preferences via the `:player-status-columns` trigger global. Players
  are always stacked top to bottom in full-width rows, so this is one
  column."
  [_num-players]
  1)

(defn- player-columns
  "Determine how many columns the player status window should have,
  given the number of players that is visible on the network. Checks
  the value, if any, stored under the key `:player-status-columns` in
  the trigger globals. If that is an integer, uses it. If it is a
  function, calls it with the number of visible players, and if it
  returns an integer, uses that. Otherwise (or if there is a problem
  calling the function, uses `default-column-calculator`."
  [visible-players]
  (let [num-players     (count visible-players)
        default-columns (default-column-calculator num-players)]
    (if-let [cols (:player-status-columns @@(requiring-resolve 'beat-link-trigger.expressions.triggers/globals))]
      (cond
        (integer? cols)
        cols

        (ifn? cols)
        (try
          (let [result (cols num-players)]
            (if (integer? result)
              result
              (do
                (timbre/warn ":player-status-columns function returned non-integer result, using default rules."
                             "Ignoring returned result:" result)
                default-columns)))
          (catch Throwable t
            (timbre/error t "Problem running :player-status-columns function, using default rules.")
            default-columns))

        :else
        (do
          (timbre/warn ":player-status-columns holds neither an integer nor a function, using default rules.")
          default-columns))
      default-columns)))

;; How the Player Status window chooses columns and scale.
;;
;; When the window is at the size it packs to, cells are drawn at the
;; interface zoom factor and stacked in one column (unless the user set
;; `:player-status-columns`). Once the user resizes or maximizes the
;; window, the rows share its height equally and are rebuilt at the
;; scale that fills it: taller rows get larger text and displays,
;; while the waveforms stretch across whatever width is left.

(def ^:private min-fit-scale
  "The smallest scale at which cells will be drawn to fit a small
  window. Below this the window scrolls instead."
  0.6)

(def ^:private max-fit-scale
  "The largest scale at which cells will be drawn to fill a big window."
  3.0)

(def ^:private max-info-share
  "The largest share of a row's width the information block may take
  when scaling up, so the waveforms always keep most of the row."
  0.28)

(defn- visible-player-cells
  "Returns the cells of the players currently visible on the network.
  Also updates the USB/SD labels in case the device is an XDJ-XZ,
  which has two USB slots instead. If we are in Opus Quad mode, the
  labels will already be in the right state."
  [players]
  (if-not (.isRunning virtual-cdj)
    []  ; While offline, cells could not show anything, so we show the no-players indicator.
    (doall (keep-indexed (fn [index player]
                         (when-let [device (.getLatestAnnouncementFrom device-finder (inc index))]
                           (when-not (opus-quad?) (update-slot-labels player device))
                           player))
                       players))))

(defn- players-present
  "Builds a grid to contain the cells of the players which are
  currently visible on the network, and if there are none, to contain
  the no-players indicator. Players are stacked top to bottom, one
  full-width row each, sharing the height equally. The user can ask
  for more columns by setting a value under the key
  `:player-status-columns` in the trigger globals."
  [visible no-players columns]
  (let [grid (seesaw/grid-panel :id :players :background Color/BLACK
                                :columns (max 1 (int (or columns (player-columns visible)))))]
    (seesaw/config! grid :items (or (seq visible) [no-players]))
    grid))

(defn- user-columns
  "Returns the column count the user asked for through
  `:player-status-columns` in the trigger globals, or `nil` if they
  have not set one."
  [visible]
  (when (contains? @@(requiring-resolve 'beat-link-trigger.expressions.triggers/globals) :player-status-columns)
    (player-columns visible)))

(defn- best-fit
  "Finds the scale factor and column count that let `n` cells, each
  `natural-w` by `natural-h` pixels at scale 1.0, fill an area of
  `avail-w` by `avail-h` pixels as fully as possible. If `forced` is
  not `nil`, only that column count is considered. Returns a tuple of
  scale and columns; ties go to fewer columns."
  [n natural-w natural-h avail-w avail-h forced]
  (let [options (for [cols (if forced [(max 1 (int forced))] (range 1 (inc n)))
                      :let [rows (long (Math/ceil (/ (double n) cols)))]]
                  [(min (/ (double avail-w) (* cols natural-w))
                        (/ (double avail-h) (* rows natural-h)))
                   cols])]
    (reduce (fn [best option] (if (> (first option) (first best)) option best)) options)))

(defn- fit-scale
  "Rounds a fitting scale down to a multiple of 0.05, so small size
  changes don't cause constant rebuilding, and keeps it within the
  supported range."
  ^double [fit]
  (max min-fit-scale (min max-fit-scale (/ (Math/floor (* 20.0 (double fit))) 20.0))))

(defonce ^{:doc "No longer needed: the Player Status window can now
  always be resized and maximized, and scales its contents to fit.
  Kept so that Global Setup Expressions which set it still work."}
  allow-ugly-resizing (atom false))

(def ^:private a9-max-share
  "The most of the window's width the A9 panel may take."
  0.42)

(def ^:private a9-status-h
  "Height of the status line above the A9 panel, in pixels at scale 1."
  26)

(defn- a9-panel-width
  "How wide the A9 panel should be for content `w` by `h` pixels: as wide
  as its shape needs at full height, but never more than its share."
  ^long [w h]
  (long (max 0 (min (* a9-max-share w)
                    (* (/ a9/width a9/height) (- h a9-status-h 12))))))

(defn- create-a9-panel
  "The DJM-A9 panel shown on the right of Player Status while mixer MIDI
  data arrives. Draws the whole mixer scaled to fit, with a status line
  naming where the data comes from."
  ^JComponent []
  (doto (proxy [javax.swing.JPanel] []
          (paintComponent [^Graphics2D g]
            (try
              (let [^javax.swing.JPanel this this
                    w (.getWidth this)
                    h (.getHeight this)
                    {:keys [availability network channels global]} (mixer/snapshot)]
                (.setColor g Color/BLACK)
                (.fillRect g 0 0 w h)
                (.setColor g palette/outline)
                (.fillRect g 0 0 1 h)
                (.setRenderingHint g RenderingHints/KEY_TEXT_ANTIALIASING RenderingHints/VALUE_TEXT_ANTIALIAS_ON)
                (.setFont g (Font. Font/SANS_SERIF Font/PLAIN 14))
                (.setColor g palette/green)
                (.drawString g (str "DJM-A9   " (:text availability)) 12 18)
                (a9/paint g 8 a9-status-h (- w 12) (- h a9-status-h 6)
                          {:channels channels
                           :global   (assoc-in global [:beat-fx :bpm] (:bpm network))}))
              (catch Throwable t
                (timbre/debug t "Problem drawing A9 panel")))))
    (.setBackground Color/BLACK)
    (.setVisible false)))

(defn- create-window
  "Creates the Player Status window. It can be resized and maximized;
  once its size differs from the size it packs to, the player cells
  are scaled, and arranged in the number of columns, that fills the
  window best."
  []
  (try
    (util/load-fonts)
    (let [^JFrame root  (seesaw/frame :title "Player Status"
                                      :on-close :dispose)
          _             (util/set-window-icon! root)
          no-players    (build-no-player-indicator)
          detail-zooms  (atom {})
          ;; The A9 panel sits on the right, shown only while mixer MIDI data arrives.
          a9-panel      (create-a9-panel)
          a9-shown?     (fn [] (.isVisible a9-panel))
          size-a9!      (fn [w h]
                          (.setPreferredSize a9-panel (Dimension. (int (if (a9-shown?) (a9-panel-width w h) 0))
                                                                  (int (max 1 h)))))
          ;; :scale and :cells describe the current cells, :chan shuts them down, :natural is their size
          ;; at scale 1.0, :columns is the current column count, and :packed-size the size the window
          ;; had after we last packed it.
          state         (atom {})
          ;; Player cells are only built while online. Building them starts the finders (and the
          ;; VirtualCdj) through the waveform components, which would block the Swing thread while
          ;; offline. While offline the window shows just the players-offline indicator.
          build-cells!  (fn [scale]
                          (let [old-chan (:chan @state)]
                            (when old-chan (>!! old-chan :done))
                            (if-not (.isRunning virtual-cdj)
                              (swap! state assoc :scale scale :chan nil :cells [] :natural [1.0 1.0]
                                     :natural-info-w 1.0)
                              (let [chan            (async/promise-chan)
                                    cells           (create-player-cells chan scale detail-zooms)
                                    ^Dimension size (.getPreferredSize ^JComponent (first cells))]
                                (swap! state assoc :scale scale :chan chan :cells cells
                                       :natural [(max 1.0 (/ (.getWidth size) scale))
                                                 (max 1.0 (/ (.getHeight size) scale))]
                                       :natural-info-w (if-let [^JComponent info (.getClientProperty
                                                                                  ^JComponent (first cells) ::info)]
                                                         (max 1.0 (/ (.getWidth (.getPreferredSize info)) scale))
                                                         1.0))))))
          show-grid!    (fn [visible columns]
                          (swap! state assoc :columns columns)
                          (seesaw/config! root :content (seesaw/border-panel
                                                         :background Color/BLACK
                                                         :center (seesaw/scrollable
                                                                  (players-present visible no-players columns)
                                                                  :hscroll :as-needed :vscroll :as-needed)
                                                         :east a9-panel))
                          (.revalidate (.getRootPane root))
                          (.repaint root))
          pack!         (fn []
                          (let [zoom (ui-scale/zoom-factor)]
                            (when (not= zoom (:scale @state))
                              (build-cells! zoom))
                            (let [visible (visible-player-cells (:cells @state))]
                              (show-grid! visible (player-columns visible))
                              (when (a9-shown?)
                                ;; Natural size: as tall as the player rows, as wide as the mixer's shape needs.
                                (let [[_ nat-h] (:natural @state)
                                      cols      (max 1 (int (player-columns visible)))
                                      rows      (max 1 (long (Math/ceil (/ (double (max 1 (count visible))) cols))))
                                      grid-h    (* rows (double nat-h) (double (or (:scale @state) 1.0)))]
                                  (size-a9! 1.0E9 (max 480.0 grid-h))))
                              (seesaw/pack! root)
                              (swap! state assoc :packed-size (.getSize root))
                              ;; Never pack wider than the screen. Shrinking the window makes it user-sized,
                              ;; so the resize handler fits rows and panel into it.
                              (let [screen (.getMaximumWindowBounds (java.awt.GraphicsEnvironment/getLocalGraphicsEnvironment))]
                                (when (> (.getWidth root) (.getWidth screen))
                                  (.setSize root (int (.getWidth screen)) (int (min (.getHeight root) (.getHeight screen)))))))))
          fit!          (fn []
                          (let [visible (visible-player-cells (:cells @state))
                                n       (count visible)
                                content (.getContentPane root)
                                _       (size-a9! (.getWidth content) (.getHeight content))
                                avail-w (- (.getWidth content) 4 (if (a9-shown?) (a9-panel-width (.getWidth content)
                                                                                                  (.getHeight content))
                                                                     0))
                                avail-h (- (.getHeight content) 4)]
                            (if (or (zero? n) (< avail-w 50) (< avail-h 50))
                              (show-grid! visible nil)
                              (let [[nat-w nat-h] (:natural @state)
                                    forced        (or (user-columns visible) 1)
                                    info-cap      (/ (* max-info-share avail-w) (double (:natural-info-w @state)))
                                    [fit _]       (best-fit n nat-w nat-h avail-w avail-h forced)
                                    scale         (fit-scale (min fit info-cap))]
                                (when (> (Math/abs (- scale (double (:scale @state)))) 0.001)
                                  (build-cells! scale))
                                ;; The natural size is only an estimate until cells are built at this scale,
                                ;; so shrink a step if the new cells turn out not to fit.
                                (let [[nat-w nat-h] (:natural @state)
                                      [refit cols]  (best-fit n nat-w nat-h avail-w avail-h forced)
                                      rescale       (fit-scale (min refit info-cap))]
                                  (when (< rescale (:scale @state))
                                    (build-cells! rescale))
                                  (show-grid! (visible-player-cells (:cells @state)) cols))))))
          user-sized?   (fn []
                          (or (ui-scale/maximized? root)
                              (and (:packed-size @state) (not= (.getSize root) (:packed-size @state)))))
          refresh!      (fn []  ; Players came or went, lay out again for the current window size.
                          (try
                            (when (.isDisplayable root)
                              (seesaw/config! no-players :text (no-player-text))
                              (if (user-sized?) (fit!) (pack!)))
                            (catch Throwable t
                              (timbre/error t "Problem laying out Player Status window"))))
          rebuild!      (fn []  ; We went online or offline: fresh cells online, none offline.
                          (try
                            (when (.isDisplayable root)
                              (build-cells! (or (:scale @state) (ui-scale/zoom-factor)))
                              (refresh!))
                            (catch Throwable t
                              (timbre/error t "Problem rebuilding Player Status window"))))
          state-key     (keyword (gensym "player-status-connection-"))
          resized!      (fn []  ; The window changed size. Fill it, or go back to natural size if it was restored.
                          (try
                            (when (.isDisplayable root)
                              (cond
                                (user-sized?)                                (fit!)
                                (not= (ui-scale/zoom-factor) (:scale @state)) (pack!)))
                            (catch Throwable t
                              (timbre/error t "Problem resizing Player Status window"))))
          resize-timer  (doto (javax.swing.Timer. 150 (reify java.awt.event.ActionListener
                                                        (actionPerformed [_this _] (resized!))))
                          (.setRepeats false))
          ;; Shows the A9 panel when mixer MIDI starts arriving, hides it when it stops, and
          ;; redraws it while shown. Laying out again gives the waveforms back the space.
          a9-timer      (javax.swing.Timer. 80 (reify java.awt.event.ActionListener
                                                 (actionPerformed [_this _]
                                                   (try
                                                     (let [want? (boolean (:available? (mixer/availability)))]
                                                       (if (not= want? (a9-shown?))
                                                         (do (.setVisible a9-panel want?)
                                                             (refresh!))
                                                         (when want? (.repaint a9-panel))))
                                                     (catch Throwable t
                                                       (timbre/debug t "Problem updating A9 panel"))))))
          zoom-key      (keyword (gensym "player-status-"))
          dev-listener  (reify DeviceAnnouncementListener  ; Update the grid contents as players come and go
                          (deviceFound [_this _]
                            (seesaw/invoke-later (refresh!)))
                          (deviceLost [_this _]
                            (seesaw/invoke-later (refresh!))))
          stop-listener (reify LifecycleListener  ; Stay open while offline, and show players again when back.
                          (started [_this _sender])  ; We rebuild once fully online, see the state watch below.
                          (stopped [_this _sender]
                            (seesaw/invoke-later (rebuild!))))]
      (.setMinimumSize root (Dimension. 320 160))
      (pack!)
      (.addDeviceAnnouncementListener device-finder dev-listener)
      (.addLifecycleListener virtual-cdj stop-listener)
      ;; Build player cells only once we are fully online (the finders are already running then,
      ;; so building cells does not start anything on the Swing thread).
      (add-watch connection/state state-key (fn [_ _ old new]
                                              (when (not= old new)
                                                (seesaw/invoke-later
                                                 (if (or (= new :online) (= old :online))
                                                   (rebuild!)
                                                   (refresh!))))))
      ;; Changing the interface zoom returns the window to its natural size at the new zoom,
      ;; unless it is maximized, in which case the cells keep filling it.
      (ui-scale/add-zoom-listener zoom-key (fn [_]
                                             (if (ui-scale/maximized? root)
                                               (refresh!)
                                               (do (swap! state dissoc :packed-size)
                                                   (pack!)))))
      (seesaw/listen root :window-closed (fn [_]
                                           (when-let [chan (:chan @state)] (>!! chan :done))
                                           (.stop resize-timer)
                                           (.stop a9-timer)
                                           (ui-scale/remove-zoom-listener zoom-key)
                                           (reset! player-window nil)
                                           (.removeDeviceAnnouncementListener device-finder dev-listener)
                                           (.removeLifecycleListener virtual-cdj stop-listener)
                                           (remove-watch connection/state state-key)
                                           (doseq [^JFrame detail (vals @waveform-windows)]
                                             (.dispose detail))))
      (ui-scale/remember-window root :player-status false)  ; Remember the display, and whether maximized.
      (seesaw/listen root :component-resized (fn [_] (.restart resize-timer)))
      (.addWindowStateListener root (reify java.awt.event.WindowStateListener
                                      (windowStateChanged [_this _] (.restart resize-timer))))
      (.setResizable root true)
      (.start a9-timer)
      (reset! player-window root))
    (catch Exception e
      (timbre/error e "Problem creating Player Status window."))))

(defn show-window
  "Open the Player Status window if it is not already open."
  [trigger-frame globals]
  (locking player-window
    (when-not @player-window (create-window)))
  (make-window-visible trigger-frame globals))
