(ns beat-link-trigger.tempo-out-window
  "The Tempo Out window: pick the source player, add the show software
  that should follow the BPM, and see what is being sent. Settings are
  saved in the preferences and restored at startup."
  (:require [beat-link-trigger.osc-out :as osc-out]
            [beat-link-trigger.palette :as palette]
            [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.tempo-out :as tempo-out]
            [beat-link-trigger.ui-scale :as ui-scale]
            [beat-link-trigger.util :as util]
            [clojure.string :as str]
            [beat-link-trigger.tabs :as tabs]
            [seesaw.core :as seesaw]
            [seesaw.mig :as mig]
            [taoensso.timbre :as timbre])
  (:import [javax.swing DefaultListModel JFrame JList Timer]))

(defonce ^{:private true :doc "The window, once created."} window (atom nil))

(defn restore-from-preferences
  "Called at startup: restores saved Tempo Out settings and starts
  sending if they were enabled."
  []
  (tempo-out/start! (:tempo-out (prefs/get-preferences))))

(defonce ^{:private true :doc "Saves settings shortly after the last edit, not on every keystroke."}
  save-timer
  (delay (seesaw/timer (fn [_]
                         (try (prefs/update-preferences assoc :tempo-out @tempo-out/config)
                              (catch Throwable t (timbre/error t "Problem saving Tempo Out settings"))))
                       :delay 500 :repeats? false :start? false)))

(defn- change-config!
  "Applies `f` to the settings, then saves them soon."
  [f & args]
  (tempo-out/configure! (apply f @tempo-out/config args))
  (.restart ^Timer @save-timer))

