(ns beat-link-trigger.autosave
  "Every 30 seconds, if anything changed, writes the whole configuration
  (triggers, rules, DJ sets, Tempo Out, settings) to a backup file. Keeps
  the newest five. At launch the newest readable backup is loaded if it
  is newer than what the preferences hold, so a crash loses at most 30 s."
  (:require [beat-link-trigger.prefs :as prefs]
            [clojure.java.io :as io]
            [seesaw.core :as seesaw]
            [taoensso.timbre :as timbre])
  (:import [java.io File]
           [java.nio.file Files StandardCopyOption]
           [java.text SimpleDateFormat]
           [java.util Date]
           [java.util.concurrent Executors ThreadFactory TimeUnit]))

(def keep-count "How many backups to keep." 5)

(defn backup-dir
  ^File []
  (io/file (System/getProperty "user.home") "Library" "Application Support"
           "Beat Link Trigger Ultimate" "autosave"))

(defn backups
  "Backup files in `dir`, newest first."
  [^File dir]
  (->> (.listFiles dir)
       (filter #(re-matches #"autosave-\d{8}-\d{6}-\d{3}\.bltx" (.getName ^File %)))
       (sort-by #(.getName ^File %))
       reverse))

(defn write-backup!
  "Writes `text` as the newest backup in `dir`, checking it reads back
  before it replaces anything, then deletes all but the newest
  `keep-count`. Returns the new file."
  ^File [^File dir ^String text]
  (.mkdirs dir)
  (let [stamp (.format (SimpleDateFormat. "yyyyMMdd-HHmmss-SSS") (Date.))
        tmp   (io/file dir (str "autosave-" stamp ".tmp"))
        dest  (io/file dir (str "autosave-" stamp ".bltx"))]
    (spit tmp text)
    (when-not (prefs/valid-file? tmp)
      (.delete tmp)
      (throw (ex-info "Backup did not read back" {:file tmp})))
    (Files/move (.toPath tmp) (.toPath dest) (into-array [StandardCopyOption/ATOMIC_MOVE]))
    (doseq [^File old (drop keep-count (backups dir))] (.delete old))
    dest))

(defn newest-valid
  "The configuration in the newest backup that reads, or nil."
  [dir]
  (some #(prefs/valid-file? %) (backups dir)))

(defn- text-of [m]
  (binding [*print-length* nil *print-level* nil *print-namespace-maps* false] (pr-str m)))

(defonce ^:private last-text (atom nil))
(defonce ^:private state-fn (atom nil))

(defn save-now!
  "Writes a backup of `m` (default: the current state) if it changed."
  ([] (when-let [f @state-fn] (save-now! (seesaw/invoke-now (f)))))
  ([m]
   (let [text (text-of m)]
     (when (not= text @last-text)
       (write-backup! (backup-dir) text)
       (reset! last-text text)))))

(defn restore-latest!
  "Called at launch, before anything reads the preferences: loads the
  newest readable backup if it differs from them."
  []
  (try
    (when-let [m (newest-valid (backup-dir))]
      (when (not= m (prefs/get-preferences))
        (timbre/info "Restoring configuration from the newest autosave.")
        (prefs/put-preferences m)))
    (catch Throwable t (timbre/error t "Problem restoring autosave"))))

(defonce ^:private executor
  (delay (Executors/newSingleThreadScheduledExecutor
          (reify ThreadFactory
            (newThread [_ r] (doto (Thread. r "Autosave") (.setDaemon true)))))))

(defn start!
  "Starts saving every 30 s. `f` returns the full configuration map and
  is called on the Swing thread."
  [f]
  (when (compare-and-set! state-fn nil f)
    (.scheduleWithFixedDelay ^java.util.concurrent.ScheduledExecutorService @executor
                             ^Runnable (fn [] (try (save-now!) (catch Throwable t (timbre/error t "Autosave failed"))))
                             30 30 TimeUnit/SECONDS)))
