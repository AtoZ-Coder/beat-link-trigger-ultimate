(ns beat-link-trigger.players
  "Provides the user interface for seeing the status of active
  players."
  (:require [beat-link-trigger.a9-panel :as a9]
            [beat-link-trigger.metadata-guard :as metadata-guard]
            [beat-link-trigger.connection :as connection]
            [beat-link-trigger.mixer :as mixer]
            [beat-link-trigger.palette :as palette]
            [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.sim-feed :as sim-feed]
            [beat-link-trigger.simulator :as simulator]
            [beat-link-trigger.tabs :as tabs]
            [beat-link-trigger.ui-scale :as ui-scale]
            [beat-link-trigger.util :as util]
            [clojure.core.async :as async :refer [<! >!!]]
            [clojure.java.io :as io]
            [clojure.string]
            [seesaw.core :as seesaw]
            [seesaw.mig :as mig]
            [taoensso.timbre :as timbre])
  (:import [beat_link_trigger.waveform SharpWaveformDetailComponent SharpWaveformPreviewComponent]
           [java.awt Color Dimension Font Graphics2D RenderingHints]
           [java.awt.event MouseEvent WindowEvent]
           [javax.imageio ImageIO]
           [javax.swing JComponent JFrame JLabel JPanel UIManager]
           [org.deepsymmetry.beatlink CdjStatus CdjStatus$TrackSourceSlot CdjStatus$TrackType
            DeviceAnnouncement DeviceAnnouncementListener DeviceFinder DeviceUpdate
            LifecycleListener MediaDetailsListener VirtualCdj]
           [org.deepsymmetry.beatlink.data AlbumArt AlbumArtListener AnalysisTagFinder AnalysisTagListener
            ArtFinder MetadataFinder MountListener SearchableItem SlotReference TimeFinder TrackMetadata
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
  (if-let [sim (sim-feed/player n)]
    (boolean (:playing sim))
    (and (.isRunning virtual-cdj)
         (when-let [^CdjStatus status (.getLatestStatusFor virtual-cdj (int n))]
           (.isPlaying status)))))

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
  (if-let [sim (sim-feed/player n)]
    (boolean (:on-air sim))
    (and (.isRunning virtual-cdj)
         (when-let [^CdjStatus status (.getLatestStatusFor virtual-cdj (int n))]
           (.isOnAir status)))))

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
  (if-let [sim (sim-feed/player n)]
    (when-let [^CdjStatus status (:status sim)]
      (let [bb (.getBeatWithinBar status)] (when (<= 1 bb 4) bb)))
  (let [result (and (.isRunning time-finder)
                    (when-let [^TrackPositionUpdate update (.getLatestPositionFor time-finder (int n))]
                      (.getBeatWithinBar update)))
        coarse (when-let [^CdjStatus status (.getLatestStatusFor virtual-cdj (int n))]
                 (.getBeatWithinBar status))  ; CDJ-3000 sends precise position even with no beat grid.
        result (if (and result (pos? result)) result coarse)]
    (when (and result (<= 1 result 4))
      result))))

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
  (if-let [sim (sim-feed/player n)]
    (when-let [^CdjStatus status (:status sim)]
      [(* 100.0 (- (double (or (:pitch sim) 1.0)) 1.0)) (.getEffectiveTempo status) (boolean (:master sim)) false false])
  (when-let [^DeviceUpdate u (when (.isRunning time-finder) (.getLatestUpdateFor time-finder n))]
    (let [^CdjStatus cdj-status (.getLatestStatusFor virtual-cdj n)]
      [(org.deepsymmetry.beatlink.Util/pitchToPercentage (.getPitch u))
       (when (not= 65535 (.getBpm u)) (.getEffectiveTempo u))  ; Detect when tempo is not valid
       (.isTempoMaster u)
       (true? (when cdj-status (.isSynced cdj-status)))
       (true? (when cdj-status (.isBpmOnlySynced cdj-status)))]))))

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
             usb-label usb-name sd-label sd-name art detail preview n]}]
  (let [gap        (scaled s 6)
        card       palette/card
        line       (java.awt.Color. 0x20242b)
        ;; Player number, title and artist on the left of the header, on-air and times on the right.
        header     (doto ^JComponent (mig/mig-panel
                                      :background card
                                      :constraints [(str "insets " gap " " (scaled s 10) " " gap " " (scaled s 10)
                                                         ", gap " (scaled s 10))
                                                    "[][grow 0, shrink 50][grow][][][][]" ""]
                                      :items [[player "aligny center"]
                                              ;; A long title may shrink: it must never push the row wider
                                              ;; than the window, or the tempo block slides out of view.
                                              [title-label "aligny center, wmin 0"]
                                              [artist-label "aligny center, wmin 0, growx"]
                                              [on-air "aligny center"]
                                              [time "aligny center"]
                                              [(seesaw/label :text "/" :foreground palette/muted) "aligny center"]
                                              [remain "aligny center"]])
                     (.setBorder (javax.swing.BorderFactory/createMatteBorder 0 0 1 0 line)))
        ;; Tempo and beat in a narrow block on the right, like a deck readout.
        info       (doto ^JComponent (mig/mig-panel
                                      :background card
                                      :constraints [(str "insets " gap " " (scaled s 10) ", gap 0 " gap ", aligny center")
                                                    "" ""]
                                      :items [[big-tempo "wrap"]
                                              [beat "wrap"]
                                              [mood-label "split 2, hidemode 3"] [bank-label "wrap, hidemode 3"]
                                              ;; Hidden, but they must stay in the row: other code finds them by id.
                                              [usb-label "split 4, hidemode 3"] [usb-name "hidemode 3"]
                                              [sd-label "hidemode 3"] [sd-name "hidemode 3"]])
                     (.setBorder (javax.swing.BorderFactory/createMatteBorder 0 1 0 0 line)))
        ;; The scrolling waveform fills the rest, play position fixed under the center needle.
        wave-panel (mig/mig-panel
                    :background card
                    :constraints ["insets 0, gap 0, fill" "[grow]" "[grow]"]
                    ;; Fixed preferred width: the waveform component asks for the whole track's width once a
                    ;; track loads, which used to widen the row and push the tempo block off to the right.
                    :items [[(or detail preview) (str "grow, push, w " (scaled s 60) ":" (scaled s 300)
                                                      ", hmin " (scaled s 60))]])
        row        (seesaw/border-panel :id (keyword (str "player-" n))
                                        :background card
                                        :north header
                                        :east info
                                        :center wave-panel)]
    ;; Shown elsewhere or not part of the compact rows: artwork, media slots, and the overview when the
    ;; scrolling detail is there. They keep updating, so nothing else changes.
    (doseq [^JComponent c [art usb-label usb-name sd-label sd-name]] (.setVisible c false))
    (.setBorder ^JComponent row (javax.swing.BorderFactory/createLineBorder palette/card-edge))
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
        last-note      (atom nil)  ; Track info guard's note while this player's info is missing.
        small-font     (let [^Font base (UIManager/getFont "Label.font")]
                         (.deriveFont base (float (* s 10.5))))
        title-label    (seesaw/label :text "[track metadata not available]"
                                     :font (Font. "sansserif" Font/BOLD (scaled s 16)) :foreground palette/text)
        artist-label   (seesaw/label :text "" :font (Font. "sansserif" Font/PLAIN (scaled s 13))
                                     :foreground palette/light-blue)
        usb-name       (seesaw/label :id :usb-name :foreground palette/muted :font small-font
                                     :text (if (opus-quad?) "" "Empty"))
        usb-label      (seesaw/label :id :usb-label :foreground palette/muted :font small-font
                                     :text (if (opus-quad?)
                                             (if (> n num-opus-usb-slots) "" (str "USB " n ":"))
                                             "USB:"))
        sd-name        (seesaw/label :id :sd-name :foreground palette/muted :font small-font
                                     :text (if (opus-quad?) "" "Empty"))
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
                                                 :usb-label usb-label :usb-name usb-name
                                                 :sd-label sd-label :sd-name sd-name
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
                             CdjStatus$TrackSourceSlot/USB_SLOT usb-name
                             CdjStatus$TrackSourceSlot/SD_SLOT sd-name
                             nil)))
        mount-listener (reify
                         MountListener
                         (mediaMounted [_this slot-reference]
                           (when-let [label (slot-elems slot-reference)]
                             (seesaw/invoke-later
                               (seesaw/config! label :text (media-description slot-reference)))))
                         (mediaUnmounted [_this slot-reference]
                           (when-let [label (slot-elems slot-reference)]
                             (seesaw/invoke-soon
                               (seesaw/config! label :text "Empty"))))

                         MediaDetailsListener
                         (detailsAvailable [_this details]
                           (let [slot-reference (.-slotReference details)
                                 label          (slot-elems slot-reference)]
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
                                 (let [note (get @metadata-guard/notes n)]
                                   (when (not= note @last-note)
                                     (reset! last-note note)
                                     (if (and note (nil? (.getLatestMetadataFor metadata-finder (int n))))
                                       (seesaw/invoke-soon (seesaw/config! title-label :text note))
                                       (update-metadata-labels (.getLatestMetadataFor metadata-finder (int n))
                                                               n title-label artist-label))))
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

(defn- create-sim-cell
  "Creates a Waveforms row for Test Mode player `n`, fed by the Playback
  Simulator instead of the network. Its waveform components are given
  the track data directly, so building it never starts the finders."
  [shutdown-chan scale detail-zooms n]
  (let [s            (double scale)
        sim          (sim-feed/player n)
        track        (:track sim)
        duration     (int (or (get-in track [:metadata :duration]) 0))
        preview      (SharpWaveformPreviewComponent. (:preview track) duration (:cue-list track))
        detail       (when @should-show-details
                       (SharpWaveformDetailComponent. ^WaveformDetail (:detail track)
                                                      ^org.deepsymmetry.beatlink.data.CueList (:cue-list track)
                                                      ^org.deepsymmetry.beatlink.data.BeatGrid (:grid track)))
        art          (scaled-canvas (* s 0.7) 80 80 (partial paint-art n))
        on-air       (scaled-canvas s 55 20 (partial paint-on-air n))
        beat         (scaled-canvas s 55 5 (partial paint-beat n))
        player       (scaled-canvas (* s 0.7) 56 56 (partial paint-player-number n))
        time         (scaled-canvas (* s 0.7) 140 40 (partial paint-time n false false))
        remain       (scaled-canvas (* s 0.7) 140 40 (partial paint-time n true false))
        tempo        (scaled-canvas s 200 80 (partial paint-big-tempo n))
        small-font   (let [^Font base (UIManager/getFont "Label.font")]
                       (.deriveFont base (float (* s 10.5))))
        title-label  (seesaw/label :font (Font. "sansserif" Font/BOLD (scaled s 16)) :foreground palette/text)
        artist-label (seesaw/label :font (Font. "sansserif" Font/PLAIN (scaled s 13)) :foreground palette/light-blue)
        hidden       (fn [] (seesaw/label :foreground palette/muted :font small-font :visible? false))
        set-labels!  (fn [track]
                       (seesaw/invoke-soon
                        (seesaw/config! title-label :text (str "TEST \u00b7 " (or (get-in track [:metadata :title])
                                                                               "[no title]")))
                        (seesaw/config! artist-label :text (or (get-in track [:metadata :artist]) "[no artist]"))))
        {:keys [row]} (layout-player-row s {:player player :title-label title-label
                                            :artist-label artist-label :big-tempo tempo
                                            :on-air on-air :beat beat :time time :remain remain
                                            :mood-label (hidden) :bank-label (hidden)
                                            :usb-label (hidden) :usb-name (hidden)
                                            :sd-label (hidden) :sd-name (hidden)
                                            :art art :detail detail :preview preview :n n})
        last-track   (atom track)
        last-state   (atom nil)]
    (when-let [song-structure (:song-structure track)]
      (.setSongStructure preview song-structure)
      (when detail (.setSongStructure ^SharpWaveformDetailComponent detail song-structure)))
    (when detail
      (.setScale ^SharpWaveformDetailComponent detail (int (get @detail-zooms n 3)))
      (seesaw/listen detail :mouse-wheel-moved
                     (fn [^java.awt.event.MouseWheelEvent e]
                       (let [zoom (max 1 (min 32 (+ (.getScale ^SharpWaveformDetailComponent detail)
                                                    (Integer/signum (.getWheelRotation e)))))]
                         (swap! detail-zooms assoc n zoom)
                         (.setScale ^SharpWaveformDetailComponent detail (int zoom))))))
    (set-labels! track)
    (let [tick! (fn []  ; Follow the simulator: a new track on the deck, then the play position.
                  (when-let [sim (sim-feed/player n)]
                    (let [track (:track sim)]
                      (when-not (identical? track @last-track)  ; The user picked another track on this deck.
                        (reset! last-track track)
                        (let [^org.deepsymmetry.beatlink.data.CueList cue-list (:cue-list track)]
                          (.setWaveformPreview preview ^org.deepsymmetry.beatlink.data.WaveformPreview (:preview track)
                                               (int (or (get-in track [:metadata :duration]) 0)) cue-list)
                          (when detail
                            (.setWaveform ^SharpWaveformDetailComponent detail ^WaveformDetail (:detail track)
                                          cue-list ^org.deepsymmetry.beatlink.data.BeatGrid (:grid track))))
                        (set-labels! track)))
                    (let [now [(:time sim) (:playing sim) (:on-air sim) (:master sim) (:pitch sim) (current-beat n)]]
                      (when (not= now @last-state)
                        (reset! last-state now)
                        (let [t (long (or (:time sim) 0)) playing (boolean (:playing sim))]
                          (.setPlaybackState preview (int n) t playing)
                          (when detail
                            (.setPlaybackState ^SharpWaveformDetailComponent detail (int n) t playing)))
                        (seesaw/repaint! [player time remain beat on-air tempo])))))]
      (async/go  ; Until the window closes or the cells are rebuilt.
        (while (nil? (async/poll! shutdown-chan))
          (try
            (async/alt!
              shutdown-chan nil
              (async/timeout 20) (tick!))
            (catch Exception e
              (timbre/error e "Problem updating Test Mode player row"))))))
    row))

(defn- create-sim-cells
  "Creates Waveforms rows for the players Test Mode is simulating."
  [shutdown-chan scale detail-zooms]
  (mapv (partial create-sim-cell shutdown-chan scale detail-zooms) (sort (keys @sim-feed/players))))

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
                                         :font (Font. Font/SANS_SERIF Font/PLAIN 15)
                                         :foreground (Color. 0x8a93a0))]
    (.setBorder no-players (javax.swing.border.EmptyBorder. 10 10 10 10))
    no-players))

