(ns beat-link-trigger.dj-chat
  "DJ Chat: a small web server on the local network. A DJ opens the
  page on a laptop or phone (QR code, or the address plus a 4-digit
  room code) and swaps short messages with the operator. Nothing is
  installed on the DJ's device and nothing leaves the local network.
  The last 200 messages are kept in memory, and every message goes to
  the session log."
  (:require [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.session-log :as session-log]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [org.httpkit.server :as server]
            [taoensso.timbre :as timbre])
  (:import [com.google.zxing BarcodeFormat EncodeHintType]
           [com.google.zxing.qrcode QRCodeWriter]
           [java.awt.image BufferedImage]
           [java.net Inet4Address InetAddress NetworkInterface]
           [java.security SecureRandom]
           [org.deepsymmetry.beatlink VirtualCdj]))

(def default-dj-replies
  "Quick replies on the DJ's page, until edited."
  ["OK / Got it" "Toilet break, back in 5" "Technical problem" "Need water"
   "Big drop coming" "10 min left" "Come to the booth"])

(def default-operator-replies
  "Quick replies in the app's chat panel, until edited."
  ["Clip ready" "10 min left" "5 min left" "Coming to you"])

(def max-length
  "Longest message accepted, in characters."
  300)

(defonce ^{:doc "`{:messages [...] :next-id n}`. A message is `{:id :from :text :urgent? :at :delivered? :seen?}`,
  where `:from` is \"op\" (sent from the app) or \"dj\"."}
  state
  (atom {:messages [] :next-id 1}))

(defonce ^{:doc "Open WebSocket channels of DJ pages that gave the right room code."}
  clients
  (atom #{}))

(defonce ^{:doc "`{:port n :stop f}` while the server runs, else nil."}
  running
  (atom nil))

(defonce ^{:doc "The current 4-digit room code, a string."}
  room
  (atom nil))

(defn replies
  "The quick replies for `who` (:dj or :operator) from the preferences."
  [who]
  (let [p (prefs/get-preferences)]
    (if (= who :dj)
      (or (:dj-chat-dj-replies p) default-dj-replies)
      (or (:dj-chat-operator-replies p) default-operator-replies))))

;;; Sending to the DJ pages.

(defn- wire [m]
  {:t "msg" :id (:id m) :from (:from m) :text (:text m) :urgent (boolean (:urgent? m)) :at (:at m)
   :seen (boolean (:seen? m))})

(defn- send-all! [m]
  (let [s (json/generate-string m)]
    (doseq [ch @clients] (server/send! ch s))))

(defn- hello []
  {:t "hello" :messages (map wire (take-last 30 (:messages @state))) :replies (replies :dj)})

(defn add-message!
  "Adds a message from \"op\" or \"dj\", logs it and sends it to every
  DJ page. Blank text is ignored; long text is cut. Returns the message."
  [from text urgent?]
  (let [text (str/trim (str text))
        text (subs text 0 (min max-length (count text)))]
    (when-not (str/blank? text)
      (let [s (swap! state (fn [{:keys [next-id] :as s}]
                             (-> s
                                 (update :messages #(vec (take-last 200 (conj % {:id next-id :from from :text text
                                                                               :urgent? (boolean urgent?)
                                                                               :at (System/currentTimeMillis)}))))
                                 (update :next-id inc))))
            m (peek (:messages s))]
        (apply session-log/event! "CHAT" (if (= from "dj") "DJ:" "Operator:") (pr-str text) (when urgent? ["URGENT"]))
        (send-all! (wire m))
        m))))

