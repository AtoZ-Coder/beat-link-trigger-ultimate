(ns beat-link-trigger.tempo-out
  "Tempo Out: streams the tempo of the master player (or one chosen
  player) to show software over OSC, each target in the format that
  software expects:

  * Resolume: `/composition/tempocontroller/tempo` as a 0 to 1 float
    over Resolume's 20 to 500 BPM range, plus an optional
    `/composition/tempocontroller/resync` on the downbeat of every Nth
    bar (off by default, N is 4 unless changed).
  * grandMA3: a command line such as `Master 3.1 At BPM 128.0` sent to
    the desk's OSC command address (default `/gma3/cmd`).
  * Avolites Titan: an HTTP request to the console's Web API (port
    4430), `/titan/script/2/Masters/SetSpeed?handle_titanId=1612&value=128.0`,
    which sets BPM Master 1. Titan has no OSC tempo input.
  * TouchDesigner or any other OSC receiver: `<prefix>/bpm` as a float,
    with optional `<prefix>/beat` (1 to 4), `<prefix>/downbeat` and
    `<prefix>/playing`.

  The BPM is the effective tempo (pitch included), rounded to 0.1 BPM.
  It is sent when it changes, on each beat, and as a keep-alive (once
  a second, every 5 seconds for grandMA3 so the command history stays
  readable). When the master changes, we switch on the new master's
  next beat. When there is no master, or the players go offline, the
  last good BPM keeps being sent so receivers keep running.

  All sending happens on one background thread, so player packets are
  never held up by the network, and a problem with one target never
  affects the others."
  (:require [beat-link-trigger.sim-feed :as sim-feed]
            [beat-link-trigger.log-limit :as log-limit]
            [beat-link-trigger.osc-out :as osc-out]
            [beat-link-trigger.session-log :as session-log]
            [clojure.string :as str]
            [taoensso.timbre :as timbre])
  (:import [java.net HttpURLConnection URL]
           [java.util Locale]
           [java.util.concurrent ArrayBlockingQueue ScheduledThreadPoolExecutor ThreadFactory ThreadPoolExecutor
            ThreadPoolExecutor$DiscardOldestPolicy TimeUnit]
           [org.deepsymmetry.beatlink Beat BeatFinder BeatListener CdjStatus DeviceUpdate
            DeviceUpdateListener VirtualCdj]))

;; Pure helpers: what to send. Kept free of side effects so they can be tested.

(def kinds
  "The target types, in menu order, with their defaults."
  [{:kind :resolume :label "Resolume"                 :port 7000 :address ""}
   {:kind :ma3      :label "grandMA3"                 :port 8000 :address "/gma3/cmd" :master "3.1"}
   {:kind :titan    :label "Avolites Titan"           :port 4430
    :address "/titan/script/2/Masters/SetSpeed?handle_titanId=1612&value={bpm}"}
   {:kind :osc      :label "TouchDesigner / any OSC"  :port 7000 :address "/blt"      :beat? true}])

