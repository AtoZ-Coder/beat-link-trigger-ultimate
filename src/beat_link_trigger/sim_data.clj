(ns beat-link-trigger.sim-data
  "Creates random beat and status objects for simulating expression
  calls, consistent with the simulated track when there is one."
  (:require [beat-link-trigger.track-files :as track-files]
            [beat-link-trigger.util :as util])
  (:import [io.kaitai.struct ByteBufferKaitaiStream]
           [org.deepsymmetry.beatlink Beat CdjStatus$TrackSourceSlot VirtualCdj]
           [org.deepsymmetry.beatlink.data BeatGrid DataReference]
           [org.deepsymmetry.cratedigger.pdb RekordboxAnlz$SongStructureTag]))

;;; The sample tracks embedded in the app, used by the simulator.

(defn format-source-slot
  "Converts the Java enum value representing the slot from which a track
  was loaded to a nice human-readable string."
  [slot]
  (util/case-enum slot
    CdjStatus$TrackSourceSlot/NO_TRACK   "No Track"
    CdjStatus$TrackSourceSlot/CD_SLOT    "CD Slot"
    CdjStatus$TrackSourceSlot/SD_SLOT    "SD Slot"
    CdjStatus$TrackSourceSlot/USB_SLOT   "USB Slot"
    CdjStatus$TrackSourceSlot/COLLECTION "rekordbox"
    "Unknown Slot"))

(defn- reformat-sample-metadata
  "Adjusts track metadata from the form stored in a show file to the
  form used for simulation, for sample data purposes."
  [metadata ^DataReference data-reference]
  (-> metadata
      (assoc :added (:data-added metadata)
             :id (.-rekordboxId data-reference)
             :slot (format-source-slot (.-slot data-reference))
             :starting-tempo (/ (:tempo metadata) 100.0)
             :type "rekordbox"
             :year (+ (rand-int 100) 1920))
      (dissoc :date-added :tempo)))

(defn- read-edn-file
  "Reads and parses an EDN file that is part of a sample track."
  [^java.nio.file.Path track-root ^String file-name]
  (let [path (.resolve track-root file-name)]
     (when (java.nio.file.Files/isReadable path)
       (track-files/read-edn-path path))))

(defn- read-sample-track-internal
  "Once we have obtained a proper path (dependent on if we are running
  from a jar or the filesystem), reads the sample track data from it."
  [player ^java.nio.file.Path path]
  (let [ref (DataReference. player
                            (rand-nth [CdjStatus$TrackSourceSlot/USB_SLOT CdjStatus$TrackSourceSlot/SD_SLOT])
                            (inc (rand-int 3000)))]
    {:art       (track-files/read-art path ref)
     :beat-grid (track-files/read-beat-grid path ref)
     :cue-list  (track-files/read-cue-list path)
     :detail    (track-files/read-detail path ref)
     :preview   (track-files/read-preview path ref)
     :phrases   (when-let [raw-ss (track-files/read-song-structure path)]
                  (RekordboxAnlz$SongStructureTag. (ByteBufferKaitaiStream. raw-ss)))
     :metadata  (-> (read-edn-file path "metadata.edn")
                    (reformat-sample-metadata ref))
     :signature (read-edn-file path "signature.edn")}))

(defn read-sample-track
  "Reads the sample track data stored for the given player number."
  [player]
  (let [url (.getResource VirtualCdj (str "/beat_link_trigger/sampleTracks/" player))
        uri (.toURI url)]
    (if (= (.getScheme uri) "jar")
      (let [^java.net.JarURLConnection conn (.openConnection url) ; Running from a jar, need to open a jar filesystem.
            jar-file-path                   (java.nio.file.Paths/get (.toURI (.getJarFileURL conn)))
            ^ClassLoader cl                 nil
            entry-name                      (.getEntryName conn)]
        (with-open [jar-filesystem (java.nio.file.FileSystems/newFileSystem jar-file-path cl)]
          (read-sample-track-internal player (.getPath jar-filesystem entry-name (into-array String [])))))
      ;; We are not running from a jar, and can build the path to the sample track directly.
      (read-sample-track-internal player (java.nio.file.Paths/get uri)))))

(def sample-track-data
  "Holds the sample track data used by the simulator and simulated
  expression calls when we can't go online. Delayed so we don't build it until the first
  time it's needed."
  (delay
   (into {} (for [player (range 1 3)]
              [player (read-sample-track player)]))))

(defn- bpm-at-beat
  "Finds the actual track tempo at the specified beat, for use when
  simulating with actual track data."
  [beat]
  (let [from-grid (.getBpm ^BeatGrid (:grid util/*simulating*) beat)]
    (if (zero? from-grid)
      (long (* (get-in util/*simulating* [:metadata :starting-tempo] 120) 100))
      from-grid)))

(defn random-beat
  "Creates a [`Beat`
  object](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/Beat.html)
  with random attributes for simulating expression calls. If a
  simulation context has been set up, makes it consistent with that
  data. If provided, the supplied options are used to further
  configure the object."
  ([]
   (random-beat {}))
  ([options]
   (let [chosen-beat (:beat util/*simulating*)
         beat        (if chosen-beat
                       (.getBeatWithinBar ^BeatGrid (:grid util/*simulating*) chosen-beat)
                       (inc (rand-int 4)))
         bpm         (if chosen-beat
                       (bpm-at-beat chosen-beat)
                       (+ 4000 (rand-int 12000)))]
     (util/simulate-beat (merge {:beat          beat
                                 :device-number (inc (rand-int 6))
                                 :bpm           bpm}
                                ;; TODO: Add next beats/bars information.
                                options)))))

(defn random-cdj-status
  "Creates a [`CdjStatus`
  object](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/CdjStatus.html)
  with random attributes for simulating expression calls. If a
  simulation context has been set up, makes it consistent with that
  data. If provided, the supplied options are used to further
  configure the object."
  ([]
   (random-cdj-status {}))
  ([options]
   (let [device         (inc (rand-int 6))
         chosen-time    (:time util/*simulating*)
         ^BeatGrid grid (:grid util/*simulating*)
         chosen-beat    (when chosen-time (.findBeatAtTime grid chosen-time))]
     (util/simulate-player-status (merge {:bb            (if chosen-beat
                                                           (.getBeatWithinBar grid chosen-beat)
                                                           (inc (rand-int 4)))
                                          :beat          (or chosen-beat (rand-int 2000))
                                          :device-number device
                                          :bpm           (if chosen-beat
                                                           (bpm-at-beat chosen-beat)
                                                           (+ 4000 (rand-int 12000)))
                                          :d-r           device
                                          :s-r           2
                                          :t-r           1
                                          :rekordbox     (inc (rand-int 1000))
                                          :f             0x40}
                                         options)))))

(defn random-beat-or-status
  "Creates either a [`Beat`
  object](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/Beat.html)
  or a [`CdjStatus`
  object](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/CdjStatus.html)
  with random attributes for simulating expression calls. If provided,
  the supplied options are used to further configure the `CdjStatus`
  object when one is being created."
  ([]
   (random-beat-or-status {}))
  ([options]
   (if (zero? (rand-int 2))
     (random-beat options)
     (random-cdj-status options))))

