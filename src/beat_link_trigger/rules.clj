(ns beat-link-trigger.rules
  "No-code trigger rules, as plain data: what a rule looks like, how it
  is checked, how its conditions and moments are judged against player
  snapshots, and what it sends. Nothing here touches Swing, the network
  or the players, so it can all be tested on its own.

  A rule reads WHEN (conditions, all true) THEN (actions) AT END
  (actions). It fires either `:while` its conditions hold, or once at
  a `:moment` (a hot cue, a time, a bar, play or stop) while they hold.

  A player snapshot is a map with `:n`, `:playing?`, `:on-air?`,
  `:master?`, `:bpm`, `:title`, `:artist`, `:track-id`, `:track` (a
  value that changes when another track loads), `:beat` (beat number),
  `:time` (ms into the track or `nil`), `:hot-cues` (hot cue number to
  ms) and `:memory-cues` (ms, sorted)."
  (:require [beat-link-trigger.osc-out :as osc-out]
            [clojure.string :as str]))

;;; What rules are made of.

(def condition-fields
  "The conditions a rule can check, in menu order."
  [[:title "Track title"] [:artist "Artist"] [:track-id "Track ID"] [:playing "Playing"] [:on-air "On-Air"]
   [:master "Tempo master"] [:tempo "Tempo (BPM)"] [:time "Position after"] [:bars "Between bars"]])

(def event-types
  "The moments an `At a moment` rule can fire on, in menu order."
  [[:hot-cue "Hot cue reached"] [:memory-cue "Memory cue reached"] [:time "Time reached"] [:bar "Bar reached"]
   [:every-bars "Every N bars"] [:track-start "Track starts"] [:track-stop "Track stops"]])

(def action-types
  "What a rule can do, in menu order."
  [[:osc "Send OSC"] [:titan-fire "Avolites: fire playback"] [:titan-release "Avolites: release playback"]])

(def value-types
  "What an OSC action can send."
  [[:number "Number"] [:text "Text"] [:bpm "Live BPM"] [:title "Track title"] [:artist "Artist"]
   [:beat "Beat in bar"]])

(def flicker-ms
  "How long a While true rule's conditions must hold (or stay broken)
  before it starts (or ends), so a fader bump doesn't fire it twice."
  150)

(defn new-condition
  "A new condition of `field` with sensible starting values."
  [field]
  (case field
    (:title :artist)           {:field field :op :is :text ""}
    :track-id                  {:field field :id 0}
    (:playing :on-air :master) {:field field :yes? true}
    :tempo                     {:field field :min 120 :max 130}
    :time                      {:field field :ms 0}
    :bars                      {:field field :from 1 :to 16}))

(defn new-action
  "A new action of `type`, sent to the target named `target`."
  [type target]
  (case type
    :osc           {:type type :target target :address "/blt/rule" :value-type :number :value "1"}
    :titan-fire    {:type type :target target :playback 1 :level 100}
    :titan-release {:type type :target target :playback 1}))

(defn new-rule
  "A new, empty While true rule."
  []
  {:id         (str (random-uuid))
   :name       ""
   :enabled?   true
   :fires      :while
   :player     :any
   :event      {:type :hot-cue :n 1}
   :conditions [(new-condition :playing)]
   :then       []
   :end        {:mode :undo :actions [] :after 8 :after-unit :beats}})

;;; Numbers typed by people.

