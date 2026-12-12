(ns beat-link-trigger.metadata-guard
  "Watches that every player with a rekordbox track loaded actually gets
  its track info (title, waveform, beat grid), and repairs what it
  can when it doesn't, without ever going offline or showing a dialog.

  Every two seconds, for each player whose track info is missing:

  * after 5 seconds: asks the source player again for its database
    port. Beat Link only asks once, when the player appears, so a
    player that was still booting (answers port 65535) or briefly
    unreachable never got asked again, and its tracks never loaded.
  * after 12 seconds: if the app only reads the USB export files
    (passive), and asking players directly is safe, it starts asking
    players directly too.
  * after 25 seconds: records a problem in the status bar with what to
    check, and keeps retrying every 10 seconds.

  When the title arrives but the waveform or beat grid does not (after
  a player drops off and comes back, or when the chosen waveform style
  is missing from the USB export):

  * after 4 seconds: hands the track to the finders again, as if it
    had just loaded.
  * after 8 seconds: loads the waveform in the next style down
    (3-Band, then RGB, then Blue) for just that track.

  Also restarts the track info finders if they stopped while online.
  Beat Link itself retries a failed request on every status packet, so
  the info appears as soon as a fix takes effect."
  (:require [beat-link-trigger.problems :as problems]
            [beat-link-trigger.session-log :as session-log]
            [taoensso.timbre :as timbre])
  (:import [java.util.concurrent Executors ScheduledExecutorService ThreadFactory TimeUnit]
           [org.deepsymmetry.beatlink CdjStatus CdjStatus$TrackType DeviceAnnouncement DeviceAnnouncementListener
            DeviceFinder VirtualCdj]
           [org.deepsymmetry.beatlink.data AnalysisTagFinder ArtFinder BeatGridFinder CrateDigger DataReference
            MetadataFinder TrackMetadata TrackMetadataUpdate WaveformDetail WaveformFinder
            WaveformFinder$WaveformStyle WaveformPreview]
           [org.deepsymmetry.cratedigger.pdb RekordboxAnlz$TaggedSection RekordboxAnlz$WaveColorPreviewTag
            RekordboxAnlz$WavePreviewTag]
           [java.nio ByteBuffer]
           [org.deepsymmetry.beatlink.dbserver ConnectionManager]))

(defonce ^{:private true :doc "Player number to `{:track key :since ms :stage n :next ms}` while info is missing."}
  waiting
  (atom {}))

(defonce ^{:doc "Player number to a short note for the Waveforms tab while its track info is missing."}
  notes
  (atom {}))

(defonce ^{:private true :doc "How many checks in a row found the finders stopped while online."}
  stopped-checks
  (atom 0))

(defn- log! [msg]
  (timbre/warn msg)
  (session-log/event! "GUARD" msg))

(defn- track-key
  "Identifies the rekordbox track a player has loaded, or nil if it has
  none we can expect info for."
  [^CdjStatus s]
  (when (and (= CdjStatus$TrackType/REKORDBOX (.getTrackType s))
             (pos? (.getRekordboxId s))
             (pos? (.getTrackSourcePlayer s)))
    [(.getTrackSourcePlayer s) (.getTrackSourceSlot s) (.getRekordboxId s)]))

(defn- has-info?
  [^MetadataFinder mf n [src slot id]]
  (when-let [^TrackMetadata md (.getLatestMetadataFor mf (int n))]
    (let [ref (.trackReference md)]
      (and (= id (.rekordboxId ref)) (= src (.player ref)) (= slot (.slot ref))))))

(defn- db-port
  "The database port Beat Link knows for player `src`, -1 if none."
  [src]
  (try (.getPlayerDBServerPort (ConnectionManager/getInstance) (int src))
       (catch Throwable _ -1)))

(defn- reask-port!
  "Makes Beat Link ask player `src` for its database port again, through
  the same listener it uses when a player appears. Beat Link has no
  public call for this."
  [src]
  (try
    (when-let [^DeviceAnnouncement a (.getLatestAnnouncementFrom (DeviceFinder/getInstance) (int src))]
      (let [f (doto (.getDeclaredField ConnectionManager "announcementListener") (.setAccessible true))
            ^DeviceAnnouncementListener l (.get f (ConnectionManager/getInstance))]
        (.deviceFound l a)
        (log! (str "Asked player " src " again for its database port (it was " (db-port src) ")."))))
    (catch Throwable t
      (timbre/warn t "Could not ask player" src "again for its database port"))))

(defn- direct-requests-safe?
  "Asking players directly is safe when we use a real player number, or
  every player accepts requests from higher numbers."
  []
  (or (<= 1 (.getDeviceNumber (VirtualCdj/getInstance)) 4)
      (not (.isAnyDeviceLimitedToThreeDatabaseClients (DeviceFinder/getInstance)))))

