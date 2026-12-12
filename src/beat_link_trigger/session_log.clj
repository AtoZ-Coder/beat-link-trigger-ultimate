(ns beat-link-trigger.session-log
  "Records a session log while turned on (Network menu, Record Session
  Log): every app log line, players coming and going, each player's
  state changes (track, play, on air, master, sync, tempo), track info
  arriving or failing, OSC sent, Tempo Out tempo changes, MIDI timecode
  starts, jumps and stops, rule firings, and a health line every 15
  seconds with beats heard per player. Each recording is one plain text file
  in Documents/BLT Ultimate Logs, ready to send for bug review.

  Writing happens on its own thread through a bounded queue, so
  logging can never slow down or stop player handling. If the queue
  fills up, lines are dropped and counted. A file stops growing at
  200 MB. The setting is saved, so a restart keeps recording."
  (:require [beat-link-trigger.sim-feed :as sim-feed]
            [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.util :as util]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [taoensso.timbre :as timbre])
  (:import [java.io File Writer]
           [java.nio.charset StandardCharsets]
           [java.time LocalDateTime ZoneId]
           [java.time.format DateTimeFormatter]
           [java.util.concurrent ArrayBlockingQueue TimeUnit]
           [java.util.concurrent.atomic AtomicLong]
           [org.deepsymmetry.beatlink Beat BeatFinder BeatListener CdjStatus DeviceAnnouncement
            DeviceAnnouncementListener DeviceFinder DeviceUpdateListener VirtualCdj]
           [org.deepsymmetry.beatlink.data BeatGridFinder MetadataFinder TrackMetadata TrackMetadataListener
            WaveformFinder]))

(def ^:private max-bytes
  "A recording stops growing at this size."
  (* 200 1024 1024))

(def ^:private ^DateTimeFormatter line-time
  (.withZone (DateTimeFormatter/ofPattern "HH:mm:ss.SSS") (ZoneId/systemDefault)))

(def ^:private ^DateTimeFormatter file-time
  (DateTimeFormatter/ofPattern "yyyy-MM-dd_HH-mm-ss"))

(defonce ^{:private true :doc "Lines waiting to be written."}
  ^ArrayBlockingQueue queue
  (ArrayBlockingQueue. 20000))

(defonce ^{:private true :doc "Lines dropped because the queue was full."}
  ^AtomicLong dropped
  (AtomicLong. 0))

(defonce ^{:doc "The open recording: `{:file File :writer Writer :bytes n}`, or nil when not recording."}
  current
  (atom nil))

(defn folder
  "Where recordings are saved."
  ^File []
  (io/file (System/getProperty "user.home") "Documents" "BLT Ultimate Logs"))

(defn recording?
  "True while a session log is being recorded."
  []
  (some? @current))

(defn event!
  "Adds a line to the session log, if recording. `category` is a short
  tag such as OSC or PLAYER. Never blocks and never throws."
  [category & parts]
  (when @current
    (try
      (let [line (str (.format line-time (java.time.Instant/now)) " " category " " (str/join " " parts))]
        (when-not (.offer queue line)
          (.incrementAndGet dropped)))
      (catch Throwable _))))

;;; Writing.

(defn- write-line!
  [^String line]
  (when-let [{:keys [^Writer writer bytes]} @current]
    (if (> bytes max-bytes)
      (when-not (:full? @current)
        (.write writer "--- Size limit reached, no more lines are written. Start a new recording to continue.\n")
        (swap! current assoc :full? true))
      (do (.write writer line)
          (.write writer "\n")
          (swap! current update :bytes + (inc (count line)))))))

(declare health-line)

(defonce ^{:private true :doc "Beats heard per player since the last health line, to spot missed beats."}
  beat-counts
  (atom {}))