(defn- mark!
  "Sets `k` (:delivered? or :seen?) on every message sent from the app."
  [k]
  (let [[old _] (swap-vals! state update :messages
                            (fn [ms] (mapv #(if (= "op" (:from %))
                                              (cond-> (assoc % :delivered? true) (= k :seen?) (assoc :seen? true))
                                              %)
                                           ms)))]
    (when (and (= k :seen?) (some #(and (= "op" (:from %)) (not (:seen? %))) (:messages old)))
      (session-log/event! "CHAT" "DJ saw the message"))))

(defn- on-receive [raw]
  (let [m (try (json/parse-string raw true) (catch Exception _ nil))]
    (when (map? m)
      (case (:t m)
        "got"  (mark! :delivered?)
        "seen" (mark! :seen?)
        "send" (when (string? (:text m))
                 (mark! :seen?)  ; Any reply means the DJ read it.
                 (add-message! "dj" (:text m) false))
        nil))))

;;; The web server.

(defn- local?
  "True for loopback and private network addresses. The chat never
  answers anyone outside the local network."
  [^String addr]
  (try
    (when (and addr (re-matches #"[0-9.]+|[0-9a-fA-F:]*:[0-9a-fA-F:.]*(%\S+)?" addr))  ; Numeric only: never a DNS lookup.
      (let [a (InetAddress/getByName addr)]
        (or (.isLoopbackAddress a) (.isSiteLocalAddress a) (.isLinkLocalAddress a))))
    (catch Exception _ false)))

(defn- room-from [query-string]
  (second (re-find #"(?:^|&)room=(\d+)" (or query-string ""))))

(defn- handler [{:keys [uri remote-addr query-string websocket? headers] :as req}]
  (cond
    ;; http-kit takes remote-addr from X-Forwarded-For when present, and we never sit behind a proxy.
    (or (contains? headers "x-forwarded-for") (not (local? remote-addr)))
    {:status 403 :body "Local network only."}

    (= uri "/")
    {:status  200
     :headers {"Content-Type" "text/html; charset=utf-8" "Cache-Control" "no-store"}
     :body    (slurp (io/resource "dj_chat/index.html") :encoding "UTF-8")}

    (and (= uri "/ws") websocket?)
    (let [ok? (and @room (= @room (room-from query-string)))]
      (server/as-channel
       req
       {:on-open    (fn [ch]
                      (if (and ok? (< (count @clients) 20))
                        (do (swap! clients conj ch)
                            (server/send! ch (json/generate-string (hello)))
                            (session-log/event! "CHAT" "DJ page connected from" remote-addr))
                        (do (server/send! ch (json/generate-string {:t "badroom"}))
                            (server/close ch))))
        :on-receive (fn [ch raw] (when (contains? @clients ch)
                                   (try (on-receive raw)
                                        (catch Throwable t (timbre/error t "DJ Chat message problem")))))
        :on-close   (fn [ch _]
                      (when (contains? @clients ch)
                        (swap! clients disj ch)
                        (session-log/event! "CHAT" "DJ page disconnected from" remote-addr)))}))

    :else
    {:status 404 :body "Not found."}))

(def ^:private ^SecureRandom random (SecureRandom.))

(defn new-room!
  "Picks a new room code, saves it, and disconnects every DJ page (they
  need the new code). Returns the code."
  []
  (let [code (format "%04d" (.nextInt random 10000))]
    (reset! room code)
    (prefs/update-preferences assoc :dj-chat-room code)
    (doseq [ch @clients] (server/close ch))
    code))

(defn port
  "The port the chat server listens on, or nil when it is off."
  []
  (:port @running))

(defn start!
  "Starts the chat server, if it is not running. Tries ports 8899 to
  8919. Returns the port, or nil when none was free."
  []
  (locking running
    (when-not @running
      (reset! room (or (:dj-chat-room (prefs/get-preferences)) (new-room!)))
      (loop [p 8899]
        (try
          (reset! running {:port p :stop (server/run-server handler {:port p :ip "0.0.0.0"})})
          (timbre/info "DJ Chat server listening on port" p)
          (catch java.net.BindException _))
        (when (and (not @running) (< p 8919))
          (recur (inc p))))
      (when-not @running (timbre/error "DJ Chat could not find a free port.")))
    (port)))

(defn stop!
  "Disconnects every DJ page and stops the server."
  []
  (locking running
    (when-let [{:keys [stop]} @running]
      (doseq [ch @clients] (server/close ch))
      (reset! clients #{})
      (stop :timeout 500)
      (reset! running nil))))

(defn set-replies!
  "Saves quick replies for `who` (:dj or :operator). New DJ replies go
  to the open DJ pages right away."
  [who lines]
  (prefs/update-preferences assoc (if (= who :dj) :dj-chat-dj-replies :dj-chat-operator-replies) (vec lines))
  (when (= who :dj) (send-all! {:t "replies" :replies (vec lines)})))

;;; Joining.

(defn addresses
  "This computer's IPv4 addresses, the one on the DJ Link network first."
  []
  (try
    (let [vcdj    (VirtualCdj/getInstance)
          dj-link (when (.isRunning vcdj) (some-> (.getLocalAddress vcdj) .getHostAddress))
          all     (for [^NetworkInterface ni (some-> (NetworkInterface/getNetworkInterfaces) enumeration-seq)
                        :when (and (.isUp ni) (not (.isLoopback ni)))
                        ^InetAddress a (enumeration-seq (.getInetAddresses ni))
                        :when (instance? Inet4Address a)]
                    (.getHostAddress a))]
      (vec (distinct (remove nil? (cons dj-link all)))))
    (catch Exception e
      (timbre/warn e "Could not list network addresses for DJ Chat.")
      [])))

(defn join-url
  "The address a DJ opens to join, with the room code so a QR scan
  joins directly."
  [address]
  (str "http://" address ":" (port) "/?room=" @room))

(defn qr-image
  "A black on white QR code for `text`, each module `scale` pixels."
  ^BufferedImage [^String text scale]
  (let [m    (.encode (QRCodeWriter.) text BarcodeFormat/QR_CODE 0 0 {EncodeHintType/MARGIN (int 2)})
        w    (.getWidth m)
        h    (.getHeight m)
        img  (BufferedImage. (* w scale) (* h scale) BufferedImage/TYPE_INT_RGB)
        g    (.createGraphics img)]
    (.setColor g java.awt.Color/WHITE)
    (.fillRect g 0 0 (* w scale) (* h scale))
    (.setColor g java.awt.Color/BLACK)
    (doseq [x (range w) y (range h) :when (.get m x y)]
      (.fillRect g (* x scale) (* y scale) scale scale))
    (.dispose g)
    img))