(defn- update-slot-labels
  "Updates the USB/SD labels of a player cell in case the device is an
  XDJ-XZ or -AZ, which have two USB slots instead."
  [cell ^DeviceAnnouncement device]
  (seesaw/invoke-soon
    ;; Missing labels must never stop the player grid from being laid out.
    (when-let [sd (seesaw/select cell [:#sd-label])]
      (when-let [usb (seesaw/select cell [:#usb-label])]
        (if (or (= "XDJ-XZ" (.getDeviceName device)) (.isXdjAz device))
          (do
            (seesaw/value! sd (if (.isXdjAz device) "USB 2:" "USB 1:"))
            (seesaw/value! usb (if (.isXdjAz device) "USB 1:" "USB 2:")))
          (do
            (seesaw/value! sd "SD:")
            (seesaw/value! usb "USB:")))))))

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
    ;; While offline, cells could not show anything, so we show the no-players indicator,
    ;; unless Test Mode is simulating players.
    (filterv (fn [cell] (some->> (seesaw/id-of cell) name (re-find #"\d+") parse-long sim-feed/player)) players)
    (doall (keep-indexed (fn [index player]
                         (when-let [device (.getLatestAnnouncementFrom device-finder (inc index))]
                           (when-not (opus-quad?) (update-slot-labels player device))
                           player))
                       players))))

(defn- offline-card
  "A card standing in for player `n`, which was seen this session but
  has dropped off the network."
  [n]
  (let [line    (java.awt.Color. 0x20242b)
        badge   (doto ^JComponent (seesaw/label :text (str n) :halign :center :foreground palette/text
                                    :font (Font. Font/SANS_SERIF Font/BOLD 15) :background (java.awt.Color. 0x232830))
                  (.setOpaque true)
                  (.setPreferredSize (Dimension. 26 22)))
        header  (doto ^JComponent (mig/mig-panel
                                   :background palette/card
                                   :constraints ["insets 6 10 6 10, gap 12" "[][grow][]" ""]
                                   :items [[badge ""]
                                           [(seesaw/label :text (str "Player " n) :foreground palette/muted) ""]
                                           [(seesaw/label :text "Player offline \u00b7 reconnecting"
                                                          :foreground palette/amber) ""]])
                  (.setBorder (javax.swing.BorderFactory/createMatteBorder 0 0 1 0 line)))
        message (seesaw/label :halign :center :foreground palette/muted :font (Font. Font/SANS_SERIF Font/PLAIN 15)
                              :text (str "<html><center>Player " n " offline. Reconnecting automatically.</center></html>"))]
    (doto ^JComponent (seesaw/border-panel :background palette/card :north header :center message)
      (.setBorder (javax.swing.BorderFactory/createLineBorder palette/card-edge)))))

(defn- player-slots
  "The visible player cells, plus an offline card for each player seen
  earlier this session that is gone now, in player number order."
  [visible]
  (let [number  (fn [c] (some->> (seesaw/id-of c) name (re-find #"\d+") parse-long))
        present (set (keep number visible))
        lost    (remove present @tabs/seen)]
    (if (empty? lost)
      visible
      (map second (sort-by first (concat (map (fn [c] [(number c) c]) visible)
                                         (map (fn [n] [n (offline-card n)]) lost)))))))

(defn- players-present
  "Builds a grid to contain the cells of the players which are
  currently visible on the network, and if there are none, to contain
  the no-players indicator. Players are stacked top to bottom, one
  full-width row each, sharing the height equally. The user can ask
  for more columns by setting a value under the key
  `:player-status-columns` in the trigger globals."
  [visible no-players columns]
  (let [items (player-slots visible)
        grid  (seesaw/grid-panel :id :players :background palette/chrome :hgap 6 :vgap 6
                                 :border (javax.swing.BorderFactory/createEmptyBorder 8 8 8 8)
                                 :columns (max 1 (int (or columns (player-columns items)))))]
    (seesaw/config! grid :items (or (seq items) [no-players]))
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

(defn- fit-to-view
  "Wraps the player grid so it is always exactly as wide as the space
  beside the A9 panel, and as tall unless the rows need more height
  (then it scrolls up and down). It never scrolls sideways, so the
  tempo and master block at the right of each row stays in view."
  ^JComponent [^JComponent grid]
  (let [holder (proxy [JPanel javax.swing.Scrollable] [(java.awt.BorderLayout.)]
                 (getPreferredScrollableViewportSize [] (.getPreferredSize ^JPanel this))
                 (getScrollableUnitIncrement [_ _ _] (int 16))
                 (getScrollableBlockIncrement [^java.awt.Rectangle r _ _] (int (.height r)))
                 (getScrollableTracksViewportWidth [] true)
                 (getScrollableTracksViewportHeight []
                   (let [^java.awt.Component parent (.getParent ^JPanel this)]
                     (boolean (and parent (>= (.getHeight parent) (.height (.getMinimumSize ^JPanel this))))))))]
    (.setBackground ^JPanel holder palette/chrome)
    (.add ^JPanel holder grid java.awt.BorderLayout/CENTER)
    (doto (javax.swing.JScrollPane. holder javax.swing.JScrollPane/VERTICAL_SCROLLBAR_AS_NEEDED
                                    javax.swing.JScrollPane/HORIZONTAL_SCROLLBAR_NEVER)
      (.setBorder (javax.swing.BorderFactory/createEmptyBorder)))))

(defn- create-window
  "Creates the Waveforms tab (formerly the Player Status window). The
  player cells are scaled, and arranged in the number of columns, that
  fills the tab best."
  []
  (try
    (util/load-fonts)
    (let [^JPanel root  (JPanel. (java.awt.BorderLayout.))  ; Holds the player grid and A9 panel.
          a9-on         (atom (boolean (:a9-panel-shown? (prefs/get-preferences))))
          a9-toggle     (doto ^javax.swing.JToggleButton (seesaw/toggle :text "A9 Mixer" :selected? @a9-on
                                             :tip "Show the DJM-A9 beside the waveforms.")
                          (.putClientProperty "FlatLaf.style"
                                              (str "arc: 6; background: #1c2026; foreground: #c9d0da;"
                                                   "borderColor: #333a44; selectedBackground: #1f4f4a;"
                                                   "selectedForeground: #ffffff")))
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
                            (if (and (not (.isRunning virtual-cdj)) (not (sim-feed/active?)))
                              (swap! state assoc :scale scale :chan nil :cells [] :natural [1.0 1.0]
                                     :natural-info-w 1.0)
                              (let [chan            (async/promise-chan)
                                    cells           (if (.isRunning virtual-cdj)
                                                      (create-player-cells chan scale detail-zooms)
                                                      (create-sim-cells chan scale detail-zooms))
                                    ^Dimension size (if (seq cells)
                                                      (.getPreferredSize ^JComponent (first cells))
                                                      (Dimension. 1 1))]
                                (swap! state assoc :scale scale :chan chan :cells cells
                                       :natural [(max 1.0 (/ (.getWidth size) scale))
                                                 (max 1.0 (/ (.getHeight size) scale))]
                                       :natural-info-w (if-let [^JComponent info (.getClientProperty
                                                                                  ^JComponent (first cells) ::info)]
                                                         (max 1.0 (/ (.getWidth (.getPreferredSize info)) scale))
                                                         1.0))))))
          show-grid!    (fn [visible columns]
                          (swap! state assoc :columns columns
                                 :shown (set (keep #(some->> (seesaw/id-of %) name (re-find #"\d+") parse-long) visible)))
                          (.removeAll root)
                          (.add root ^java.awt.Component (seesaw/border-panel
                                      :background palette/chrome
                                      :center (fit-to-view (players-present visible no-players columns))
                                      :east a9-panel)
                                java.awt.BorderLayout/CENTER)
                          (.revalidate root)
                          (.repaint root))
          fit!          (fn []
                          (let [visible (visible-player-cells (:cells @state))
                                n       (count (player-slots visible))
                                content root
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
          refresh!      (fn []  ; Players came or went, lay out again for the current window size.
                          (try
                            (when (.isDisplayable root)
                              (seesaw/config! no-players :text (no-player-text))
                              (fit!))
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
          resize-timer  (doto (javax.swing.Timer. 150 (reify java.awt.event.ActionListener
                                                        (actionPerformed [_this _] (refresh!))))
                          (.setRepeats false))
          ;; Shows the A9 panel while the A9 Mixer button is on, and redraws it while shown.
          ;; Laying out again gives the waveforms back the space.
          ticks         (atom 0)
          a9-timer      (javax.swing.Timer. 80 (reify java.awt.event.ActionListener
                                                 (actionPerformed [_this _]
                                                   (try
                                                     ;; Safety net, about once a second: if the players on the network
                                                     ;; differ from the rows shown (a missed event, or cells built before
                                                     ;; we were fully online), build and lay out again.
                                                     (when (zero? (mod (swap! ticks inc) 12))
                                                       (let [now (if (.isRunning virtual-cdj)
                                                                   (set (keep #(let [n (.getDeviceNumber ^DeviceAnnouncement %)]
                                                                                 (when (<= 1 n 6) n))
                                                                              (.getCurrentDevices device-finder)))
                                                                   (set (keys @sim-feed/players)))]
                                                         (when (not= now (:shown @state))
                                                           ;; Test Mode players come and go while offline: fresh cells.
                                                           (if (or (and (seq now) (empty? (:cells @state)))
                                                                   (and (seq now) (not (.isRunning virtual-cdj))))
                                                             (rebuild!)
                                                             (refresh!)))))
                                                     (let [want? @a9-on]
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
      (build-cells! (ui-scale/zoom-factor))
      (fit!)
      (seesaw/listen a9-toggle :item-state-changed
                     (fn [_]
                       (reset! a9-on (seesaw/value a9-toggle))
                       (prefs/update-preferences assoc :a9-panel-shown? @a9-on)))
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
      (ui-scale/add-zoom-listener zoom-key (fn [_] (refresh!)))
      (seesaw/listen root :component-resized (fn [_] (.restart resize-timer)))
      (.start a9-timer)
      (tabs/add! "Waveforms" root)
      ;; The A9 button sits at the right end of the tab bar, shown only on this tab.
      (.add ^JPanel @tabs/tools ^java.awt.Component a9-toggle (int 0))
      (let [^javax.swing.JTabbedPane pane @tabs/pane]
        (.addChangeListener pane (reify javax.swing.event.ChangeListener
                                   (stateChanged [_this _]
                                     (.setVisible ^java.awt.Component a9-toggle (= root (.getSelectedComponent pane)))))))
      (reset! player-window root))
    (catch Exception e
      (timbre/error e "Problem creating Waveforms tab."))))

(defn show-window
  "Shows the Waveforms tab, creating it the first time. Call on the
  Swing thread."
  [_trigger-frame _globals]
  (locking player-window
    (when-not @player-window (create-window)))
  (tabs/select! "Waveforms"))
