(ns beat-link-trigger.rules-ui
  "The Rules part of the Triggers window, the rule editor, and the Rule
  Log window. Rules are built from menus, checked as you type, and can
  only be saved when they are valid."
  (:require [beat-link-trigger.palette :as palette]
            [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.rules :as rules]
            [beat-link-trigger.rules-engine :as engine]
            [beat-link-trigger.ui-scale :as ui-scale]
            [beat-link-trigger.util :as util]
            [clojure.string :as str]
            [seesaw.chooser :as chooser]
            [beat-link-trigger.tabs :as tabs]
            [seesaw.core :as seesaw]
            [seesaw.mig :as mig]
            [taoensso.timbre :as timbre])
  (:import [java.text SimpleDateFormat]
           [java.util Date]
           [javax.swing BorderFactory JComponent JFrame JOptionPane JPopupMenu JTextField Timer UIManager]))

(defn- esc [s] (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")))

(defn- label-of [pairs k] (or (some (fn [[pk l]] (when (= pk k) l)) pairs) (str k)))
(defn- key-of [pairs l] (ffirst (filter #(= l (second %)) pairs)))  ; not `some`: a key can be false

(defn- summary-html
  [rule]
  (str "<html><b>" (esc (:name rule)) "</b>&nbsp; "
       (str/join " " (for [[kind text] (rules/summary rule)]
                       (if (= kind :kw)
                         (str "<font color='#FF9B23'><b>" text "</b></font>")
                         (esc text))))
       "</html>"))

(def ^:private light-colors
  {:off palette/muted :armed palette/green :firing palette/green :problem palette/red})

;;; The editor.

(defn- text-field
  "A text field showing `value` that calls `on-change` with each edit."
  [value columns on-change]
  (let [f (seesaw/text :text (str value) :columns columns)]
    (seesaw/listen f :document (fn [_] (on-change (seesaw/text f))))
    f))

(defn- combo
  "A combobox of `pairs` ([key label] ...) showing `selected`, calling
  `on-change` with the chosen key."
  [pairs selected on-change]
  (let [c (seesaw/combobox :model (map second pairs))]
    ;; Never leave the box blank: an unknown value shows the first choice.
    (if (some #(= selected (first %)) pairs)
      (seesaw/selection! c (label-of pairs selected))
      (.setSelectedIndex c 0))
    (seesaw/listen c :action-performed (fn [_] (on-change (key-of pairs (seesaw/selection c)))))
    c))

(defn- number-or-text [s] (or (rules/parse-number s) s))

(def ^:private hot-cues (map (fn [n] [n (str (get "ABCDEFGH" (dec n)))]) (range 1 9)))

(defn- use-loaded-button
  "A button that offers what each player has loaded, and calls `pick`
  with the chosen player's snapshot."
  [pick]
  (let [b (seesaw/button :text "Use loaded")]
    (seesaw/listen b :action-performed
                   (fn [_]
                     (let [snaps (vals @engine/snapshots)
                           ^JPopupMenu menu
                           (seesaw/popup :items (if (seq snaps)
                                                  (for [s snaps]
                                                    (seesaw/action :name (str "Player " (:n s) ": " (or (:title s) "no title")
                                                                              " (" (or (:artist s) "?") ", ID " (:track-id s) ")")
                                                                   :handler (fn [_] (pick s))))
                                                  [(seesaw/action :name "No players found" :enabled? false)]))]
                       (.show menu ^JComponent b 0 (.getHeight ^JComponent b)))))
    b))

(defn- condition-row
  "Controls for condition `i`. `set!` replaces the condition (value
  edits), `swap-cond!` replaces it and rebuilds (shape changes)."
  [c set-val! reshape! remove!]
  (let [items (case (:field c)
                (:title :artist)
                (let [f (text-field (:text c) 22 #(set-val! assoc :text %))]
                  [(combo [[:is "is"] [:contains "contains"] [:starts-with "starts with"]] (:op c) #(set-val! assoc :op %))
                   :br f
                   (use-loaded-button #(seesaw/text! f (str (get % (:field c)))))])
                :track-id
                (let [f (text-field (:id c) 8 #(set-val! assoc :id (number-or-text %)))]
                  [f (use-loaded-button #(seesaw/text! f (str (:track-id %))))])
                (:playing :on-air :master)
                [(combo [[true "yes"] [false "no"]] (:yes? c) #(set-val! assoc :yes? %))]
                :tempo
                [(text-field (:min c) 5 #(set-val! assoc :min (number-or-text %))) "to"
                 (text-field (:max c) 5 #(set-val! assoc :max (number-or-text %))) "BPM"]
                :time
                [(text-field (rules/format-time (:ms c)) 6 #(set-val! assoc :ms (or (rules/parse-time %) %))) "(m:ss)"]
                :bars
                [(text-field (:from c) 4 #(set-val! assoc :from (number-or-text %))) "to"
                 (text-field (:to c) 4 #(set-val! assoc :to (number-or-text %)))]
                [])]
    (concat [(combo rules/condition-fields (:field c) #(reshape! (constantly (rules/new-condition %))))]
            items
            [(seesaw/button :text "−" :listen [:action-performed (fn [_] (remove!))])])))

(defn- action-row
  [a target-names set-val! reshape! remove!]
  (let [names (distinct (remove str/blank? (concat target-names [(:target a)])))
        items (case (:type a)
                :osc [(text-field (:address a) 22 #(set-val! assoc :address (str/trim %)))
                      (combo rules/value-types (:value-type a) #(reshape! assoc :value-type %))
                      (seesaw/config! (text-field (:value a) 8 #(set-val! assoc :value %))
                                      :enabled? (contains? #{:number :text} (:value-type a)))]
                :titan-fire [" playback" (text-field (:playback a) 5 #(set-val! assoc :playback (number-or-text %)))
                             " level %" (text-field (:level a) 4 #(set-val! assoc :level (number-or-text %)))]
                :titan-release [" playback" (text-field (:playback a) 5 #(set-val! assoc :playback (number-or-text %)))]
                [])]
    (concat [(combo rules/action-types (:type a) #(reshape! (constantly (rules/new-action % (:target a)))))
             (let [c (seesaw/combobox :model (if (seq names) names [""]) :editable? true
                                       :tip "Pick a saved target, or type an IP:port like 192.168.1.50:7000")]
               (seesaw/selection! c (str (:target a)))
               (seesaw/listen c :action-performed (fn [_] (set-val! assoc :target (str/trim (str (seesaw/selection c))))))
               c)]
            items
            [(seesaw/button :text "−" :listen [:action-performed (fn [_] (remove!))])])))

(defn- flow
  "One row of controls, left to right. Wide text fields stretch with the
  window, the − button sits at the right edge, and `:br` starts a
  second line."
  [items]
  (let [items (vec items)
        minus? #(and (instance? javax.swing.JButton %) (= "−" (seesaw/text %)))
        br     (.indexOf ^java.util.List items :br)
        ;; Keep the − button at the end of the first line.
        items  (if (and (pos? br) (minus? (peek items)))
                 (vec (concat (subvec items 0 br) [(peek items)] (subvec items br (dec (count items)))))
                 items)]
    (mig/mig-panel
     :constraints ["insets 0, nogrid, fillx, hidemode 3"]
     :items (keep-indexed
             (fn [i x]
               (when-not (= :br x)
                 (let [br?   (= :br (get items (inc i)))
                       base  (cond
                               (and (instance? JTextField x) (>= (.getColumns ^JTextField x) 12)) "growx, wmin 80"
                               (minus? x) "gapleft push"
                               :else "")]
                   [x (str base (when br? ", wrap"))])))
             items))))

(defn- grid-row
  "A labelled row of the editor: the label in the left column, controls
  in the right one."
  [label items]
  [[(if (string? label) (seesaw/label :text label) label) "top, gaptop 4"]
   [(flow items) "growx"]])

(defn- note-row
  "Muted explanation under a row, wrapping to the window width."
  [text]
  [["" ""] [(ui-scale/wrapping-text text :foreground palette/muted) "growx, wmin 0"]])

(defn- header
  "A section title spanning the editor, with a rule line after it."
  [kw text]
  [[(mig/mig-panel :constraints ["insets 0, fillx"]
                   :items [[(seesaw/label :text (str "<html><font color='#FF9B23'><b>" kw "</b></font>&nbsp; " text "</html>")
                                          :font "SansSerif-PLAIN-14") ""]
                           [(seesaw/separator) "growx, pushx, gapleft 8"]])
    "span 2, growx, gaptop 18, gapbottom 4"]])

(defn edit-rule!
  "Opens the editor for `rule` in `layer` (`:house` or `:dj`), or for a
  new rule when `rule` is `nil`."
  [layer rule]
  (let [draft    (atom (or rule (rules/new-rule)))
        ticks    (atom [])
        ^JComponent body (mig/mig-panel :constraints ["insets 14 16 14 16, fillx, wrap 2, hidemode 3"
                                                      "[right, 64::]12[grow, fill]" "[]6[]"])
        problems (seesaw/label :text " " :foreground palette/red)
        now-l    (seesaw/label :text " " :foreground palette/muted)
        save-b   (seesaw/button :text "Save")
        test-t   (seesaw/button :text "Test THEN")
        test-e   (seesaw/button :text "Test AT END")
        check!   (fn []
                   (let [ps (rules/problems @draft (engine/targets))]
                     (seesaw/config! problems
                                     :foreground (if (seq ps) palette/red palette/green)
                                     :text (if (seq ps)
                                             (str "<html>" (count ps) " problem" (when (> (count ps) 1) "s")
                                                  " to fix before saving:<br>" (str/join "<br>" (map esc ps)) "</html>")
                                             "Rule is valid."))
                     (doseq [b [save-b test-t test-e]] (seesaw/config! b :enabled? (empty? ps)))))
        rebuild! (atom nil)
        set-in!  (fn [path] (fn [f & args] (apply swap! draft update-in path f args) (check!)))
        shape-in! (fn [path] (fn [f & args] (apply swap! draft update-in path f args) (@rebuild!)))
        drop-at  (fn [path i] (fn [] (swap! draft update-in path (fn [v] (vec (concat (take i v) (drop (inc i) v)))))
                                (@rebuild!)))
        add-button (fn [text f] (flow [(seesaw/button :text text :listen [:action-performed (fn [_] (f) (@rebuild!))])]))
        actions  (fn [path]
                   (let [names (keys (engine/targets))]
                     (concat
                      (mapcat (fn [i a]
                                (let [[kind target & more] (action-row a names (set-in! (conj path i))
                                                                       (shape-in! (conj path i)) (drop-at path i))
                                      minus (last more)
                                      details (butlast more)]
                                  (grid-row (seesaw/label :text (str (inc i) ".") :foreground palette/muted)
                                            (concat [kind target minus] (when (seq details) (cons :br details))))))
                              (range) (get-in @draft path))
                      [["" ""] [(add-button "+ Add action"
                                            #(swap! draft update-in path (fnil conj [])
                                                    (rules/new-action :osc (or (first names) "")))) ""]])))
        ^JFrame frame (seesaw/frame :title (if rule (str "Edit Rule: " (:name rule)) "New Rule") :on-close :dispose)]
    (reset! rebuild!
            (fn []
              (let [d      @draft
                    moment (= :moment (:fires d))
                    tick-ls (mapv (fn [_] (seesaw/label :text " " :font "SansSerif-BOLD-14")) (:conditions d))
                    event  (:event d)]
                (reset! ticks tick-ls)
                (seesaw/config!
                 body :items
                 (concat
                  (grid-row "Name" [(text-field (:name d) 24 #((set-in! [:name]) (constantly %)))])
                  (grid-row "Fires"
                            (concat
                             [(combo [[:while "While true"] [:moment "At a moment"]] (:fires d)
                                     #((shape-in! [:fires]) (constantly %)))]
                             (when moment
                               [(combo rules/event-types (:type event)
                                       #((shape-in! [:event]) (constantly {:type % :n 1 :ms 0})))])
                             (when moment
                               (case (:type event)
                                 :hot-cue [(combo hot-cues (:n event) #((set-in! [:event :n]) (constantly %)))]
                                 :time    [(text-field (rules/format-time (:ms event)) 6
                                                       #((set-in! [:event :ms]) (constantly (or (rules/parse-time %) %))))
                                           "m:ss"]
                                 (:memory-cue :bar :every-bars)
                                 [(text-field (:n event) 5 #((set-in! [:event :n]) (constantly (number-or-text %))))]
                                 []))))
                  (note-row (if moment "Fires once when this happens while the conditions hold."
                                "Starts when all conditions are true, ends when any is false."))
                  (header "WHEN" "all of these are true")
                  (grid-row "Player" [(combo [[:any "Any player"] [:master "Master"] [1 "Player 1"] [2 "Player 2"]
                                              [3 "Player 3"] [4 "Player 4"] [5 "Player 5"] [6 "Player 6"]]
                                             (:player d) #((set-in! [:player]) (constantly %)))])
                  (mapcat (fn [i c] (grid-row (nth tick-ls i)
                                              (condition-row c (set-in! [:conditions i]) (shape-in! [:conditions i])
                                                             (drop-at [:conditions] i))))
                          (range) (:conditions d))
                  [["" ""] [(add-button "+ Add condition" #(swap! draft update :conditions conj
                                                                  (rules/new-condition :title))) ""]]
                  (header "THEN" "sent when the rule fires")
                  (actions [:then])
                  (header "AT END" (if moment "sent after the time below, or when the track stops"
                                       "sent when the rule stops being true, or its player goes offline"))
                  (grid-row "Do"
                            (concat
                             [(combo [[:undo "Undo THEN"] [:actions "Send these actions"] [:none "Nothing"]]
                                     (get-in d [:end :mode]) #((shape-in! [:end :mode]) (constantly %)))]
                             (when moment
                               ["after" (text-field (get-in d [:end :after]) 4
                                                    #((set-in! [:end :after]) (constantly (number-or-text %))))
                                (combo [[:beats "beats"] [:seconds "seconds"]] (get-in d [:end :after-unit] :beats)
                                       #((set-in! [:end :after-unit]) (constantly %)))])))
                  (note-row (str (case (get-in d [:end :mode])
                                   :actions "Sends the actions below."
                                   :none    "Sends nothing."
                                   "Sets numbers sent by THEN back to 0 and releases playbacks.")
                                 (when moment " An after time of 0 waits until the track stops.")))
                  (when (= :actions (get-in d [:end :mode])) (actions [:end :actions]))))
                (check!)
                (.revalidate body)
                (.repaint body))))
    (@rebuild!)
    (seesaw/listen test-t :action-performed (fn [_] (engine/test-actions! @draft (:then @draft))))
    (seesaw/listen test-e :action-performed (fn [_] (engine/test-actions! @draft (rules/end-actions @draft))))
    (seesaw/listen save-b :action-performed
                   (fn [_]
                     (let [r @draft]
                       (engine/change! update layer
                                       (fn [rs] (if (some #(= (:id r) (:id %)) rs)
                                                  (mapv #(if (= (:id r) (:id %)) r %) rs)
                                                  (conj (vec rs) r))))
                       (seesaw/dispose! frame))))
    (let [timer (seesaw/timer
                 (fn [_]
                   (let [d     @draft
                         cands (rules/candidates d @engine/snapshots)
                         score (fn [s] (count (filter #(rules/condition-true? % s) (:conditions d))))
                         best  (first (sort-by (comp - score) cands))]
                     (doseq [[l c] (map vector @ticks (:conditions d))]
                       (let [ok? (rules/condition-true? c best)]
                         (seesaw/config! l :text (if ok? "✓" "✗") :foreground (if ok? palette/green palette/red))))
                     (seesaw/config! now-l
                                     :text (cond
                                             (nil? best) (str "Now: waiting for " (rules/player-text (:player d)))
                                             (rules/all-true? d best) (str "Now: all conditions true on Player " (:n best))
                                             :else (str "Now: " (score best) " of " (count (:conditions d))
                                                        " conditions true on Player " (:n best)))))
                   nil)
                 :delay 250)]
      (seesaw/listen frame :window-closed (fn [_] (.stop ^Timer timer))))
    (seesaw/config! frame :content
                    (seesaw/border-panel
                     :center (ui-scale/reflow-scroll body)
                     :south (mig/mig-panel
                             :constraints ["insets 10 16 14 16, fillx"]
                             :border (BorderFactory/createMatteBorder 1 0 0 0 ^java.awt.Color (UIManager/getColor "Separator.foreground"))
                             :items [[now-l "span, wmin 0, wrap"]
                                     [problems "span, growx, wmin 0, wrap"]
                                     [test-t "sg b"] [test-e "sg b"]
                                     [(seesaw/button :text "Cancel"
                                                     :listen [:action-performed (fn [_] (seesaw/dispose! frame))])
                                      "gapleft push, sg b"]
                                     [save-b "sg b"]])))
    (util/set-window-icon! frame)
    (.setDefaultButton (.getRootPane frame) save-b)
    (ui-scale/fit-window! frame :rule-editor {:min-w 520 :min-h 420 :default-w 720 :default-h 700})
    (seesaw/show! frame)))

;;; The Rule Log window.

(defonce ^:private log-window (atom nil))

(defn create-log-tab!
  "Builds the Rule Log tab, once: the last 50 things rules sent. Call
  on the Swing thread."
  []
  (or @log-window
                         (let [area (seesaw/text :multi-line? true :editable? false :font "Monospaced-PLAIN-12")
                               fmt  (SimpleDateFormat. "HH:mm:ss")
                               f    (seesaw/frame :title "Rule Log" :on-close :hide
                                                  :content (seesaw/border-panel
                                                            :border 12
                                                            :center (seesaw/scrollable area)))
                               shown (atom nil)]
                           (seesaw/timer (fn [_]
                                           (let [l @engine/rule-log]
                                             (when-not (identical? l @shown)
                                               (reset! shown l)
                                               (seesaw/text! area (if (empty? l)
                                                                    "Rule log: nothing sent by rules yet. The last 50 rule messages show here."
                                                                    (str/join "\n"
                                                                            (for [{:keys [at rule what ok?]} (rseq l)]
                                                                              (str (.format fmt (Date. (long at))) "  "
                                                                                   (if ok? "sent  " "FAILED") "  "
                                                                                   rule ": " what)))))))
                                           nil)
                                         :delay 500)
                           (util/set-window-icon! f)
                           (seesaw/config! area :rows 16 :columns 80)
                           (ui-scale/fit-window! f :rule-log {:min-w 360 :min-h 200})
                           (reset! log-window (tabs/adopt! "Log" f)))))

(defn show-log
  "Shows the Rule Log tab, creating it the first time."
  []
  (seesaw/invoke-later
   (try
     (create-log-tab!)
     (tabs/select! "Log")
     (catch Throwable t (timbre/error t "Problem opening Rule Log")))))

;;; Rule sets.

(defn- set-file-ext [] (util/extension-for-file-type :rule-set))

(defn- export-set! [parent]
  (let [{:keys [dj set-name]} @engine/config]
    (when-let [file (chooser/choose-file parent :type :save :all-files? false
                                         :filters [["Rule set files" [(set-file-ext)]]])]
      (when-let [file (util/confirm-overwrite-file file (set-file-ext) parent)]
        (try
          (spit file (binding [*print-length* nil *print-level* nil]
                       (pr-str {:beat-link-trigger-rule-set 1 :name (or set-name "Imported set") :rules dj})))
          (catch Exception e
            (seesaw/alert parent (str "<html>Unable to export.<br><br>" (esc e)) :title "Problem Writing File"
                          :type :error)))))))

(defn- import-set! [parent]
  (when-let [file (chooser/choose-file parent :all-files? false :filters [["Rule set files" [(set-file-ext)]]])]
    (try
      (let [{:keys [name rules]} (prefs/read-file :beat-link-trigger-rule-set file)
            name (str (or name (.getName ^java.io.File file)))]
        (engine/change! assoc-in [:sets name] (engine/clean rules))
        (seesaw/alert parent (str "Imported DJ set \"" name "\". Pick it in the DJ set list to load it.")))
      (catch Exception e
        (seesaw/alert parent (str "<html>Unable to import.<br><br>" (esc e)) :title "Problem Reading File"
                      :type :error)))))

(defn- save-as! [parent]
  (when-let [n (JOptionPane/showInputDialog parent "Name for this DJ set:" (or (:set-name @engine/config) ""))]
    (when-not (str/blank? n)
      (let [n (str/trim n)]
        (engine/change! (fn [c] (-> c (assoc-in [:sets n] (:dj c)) (assoc :set-name n))))))))

(defn- choose-set!
  "Asks before loading the DJ set `n`: what ends, what fires at once,
  what is missing. Returns true if it was loaded."
  [parent n]
  (let [{:keys [dj sets set-name]} @engine/config
        new-rules (get sets n)
        ts        (engine/targets)
        firing    (filter #(= :firing (get-in @engine/status [(:id %) :light])) dj)
        now-true  (engine/already-true new-rules)
        missing   (filter (fn [r] (some #(str/includes? % "doesn't exist") (rules/problems r ts))) new-rules)
        msg       (str "<html><b>Load DJ set \"" (esc n) "\"?</b><br><br>"
                       (when (and set-name (not= dj (get sets set-name)))
                         (str "<font color='#FF9B23'>Unsaved changes to \"" (esc set-name) "\" will be lost.</font><br>"))
                       (when (seq firing) (str (count firing) " rule(s) firing now will send AT END first.<br>"))
                       (when (seq now-true) (str "Already true in the new set: " (esc (str/join ", " now-true)) "<br>"))
                       (when (seq missing) (str "<font color='#FF3050'>" (count missing)
                                                " rule(s) use a target this computer doesn't have and will stay off.</font><br>"))
                       "</html>")
        choice    (JOptionPane/showOptionDialog parent msg "Load DJ Set" JOptionPane/YES_NO_CANCEL_OPTION
                                                JOptionPane/QUESTION_MESSAGE nil
                                                (to-array ["Load and fire" "Load quietly" "Cancel"]) "Load and fire")]
    (when (#{0 1} choice)
      (engine/load-set! n (= 1 choice))
      true)))

;;; The Rules section of the Triggers window.

(defn- rule-row
  [layer rule locked? lights]
  (let [light  (seesaw/label :text "●" :font "SansSerif-PLAIN-18" :foreground palette/muted)
        status (seesaw/label :text " " :foreground palette/muted)
        on     (seesaw/checkbox :selected? (:enabled? rule) :enabled? (not locked?) :tip "Turn this rule on or off")
        update-rule (fn [f] (engine/change! update layer (fn [rs] (mapv #(if (= (:id %) (:id rule)) (f %) %) rs))))]
    (swap! lights assoc (:id rule) [light status])
    (seesaw/listen on :item-state-changed (fn [_] (update-rule #(assoc % :enabled? (seesaw/value on)))))
    (mig/mig-panel
     :constraints ["insets 6 12 6 12, fillx"]
     :border (BorderFactory/createMatteBorder 0 0 1 0 ^java.awt.Color (UIManager/getColor "Separator.foreground"))
     :items [[(seesaw/label :text (if (= layer :house) "HOUSE" "DJ") :font "SansSerif-BOLD-11"
                            :foreground (if (= layer :house) palette/green palette/amber)) "w 46!"]
             [on ""]
             [(seesaw/label :text (summary-html rule) :tip (summary-html rule)) "growx, pushx, wmin 0"]
             [(seesaw/button :text "Edit…" :enabled? (not locked?)
                             :listen [:action-performed (fn [_] (edit-rule! layer rule))]) ""]
             [(seesaw/button :text "Delete" :enabled? (not locked?)
                             :listen [:action-performed
                                      (fn [_]
                                        (when (= JOptionPane/YES_OPTION
                                                 (JOptionPane/showConfirmDialog
                                                  nil (str "Delete rule \"" (:name rule) "\"?") "Delete Rule"
                                                  JOptionPane/YES_NO_OPTION))
                                          (engine/change! update layer (fn [rs] (vec (remove #(= (:id %) (:id rule)) rs))))))])
              ""]
             [light "wrap"]
             [status "skip 2, span, wmin 0"]])))

(defn section
  "The Rules panel shown at the top of the Triggers window."
  []
  (let [rows     (seesaw/vertical-panel)
        lights   (atom {})
        updating (atom false)
        sets     (seesaw/combobox :model [])
        house-l  (seesaw/label)
        unsaved  (seesaw/label :text "unsaved" :foreground palette/amber)
        lock     (seesaw/checkbox :text "Lock rules")
        save-b   (seesaw/menu-item :text "Save")
        save-as  (seesaw/menu-item :text "Save As…")
        export-b (seesaw/menu-item :text "Export…")
        import-b (seesaw/menu-item :text "Import…")
        set-menu (seesaw/popup :items [save-b save-as (seesaw/separator) export-b import-b])
        set-b    (seesaw/button :text "Set ▾" :tip "Save, export or import the DJ set")
        new-h    (seesaw/button :text "+ House rule")
        new-d    (seesaw/button :text "+ DJ rule")
        ^JComponent panel (mig/mig-panel
                  :constraints ["fillx, wrap 1, insets 12 12 6 12" "[grow, fill]"]
                  :items [[(mig/mig-panel
                            :constraints ["insets 0, nogrid, fillx"]
                            :items [[(seesaw/label :text "Rules" :font "SansSerif-BOLD-15"
                                                   :tip "Rules send OSC and Avolites commands to IP:port or the targets in Network > Tempo Out.")
                                     ""]
                                    [house-l "gapleft 12"]
                                    [lock "gapleft push"]
                                    [(seesaw/button :text "Log" :tip "The last 50 things rules sent"
                                                    :listen [:action-performed (fn [_] (show-log))]) ""]])
                           ""]
                          [(mig/mig-panel
                            :constraints ["insets 0, nogrid, fillx, hidemode 3"]
                            :items [["DJ set:" ""] [sets "wmin 90"] [unsaved ""] [set-b ""]
                                    [new-h "gapleft push"] [new-d ""]])
                           ""]
                          [rows "gaptop 6"]
                          [(mig/mig-panel
                            :constraints ["insets 0, fillx"]
                            :items [[(seesaw/label :text "Code triggers" :font "SansSerif-BOLD-15") ""]
                                    [(seesaw/separator) "growx, pushx, gapleft 8"]])
                           "gaptop 12"]])
        refresh! (fn []
                   (let [{:keys [house dj set-name locked?] :as c} @engine/config
                         names (sort (keys (:sets c)))]
                     (reset! updating true)
                     (try
                       (seesaw/config! sets :model (cons "(none)" names))
                       (seesaw/selection! sets (or set-name "(none)"))
                       (finally (reset! updating false)))
                     (seesaw/text! house-l (str "House rules: " (count (filter :enabled? house)) " on"))
                     (seesaw/config! unsaved :visible? (and (some? set-name) (not= dj (get-in c [:sets set-name]))))
                     (seesaw/value! lock locked?)
                     (doseq [b [save-b save-as import-b new-h new-d]] (seesaw/config! b :enabled? (not locked?)))
                     (reset! lights {})
                     (seesaw/config! rows :items (or (seq (concat (map #(rule-row :house % locked? lights) house)
                                                                   (map #(rule-row :dj % locked? lights) dj)))
                                                     [(seesaw/label :foreground palette/muted
                                                                    :border (BorderFactory/createEmptyBorder 6 8 6 8)
                                                                    :text "No rules yet. Add a House rule (always on) or a DJ rule (saved in the DJ set).")]))
                     (.revalidate panel)))]
    (refresh!)
    (add-watch engine/config ::section (fn [_ _ old new] (when (not= old new) (seesaw/invoke-later (refresh!)))))
    (seesaw/listen sets :action-performed
                   (fn [_]
                     (when-not @updating
                       (let [n (seesaw/selection sets)]
                         (when-not (and (not= n "(none)") (not= n (:set-name @engine/config))
                                        (choose-set! panel n))
                           (refresh!))))))
    (seesaw/listen lock :action-performed (fn [_] (engine/change! assoc :locked? (seesaw/value lock))))
    (seesaw/listen save-b :action-performed
                   (fn [_] (if-let [n (:set-name @engine/config)]
                             (engine/change! (fn [c] (assoc-in c [:sets n] (:dj c))))
                             (save-as! panel))))
    (seesaw/listen save-as :action-performed (fn [_] (save-as! panel)))
    (seesaw/listen export-b :action-performed (fn [_] (export-set! panel)))
    (seesaw/listen import-b :action-performed (fn [_] (import-set! panel)))
    (seesaw/listen set-b :action-performed (fn [_] (.show ^JPopupMenu set-menu set-b 0 (.getHeight set-b))))
    (seesaw/listen new-h :action-performed (fn [_] (edit-rule! :house nil)))
    (seesaw/listen new-d :action-performed (fn [_] (edit-rule! :dj nil)))
    (seesaw/timer (fn [_]
                    (doseq [[id [light status]] @lights]
                      (let [{l :light text :text} (get @engine/status id)]
                        (seesaw/config! light :foreground (light-colors l palette/muted)
                                        :text (if (= l :firing) "◉" "●"))
                        (seesaw/config! status :text (or text " "))))
                    nil)
                  :delay 250)
    panel))