(defonce ^{:private true :doc "The writer thread, started once."}
  writer-thread
  (delay
    (doto (Thread.
           ^Runnable
           (fn []
             (let [last-health (atom (System/currentTimeMillis))]
               (while true
                 (try
                   (when-let [line (.poll queue 500 TimeUnit/MILLISECONDS)]
                     (write-line! line))
                   (when (and @current (>= (- (System/currentTimeMillis) @last-health) 15000))
                     (reset! last-health (System/currentTimeMillis))
                     (let [n (.getAndSet dropped 0)]
                       (when (pos? n) (write-line! (str "--- " n " lines dropped, too many at once"))))
                     (write-line! (str (.format line-time (java.time.Instant/now)) " HEALTH " (health-line)))
                     (reset! beat-counts {}))
                   ;; Flush whenever we catch up, so the file is complete even if the app is killed.
                   (when (.isEmpty queue)
                     (when-let [^Writer w (:writer @current)] (.flush w)))
                   (catch InterruptedException _)
                   (catch Throwable t
                     (binding [*out* *err*] (println "Session log problem:" t)))))))
           "Session Log")
      (.setDaemon true)
      (.start))))

;;; What we watch.

(defn- player-summary
  "The parts of a player's status worth logging when they change."
  [^CdjStatus s]
  {:track   (if (pos? (.getRekordboxId s))
              (str (.name (.getTrackType s)) " id " (.getRekordboxId s) " from player " (.getTrackSourcePlayer s)
                   " " (.name (.getTrackSourceSlot s)))
              (.name (.getTrackType s)))
   :playing (.isPlaying s)
   :on-air  (.isOnAir s)
   :master  (.isTempoMaster s)
   :synced  (.isSynced s)
   :bpm     (when (not= 65535 (.getBpm s)) (/ (Math/round (* 10.0 (.getEffectiveTempo s))) 10.0))})

(defonce ^{:private true :doc "Last logged summary per player."}
  last-summary
  (atom {}))

(defn- on-status [update]
  (when (and @current (instance? CdjStatus update))
    (let [^CdjStatus s update
          n            (.getDeviceNumber s)
          now          (player-summary s)
          before       (get @last-summary n)]
      (when (not= now before)
        (swap! last-summary assoc n now)
        (event! "PLAYER" (str n ":")
                (str/join ", " (for [[k v] now :when (not= v (get before k))] (str (name k) " " v))))))))

(defn- describe-announcement [^DeviceAnnouncement a]
  (str (.getDeviceName a) " #" (.getDeviceNumber a) " at " (.getHostAddress (.getAddress a))))

(defonce ^{:private true :doc "Installs the listeners once."}
  listeners
  (delay
    (.addUpdateListener (VirtualCdj/getInstance)
                        (reify DeviceUpdateListener
                          (received [_ u] (try (on-status u) (catch Throwable _)))))
    (.addBeatListener (BeatFinder/getInstance)
                      (reify BeatListener
                        (newBeat [_ b] (swap! beat-counts update (.getDeviceNumber ^Beat b) (fnil inc 0)))))
    (.addDeviceAnnouncementListener (DeviceFinder/getInstance)
                                    (reify DeviceAnnouncementListener
                                      (deviceFound [_ a] (event! "NET" "Found" (describe-announcement a)))
                                      (deviceLost [_ a]
                                        (swap! last-summary dissoc (.getDeviceNumber a))
                                        (event! "NET" "Lost" (describe-announcement a)))))
    (sim-feed/add-listener! ::session-log
                            (fn [kind value]
                              (case kind
                                :status (on-status value)
                                :track  (event! "TEST" (str (:player value) ":")
                                                (str "loaded \"" (:title value) "\" by " (:artist value)))
                                :note   (event! "TEST" "" value)
                                nil)))
    (.addTrackMetadataListener (MetadataFinder/getInstance)
                               (reify TrackMetadataListener
                                 (metadataChanged [_ u]
                                   (let [^TrackMetadata md (.metadata u)]
                                     (event! "META" (str (.player u) ":")
                                             (if md
                                               (str "loaded \"" (.getTitle md) "\" by "
                                                    (some-> (.getArtist md) .label))
                                               "cleared"))))))
    true))

