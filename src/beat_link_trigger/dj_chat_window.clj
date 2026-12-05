(ns beat-link-trigger.dj-chat-window
  "The floating DJ Chat panel: turn the chat on, show the QR code and
  room code, read and send messages, see Delivered and Seen, and edit
  quick replies. A Chat button at the right of the tab bar opens it and
  turns amber when a DJ writes while it is hidden."
  (:require [beat-link-trigger.dj-chat :as dj-chat]
            [beat-link-trigger.palette :as palette]
            [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.tabs :as tabs]
            [beat-link-trigger.ui-scale :as ui-scale]
            [clojure.string :as str]
            [seesaw.core :as seesaw]
            [seesaw.mig :as mig]
            [taoensso.timbre :as timbre])
  (:import [java.text SimpleDateFormat]
           [java.util Date]
           [javax.swing ImageIcon JEditorPane JFrame JPanel]))

(defonce ^{:private true :doc "The panel, once created."} window (atom nil))

(declare show-window)

(defonce ^{:private true :doc "The Chat button on the tab bar."}
  chat-button
  (delay (doto ^javax.swing.JComponent
          (seesaw/button :text "Chat" :font "SansSerif-PLAIN-12" :tip "DJ Chat"
                         :listen [:action-performed (fn [_] (show-window))])
           (.putClientProperty "FlatLaf.style" "arc: 6; background: #1c2026; foreground: #c9d0da; borderColor: #333a44"))))

(defn- unread! [on?]
  (seesaw/config! @chat-button :text (if on? "Chat ● new" "Chat")
                  :foreground (if on? palette/amber (java.awt.Color. 0xc9d0da))))

