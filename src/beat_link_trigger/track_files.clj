(ns beat-link-trigger.track-files
  "Reads track data (art, beat grid, cues, waveforms, song structure)
  stored as files, such as the sample tracks embedded in the app for
  the simulator and overlay."
  (:require [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.util :as util]
            [clojure.edn :as edn])
  (:import [org.deepsymmetry.beatlink CdjStatus$TrackSourceSlot]
           [org.deepsymmetry.beatlink.data AlbumArt BeatGrid CueList DataReference
            WaveformDetail WaveformFinder$WaveformStyle WaveformPreview]
           [org.deepsymmetry.beatlink.dbserver Message]
           [java.nio.file Files FileSystem OpenOption Path]))

(defn build-filesystem-path
  "Construct a path in the specified filesystem; translates from
  idiomatic Clojure to Java interop with the `java.nio` package."
  ^Path [^FileSystem filesystem & elements]
  (.getPath filesystem (first elements) (into-array String (rest elements))))

(defn read-edn-path
  "Parse the file at the specified path as EDN, and return the results."
  [path]
  (edn/read-string {:readers @prefs/prefs-readers} (String. (Files/readAllBytes path) "UTF-8")))

(def ^OpenOption/1 empty-open-options
  "The Filesystem options used for default behavior."
  (make-array OpenOption 0))

(defn gather-byte-buffers
  "Collects all the sqeuentially numbered files with the specified
  prefix and suffix for the specified track into a vector of byte
  buffers."
  [prefix suffix ^Path track-root]
  (loop [byte-buffers []
         idx          0]
    (let [file-path   (.resolve track-root (str prefix idx suffix))
          next-buffer (when (Files/isReadable file-path)
                        (with-open [file-channel (Files/newByteChannel file-path empty-open-options)]
                          (let [buffer (java.nio.ByteBuffer/allocate (.size file-channel))]
                            (.read file-channel buffer)
                            (.flip buffer))))]
        (if next-buffer
          (recur (conj byte-buffers next-buffer) (inc idx))
          byte-buffers))))

(def ^{:tag DataReference} dummy-reference
  "A meaningless data reference we can use to construct metadata items
  from the show file."
  (DataReference. 0 CdjStatus$TrackSourceSlot/COLLECTION 0))

(defn read-art
  "Loads album art for an imported track. Returns `nil` if none is
  found. If it should have a particular simulated source, you can pass
  `data-reference`, otherwise a meaningless dummy one is used."
  ([^Path track-root]
   (read-art track-root dummy-reference))
  ([^Path track-root ^DataReference data-reference]
   (let [path (.resolve track-root "art.jpg")]
     (when (Files/isReadable path)
       (let [bytes (Files/readAllBytes path)]
         (AlbumArt. data-reference (java.nio.ByteBuffer/wrap bytes)))))))

(defn read-beat-grid
  "Re-creates a [`BeatGrid`
  object](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/data/BeatGrid.html)
  from an imported track. Returns `nil` if none is found. If it should
  have a particular simulated source, you can pass `data-reference`,
  otherwise a meaningless dummy one is used."
  ([^Path track-root]
   (read-beat-grid track-root dummy-reference))
  ([^Path track-root ^DataReference data-reference]
   (when (Files/isReadable (.resolve track-root "beat-grid.edn"))
     (let [grid-vec (read-edn-path (.resolve track-root "beat-grid.edn"))
           beats    (int-array (map int (nth grid-vec 0)))
           times    (long-array (nth grid-vec 1))
           tempos   (if (> (count grid-vec) 2) ; Cope with older show beat grids that lack tempos.
                      (int-array (map int (nth grid-vec 2))) ; We have real tempo values.
                      (int-array (count beats)))] ; Just use zero for all tempos.
       (BeatGrid. data-reference beats tempos times)))))

(defn read-cue-list
  "Re-creates a CueList object from an imported track. Returns `nil` if
  none is found."
  [^Path track-root]
  (if (Files/isReadable (.resolve track-root "cue-list.dbserver"))
    (with-open [input-stream (Files/newInputStream (.resolve track-root "cue-list.dbserver") empty-open-options)
                data-stream  (java.io.DataInputStream. input-stream)]
      (CueList. (Message/read data-stream)))
    (let [tag-byte-buffers (gather-byte-buffers "cue-list-" ".kaitai" track-root)
          ext-byte-buffers (gather-byte-buffers "cue-extended-" ".kaitai" track-root)]
      (when (seq tag-byte-buffers) (CueList. tag-byte-buffers ext-byte-buffers)))))

(defn waveform-filename
  "Determines the name under which a waveform should be saved, given its
  type prefix and the waveform style."
  [prefix ^WaveformFinder$WaveformStyle style]
  (str prefix
       (util/case-enum style
         WaveformFinder$WaveformStyle/BLUE       ""
         WaveformFinder$WaveformStyle/RGB        "-color"
         WaveformFinder$WaveformStyle/THREE_BAND "-3band")
       ".data"))

(defn find-readable-waveform
  "Given the root path of a track, and a waveform type prefix, tries all
  waveform styles until a corresponding readable file is found within
  the track, and returns a tuple of its path and the style, or `nil`
  is no readable file was found."
  [track-root prefix]
  (loop [styles (WaveformFinder$WaveformStyle/values)]
    (let [style (first styles)
          left  (rest styles)
          path  (.resolve track-root (waveform-filename prefix style))]
      (if (Files/isReadable path)
        [path style]
        (when (seq left) (recur left))))))

(defn read-detail
  "Re-creates a [`WaveformDetail`
  object](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/data/WaveformDetail.html)
  from an imported track. Returns `nil` if none is found. If it should
  have a particular simulated source, you can pass `data-reference`,
  otherwise a meaningless dummy one is used."
  ([^Path track-root]
   (read-detail track-root dummy-reference))
  ([^Path track-root ^DataReference data-reference]
   (let [[path style] (find-readable-waveform track-root "detail")]
     (when path
       (let [bytes (Files/readAllBytes path)]
         (WaveformDetail. data-reference (java.nio.ByteBuffer/wrap bytes) style))))))

(defn read-preview
  "Re-creates a [`WaveformPreview`
  object](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/data/WaveformPreview.html)
  from an imported track. Returns `nil` if none is found. If it should
  have a particular simulated source, you can pass `data-reference`,
  otherwise a meaningless dummy one is used."
  ([^Path track-root]
   (read-preview track-root dummy-reference))
  ([^Path track-root ^DataReference data-reference]
   (let [[path style] (find-readable-waveform track-root "preview")]
     (when path
       (let [bytes (Files/readAllBytes path)]
         (WaveformPreview. data-reference (java.nio.ByteBuffer/wrap bytes) style))))))

(defn read-song-structure
  "Loads song structure (phrase analysis information) for an imported
  track. Returns `nil` if none is found. Otherwise, the raw bytes from
  which it can be recreated."
  ^byte/1 [^Path track-root]
  (let [path (.resolve track-root "song-structure.kaitai")]
    (when (Files/isReadable path)
      (Files/readAllBytes path))))