(defn kind-label
  "The display name of a target type."
  [kind]
  (or (:label (first (filter #(= kind (:kind %)) kinds))) (name kind)))

(defn new-target
  "Returns a new target of `kind` with that kind's defaults."
  [kind target-name]
  (let [defaults (first (filter #(= kind (:kind %)) kinds))]
    (merge {:id        (str (java.util.UUID/randomUUID))
            :name      target-name
            :kind      kind
            :enabled?  true
            :host-port (str "127.0.0.1:" (:port defaults))
            :address   ""
            :master    "3.1"
            ;; :resync? was the old always-on bar-1 resync. It is ignored now, so targets saved with it
            ;; on don't start resyncing again. :resync-on? and :resync-bars replace it.
            :resync-on?  false
            :resync-bars 4
            :beat?     false
            :downbeat? false
            :playing?  false}
           (dissoc defaults :kind :label :port))))

(defn round-bpm
  "Rounds a tempo to 0.1 BPM, so receivers don't jitter."
  [bpm]
  (/ (Math/round (* 10.0 (double bpm))) 10.0))

(def resolume-min-bpm "Lowest tempo Resolume accepts." 20.0)
(def resolume-max-bpm "Highest tempo Resolume accepts." 500.0)

(defn resolume-value
  "Converts a BPM to Resolume's normalized 0 to 1 tempo value."
  [bpm]
  (-> (/ (- (double bpm) resolume-min-bpm) (- resolume-max-bpm resolume-min-bpm))
      (max 0.0)
      (min 1.0)))

(defn valid-ma3-master?
  "Checks a grandMA3 master number such as `3.1` or `1`."
  [master]
  (boolean (and (string? master) (re-matches #"\d{1,4}(\.\d{1,4})?" (str/trim master)))))

(defn ma3-command
  "The grandMA3 command line that sets a speed master to a BPM."
  [master bpm]
  (String/format Locale/ROOT "Master %s At BPM %.1f" (to-array [(str/trim master) (double bpm)])))

(defn valid-titan-path?
  "Checks a Titan Web API path: starts with a slash, has `{bpm}` where
  the tempo goes, and no spaces."
  [path]
  (boolean (and (string? path)
                (re-matches #"/\S*" (str/trim path))
                (str/includes? path "{bpm}"))))

(defn titan-url
  "The Titan Web API URL that sets the BPM, for a `host:port` target and
  a path with `{bpm}` in it. Returns `nil` if either is not valid."
  [host-port path bpm]
  (when-let [{:keys [host port]} (osc-out/parse-target host-port)]
    (when (valid-titan-path? path)
      (str "http://" host ":" port (str/replace (str/trim path) "{bpm}" (String/format Locale/ROOT "%.1f" (to-array [(double bpm)])))))))

(defn- prefix
  "Cleans up an address prefix: no trailing slash, `/blt` if blank."
  [address]
  (let [a (str/replace (str/trim (or address "")) #"/+$" "")]
    (if (str/blank? a) "/blt" a)))

(defn tempo-messages
  "The OSC messages that send `bpm` to `target`, as `[address & args]`
  vectors."
  [{:keys [kind address master]} bpm]
  (case kind
    :resolume [["/composition/tempocontroller/tempo" (float (resolume-value bpm))]]
    :ma3      (when (valid-ma3-master? master)
                [[(if (str/blank? address) "/gma3/cmd" (str/trim address)) (ma3-command master bpm)]])
    :osc      [[(str (prefix address) "/bpm") (float bpm)]]
    nil))

(defn resync-bars
  "How many bars apart Resolume resyncs go out for target `t`: a whole
  number from 1 to 64, 4 when missing or damaged."
  [t]
  (let [n (:resync-bars t)]
    (if (and (integer? n) (<= 1 n 64)) (int n) 4)))

(defn resync-due?
  "True when target `t` wants a resync on this beat: resync is on, this
  is a downbeat, and `bar` (bars counted from the start of the track,
  or from when playback started if that is unknown) is a multiple of
  the target's bar count."
  [t beat-in-bar bar]
  (boolean (and (:resync-on? t) (= 1 beat-in-bar) (integer? bar) (zero? (mod bar (resync-bars t))))))

(defn beat-messages
  "The OSC messages to send on a beat, given its position in the bar (1
  to 4) and, for Resolume resync, the bar number."
  ([t beat-in-bar] (beat-messages t beat-in-bar nil))
  ([{:keys [kind address beat? downbeat?] :as t} beat-in-bar bar]
    (case kind
      ;; Resync only every Nth bar, and only when asked: a resync on every bar jolted Resolume's clips.
      :resolume (when (resync-due? t beat-in-bar bar)
                  [["/composition/tempocontroller/resync" (int 1)]])
      :osc      (cond-> []
                  beat?                             (conj [(str (prefix address) "/beat") (int beat-in-bar)])
                  (and downbeat? (= 1 beat-in-bar)) (conj [(str (prefix address) "/downbeat") (int 1)]))
      nil)))

(defn playing-messages
  "The OSC messages to send when the source starts or stops playing."
  [{:keys [kind address playing?]} playing]
  (when (and (= kind :osc) playing?)
    [[(str (prefix address) "/playing") (int (if playing 1 0))]]))

(defn keep-alive-ms
  "How often the tempo is sent again when nothing changes."
  [{:keys [kind]}]
  (if (#{:ma3 :titan} kind) 5000 1000))

;; Configuration and live state.

(defonce ^{:doc "Tempo Out settings, as saved in the preferences.
  `:enabled?` turns sending on, `:source` is `:master` or a player
  number, and `:targets` is a vector of target maps (see `new-target`)."}
  config
  (atom {:enabled? false :source :master :targets []}))

(defonce ^{:doc "Live state for the window. `:bpm` is the last good
  rounded BPM (kept when the source goes away), `:player` the player it
  came from, `:beat` the last beat in the bar, `:playing?` whether the
  source plays, `:live?` whether the source is still sending, and
  `:sent` maps target id to `{:at ms :ok? bool :what text}`."}
  status
  (atom {:bpm nil :player nil :beat nil :playing? false :live? false :sent {}}))

(defonce ^{:private true :doc "Keep-alive bookkeeping: target id to last send time."}
  last-tempo-send
  (atom {}))

(defonce ^{:private true :doc "Last time a packet came from the source player."}
  last-heard
  (atom 0))

(defonce ^{:private true :doc "The one thread that does all the sending."}
  ^ScheduledThreadPoolExecutor executor
  (ScheduledThreadPoolExecutor. 1 (reify ThreadFactory
                                    (newThread [_ r] (doto (Thread. ^Runnable r "Tempo Out") (.setDaemon true))))))

(def ^:private max-queued
  "Sends waiting beyond this many are dropped: a stuck network must not
  pile up stale tempos."
  64)

(defn- run-later
  "Queues `f` on the sending thread, unless it is badly backed up."
  [f]
  (let [^ScheduledThreadPoolExecutor pool executor]
    (if (< (.size (.getQueue pool)) max-queued)
      (.execute pool ^Runnable (fn [] (try (f) (catch Throwable t (timbre/error t "Problem in Tempo Out")))))
      (timbre/debug "Tempo Out queue full, dropping a send"))))

(defn- active-targets []
  (when (:enabled? @config)
    (filter :enabled? (:targets @config))))

(defonce ^{:private true :doc "Target id to the last `[what ok?]` written to the session log."}
  last-logged
  (atom {}))

(defn- record! [id ok? what]
  ;; Keep-alives and per-beat sends repeat the same tempo many times a second: log only what changed.
  (when (and (session-log/recording?)
             (not (re-find #"^Beat \d$" what))
             (not= [what ok?] (get-in (swap-vals! last-logged assoc id [what ok?]) [0 id])))
    (session-log/event! "TEMPO" (str (or (:name (first (filter #(= id (:id %)) (:targets @config)))) id) ":")
                        what (if ok? "ok" "FAILED")))
  (swap! status assoc-in [:sent id] {:at (System/currentTimeMillis) :ok? ok? :what what}))

(defn- send-to!
  "Sends OSC messages to one target and records how it went."
  [{:keys [id host-port]} messages what]
  (when (seq messages)
    (let [ok? (every? true? (mapv (fn [[address & args]] (apply osc-out/send! host-port address args)) messages))]
      (record! id ok? what)
      ok?)))

(defonce ^{:private true
           :doc "Sends HTTP requests to Titan consoles on their own thread, so a
  slow or missing console never delays OSC. Holds at most one waiting
  request: a newer tempo replaces an older one that hasn't gone yet."}
  ^ThreadPoolExecutor http-executor
  (ThreadPoolExecutor. 1 1 0 TimeUnit/MILLISECONDS (ArrayBlockingQueue. 1)
                       (reify ThreadFactory
                         (newThread [_ r] (doto (Thread. ^Runnable r "Tempo Out HTTP") (.setDaemon true))))
                       (ThreadPoolExecutor$DiscardOldestPolicy.)))

(defn- http-get!
  "Sends one GET request with short timeouts. Returns `true` on a 2xx
  answer. Logs (rate-limited) and returns `false` on any problem."
  [log-key ^String url]
  (try
    (let [^HttpURLConnection conn (.openConnection (URL. url))]
      (.setConnectTimeout conn 1000)
      (.setReadTimeout conn 1000)
      (.setUseCaches conn false)
      (try
        (let [code (.getResponseCode conn)]
          (or (<= 200 code 299)
              (do (log-limit/error! log-key (str "Titan answered " code " to " url)) false)))
        (finally (.disconnect conn))))
    (catch Throwable t
      (log-limit/error! log-key t (str "Problem sending tempo to Titan: " url))
      false)))

(defn- send-titan!
  "Queues the Titan Web API request for `bpm`."
  [{:keys [id host-port address]} bpm what]
  (if-let [url (titan-url host-port address bpm)]
    (.execute http-executor ^Runnable (fn [] (record! id (http-get! [::http host-port] url) what)))
    (record! id false what)))

(defn- send-tempo!
  "Sends the current BPM to `targets`."
  [targets bpm]
  (doseq [target targets]
    (let [what (format "%.1f BPM" (double bpm))]
      (if (= :titan (:kind target))
        (send-titan! target bpm what)
        (send-to! target (tempo-messages target bpm) what)))
    (swap! last-tempo-send assoc (:id target) (System/currentTimeMillis))))

(defn test-target!
  "Sends 120.0 BPM to one target, even when Tempo Out is switched off,
  so you can watch the receiver move. Returns at once."
  [target]
  (run-later #(if (= :titan (:kind target))
                (send-titan! target 120.0 "Test: 120.0 BPM")
                (send-to! target (tempo-messages target 120.0) "Test: 120.0 BPM"))))

;; Following the source player.

(defn- source-matches?
  "Does this packet come from the player we should follow? In master
  mode, a beat from a new master switches to it; status packets only
  switch when we have no source yet or ours has stopped. While ours is
  stopped, a playing player takes over even if it is not master: a
  stopped CDJ keeps the master flag, and following it froze the tempo."
  [^DeviceUpdate update beat?]
  (let [source (:source @config)
        n      (.getDeviceNumber update)]
    (if (= source :master)
      (let [current  (:player @status)
            stopped? (not (:playing? @status))]
        (or (= n current)
            (and (sim-feed/master? update)
                 (or beat? (nil? current) stopped?))
            (and stopped? current
                 (or beat? (and (instance? CdjStatus update) (.isPlaying ^CdjStatus update))))))
      (= n source))))

(defn- usable-tempo?
  [^DeviceUpdate update]
  (and (not= 65535 (.getBpm update)) (pos? (.getEffectiveTempo update))))

(defn- note-tempo!
  "Records a new tempo from the source and sends it if the rounded value
  changed."
  [n bpm]
  (let [rounded         (round-bpm bpm)
        [before _after] (swap-vals! status assoc :bpm rounded :player n :live? true)]
    (reset! last-heard (System/currentTimeMillis))
    (when (not= rounded (:bpm before))
      (run-later #(send-tempo! (active-targets) rounded)))))

(defn- on-status
  [^DeviceUpdate update]
  (when (and (instance? CdjStatus update) (source-matches? update false))
    (let [^CdjStatus cdj update
          n                (.getDeviceNumber cdj)
          playing          (.isPlaying cdj)
          was-playing      (:playing? @status)]
      (if (usable-tempo? cdj)
        (note-tempo! n (.getEffectiveTempo cdj))
        (do (swap! status assoc :player n :live? true)
            (reset! last-heard (System/currentTimeMillis))))
      (when (not= playing was-playing)
        (swap! status assoc :playing? playing :beat (when playing (:beat @status)) :bar-count nil)
        (run-later #(doseq [t (active-targets)]
                      (send-to! t (playing-messages t playing) (if playing "Playing" "Stopped"))))))))

(defn bar-from-status
  "Works out which bar of the track a downbeat starts, counted from 0,
  from the player's latest status. The status can lag the beat packet
  by one beat, so a status still showing beat 4 means the next beat.
  Returns nil when the player doesn't report a beat number."
  [beat-number beat-in-bar-of-status]
  (when (and (integer? beat-number) (pos? beat-number))
    (let [b (if (= 1 beat-in-bar-of-status) beat-number (inc beat-number))]
      (quot (dec b) 4))))

(defn- downbeat-bar
  "The bar number for a downbeat from player `n`: the bar of the track
  when the player reports beat numbers, otherwise a count of downbeats
  since this player started playing."
  [n]
  (let [^CdjStatus s (or (:status (sim-feed/player n))
                         (try (.getLatestStatusFor (VirtualCdj/getInstance) (int n)) (catch Throwable _ nil)))
        from-track   (when (instance? CdjStatus s) (bar-from-status (.getBeatNumber s) (.getBeatWithinBar s)))]
    (or from-track
        (let [{:keys [bar-count bar-player]} @status]
          (if (and (= n bar-player) bar-count) (inc bar-count) 0)))))

(defn- on-beat
  [^Beat beat]
  (when (and (instance? Beat beat) (source-matches? beat true))
    (let [n      (.getDeviceNumber beat)
          in-bar (.getBeatWithinBar beat)
          bar    (when (= 1 in-bar) (downbeat-bar n))]
      (when (usable-tempo? beat)
        (note-tempo! n (.getEffectiveTempo beat)))
      (swap! status assoc :beat in-bar :player n)
      (when bar (swap! status assoc :bar-count bar :bar-player n))
      (let [bpm (:bpm @status)]
        (run-later (fn []
                     (let [targets (active-targets)]
                       ;; Desks get the tempo only on change and keep-alive, so grandMA3's command
                       ;; history isn't flooded with a line per beat.
                       (when bpm (send-tempo! (remove #(#{:ma3 :titan} (:kind %)) targets) bpm))
                       (doseq [t targets]
                         (send-to! t (beat-messages t in-bar bar)
                                   (if (resync-due? t in-bar bar) (str "Beat 1, resync (bar " (inc bar) ")")
                                       (str "Beat " in-bar)))))))))))

(defn- keep-alive!
  "Runs every 250 ms on the sending thread: resends the last good BPM to
  each target whose keep-alive is due, and notices a silent source."
  []
  (when (> (- (System/currentTimeMillis) @last-heard) 2000)
    (swap! status assoc :live? false))
  (when-let [bpm (:bpm @status)]
    (let [now (System/currentTimeMillis)]
      (doseq [t (active-targets)]
        (when (>= (- now (get @last-tempo-send (:id t) 0)) (keep-alive-ms t))
          (send-tempo! [t] bpm))))))

(defn no-master?
  "True when players are online but none is tempo master."
  []
  (try
    (let [vcdj (VirtualCdj/getInstance)]
      (and (.isRunning vcdj) (nil? (.getTempoMaster vcdj))))
    (catch Throwable _ false)))

(defonce ^{:private true :doc "Set once the listeners and keep-alive are installed."}
  started
  (delay
    (.addUpdateListener (VirtualCdj/getInstance)
                        (reify DeviceUpdateListener
                          (received [_ update]
                            (try (on-status update)
                                 (catch Throwable t (timbre/error t "Problem reading status for Tempo Out"))))))
    (.addBeatListener (BeatFinder/getInstance)
                      (reify BeatListener
                        (newBeat [_ beat]
                          (try (on-beat beat)
                               (catch Throwable t (timbre/error t "Problem reading beat for Tempo Out"))))))
    (sim-feed/add-listener! ::tempo-out  ; Test Mode players drive Tempo Out like real ones.
                            (fn [kind value]
                              (case kind
                                :status (on-status value)
                                :beat   (on-beat value)
                                nil)))
    (.scheduleWithFixedDelay executor
                             ^Runnable (fn [] (try (keep-alive!) (catch Throwable t (timbre/error t "Tempo Out keep-alive"))))
                             250 250 TimeUnit/MILLISECONDS)
    true))

(defn- clean-target
  "Fills in anything missing from a saved target, so a damaged or older
  entry never stops the app from starting."
  [t]
  (when (and (map? t) (#{:resolume :ma3 :titan :osc} (:kind t)))
    (merge (new-target (:kind t) (str (or (:name t) (kind-label (:kind t)))))
           (select-keys t [:id :name :enabled? :host-port :address :master :resync-on? :resync-bars
                           :beat? :downbeat? :playing?]))))

(defn configure!
  "Replaces the settings (as saved in the preferences) and starts
  listening if needed."
  [settings]
  (let [source             (if (#{1 2 3 4} (:source settings)) (:source settings) :master)
        [before _after]    (swap-vals! config (constantly {:enabled? (boolean (:enabled? settings))
                                                           :source   source
                                                           :targets  (vec (keep clean-target (:targets settings)))}))]
    (when (not= source (:source before))
      (swap! status assoc :player nil)))
  (force started))

(defn start!
  "Called at startup with the saved settings, if any."
  [settings]
  (try
    (configure! (or settings {}))
    (catch Throwable t
      (timbre/error t "Problem starting Tempo Out"))))