(defn- esc [s] (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")))

(defn- hex [^java.awt.Color c] (format "#%06x" (bit-and (.getRGB c) 0xffffff)))

(defn- messages-html [messages]
  (let [fmt (SimpleDateFormat. "HH:mm")]
    (str "<html><body style='font-family: SansSerif; font-size: 14pt; color: #e6eaf2'>"
         (if (empty? messages)
           (str "<p style='color: " (hex palette/muted) "'>No messages yet.</p>")
           (str/join
            (for [{:keys [from text at urgent? delivered? seen?]} messages
                  :let [op? (= "op" from)]]
              (str "<p style='margin-top: 6px'><font color='" (hex palette/muted) "'>" (.format fmt (Date. (long at)))
                   "</font> <b><font color='" (hex (if op? palette/light-blue palette/amber)) "'>"
                   (if op? "You" "DJ") ":</font></b> "
                   (when urgent? (str "<font color='" (hex palette/red) "'>URGENT</font> "))
                   (esc text)
                   (when op?
                     (str " <font color='" (hex (if seen? palette/green palette/muted)) "'>"
                          (cond seen? "✓✓ Seen" delivered? "✓ Delivered" :else "…") "</font>"))
                   "</p>"))))
         "</body></html>")))

(defn- status-text
  "Delivery of the newest message sent from the app, with the warning
  after 30 seconds unseen. Returns `[text color]`."
  []
  (let [m   (last (filter #(= "op" (:from %)) (:messages @dj-chat/state)))
        age (when m (quot (- (System/currentTimeMillis) (:at m)) 1000))]
    (cond
      (nil? (dj-chat/port))  ["Chat is off." palette/muted]
      (nil? m)               ["" palette/muted]
      (:seen? m)             ["Seen ✓✓" palette/green]
      (and (:delivered? m) (>= age 30)) [(str "Delivered, not seen for " age " s") palette/amber]
      (:delivered? m)        ["Delivered ✓" palette/muted]
      (empty? @dj-chat/clients) ["Waiting: no DJ page is open" palette/amber]
      (>= age 30)            [(str "Not delivered for " age " s") palette/amber]
      :else                  ["Sending…" palette/muted])))

(defn- edit-replies
  "Lets the user edit both quick reply lists, one per line."
  [parent rebuild!]
  (let [dj (seesaw/text :multi-line? true :rows 8 :columns 28 :text (str/join "\n" (dj-chat/replies :dj)))
        op (seesaw/text :multi-line? true :rows 8 :columns 28 :text (str/join "\n" (dj-chat/replies :operator)))
        lines (fn [w] (vec (take 12 (remove str/blank? (map str/trim (str/split-lines (seesaw/text w)))))))]
    (-> (seesaw/dialog :parent parent :title "Quick Replies" :option-type :ok-cancel
                       :content (mig/mig-panel :items [["One reply per line, up to 12." "span, wrap"]
                                                       ["DJ's page:"] ["Yours:" "wrap"]
                                                       [(seesaw/scrollable dj)] [(seesaw/scrollable op)]])
                       :success-fn (fn [_]
                                     (dj-chat/set-replies! :dj (lines dj))
                                     (dj-chat/set-replies! :operator (lines op))
                                     (rebuild!)))
        seesaw/pack! seesaw/show!)))

(defn- create-window []
  (let [root      (seesaw/frame :title "DJ Chat" :on-close :hide)
        on        (seesaw/checkbox :text "Chat on" :selected? (some? (dj-chat/port)))
        djs       (seesaw/label :foreground palette/muted)
        join-btn  (seesaw/toggle :text "Join info" :selected? true)
        qr        (seesaw/label)
        code      (seesaw/label :font "Monospaced-BOLD-28")
        url       (seesaw/text :editable? false :columns 16)
        new-code  (seesaw/button :text "New code")
        listed    (atom (dj-chat/addresses))
        address   (seesaw/combobox :model @listed)
        join      (mig/mig-panel :constraints ["insets 0, gap 6" "[][grow]"]
                                 :items [[qr "spany 5, top"]
                                         ["Scan with a phone camera, or open this on a laptop:" "wrap"]
                                         [url "growx, wmin 0, wrap"]
                                         [address "growx, wmin 0, wrap"]
                                         [code "split 2"] [new-code "wrap"]
                                         [(seesaw/label :foreground palette/muted
                                                        :text "Same network only. The DJ keeps the page open.")
                                          "wrap"]])
        pane      (doto (JEditorPane. "text/html" "")
                    (.setEditable false)
                    (.setBackground palette/black))
        status    (seesaw/label :font "SansSerif-BOLD-13")
        replies   (seesaw/grid-panel :columns 2 :hgap 6 :vgap 6)
        urgent    (seesaw/checkbox :text "Urgent" :foreground palette/red
                                   :tip "Stronger highlight on the DJ's page, and one short vibration on Android.")
        field     (seesaw/text :columns 20)
        send-btn  (seesaw/button :text "Send")
        edit-btn  (seesaw/button :text "Edit quick replies…")
        send!     (fn [text]
                    (when-let [m (and (dj-chat/port) (dj-chat/add-message! "op" text (seesaw/value urgent)))]
                      (seesaw/value! urgent false)  ; Urgent is for one message only.
                      m))
        rebuild!  (fn rebuild! []
                    (.removeAll ^JPanel replies)
                    (doseq [r (dj-chat/replies :operator)]
                      (.add ^JPanel replies (seesaw/button :text r :listen [:action-performed (fn [_] (send! r))])))
                    (.revalidate ^JPanel replies)
                    (.repaint ^JPanel replies))
        show-join (fn []
                    (let [port (dj-chat/port)
                          addr (seesaw/selection address)]
                      (seesaw/config! join :visible? (boolean (and port (seesaw/value join-btn))))
                      (when (and port addr)
                        (let [u (dj-chat/join-url addr)]
                          (seesaw/text! url u)
                          (seesaw/config! qr :icon (ImageIcon. (dj-chat/qr-image u 4)))
                          (seesaw/text! code (str "Room " @dj-chat/room))))))
        refresh-addresses (fn []
                            (let [now (dj-chat/addresses)
                                  sel (seesaw/selection address)]
                              (when (not= now @listed)  ; The network changed, say the laptop moved to the booth Wi-Fi.
                                (reset! listed now)
                                (seesaw/config! address :model now)
                                (when (some #{sel} now) (seesaw/selection! address sel)))
                              (show-join)))
        render!   (fn []
                    (.setText pane (messages-html (:messages @dj-chat/state)))
                    (.setCaretPosition pane (.getLength (.getDocument pane))))
        timer     (seesaw/timer (fn [_]
                                  (let [[t c] (status-text)
                                        n     (count @dj-chat/clients)]
                                    (seesaw/config! status :text t :foreground c)
                                    (seesaw/text! djs (cond (nil? (dj-chat/port)) ""
                                                            (= 1 n) "1 DJ page open"
                                                            :else (str n " DJ pages open")))))
                                :delay 1000 :start? false)]
    (seesaw/config! root :content
                    (mig/mig-panel :constraints ["fill, insets 10, gap 6" "[grow]" "[][][grow][][][]"]
                                   :items [[on "split 3"] [djs "growx, wmin 0"] [join-btn "wrap"]
                                           [join "growx, hidemode 3, wrap"]
                                           [(seesaw/scrollable pane) "grow, wrap"]
                                           [status "split 2, growx, wmin 0"] [edit-btn "wrap"]
                                           [replies "growx, wrap"]
                                           [urgent "split 3"] [field "growx, wmin 0"] [send-btn]]))
    (.setAlwaysOnTop root true)
    (seesaw/listen on :action-performed
                   (fn [_]
                     (let [want? (seesaw/value on)]
                       (if want? (dj-chat/start!) (dj-chat/stop!))
                       (prefs/update-preferences assoc :dj-chat-on? want?)
                       (when (and want? (nil? (dj-chat/port)))
                         (seesaw/value! on false)
                         (seesaw/alert root "Could not start DJ Chat: ports 8899 to 8919 are all in use." :type :error))
                       (refresh-addresses))))
    (seesaw/listen join-btn :item-state-changed (fn [_] (show-join)))
    (seesaw/listen address :action-performed (fn [_] (show-join)))
    (seesaw/listen new-code :action-performed (fn [_]
                                                (when (seesaw/confirm root "Make a new room code? Open DJ pages are disconnected and need the new code."
                                                                      :type :question :option-type :ok-cancel)
                                                  (dj-chat/new-room!)
                                                  (show-join))))
    (seesaw/listen field :action-performed (fn [_] (when (send! (seesaw/text field)) (seesaw/text! field ""))))
    (seesaw/listen edit-btn :action-performed (fn [_] (edit-replies root rebuild!)))
    (seesaw/listen send-btn :action-performed (fn [_] (when (send! (seesaw/text field)) (seesaw/text! field ""))))
    (seesaw/listen root :window-activated (fn [_] (unread! false) (refresh-addresses)))
    (add-watch dj-chat/state ::window (fn [_ _ old new]
                                        (when (not= (:messages old) (:messages new))
                                          (seesaw/invoke-later (render!)))))
    (rebuild!)
    (render!)
    (show-join)
    (.start ^javax.swing.Timer timer)
    (ui-scale/fit-window! root :dj-chat {:min-w 420 :min-h 460 :default-w 520 :default-h 720})
    root))

(defn show-window
  "Shows the DJ Chat panel, creating it the first time."
  []
  (seesaw/invoke-later
   (try
     (let [^JFrame w (or @window (reset! window (create-window)))]
       (seesaw/show! w)
       (.toFront w)
       (unread! false))
     (catch Throwable t
       (timbre/error t "Problem opening DJ Chat")))))

(defn- incoming!
  "A DJ wrote: show the panel without taking the keyboard, and mark the
  Chat button until the panel is looked at."
  []
  (try
    (let [^JFrame w (or @window (reset! window (create-window)))]
      (when-not (.isActive w)
        (unread! true)
        (when-not (.isVisible w)
          (.setAutoRequestFocus w false)
          (.setVisible w true)
          (.setAutoRequestFocus w true))))
    (catch Throwable t
      (timbre/error t "Problem showing a DJ Chat message"))))

(defn restore-from-preferences
  "Called at startup: adds the Chat button to the tab bar, and turns the
  chat back on (without opening the panel) if it was on."
  []
  (seesaw/invoke-later
   (try
     (.add ^JPanel @tabs/tools ^java.awt.Component @chat-button (int 0))
     (.revalidate ^JPanel @tabs/tools)
     (add-watch dj-chat/state ::incoming (fn [_ _ old new]
                                           (let [m (peek (:messages new))]
                                             (when (and (= "dj" (:from m)) (not= m (peek (:messages old))))
                                               (seesaw/invoke-later (incoming!))))))
     (catch Throwable t (timbre/error t "Problem adding the Chat button"))))
  (when (:dj-chat-on? (prefs/get-preferences))
    (when-not (dj-chat/start!)
      (timbre/error "DJ Chat was on, but could not start."))))