(defn- target-by-id [id]
  (first (filter #(= id (:id %)) (:targets @tempo-out/config))))

(defn- update-target!
  "Changes one field of the target with `id`."
  [id k v]
  (change-config! update :targets (fn [ts] (mapv #(if (= id (:id %)) (assoc % k v) %) ts))))

(def ^:private source-choices
  [[:master "Master player"] [1 "Player 1"] [2 "Player 2"] [3 "Player 3"] [4 "Player 4"]])

(def ^:private hints
  {:resolume (str "In Resolume: Preferences > OSC, turn on OSC Input (port 7000 by default). "
                  "Resync sends Resolume's Resync on the downbeat of every Nth bar of the track, "
                  "so its bar lines up with the DJ's. Leave it off to send BPM only.")
   :ma3      (str "In grandMA3: Menu > In & Out > OSC, add a line with Receive and Receive Command on. "
                  "Use its port (8000 by default) and prefix (address /gma3/cmd for prefix gma3, /cmd for none). "
                  "Speed masters run 0 to 225 BPM. The BPM is sent on change and every 5 seconds.")
   :titan    (str "Titan has no OSC tempo input, so this uses its Web API: the console's IP, port 4430. "
                  "1612 is BPM Master 1 (1616, 1620, 1624 are Masters 2 to 4). {bpm} is replaced by the tempo. "
                  "These IDs can change between Titan versions: if Test does nothing, check the ID on your console. "
                  "The BPM is sent on change and every 5 seconds. Press Test and watch the BPM master.")
   :osc      "Sends prefix/bpm as a float. In TouchDesigner, read it with an OSC In CHOP on the same port."})

(defn- escape-html [^String s]
  (-> s (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")))

(defn- age-text [ms]
  (let [s (quot (- (System/currentTimeMillis) ms) 1000)]
    (if (< s 1) "just now" (str s " s ago"))))

(defn- target-line
  "One line describing a target for the list."
  [{:keys [id name kind enabled? host-port]}]
  (let [{:keys [at ok? what]} (get-in @tempo-out/status [:sent id])]
    (str "<html><b>" (escape-html (str name)) "</b>  <font color='#7C86A3'>"
         (tempo-out/kind-label kind) ", " (escape-html (str host-port)) "</font><br>"
         (cond
           (not enabled?)                        "<font color='#7C86A3'>Off</font>"
           (nil? (osc-out/parse-target host-port)) "<font color='#FF3050'>Host:port is not valid</font>"
           (nil? at)                             "<font color='#FF9B23'>Nothing sent yet</font>"
           ok?                                   (str "<font color='#3CCB6E'>Sent " what ", " (age-text at) "</font>")
           :else                                 (str "<font color='#FF3050'>Failed to send " what ", " (age-text at)
                                                      ". See the log.</font>"))
         "</html>")))

(defn- source-text
  "What the window shows about the source and the BPM being sent."
  []
  (let [{:keys [enabled?]}              @tempo-out/config
        {:keys [bpm player beat live?]} @tempo-out/status]
    (cond
      (not enabled?)       ["Not sending." palette/muted]
      (nil? bpm)           ["Waiting for a player with a track loaded." palette/amber]
      (not live?)          [(format "Holding %.1f BPM, players offline." (double bpm)) palette/amber]
      (tempo-out/no-master?) [(format "Holding %.1f BPM, no master." (double bpm)) palette/amber]
      :else                [(str (format "%.1f BPM" (double bpm)) "   Player " player
                                 (when beat (str "   beat " beat)))
                            palette/green])))

(defn- create-window
  []
  (let [cfg        @tempo-out/config
        enabled    (seesaw/checkbox :text "Send tempo" :selected? (:enabled? cfg))
        source     (seesaw/combobox :model (map second source-choices))
        bpm-label  (seesaw/label :text " " :font "Monospaced-BOLD-18")
        model      (DefaultListModel.)
        targets    (seesaw/listbox :model model)
        add-kind   (seesaw/combobox :model (map :label tempo-out/kinds))
        add-btn    (seesaw/button :text "Add…")
        empty-l    (ui-scale/wrapping-text "No targets yet. Pick the software, press Add… and type its name and IP:port."
                                           :foreground palette/muted)
        remove-btn (seesaw/button :text "Remove")
        ;; Editor for the selected target.
        name-f     (seesaw/text :columns 16)
        on-f       (seesaw/checkbox :text "Send to this target")
        host-f     (seesaw/text :columns 16)
        addr-label (seesaw/label :text "Address:")
        addr-f     (seesaw/text :columns 16)
        master-l   (seesaw/label :text "Speed master:")
        master-f   (seesaw/text :columns 6)
        resync-f   (seesaw/checkbox :text "Resync every")
        bars-f     (seesaw/spinner :model (seesaw/spinner-model 4 :from 1 :to 64 :by 1))
        bars-l     (seesaw/label :text "bars")
        beat-f     (seesaw/checkbox :text "Beat 1-4 (prefix/beat)")
        down-f     (seesaw/checkbox :text "Downbeat (prefix/downbeat)")
        play-f     (seesaw/checkbox :text "Playing 1/0 (prefix/playing)")
        problem    (seesaw/label :text " " :foreground palette/red)
        hint       (ui-scale/wrapping-text " " :foreground palette/muted)
        test-btn   (seesaw/button :text "Test (send 120.0)")
        editor     (mig/mig-panel
                    :constraints ["hidemode 3, fillx, insets 0" "[right]8[grow]"]
                    ;; Hidden rows vanish completely (hidemode 3), so each lone control
                    ;; skips the label column itself instead of using a blank label.
                    :items [["Name:" "align right"] [name-f "growx, wmin 80, wrap"]
                            [on-f "skip 1, wrap"]
                            ["Host:port:" "align right"] [host-f "growx, wmin 80, wrap"]
                            [addr-label "align right"] [addr-f "growx, wmin 80, wrap"]
                            [master-l "align right"] [master-f "wrap"]
                            [resync-f "skip 1, split 3"] [bars-f "w 60!"] [bars-l "wrap"]
                            [beat-f "skip 1, wrap"]
                            [down-f "skip 1, wrap"]
                            [play-f "skip 1, wrap"]
                            [test-btn "skip 1, gaptop 6, wrap"]
                            [problem "span, growx, wmin 0, wrap"]
                            [hint "span, growx, wmin 0, gaptop 6"]])
        loading?   (atom false)  ; True while filling the editor, so that isn't saved as an edit.
        selected   (fn [] (when-let [id (seesaw/selection targets)] (target-by-id id)))
        reload-list (fn [select-id]
                      (.clear model)
                      (doseq [t (:targets @tempo-out/config)] (.addElement model (:id t)))
                      (seesaw/config! empty-l :visible? (.isEmpty model))
                      (when select-id (seesaw/selection! targets select-id)))
        show-target (fn []
                      (reset! loading? true)
                      (try
                        (let [t (selected)]
                          (seesaw/config! editor :visible? (some? t))
                          (when t
                            (seesaw/text! name-f (:name t))
                            (seesaw/value! on-f (:enabled? t))
                            (seesaw/text! host-f (:host-port t))
                            (seesaw/text! addr-f (:address t))
                            (seesaw/text! master-f (:master t))
                            (seesaw/value! resync-f (boolean (:resync-on? t)))
                            (seesaw/value! bars-f (tempo-out/resync-bars t))
                            (seesaw/value! beat-f (:beat? t))
                            (seesaw/value! down-f (:downbeat? t))
                            (seesaw/value! play-f (:playing? t))
                            (let [kind (:kind t)]
                              (seesaw/text! addr-label (case kind :ma3 "Command address:" :titan "Web API path:"
                                                             "Address prefix:"))
                              (doseq [w [addr-label addr-f]] (seesaw/config! w :visible? (not= kind :resolume)))
                              (doseq [w [master-l master-f]] (seesaw/config! w :visible? (= kind :ma3)))
                              (doseq [w [resync-f bars-f bars-l]] (seesaw/config! w :visible? (= kind :resolume)))
                              (doseq [w [beat-f down-f play-f]] (seesaw/config! w :visible? (= kind :osc)))
                              (seesaw/text! hint (hints kind)))))
                        (finally (reset! loading? false))))
        check      (fn []
                     (seesaw/text! problem
                                   (if-let [t (selected)]
                                     (cond
                                       (str/blank? (:name t)) "Give this target a name."
                                       (nil? (osc-out/parse-target (:host-port t)))
                                       "Host:port must look like 192.168.1.40:7000."
                                       (and (= :titan (:kind t)) (not (tempo-out/valid-titan-path? (:address t))))
                                       "The path must start with / and contain {bpm}."
                                       (and (#{:ma3 :osc} (:kind t)) (not (str/blank? (:address t)))
                                            (not (osc-out/valid-address? (str/trim (:address t)))))
                                       "The address must start with / and have no spaces."
                                       (and (= :ma3 (:kind t)) (not (tempo-out/valid-ma3-master? (:master t))))
                                       "Speed master must be a number like 3.1."
                                       :else " ")
                                     " ")))
        edit       (fn [k v]
                     (when-not @loading?
                       (when-let [t (selected)]
                         (update-target! (:id t) k v)
                         (check)
                         (.repaint ^JList targets))))
        ^JFrame root (seesaw/frame :title "Tempo Out" :on-close :hide
                                   :content (mig/mig-panel
                                             :constraints ["insets 12, fill, hidemode 3"
                                                           "[grow 40, fill, 220::]16[grow 60, fill, 260::]"
                                                           "[][]8[][grow, fill]"]
                                             :items [[(mig/mig-panel :constraints ["insets 0"]
                                                                     :items [[enabled ""] ["Source:" "gapleft 24"] [source ""]])
                                                      "span, wrap"]
                                                     [bpm-label "span, wrap"]
                                                     [(mig/mig-panel :constraints ["insets 0"]
                                                                     :items [[(seesaw/label :text "Targets" :font "SansSerif-BOLD-14") ""]
                                                                             [add-kind "gapleft 12"] [add-btn ""]
                                                                             [remove-btn "gapleft 12"]])
                                                      "span, wrap"]
                                                     [(seesaw/scrollable targets :hscroll :never) "hmin 120"]
                                                     [(seesaw/border-panel :north empty-l
                                                                           :center (ui-scale/reflow-scroll editor))
                                                      ""]]))
        timer      (seesaw/timer (fn [_]
                                   (let [[text color] (source-text)]
                                     (seesaw/config! bpm-label :text text :foreground color))
                                   (.repaint ^JList targets)
                                   nil)
                                 :delay 250)]
    (util/set-window-icon! root)
    (seesaw/config! targets :renderer (fn [renderer {:keys [value]}]
                                        (seesaw/config! renderer :text (if-let [t (target-by-id value)]
                                                                         (target-line t)
                                                                         ""))))
    (seesaw/selection! source (some (fn [[k label]] (when (= k (:source cfg)) label)) source-choices))
    (seesaw/listen enabled :item-state-changed (fn [_] (change-config! assoc :enabled? (seesaw/value enabled))))
    (seesaw/listen source :action-performed
                   (fn [_] (let [label (seesaw/selection source)]
                             (change-config! assoc :source (some (fn [[k l]] (when (= l label) k)) source-choices)))))
    (seesaw/listen targets :selection (fn [_] (show-target) (check)))
    (seesaw/listen add-btn :action-performed
                   (fn [_]
                     (let [{:keys [kind label port]} (nth tempo-out/kinds (.getSelectedIndex ^javax.swing.JComboBox add-kind))
                           n  (seesaw/text :text label :columns 18)
                           hp (seesaw/text :text (str "192.168.1.50:" port) :columns 18)
                           ok (= :success (seesaw/show! (seesaw/pack! (seesaw/dialog
                                                                       :parent root :title (str "Add " label)
                                                                       :option-type :ok-cancel
                                                                       :content (mig/mig-panel :items [["Name:" "align right"] [n "wrap"]
                                                                                                       ["IP:port:" "align right"] [hp ""]])))))
                           host-port (str/trim (seesaw/text hp))]
                       (when ok
                         (if (osc-out/parse-target host-port)
                           (let [t (assoc (tempo-out/new-target kind (str/trim (seesaw/text n))) :host-port host-port)]
                             (change-config! update :targets conj t)
                             (reload-list (:id t)))
                           (seesaw/alert root (str "\"" host-port "\" is not an IP:port like 192.168.1.50:7000.")))))))
    (seesaw/listen remove-btn :action-performed
                   (fn [_]
                     (when-let [t (selected)]
                       (when (= :success (seesaw/show! (seesaw/dialog :content (str "Remove " (:name t) "?")
                                                                      :option-type :ok-cancel :parent root)))
                         (change-config! update :targets (fn [ts] (vec (remove #(= (:id t) (:id %)) ts))))
                         (reload-list nil)
                         (show-target)))))
    (doseq [[field k] [[name-f :name] [host-f :host-port] [addr-f :address] [master-f :master]]]
      (seesaw/listen field :document (fn [_] (edit k (seesaw/text field)))))
    (doseq [[box k] [[on-f :enabled?] [resync-f :resync-on?] [beat-f :beat?] [down-f :downbeat?] [play-f :playing?]]]
      (seesaw/listen box :item-state-changed (fn [_] (edit k (seesaw/value box)))))
    (seesaw/listen bars-f :state-changed (fn [_] (edit :resync-bars (int (seesaw/value bars-f)))))
    (seesaw/listen test-btn :action-performed (fn [_] (when-let [t (selected)] (tempo-out/test-target! t))))
    (reload-list (:id (first (:targets cfg))))
    (show-target)
    (check)
    ;; The tab is built before saved settings are restored at startup, so follow the settings when
    ;; they change from outside: otherwise saved targets only appeared after adding a new one.
    (add-watch tempo-out/config ::window
               (fn [_ _ old new]
                 (when (or (not= (map :id (:targets old)) (map :id (:targets new)))
                           (not= (:enabled? old) (:enabled? new))
                           (not= (:source old) (:source new)))
                   (seesaw/invoke-later
                    (let [cfg @tempo-out/config]
                      (when (not= (boolean (seesaw/value enabled)) (boolean (:enabled? cfg)))
                        (seesaw/value! enabled (boolean (:enabled? cfg))))
                      (let [label (some (fn [[k l]] (when (= k (:source cfg)) l)) source-choices)]
                        (when (and label (not= label (seesaw/selection source)))
                          (seesaw/selection! source label)))
                      (when (not= (map :id (:targets cfg)) (enumeration-seq (.elements model)))
                        (reload-list (or (some-> (seesaw/selection targets) target-by-id :id)
                                         (:id (first (:targets cfg)))))
                        (show-target)
                        (check)))))))
    (seesaw/listen root :window-closed (fn [_] (.stop ^Timer timer)))
    (ui-scale/fit-window! root :tempo-out {:min-w 560 :min-h 380 :default-w 880 :default-h 520})
    root))

(defn create-tab!
  "Builds the Tempo Out tab, once. Call on the Swing thread."
  []
  (or @window (reset! window (tabs/adopt! "Tempo Out" (create-window)))))

(defn show-window
  "Shows the Tempo Out tab, creating it the first time."
  []
  (seesaw/invoke-later
   (try
     (create-tab!)
     (tabs/select! "Tempo Out")
     (catch Throwable t
       (timbre/error t "Problem opening Tempo Out window")))))