(defn- ensure-finders!
  "Restarts the track info finders if they stopped while we are online.
  Waits for two checks in a row, so going online has time to start them."
  []
  (if (.isRunning (MetadataFinder/getInstance))
    (reset! stopped-checks 0)
    (when (>= (swap! stopped-checks inc) 2)
      (reset! stopped-checks 0)
      (log! "Track info finders had stopped while online, restarting them.")
      (doseq [start! [#(.start (MetadataFinder/getInstance))
                      #(.start (CrateDigger/getInstance))
                      #(.start (ArtFinder/getInstance))
                      #(.start (BeatGridFinder/getInstance))
                      #(.start (WaveformFinder/getInstance))
                      #(.start (AnalysisTagFinder/getInstance))]]
        (try (start!) (catch Throwable t (timbre/error t "Problem restarting a track info finder")))))))

(defn- describe [[src slot id]]
  (str "track " id " from player " src " " (.name ^Enum slot)))

(defn- fix-step!
  "Takes the next repair step for player `n`, given how long its info
  has been missing. Returns the updated waiting entry."
  [n {:keys [track since stage next] :as entry} now]
  (let [age    (- now since)
        secs   (quot age 1000)
        src    (first track)
        port   (db-port src)
        bad-port? (or (<= port 0) (= port 65535))]
    (cond
      (and (= stage 0) (>= age 5000))
      (do (log! (str "Player " n ": no track info for " (describe track) " after " secs " s, retrying."
                     " Database port " port "."))
          (when bad-port? (reask-port! src))
          (assoc entry :stage 1))

      (and (= stage 1) (>= age 12000))
      (let [mf (MetadataFinder/getInstance)]
        (when (and (.isPassive mf) (direct-requests-safe?))
          (log! "Asking players directly for track info too, not just reading the USB export files.")
          (.setPassive mf false))
        (when bad-port? (reask-port! src))
        (assoc entry :stage 2))

      (and (= stage 2) (>= age 25000))
      (let [vcdj (VirtualCdj/getInstance)
            us   (.getDeviceNumber vcdj)]
        (problems/record! (str "Player " n " track info is not loading (" (describe track) "). App is player " us
                               (if (> us 4)
                                 ". Turn on Network > Use Real Player Number? and go offline and online, or free a player number 1-4."
                                 (str ". Check the network cable to player " src ". Still retrying."))))
        (session-log/event! "GUARD" (session-log/health-line))
        (reask-port! src)
        (assoc entry :stage 3 :next (+ now 10000)))

      (and (= stage 3) (>= now next))
      (do (reask-port! src)
          (assoc entry :next (+ now 10000)))

      :else entry)))

(defonce ^{:private true :doc "Player number to `{:track key :since ms :stage n}` while the title is in but
  the waveform or beat grid is not."}
  parts-waiting
  (atom {}))

(defn- private-method [^Class c name & types]
  (doto (.getDeclaredMethod c name (into-array Class types)) (.setAccessible true)))

(defn- redeliver!
  "Hands player `n`'s track to every track info finder again, as if it
  had just loaded. Beat Link has no public call for this."
  [n ^TrackMetadata md]
  (.invoke (private-method MetadataFinder "deliverTrackMetadataUpdate" Integer/TYPE TrackMetadata)
           (MetadataFinder/getInstance) (object-array [(int n) md])))

(def ^:private fallback-styles
  "The styles to try, in order, when the chosen one cannot be loaded."
  {WaveformFinder$WaveformStyle/THREE_BAND [WaveformFinder$WaveformStyle/RGB WaveformFinder$WaveformStyle/BLUE]
   WaveformFinder$WaveformStyle/RGB        [WaveformFinder$WaveformStyle/BLUE]})

(defn- tag [^DataReference ref ext type]
  (try (.requestAnalysisTagFrom (AnalysisTagFinder/getInstance) ref ext type)
       (catch Throwable _ nil)))

(defn- load-detail [^DataReference ref style]
  (when-let [^RekordboxAnlz$TaggedSection t (tag ref ".EXT" (if (= style WaveformFinder$WaveformStyle/RGB) "PWV5" "PWV3"))]
    (WaveformDetail. ref t)))

(defn- load-preview [^DataReference ref style]
  (if (= style WaveformFinder$WaveformStyle/RGB)
    (when-let [^RekordboxAnlz$TaggedSection t (tag ref ".EXT" "PWV4")]
      (WaveformPreview. ref (ByteBuffer/wrap (.entries ^RekordboxAnlz$WaveColorPreviewTag (.body t))) style))
    (when-let [^RekordboxAnlz$TaggedSection t (tag ref ".DAT" "PWAV")]
      (WaveformPreview. ref (ByteBuffer/wrap (.data ^RekordboxAnlz$WavePreviewTag (.body t))) style))))

(defn- install-fallback!
  "Loads player `n`'s missing waveform parts in the first fallback style
  that the USB export has, and gives them to the waveform finder as if
  it had found them, so every view and the remaining time use them."
  [n ^TrackMetadata md need-detail? need-preview?]
  (let [wf     (WaveformFinder/getInstance)
        ref    (.trackReference md)
        update (.newInstance (doto (.getDeclaredConstructor TrackMetadataUpdate (into-array Class [Integer/TYPE TrackMetadata]))
                               (.setAccessible true))
                             (object-array [(int n) md]))]
    (doseq [[need? kind load! cls]
            [[need-detail? "updateDetail" load-detail WaveformDetail]
             [need-preview? "updatePreview" load-preview WaveformPreview]]
            :when need?]
      (when-let [[style found] (first (keep (fn [style] (when-let [w (load! ref style)] [style w]))
                                            (get fallback-styles (.getPreferredStyle wf))))]
        (.invoke (private-method WaveformFinder kind TrackMetadataUpdate cls) wf (object-array [update found]))
        (log! (str "Player " n ": the " (.getPreferredStyle wf) " waveform is not in the USB export, showing "
                   style " for this track."))))))

(defn- check-parts!
  "Watches that the waveform and beat grid follow the title, see the
  namespace docs."
  [statuses now]
  (let [mf (MetadataFinder/getInstance)
        wf (WaveformFinder/getInstance)
        bg (BeatGridFinder/getInstance)
        missing (into {}
                      (for [^CdjStatus s statuses
                            :let [n     (.getDeviceNumber s)
                                  track (track-key s)
                                  md    (.getLatestMetadataFor mf (int n))
                                  need-detail?  (and (.isRunning wf) (.isFindingDetails wf) (nil? (.getLatestDetailFor wf (int n))))
                                  need-preview? (and (.isRunning wf) (nil? (.getLatestPreviewFor wf (int n))))
                                  need-grid?    (and (.isRunning bg) (nil? (.getLatestBeatGridFor bg (int n))))]
                            :when (and track md (has-info? mf n track) (or need-detail? need-preview? need-grid?))]
                        [n {:track track :md md :detail? need-detail? :preview? need-preview?}]))]
    (reset! parts-waiting
            (into {}
                  (for [[n {:keys [track md detail? preview?]}] missing
                        :let [old   (get @parts-waiting n)
                              entry (if (= track (:track old)) old {:track track :since now :stage 0})
                              age   (- now (:since entry))]]
                    [n (cond
                         (and (= 0 (:stage entry)) (>= age 4000))
                         (do (log! (str "Player " n ": title is in but waveform or beat grid is missing, asking again."))
                             (try (redeliver! n md) (catch Throwable t (timbre/warn t "Could not hand the track over again")))
                             (assoc entry :stage 1))

                         (and (= 1 (:stage entry)) (>= age 8000))
                         (do (when (or detail? preview?)
                               (try (install-fallback! n md detail? preview?)
                                    (catch Throwable t (timbre/warn t "Could not load a fallback waveform"))))
                             (assoc entry :stage 2))

                         :else entry)])))))

(defn check!
  "One pass over the players. Runs every two seconds."
  []
  (let [vcdj (VirtualCdj/getInstance)]
    (if-not (.isRunning vcdj)
      (do (reset! waiting {}) (reset! parts-waiting {}) (reset! notes {}) (reset! stopped-checks 0))
      (let [mf      (MetadataFinder/getInstance)
            now     (System/currentTimeMillis)
            _       (ensure-finders!)
            missing (into {}
                          (for [s (.getLatestStatus vcdj)
                                :when (instance? CdjStatus s)
                                :let [^CdjStatus s s
                                      n     (.getDeviceNumber s)
                                      track (track-key s)]
                                :when (and track (.isRunning mf) (not (has-info? mf n track)))]
                            [n track]))]
        (check-parts! (filter #(instance? CdjStatus %) (.getLatestStatus vcdj)) now)
        (doseq [[n {:keys [stage since]}] @waiting
                :when (and (not (contains? missing n)) (pos? stage))]
          (log! (str "Player " n ": track info arrived after " (quot (- now since) 1000) " s.")))
        (reset! waiting
                (into {}
                      (for [[n track] missing
                            :let [old   (get @waiting n)
                                  entry (if (= track (:track old)) old {:track track :since now :stage 0})]]
                        [n (fix-step! n entry now)])))
        (reset! notes
                (into {}
                      (for [[n {:keys [since stage]}] @waiting
                            :when (pos? stage)]
                        [n (str "[loading track info, retrying for " (quot (- now since) 1000) " s]")])))))))

(defonce ^{:private true :doc "Starts the checks once."}
  started
  (delay
    (let [^ScheduledExecutorService pool
          (Executors/newSingleThreadScheduledExecutor
           (reify ThreadFactory
             (newThread [_ r] (doto (Thread. ^Runnable r "Track Info Guard") (.setDaemon true)))))]
      (.scheduleWithFixedDelay pool
                               ^Runnable (fn [] (try (check!) (catch Throwable t (timbre/error t "Track info guard"))))
                               3 2 TimeUnit/SECONDS)
      true)))

(defn start!
  "Starts watching. Safe to call more than once."
  []
  @started)
