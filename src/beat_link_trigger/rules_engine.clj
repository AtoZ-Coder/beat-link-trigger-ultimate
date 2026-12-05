(ns beat-link-trigger.rules-engine
  "Runs the no-code rules. Every 20 ms, on one background thread, it
  takes a snapshot of each player, moves every rule on (see
  `beat-link-trigger.rules`) and sends what fires. No user code runs,
  OSC sends never wait, and Avolites Titan requests go out on their
  own thread with short timeouts, so a slow receiver cannot hold up
  the players or other rules.

  Rules come in two layers: House rules, always on, and the rules of
  the DJ set that is loaded. Both are saved in the preferences, along
  with the named DJ sets."
  (:require [beat-link-trigger.log-limit :as log-limit]
            [beat-link-trigger.osc-out :as osc-out]
            [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.rules :as rules]
            [beat-link-trigger.session-log :as session-log]
            [beat-link-trigger.sim-feed :as sim-feed]
            [beat-link-trigger.tempo-out :as tempo-out]
            [taoensso.timbre :as timbre])
  (:import [java.net HttpURLConnection URL]
           [java.util.concurrent ArrayBlockingQueue ScheduledThreadPoolExecutor ThreadFactory ThreadPoolExecutor
            TimeUnit]
           [org.deepsymmetry.beatlink CdjStatus]
           [org.deepsymmetry.beatlink.data CueList CueList$Entry MetadataFinder TimeFinder TrackMetadata]))

