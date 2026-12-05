(ns beat-link-trigger.sim-feed
  "What the simulated players of Test Mode are doing, for the parts of
  the app that otherwise read the Beat Link finders: the Waveforms tab,
  rules, Tempo Out and the session log. The Playback Simulator writes
  here; nothing here talks to the network. Kept free of other app
  namespaces so anything can require it without a cycle.")

(defonce ^{:doc "Player number to what its simulator is doing: `:playing`,
  `:on-air`, `:master`, `:pitch`, `:time` (ms into the track),
  `:status` (the latest simulated `CdjStatus`) and `:track` (the
  simulation data: `:metadata` map, `:cue-list`, `:grid`, `:detail`,
  `:preview`). Empty when Test Mode is off."}
  players
  (atom {}))

(defonce ^{:doc "Key to a function of `[kind value]`, called on the
  simulator thread. Kinds: `:status` (a `CdjStatus`), `:beat` (a
  `Beat`), `:track` (`{:player n :title t :artist a}`) and `:note`
  (a string about Test Mode itself)."}
  listeners
  (atom {}))

(defn player
  "What simulated player `n` is doing, or `nil` if it isn't simulated."
  [n]
  (when n (get @players (long n))))

(defn active?
  "True while any simulated player exists."
  []
  (boolean (seq @players)))

(defn add-listener!
  "Registers `f`, a function of `[kind value]`, under `k`."
  [k f]
  (swap! listeners assoc k f))

(defn publish!
  "Hands `value` of `kind` to every listener. A failing listener is
  skipped, so it can't stop the simulation."
  [kind value]
  (doseq [f (vals @listeners)]
    (try (f kind value)
         (catch Throwable t
           (binding [*out* *err*] (println "Test Mode listener problem:" t))))))

(defn master?
  "Is the device that sent `update` the tempo master? Simulated players
  answer from their Master switch; real ones ask Beat Link, which
  throws for a beat packet while offline, so that counts as no."
  [^org.deepsymmetry.beatlink.DeviceUpdate update]
  (if-let [p (player (.getDeviceNumber update))]
    (boolean (:master p))
    (try (.isTempoMaster update) (catch Throwable _ false))))