(defn parse-number
  "Reads a typed number. Returns a long for whole numbers, a double
  otherwise, `nil` if it isn't a finite number."
  [s]
  (let [s (str/trim (str s))]
    (cond
      (re-matches #"-?\d{1,15}" s)               (parse-long s)
      (re-matches #"-?\d*\.\d+|-?\d+\.\d*" s)    (parse-double s)
      :else                                      nil)))

(defn parse-time
  "Reads `m:ss`, `m:ss.s` or plain seconds as milliseconds, or `nil`."
  [s]
  (let [s (str/trim (str s))]
    (if-let [[_ m sec] (re-matches #"(\d{1,3}):(\d{1,2}(?:\.\d+)?)" s)]
      (let [sec (parse-double sec)]
        (when (< sec 60) (long (* 1000 (+ (* 60 (parse-long m)) sec)))))
      (when-let [sec (parse-number s)]
        (when-not (neg? sec) (long (* 1000 sec)))))))

(defn format-time
  "Milliseconds as `m:ss`."
  [ms]
  (if (number? ms)
    (let [s (quot (long ms) 1000)]
      (format "%d:%02d" (quot s 60) (rem s 60)))
    (str ms)))

;;; Checking a rule before it may run.

(defn direct-target?
  "True when `t` is typed as `host:port` instead of naming a saved target.
  A numeric host must be a real IPv4 address."
  [t]
  (boolean (when-let [{:keys [host]} (osc-out/parse-target (str t))]
             (or (not (re-matches #"[\d.]+" host))
                 (let [parts (str/split host #"\.")]
                   (and (= 4 (count parts)) (every? #(<= 0 (parse-long %) 255) parts)))))))

(defn- check-action
  "Problems with one action. `targets` maps target names to their kind."
  [where {:keys [type target address value-type value playback level]} targets]
  (let [kind (or (get targets target) (when (direct-target? target) :osc))]
    (concat
     (cond
       (str/blank? (str target)) [(str where ": pick a target, or type an IP:port like 192.168.1.50:7000.")]
       (nil? kind)               [(str where ": target \"" target "\" doesn't exist. Type an IP:port like 192.168.1.50:7000, or add it in Network > Tempo Out.")]
       (and (= type :osc) (= kind :titan))
       [(str where ": \"" target "\" is an Avolites Titan, it can't take OSC.")]
       (and (not= type :osc) (not= kind :titan))
       [(str where ": \"" target "\" is not an Avolites Titan target.")])
     (case type
       :osc (concat (when-not (osc-out/valid-address? address)
                      [(str where ": address must start with / and have no spaces.")])
                    (when (and (= value-type :number) (nil? (parse-number value)))
                      [(str where ": value must be a number.")]))
       (:titan-fire :titan-release)
       (concat (when-not (and (int? playback) (<= 1 playback 9999))
                 [(str where ": playback must be a number from 1 to 9999.")])
               (when (and (= type :titan-fire) (not (and (number? level) (<= 0 level 100))))
                 [(str where ": level must be 0 to 100.")]))
       [(str where ": unknown action.")]))))

(defn- check-condition
  [where {:keys [field text id min max ms from to]}]
  (case field
    (:title :artist) (when (str/blank? text) [(str where ": type the text to match.")])
    :track-id        (when-not (and (int? id) (pos? id)) [(str where ": track ID must be a positive number.")])
    (:playing :on-air :master) nil
    :tempo           (when-not (and (number? min) (number? max) (<= 0 min max 999))
                       [(str where ": tempo needs a low and high BPM, low first.")])
    :time            (when-not (and (int? ms) (>= ms 0)) [(str where ": type a time like 1:24.")])
    :bars            (when-not (and (int? from) (int? to) (<= 1 from to))
                       [(str where ": bars need a first and last bar, first one lower.")])
    [(str where ": unknown condition.")]))

(defn- check-event
  [{:keys [type n ms]}]
  (case type
    :hot-cue                 (when-not (and (int? n) (<= 1 n 8)) ["Pick a hot cue from A to H."])
    (:memory-cue :bar :every-bars) (when-not (and (int? n) (<= 1 n 9999)) ["The moment needs a number of 1 or more."])
    :time                    (when-not (and (int? ms) (>= ms 0)) ["Type the moment's time like 1:24."])
    (:track-start :track-stop) nil
    ["Pick a moment."]))

(defn problems
  "Everything wrong with `rule`, as sentences, empty when it may run.
  `targets` maps the names of saved targets to their kind (`:titan`
  for Avolites, anything else is an OSC receiver). Never throws: a
  damaged rule just reports that it is damaged."
  [rule targets]
  (try
    (let [{:keys [fires event conditions then end]} rule
          actions (fn [label as] (mapcat (fn [i a] (check-action (str label " action " (inc i)) a targets))
                                         (range) as))]
      (vec (concat
            (when (str/blank? (:name rule)) ["Give the rule a name."])
            (when-not (#{:any :master 1 2 3 4} (:player rule)) ["Pick a player."])
            (when (= fires :moment) (check-event event))
            (when (and (= fires :while) (empty? conditions)) ["Add at least one condition."])
            (mapcat (fn [i c] (check-condition (str "Condition " (inc i)) c)) (range) conditions)
            (when (empty? then) ["Add at least one THEN action."])
            (actions "THEN" then)
            (when (= :actions (:mode end)) (actions "AT END" (:actions end)))
            (when (and (= fires :moment) (not (and (int? (:after end)) (<= 0 (:after end) 9999))))
              ["AT END needs a number of beats or seconds (0 means when the track stops)."]))))
    (catch Exception _
      ["This rule is damaged. Edit it or delete it."])))

;;; Judging conditions and moments.

(defn bar-of
  "The bar a beat number falls in (4 beats a bar), or `nil`."
  [beat]
  (when (and (int? beat) (pos? beat)) (inc (quot (dec beat) 4))))

(defn beat-in-bar
  "Where in its bar (1 to 4) a beat number falls, or `nil`."
  [beat]
  (when (and (int? beat) (pos? beat)) (inc (rem (dec beat) 4))))

(defn condition-true?
  "Does player snapshot `s` meet condition `c`? Unknown data never
  matches."
  [c s]
  (boolean
   (when s
     (case (:field c)
       (:title :artist) (when-let [v (some-> (get s (:field c)) str/lower-case)]
                          (let [t (str/lower-case (str/trim (str (:text c))))]
                            (case (:op c)
                              :contains    (str/includes? v t)
                              :starts-with (str/starts-with? v t)
                              (= v t))))
       :track-id        (= (:track-id s) (:id c))
       :playing         (= (:yes? c) (boolean (:playing? s)))
       :on-air          (= (:yes? c) (boolean (:on-air? s)))
       :master          (= (:yes? c) (boolean (:master? s)))
       :tempo           (when-let [b (:bpm s)] (<= (:min c) b (:max c)))
       :time            (when-let [t (:time s)] (>= t (:ms c)))
       :bars            (when-let [b (bar-of (:beat s))] (<= (:from c) b (:to c)))
       false))))

(defn all-true?
  "Does snapshot `s` meet every condition of `rule`?"
  [rule s]
  (boolean (and s (every? #(condition-true? % s) (:conditions rule)))))

(defn candidates
  "The snapshots of the players `rule` watches, from `snaps` (player
  number to snapshot, absent players left out)."
  [rule snaps]
  (let [p (:player rule)]
    (case p
      :any    (keep snaps [1 2 3 4 5 6])
      :master (filter :master? (keep snaps [1 2 3 4 5 6]))
      (keep snaps [p]))))

(defn step-while
  "Moves a While true rule on by one look at the players. `st` is its
  state from last time (`{}` at first). Returns `[st effect snapshot]`
  where `effect` is `:start`, `:end` or `nil` and `snapshot` is the
  player it is about. A player it already follows keeps it while it
  still matches, so Any player doesn't hop between decks."
  [rule st snaps now]
  (let [cands   (candidates rule snaps)
        current (some #(when (= (:n %) (:player st)) %) cands)
        matched (if (all-true? rule current) current (first (filter #(all-true? rule %) cands)))
        raw     (some? matched)
        st      (if (= raw (:raw st)) st (assoc st :raw raw :since now))
        steady? (>= (- now (:since st)) flicker-ms)
        st      (if matched (assoc st :player (:n matched) :snap matched) st)]
    (cond
      (:quiet? st)                            [(if raw st (dissoc st :quiet?)) nil nil]
      (and raw (not (:active? st)) steady?)   [(assoc st :active? true) :start matched]
      (and (not raw) (:active? st) steady?)   [(dissoc st :active?) :end (or (snaps (:player st)) (:snap st))]
      :else                                   [st nil nil])))

(def ^:private near-ms "How close a jump must land to a cue to count as reaching it." 150)
(def ^:private rearm-ms "How far the playhead must move from a cue before it can fire again." 1500)

(defn- cue-ms
  "Where in the track a position-based moment sits, or `nil`."
  [{:keys [type n ms]} s]
  (case type
    :hot-cue    (get (:hot-cues s) n)
    :memory-cue (nth (:memory-cues s) (dec n) nil)
    :time       ms
    nil))

(defn- abs-diff [a b] (Math/abs (- (long a) (long b))))

(defn step-moment
  "Moves an At a moment rule on by one look at the players. `prev` and
  `snaps` are the snapshots last time and now. `st` holds `:armed`, a
  map from player to whether a position moment may fire again. Returns
  `[st fired]`, `fired` being the snapshots of the players it fired
  for. A position moment fires once when the playhead passes it or
  jumps onto it, then only after moving well away (a loop, a hot cue,
  a needle drop)."
  [rule st prev snaps]
  (let [{:keys [type n] :as event} (:event rule)
        cands (set (map :n (candidates rule snaps)))]
    (reduce
     (fn [[st fired] [p0 s]]
       (let [p         (when (= (:track p0) (:track s)) p0)
             c         (cue-ms event s)
             t         (:time s)
             ;; Re-arm only on a new track, not when a player or its
             ;; position drops out for a moment, or it fires again.
             armed?    (if (and p0 (not p)) true (get-in st [:armed (:n s)] true))
             hit       (case type
                         (:hot-cue :memory-cue :time)
                         (and c t armed?
                              (or (<= (abs-diff t c) near-ms)
                                  (when-let [tp (:time p)] (and (< tp c) (<= c t) (< (- t tp) 1000)))))
                         :bar         (and p (not= (:beat p) (:beat s)) (= 1 (beat-in-bar (:beat s)))
                                           (= n (bar-of (:beat s))))
                         :every-bars  (and p (not= (:beat p) (:beat s)) (= 1 (beat-in-bar (:beat s)))
                                           (zero? (mod (dec (bar-of (:beat s))) n)))
                         :track-start (and p (not (:playing? p)) (:playing? s))
                         :track-stop  (and p (:playing? p) (not (:playing? s)))
                         false)
             armed?    (cond hit false
                             (and c t (> (abs-diff t c) rearm-ms)) true
                             :else armed?)
             fire?     (and hit (cands (:n s)) (all-true? rule s))]
         [(assoc-in st [:armed (:n s)] armed?) (if fire? (conj fired s) fired)]))
     [st []]
     (keep (fn [s] [(prev (:n s)) s]) (vals snaps)))))

;;; What gets sent.

(defn action-value
  "The value an OSC action sends, filled in from player snapshot `s`
  for live values. `nil` when there is nothing to send."
  [{:keys [value-type value]} s]
  (case value-type
    :number (let [v (parse-number value)] (cond (int? v) (int v) (number? v) (float v)))
    :text   (str value)
    :bpm    (some-> (:bpm s) float)
    :title  (:title s)
    :artist (:artist s)
    :beat   (some-> (beat-in-bar (:beat s)) int)
    nil))

(defn end-actions
  "The actions a rule sends AT END. Undo THEN sends each THEN OSC number
  again as 0 and releases each playback THEN fired."
  [rule]
  (case (get-in rule [:end :mode])
    :undo    (keep (fn [a] (case (:type a)
                             :osc        (when (= :number (:value-type a)) (assoc a :value "0"))
                             :titan-fire (assoc a :type :titan-release)
                             nil))
                   (:then rule))
    :actions (get-in rule [:end :actions])
    []))

(defn titan-path
  "The Titan Web API path for a playback action. Titan changed its URLs
  over the years, so this follows the style of the target's Tempo Out
  path: with `/titan/script/2/` it uses the older handle form, without
  it the newer Titan 19 form."
  [tempo-path {:keys [type playback level]}]
  (let [legacy? (str/includes? (str tempo-path) "/titan/script/2/")
        lvl     (String/format java.util.Locale/ROOT "%.2f" (to-array [(/ (double (or level 100)) 100.0)]))]
    (case [legacy? type]
      [true :titan-fire]     (str "/titan/script/2/Playbacks/FirePlaybackAtLevel?handle_userNumber=" playback
                                  "&level_level=" lvl "&alwaysRefire=false")
      [true :titan-release]  (str "/titan/script/2/Playbacks/KillPlayback?handle_userNumber=" playback)
      [false :titan-fire]    (str "/titan/script/Playbacks/FirePlaybackAtLevel?userNumber=" playback
                                  "&level=" lvl "&bool=false")
      [false :titan-release] (str "/titan/script/Playbacks/KillPlayback?userNumber=" playback))))

;;; Plain-English summaries.

(defn- label [pairs k] (or (some (fn [[pk l]] (when (= pk k) l)) pairs) (str k)))

(defn player-text [p] (case p :any "Any player" :master "Master" (str "Player " p)))

(defn- condition-text
  [{:keys [field op text id yes? min max ms from to]}]
  (case field
    (:title :artist) (str (label condition-fields field) " "
                          (case op :contains "contains" :starts-with "starts with" "is") " \"" text "\"")
    :track-id        (str "Track ID " id)
    (:playing :on-air :master) (str (when-not yes? "not ") (label condition-fields field))
    :tempo           (str min " to " max " BPM")
    :time            (str "after " (format-time ms))
    :bars            (str "bars " from " to " to)
    "?"))

(defn- event-text
  [{:keys [type n ms]}]
  (case type
    :hot-cue     (str "hot cue " (get "ABCDEFGH" (dec (or n 1)) "?"))
    :memory-cue  (str "memory cue " n)
    :time        (format-time ms)
    :bar         (str "bar " n)
    :every-bars  (str "every " n " bars")
    :track-start "track start"
    :track-stop  "track stop"
    "?"))

(defn action-text
  "One action in a few words."
  [{:keys [type target address value-type value playback level]}]
  (case type
    :osc           (str target " " address " "
                        (if (#{:number :text} value-type) value (str "[" (label value-types value-type) "]")))
    :titan-fire    (str target " fire playback " playback " at " level "%")
    :titan-release (str target " release playback " playback)
    "?"))

(defn summary
  "The rule as one sentence, `[[kind text] ...]` where kind is `:kw`
  for the WHEN/THEN/AT END words and `:text` for the rest."
  [rule]
  (let [end (end-actions rule)]
    (concat
     (when (= :moment (:fires rule)) [[:kw "AT"] [:text (event-text (:event rule))]])
     [[:kw "WHEN"] [:text (str/join ", " (cons (player-text (:player rule)) (map condition-text (:conditions rule))))]
      [:kw "THEN"] [:text (str/join ", " (map action-text (:then rule)))]]
     (when (seq end)
       [[:kw "AT END"] [:text (str (when (= :moment (:fires rule))
                                     (if (pos? (get-in rule [:end :after] 0))
                                       (str "after " (get-in rule [:end :after]) " "
                                            (name (get-in rule [:end :after-unit] :beats)) ", ")
                                       "when the track stops, "))
                                   (str/join ", " (map action-text end)))]]))))
