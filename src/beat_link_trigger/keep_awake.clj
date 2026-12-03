(ns beat-link-trigger.keep-awake
  "Keeps a Mac from sleeping while the app runs. If the computer or its
  display sleeps mid-show, the network drops and the players go
  offline, and MIDI timecode stops. We ask the built-in `caffeinate`
  tool to hold the system and display awake for as long as our process
  lives. It exits on its own when we quit, even after a crash. (App Nap,
  which throttles background apps, is turned off separately in the
  app's Info.plist by the Mac build.)"
  (:require [taoensso.timbre :as timbre]))

(def ^:private caffeinate "/usr/bin/caffeinate")

(defonce ^{:private true :doc "The running caffeinate process, if any."}
  process
  (atom nil))

(defn- mac?
  []
  (.startsWith (System/getProperty "os.name" "") "Mac"))

(defn start!
  "On a Mac, starts holding the system and display awake until this
  process exits. Does nothing elsewhere, or if already started. Never
  throws."
  []
  (try
    (when (and (mac?) (.canExecute (java.io.File. ^String caffeinate)))
      (locking process
        (let [^Process existing @process]
          (when-not (and existing (.isAlive existing))
            (let [pid (str (.pid (java.lang.ProcessHandle/current)))
                  p   (-> (ProcessBuilder. ^java.util.List [caffeinate "-d" "-i" "-w" pid])
                          (.redirectErrorStream true)
                          (.redirectOutput java.lang.ProcessBuilder$Redirect/DISCARD)
                          (.start))]
              (reset! process p)
              (timbre/info "Keeping the Mac and its display awake while the app runs."))))))
    (catch Throwable t
      (timbre/warn t "Unable to keep the Mac awake; it may sleep during a show.")))
  nil)