(defn health-line
  "One line on the state of the connection and of each player's track info."
  []
  (try
    (let [vcdj    (VirtualCdj/getInstance)
          mf      (MetadataFinder/getInstance)
          online? (.isRunning vcdj)]
      (str (if online? (str "online as player " (.getDeviceNumber vcdj)) "offline")
           ", real player number " (if ((requiring-resolve 'beat-link-trigger.triggers/real-player?)) "on" "off")
           (when online?
             (str ", sending status " (.isSendingStatus vcdj)
                  ", track info " (cond (not (.isRunning mf)) "STOPPED" (.isPassive mf) "passive" :else "active")
                  ", players "
                  (str/join " "
                            (for [^CdjStatus s (sort-by #(.getDeviceNumber ^CdjStatus %)
                                                        (filter #(instance? CdjStatus %) (.getLatestStatus vcdj)))
                                  :let [n (.getDeviceNumber s)]]
                              (str n "=" (cond (not (pos? (.getRekordboxId s))) "empty"
                                               (nil? (.getLatestMetadataFor mf (int n))) "NO-INFO"
                                               (nil? (.getLatestDetailFor (WaveformFinder/getInstance) (int n))) "NO-WAVE"
                                               (nil? (.getLatestBeatGridFor (BeatGridFinder/getInstance) (int n))) "NO-GRID"
                                               :else "ok"))))
                  ", beats since last health "
                  (let [counts @beat-counts]
                    (if (seq counts) (str/join " " (for [[n c] (sort counts)] (str n "=" c))) "none"))))))
    (catch Throwable t (str "unavailable: " t))))

(defn- header []
  (str "Beat Link Trigger Ultimate session log\n"
       "Version " (util/get-version) " built " (or (util/get-build-date) "not yet") "\n"
       "Java " (util/get-java-version) ", " (util/get-os-version) "\n"
       "Started " (LocalDateTime/now) "\n"
       "Network: "
       (try (str/join "; " (for [i (enumeration-seq (java.net.NetworkInterface/getNetworkInterfaces))
                                 :when (and (.isUp ^java.net.NetworkInterface i)
                                            (not (.isLoopback ^java.net.NetworkInterface i)))
                                 a (.getInterfaceAddresses ^java.net.NetworkInterface i)
                                 :when (instance? java.net.Inet4Address (.getAddress ^java.net.InterfaceAddress a))]
                             (str (.getName ^java.net.NetworkInterface i) " "
                                  (.getHostAddress (.getAddress ^java.net.InterfaceAddress a)) "/"
                                  (.getNetworkPrefixLength ^java.net.InterfaceAddress a))))
            (catch Throwable t (str t)))
       "\n"
       "State: " (health-line) "\n"
       "Devices: " (try (str/join "; " (map describe-announcement (.getCurrentDevices (DeviceFinder/getInstance))))
                        (catch Throwable t (str t)))
       "\n---\n"))

(defn- install-appender! []
  (timbre/merge-config!
   {:appenders {:session-log {:enabled?  true
                              :async?    false
                              :min-level :info
                              :fn        (fn [data]
                                           (when @current
                                             (try
                                               (event! "LOG" (str/trim-newline (force (:output_ data))))
                                               (catch Throwable _))))}}}))

(defn start!
  "Starts a new recording, closing any open one. Returns the file, or
  nil if it could not be created."
  []
  (locking queue
    (try
      (when-let [{:keys [^Writer writer]} @current] (reset! current nil) (.close writer))
      (let [dir  (folder)
            _    (.mkdirs dir)
            file (io/file dir (str "session-" (.format file-time (LocalDateTime/now)) ".log"))
            w    (io/writer file :encoding (.name StandardCharsets/UTF_8))]
        (.write w ^String (header))
        (.flush w)
        (reset! last-summary {})
        (reset! current {:file file :writer w :bytes 0})
        @writer-thread
        @listeners
        (install-appender!)
        (timbre/info "Session log recording to" (.getPath file))
        file)
      (catch Throwable t
        (reset! current nil)
        (timbre/error t "Could not start the session log")
        nil))))

(defn stop!
  "Stops recording and closes the file."
  []
  (locking queue
    (when-let [{:keys [^Writer writer]} @current]
      (event! "LOG" "Session log stopped.")
      (Thread/sleep 600)  ; Let the writer catch up.
      (reset! current nil)
      (try (.close writer) (catch Throwable _)))))

(defn set-recording!
  "Turns recording on or off, and saves the choice."
  [on?]
  (prefs/update-preferences assoc :session-log? (boolean on?))
  (if on? (start!) (stop!)))

(defn restore-from-preferences
  "Called at startup: keeps recording if it was on when the app quit."
  []
  (when (:session-log? (prefs/get-preferences))
    (start!)))

(defn open-folder
  "Shows the recordings in Finder."
  []
  (let [dir (folder)]
    (.mkdirs dir)
    (.open (java.awt.Desktop/getDesktop) dir)))