(defonce ^{:doc "The rules, as saved: `:house` and `:dj` rule vectors,
  `:set-name` (the DJ set loaded, or `nil`), `:sets` (set name to rule
  vector) and `:locked?`."}
  config
  (atom {:house [] :dj [] :set-name nil :sets {} :locked? false}))

(defonce ^{:doc "Player number to its latest snapshot, for the editor's live ticks."}
  snapshots
  (atom {}))

(defonce ^{:doc "Rule id to `{:light kw :text str}` for the Triggers window.
  Lights: `:off`, `:armed`, `:firing`, `:problem`."}
  status
  (atom {}))

(defonce ^{:doc "The last 50 things rules sent, newest last."}
  rule-log
  (atom []))

;; Touched only on the rules thread.
(defonce ^:private rule-state (atom {}))
(defonce ^:private pending-ends (atom []))

(defonce ^:private ^ScheduledThreadPoolExecutor executor
  (ScheduledThreadPoolExecutor. 1 (reify ThreadFactory
                                    (newThread [_ r] (doto (Thread. ^Runnable r "Rules") (.setDaemon true))))))

(defonce ^:private ^ThreadPoolExecutor http-executor
  (ThreadPoolExecutor. 1 1 0 TimeUnit/MILLISECONDS (ArrayBlockingQueue. 32)
                       (reify ThreadFactory
                         (newThread [_ r] (doto (Thread. ^Runnable r "Rules HTTP") (.setDaemon true))))))

(defn- on-rules-thread
  "Runs `f` on the rules thread, logging any problem."
  [f]
  (.execute executor ^Runnable (fn [] (try (f) (catch Throwable t (log-limit/error! ::job t "Problem running rules"))))))

;;; Targets: the ones saved in Tempo Out, by name.

(defn targets
  "Saved target names to their kind."
  []
  (into {} (map (juxt :name :kind)) (:targets @tempo-out/config)))

(defn- target-named [n]
  (or (first (filter #(= n (:name %)) (:targets @tempo-out/config)))
      (when (rules/direct-target? n) {:name n :kind :osc :host-port n})))

;;; Sending.

(defn- log! [rule-name what ok?]
  (session-log/event! "RULE" (str "\"" rule-name "\":") what (if ok? "ok" "FAILED"))
  (swap! rule-log (fn [l] (vec (take-last 50 (conj l {:at (System/currentTimeMillis) :rule rule-name
                                                      :what what :ok? ok?}))))))

(defn- http-get!
  "One Titan Web API request with short timeouts. Never throws."
  [^String url]
  (try
    (let [^HttpURLConnection conn (.openConnection (URL. url))]
      (.setConnectTimeout conn 300)
      (.setReadTimeout conn 300)
      (try (<= 200 (.getResponseCode conn) 299)
           (finally (.disconnect conn))))
    (catch Throwable t
      (log-limit/error! [::http url] t (str "Problem sending to Titan: " url))
      false)))

(defn- send-action!
  [rule-name {:keys [type target address] :as action} snap]
  (let [t    (target-named target)
        what (str (rules/action-text action))]
    (cond
      (nil? t) (log! rule-name (str what " (target missing)") false)

      (= type :osc)
      (if-some [v (rules/action-value action snap)]
        (log! rule-name (str target " " address " " v) (osc-out/send! (:host-port t) address v))
        (log! rule-name (str what " (no value yet)") false))

      :else
      (if-let [{:keys [host port]} (osc-out/parse-target (:host-port t))]
        (let [url (str "http://" host ":" port (rules/titan-path (:address t) action))]
          (try
            (.execute http-executor ^Runnable (fn [] (log! rule-name what (http-get! url))))
            (catch java.util.concurrent.RejectedExecutionException _
              (log! rule-name (str what " (Titan not answering, skipped)") false))))
        (log! rule-name (str what " (bad host:port)") false)))))

(defn- send-all! [rule-name actions snap]
  (doseq [a actions]
    (try (send-action! rule-name a snap)
         (catch Throwable t (log-limit/error! [::send rule-name] t "Problem sending a rule action")))))

(defn test-actions!
  "Sends `actions` now, for the editor's Test buttons, using the live
  values of the first player a rule watches."
  [rule actions]
  (on-rules-thread #(send-all! (str "Test: " (:name rule)) actions
                               (first (rules/candidates rule @snapshots)))))

;;; Reading the players.

(defn- snapshot
  "What a rule needs to know about player `n`, or `nil` if it is gone
  or silent for 2 seconds."
  [status-fn n]
  (let [st (status-fn n)]
    (when (and (instance? CdjStatus st)
               (< (- (System/nanoTime) (.getTimestamp ^CdjStatus st)) 2000000000))
      (let [^CdjStatus st st
            sim (sim-feed/player n)  ; Test Mode: the simulator knows the track and position.
            mf (MetadataFinder/getInstance)
            tf (TimeFinder/getInstance)
            ^TrackMetadata md (when (and (not sim) (.isRunning mf)) (.getLatestMetadataFor mf (int n)))
            entries (if sim
                      (some-> ^CueList (get-in sim [:track :cue-list]) .entries)
                      (some-> md .getCueList .entries))
            t   (if sim
                  (:time sim)
                  (when (.isRunning tf) (.getTimeFor tf (int n))))]
        {:n           n
         :playing?    (.isPlaying st)
         :on-air?     (.isOnAir st)
         :master?     (.isTempoMaster st)
         :bpm         (when (not= 65535 (.getBpm st)) (.getEffectiveTempo st))
         :title       (if sim (get-in sim [:track :metadata :title]) (some-> md .getTitle))
         :artist      (if sim (get-in sim [:track :metadata :artist]) (some-> md .getArtist .label))
         :track-id    (.getRekordboxId st)
         :track       [(.getTrackSourcePlayer st) (str (.getTrackSourceSlot st)) (.getRekordboxId st)]
         :beat        (.getBeatNumber st)
         :time        (when (and t (>= t 0)) t)
         :hot-cues    (into {} (keep (fn [^CueList$Entry e] (when (pos? (.hotCueNumber e))
                                                              [(.hotCueNumber e) (.cueTime e)])))
                            entries)
         :memory-cues (sort (keep (fn [^CueList$Entry e] (when (zero? (.hotCueNumber e)) (.cueTime e))) entries))}))))

;;; Moving the rules on.

(defn- runnable
  "The rules that may run: enabled and with no problems."
  []
  (let [ts (targets)
        {:keys [house dj]} @config]
    (filter #(and (:enabled? %) (empty? (rules/problems % ts))) (concat house dj))))

(defn- end-now!
  "Sends AT END for a rule that was firing and forgets its state."
  [rule]
  (let [st (get @rule-state (:id rule))]
    (when (:active? st)
      (send-all! (:name rule) (rules/end-actions rule) (:snap st)))
    (swap! rule-state dissoc (:id rule))))

(defn- run-pending-ends!
  "Sends AT END for At a moment rules whose time is up or whose player
  stopped."
  [snaps now]
  (let [[due later] ((juxt filter remove)
                     (fn [{:keys [at player]}]
                       (or (and at (>= now at)) (not (:playing? (snaps player)))))
                     @pending-ends)]
    (reset! pending-ends (vec later))
    (doseq [{:keys [rule snap]} due]
      (send-all! (:name rule) (rules/end-actions rule) snap))))

(defn- end-delay-ms
  "How long after firing a moment rule's AT END is due, or `nil` for
  when the track stops."
  [rule snap]
  (let [{:keys [after after-unit]} (:end rule)]
    (when (pos? after)
      (if (= after-unit :seconds)
        (* 1000 after)
        (long (* after (/ 60000.0 (or (:bpm snap) 120.0))))))))

(defn- light
  [rule ts snaps]
  (let [problem (first (rules/problems rule ts))
        st      (get @rule-state (:id rule))
        cands   (rules/candidates rule snaps)
        best    (apply max 0 (map (fn [s] (count (filter #(rules/condition-true? % s) (:conditions rule)))) cands))]
    (cond
      problem                 {:light :problem :text (str "Off: " problem)}
      (not (:enabled? rule))  {:light :off :text "Off"}
      (or (:active? st) (some #(= (:id rule) (:id (:rule %))) @pending-ends))
      {:light :firing :text (str "Firing: " (rules/player-text (:player st (:n (:snap st))))
                                 (when-let [t (:title (:snap st))] (str ", " t)))}
      (:quiet? st)            {:light :armed :text "Loaded quietly: waits for its conditions to change"}
      (empty? cands)          {:light :armed :text (str "Waiting for " (rules/player-text (:player rule)))}
      :else                   {:light :armed :text (str "Armed: " best " of " (count (:conditions rule))
                                                         " conditions true")})))

(defonce ^:private prev-snaps (atom {}))
(defonce ^:private status-fn (atom (constantly nil)))
(defonce ^:private ticks (atom 0))

(defn- tick! []
  (let [now   (System/currentTimeMillis)
        snaps (into {} (keep (fn [n] (when-let [s (snapshot @status-fn n)] [n s]))) [1 2 3 4 5 6])
        prev  @prev-snaps]
    (reset! snapshots snaps)
    (doseq [rule (runnable)]
      (let [st (get @rule-state (:id rule) {})]
        (if (= :moment (:fires rule))
          (let [[st fired] (rules/step-moment rule st prev snaps)]
            (swap! rule-state assoc (:id rule) st)
            (doseq [s fired]
              (send-all! (:name rule) (:then rule) s)
              (when (seq (rules/end-actions rule))
                (swap! pending-ends conj {:rule rule :player (:n s) :snap s
                                          :at (some->> (end-delay-ms rule s) (+ now))}))))
          (let [[st effect s] (rules/step-while rule st snaps now)]
            (swap! rule-state assoc (:id rule) st)
            (case effect
              :start (send-all! (:name rule) (:then rule) s)
              :end   (send-all! (:name rule) (rules/end-actions rule) s)
              nil)))))
    (run-pending-ends! snaps now)
    (reset! prev-snaps snaps)
    (when (zero? (mod (swap! ticks inc) 10))
      (let [ts (targets)]
        (reset! status (into {} (map (fn [r] [(:id r) (light r ts snaps)]))
                             (concat (:house @config) (:dj @config))))))))

;;; Changing the rules.

(defn- save! []
  (try (prefs/update-preferences assoc :rules @config)
       (catch Throwable t (timbre/error t "Problem saving rules"))))

(defn- settle!
  "After the rules change: any rule that was firing and is now gone,
  off or edited sends AT END, so nothing is left stuck on. Runs on the
  rules thread."
  [before]
  (let [after (into {} (map (juxt :id identity)) (runnable))]
    (doseq [rule before
            :when (not= rule (after (:id rule)))]
      (end-now! rule)
      (let [[gone keep] ((juxt filter remove) #(= (:id rule) (:id (:rule %))) @pending-ends)]
        (reset! pending-ends (vec keep))
        (doseq [{:keys [rule snap]} gone]
          (send-all! (:name rule) (rules/end-actions rule) snap))))))

(defn change!
  "Applies `f` to the rules config, saves it, and settles any rule that
  stopped running."
  [f & args]
  (let [before (runnable)]
    (apply swap! config f args)
    (save!)
    (on-rules-thread #(settle! before))))

(defn already-true
  "Names of the While true rules in `rule-list` whose conditions hold
  right now."
  [rule-list]
  (let [snaps @snapshots]
    (for [r rule-list
          :when (and (:enabled? r) (= :while (:fires r)) (some #(rules/all-true? r %) (rules/candidates r snaps)))]
      (:name r))))

(defn load-set!
  "Loads the DJ set `set-name` in place of the current DJ rules. With
  `quiet?`, rules already true wait for their conditions to change
  instead of firing at once."
  [set-name quiet?]
  (let [new-rules (get-in @config [:sets set-name] [])]
    (change! assoc :dj new-rules :set-name set-name)
    (when quiet?
      (on-rules-thread
       (fn []
         (let [now (System/currentTimeMillis) snaps @snapshots]
           (doseq [r new-rules
                   :when (some #(rules/all-true? r %) (rules/candidates r snaps))]
             (swap! rule-state assoc (:id r) {:raw true :since now :quiet? true}))))))))

(defn clean
  "Keeps the rules in a saved list that are at least maps with an id,
  so damaged ones show up as problems instead of stopping startup."
  [rs]
  (vec (filter #(and (map? %) (string? (:id %))) rs)))

(defn reload!
  "Reads the rules from the preferences."
  []
  (let [saved (:rules (prefs/get-preferences))]
    (reset! config {:house    (clean (:house saved))
                    :dj       (clean (:dj saved))
                    :set-name (:set-name saved)
                    :sets     (into {} (keep (fn [[k v]] (when (string? k) [k (clean v)]))) (:sets saved))
                    :locked?  (boolean (:locked? saved))})))

(defn start!
  "Called once when the Triggers window opens. `status-fn` returns the
  latest status packet for a player number, online or simulated."
  [f]
  (try
    (reload!)
    (reset! status-fn f)
    (.scheduleWithFixedDelay executor ^Runnable (fn [] (try (tick!) (catch Throwable t (log-limit/error! ::tick t "Problem running rules"))))
                             500 20 TimeUnit/MILLISECONDS)
    (catch Throwable t
      (timbre/error t "Problem starting rules"))))
