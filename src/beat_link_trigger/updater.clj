(ns beat-link-trigger.updater
  "Manual \"Check for Updates\" support. Nothing here runs unless the
  user picks the menu item, so the app stays fully offline otherwise.
  When asked, it looks at the mac-test-build prerelease on GitHub,
  compares the build commit there with the one baked into this app,
  and if they differ, downloads the Apple Silicon installer and opens
  it. New builds only appear there after the Mac build workflow runs,
  so changes that have not been built yet are not offered."
  (:require [beat-link-trigger.util :as util]
            [cheshire.core :as json]
            [clojure.string :as str]
            [seesaw.core :as seesaw]
            [taoensso.timbre :as timbre])
  (:import [java.awt Desktop Dimension KeyboardFocusManager Window]
           [java.io File FileOutputStream InputStream]
           [java.net URI SocketException UnknownHostException]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpResponse$BodyHandlers
            HttpTimeoutException]
           [java.nio.channels UnresolvedAddressException]
           [java.nio.file Files StandardCopyOption]
           [java.security MessageDigest]
           [java.time Duration]
           [javax.net.ssl SSLException]
           [javax.swing JDialog JOptionPane JProgressBar]))

(def ^:private release-url
  "Where the newest test build is published."
  "https://api.github.com/repos/AtoZ-Coder/beat-link-trigger-ultimate/releases/tags/mac-test-build")

(def ^:private asset-pattern
  "Matches the Apple Silicon installer name and captures its commit."
  #"^Beat-Link-Trigger-Ultimate-([0-9a-f]+)-Apple-Silicon\.pkg$")

(def ^:private dialog-title "Check for Updates")

(defonce ^:private checking
  (atom false))

(defn- day
  "Turns an ISO timestamp into just its date, for messages."
  [timestamp]
  (when (string? timestamp)
    (first (str/split timestamp #"T"))))

(defn- same-commit?
  "Compares two abbreviated commits, allowing for different lengths."
  [a b]
  (and (string? a) (string? b) (seq a) (seq b)
       (or (str/starts-with? a b) (str/starts-with? b a))))

(defn- apple-silicon-mac?
  []
  (and (re-find #"(?i)mac" (System/getProperty "os.name" ""))
       (#{"aarch64" "arm64"} (System/getProperty "os.arch" ""))))

(defn- client
  ^HttpClient []
  (-> (HttpClient/newBuilder)
      (.connectTimeout (Duration/ofSeconds 5))
      (.followRedirects HttpClient$Redirect/NORMAL)
      (.build)))

(defn- request
  ^HttpRequest [^String url accept timeout-seconds]
  (-> (HttpRequest/newBuilder (URI. url))
      (.timeout (Duration/ofSeconds timeout-seconds))
      (.header "Accept" accept)
      (.header "User-Agent" "beat-link-trigger-ultimate-updater")
      (.GET)
      (.build)))

(defn- offline-error?
  "Checks whether an exception means we could not reach the internet.
  On a show network with no internet these are what Java reports:
  no DNS, no route, refused or timed-out connections, or a captive
  network breaking the secure connection."
  [e]
  (some (fn [cause]
          (some #(instance? % cause)
                [UnknownHostException SocketException UnresolvedAddressException
                 HttpTimeoutException SSLException]))
        (take-while some? (iterate #(.getCause ^Throwable %) e))))

(defn- message
  "Shows a short message on the Swing thread."
  [parent text type]
  (seesaw/invoke-later
   (seesaw/alert parent text :title dialog-title :type type)))

(defn- latest-build
  "Asks GitHub for the newest Apple Silicon installer. Returns a map
  with `:commit`, `:name`, `:url`, `:size` and `:built`, or a keyword
  describing why there is none."
  []
  (let [response (.send (client) (request release-url "application/vnd.github+json" 10)
                        (HttpResponse$BodyHandlers/ofString))
        status   (.statusCode response)]
    (cond
      (= 404 status)
      :not-found

      (#{403 429} status)
      (do (timbre/warn "Update check refused by GitHub, status" status)
          :rate-limited)

      (not= 200 status)
      (do (timbre/warn "Update check got HTTP status" status)
          :unavailable)

      :else
      (let [assets (:assets (json/parse-string (.body response) true))]
        (or (some (fn [{:keys [name browser_download_url size updated_at digest]}]
                    (when-let [[_ commit] (re-matches asset-pattern (str name))]
                      {:commit commit :name name :url browser_download_url
                       :size size :built updated_at
                       :sha256 (second (re-matches #"(?i)sha256:([0-9a-f]{64})" (str digest)))}))
                  assets)
            :not-found)))))

(defn- megabytes
  [bytes]
  (format "%.1f MB" (/ (double bytes) 1048576.0)))

(defn- progress-text
  [done total]
  (if (and total (pos? total))
    (str (megabytes done) " of " (megabytes total) "  (" (int (* 100 (/ (double done) total))) "%)")
    (megabytes done)))

(defn- progress-window
  "Creates the download window: a status line, a bar showing how much
  has arrived, and a button that cancels the download, then closes the
  window once it is done. It is owned by the window the user was
  working in, so it opens in front of it. Must be called on the Swing
  thread. Returns a map of the parts the download updates."
  [parent {:keys [name size]} cancelled]
  (let [status (seesaw/label :text (str "Downloading " name))
        detail (seesaw/label :text "Connecting to GitHub...")
        bar    (doto (JProgressBar. 0 1000)
                 (.setIndeterminate true)
                 (.setStringPainted true)
                 (.setString "Connecting...")
                 (.setPreferredSize (Dimension. 420 22)))
        button (seesaw/button :text "Cancel")
        owner  (when (instance? Window parent) parent)
        dialog (doto (JDialog. ^Window owner dialog-title java.awt.Dialog$ModalityType/MODELESS)
                 (.setDefaultCloseOperation JDialog/DO_NOTHING_ON_CLOSE)
                 (.setContentPane (seesaw/border-panel
                                   :border 14 :vgap 8
                                   :north (seesaw/vertical-panel :items [status detail])
                                   :center bar
                                   :south (seesaw/flow-panel :align :right :items [button]))))
        parts  {:dialog dialog :status status :detail detail :bar bar :button button :size size}]
    (seesaw/listen button :action (fn [_]
                                    (if (= "Cancel" (seesaw/text button))
                                      (do (reset! cancelled true)
                                          (seesaw/config! detail :text "Cancelling..."))
                                      (seesaw/dispose! dialog))))
    (seesaw/listen dialog :window-closing (fn [_] (.doClick ^javax.swing.AbstractButton button)))
    (.pack dialog)
    (.setLocationRelativeTo dialog owner)
    (.setVisible dialog true)
    (.toFront dialog)
    parts))

(defn- show-progress
  "Updates the bar with how much of the installer has arrived."
  [{:keys [^JProgressBar bar detail size]} done]
  (seesaw/invoke-later
   (when (and size (pos? size))
     (.setIndeterminate bar false)
     (.setValue bar (int (* 1000 (/ (double done) size)))))
   (.setString bar (progress-text done size))
   (seesaw/config! detail :text "Downloading from GitHub...")))

(defn- finish-window
  "Shows the final status in the download window and turns Cancel into Close."
  [{:keys [^JProgressBar bar status detail button] :as parts} headline text error?]
  (seesaw/invoke-later
   (.setIndeterminate bar false)
   (when-not error? (.setValue bar 1000))
   (seesaw/config! status :text headline :foreground (when error? java.awt.Color/RED))
   (seesaw/config! detail :text (str "<html>" (str/replace (str text) "\n" "<br>") "</html>"))
   (seesaw/config! button :text "Close")
   (.pack ^JDialog (:dialog parts))))

(defn- download
  "Downloads the installer to a temporary file, reporting progress as
  it goes and stopping if `cancelled` becomes true. Writes to a partial
  file first so a dropped connection never leaves a broken installer
  behind, and checks GitHub sent the whole thing, byte for byte when
  GitHub lists the file's SHA-256 digest. Returns the finished file."
  ^File [{:keys [name url size sha256]} on-progress cancelled]
  (let [dir     (doto (File. (System/getProperty "java.io.tmpdir") "blt-ultimate-update") (.mkdirs))
        target  (File. dir ^String name)
        partial (File. dir (str name ".part"))
        md      (MessageDigest/getInstance "SHA-256")
        resp    (.send (client) (request url "application/octet-stream" 600)
                       (HttpResponse$BodyHandlers/ofInputStream))
        status  (.statusCode resp)]
    (with-open [^InputStream in (.body resp)]
      (when (not= 200 status)
        (throw (ex-info (str "GitHub answered with HTTP status " status ".") {:status status})))
      (try
        (with-open [out (FileOutputStream. partial)]
          (let [buffer (byte-array 65536)]
            (loop [done 0 last-report 0]
              (when @cancelled
                (throw (ex-info "Download cancelled." {:cancelled true})))
              (let [n (.read in buffer)]
                (if (neg? n)
                  (on-progress done)
                  (let [done (+ done n)
                        now  (System/currentTimeMillis)]
                    (.write out buffer 0 n)
                    (.update md buffer 0 n)
                    (if (> (- now last-report) 100)
                      (do (on-progress done) (recur done now))
                      (recur done last-report))))))))
        (catch Throwable t
          (.delete partial)
          (throw t))))
    (when (and (number? size) (not= (long size) (.length partial)))
      (.delete partial)
      (throw (ex-info (str "The download was incomplete (" (.length partial) " of " size " bytes).")
                      {:expected size :received (.length partial)})))
    (when sha256
      (let [actual (format "%064x" (BigInteger. 1 (.digest md)))]
        (when-not (.equalsIgnoreCase ^String sha256 actual)
          (.delete partial)
          (throw (ex-info "The download was damaged (its checksum does not match GitHub's). Try again."
                          {:expected sha256 :received actual})))))
    (Files/move (.toPath partial) (.toPath target)
                (into-array StandardCopyOption [StandardCopyOption/REPLACE_EXISTING]))
    target))

(defn- download-and-open
  "Downloads the installer while showing its progress, then opens it so
  macOS Installer takes over. Runs off the Swing thread."
  [parent latest]
  (let [cancelled (atom false)
        parts     (let [p (promise)]
                    (seesaw/invoke-now (deliver p (progress-window parent latest cancelled)))
                    @p)]
    (try
      (let [target (download latest #(show-progress parts %) cancelled)]
        (finish-window parts "Opening the installer..." "Download complete." false)
        (try
          (.open (Desktop/getDesktop) target)
          (catch Throwable t
            (throw (ex-info (str "Could not open the installer. It is saved at:\n" target)
                            {:file target} t))))
        (timbre/info "Opened update installer" (str target))
        (finish-window parts "The installer is open."
                       "Quit Beat Link Trigger Ultimate, then finish the install." false))
      (catch Throwable t
        (cond
          (:cancelled (ex-data t))
          (do (timbre/info "Update download cancelled.")
              (seesaw/invoke-later (seesaw/dispose! (:dialog parts))))

          (:file (ex-data t))
          (do (timbre/error t "Unable to open update installer.")
              (finish-window parts "The download finished, but the installer did not open."
                             (str (.getMessage t) "\nOpen it from Finder to install.") true))

          (offline-error? t)
          (do (timbre/warn t "Update download lost its connection.")
              (finish-window parts "Download failed."
                             "The internet connection dropped. Try again when you are online." true))

          :else
          (do (timbre/error t "Unable to download or open update.")
              (finish-window parts "Download failed." (str (.getMessage t)) true)))))))

(defn- run-check
  [parent]
  (try
    (let [latest (latest-build)
          mine   (util/get-build-info)]
      (timbre/info "Update check: this build" (pr-str mine) "newest" (pr-str latest))
      (cond
        (= :not-found latest)
        (message parent "No Mac build was found on GitHub yet." :warning)

        (= :rate-limited latest)
        (message parent "GitHub is limiting update checks right now. Try again in an hour." :warning)

        (keyword? latest)
        (message parent "GitHub did not answer the update check. Try again later." :warning)

        (same-commit? (:commit mine) (:commit latest))
        (message parent (str "You have the newest build (" (:commit mine)
                             (when-let [d (day (:built mine))] (str ", built " d)) ").\n\n"
                             "Newer changes show up here after the next Mac build.")
                 :info)

        :else
        (seesaw/invoke-later
         (let [text   (str "A new build is available: " (:commit latest)
                           (when-let [d (day (:built latest))] (str ", built " d))
                           (when-let [size (:size latest)] (str ", " (megabytes size)))
                           ".\nThis app is build "
                           (if mine
                             (str (:commit mine)
                                  (when-let [d (day (:built mine))] (str ", built " d)))
                             "unknown (run from source or built by hand)")
                           ".\n\nDownload and install it now?")
               choice (JOptionPane/showOptionDialog
                       parent text dialog-title JOptionPane/YES_NO_OPTION JOptionPane/QUESTION_MESSAGE
                       nil (to-array ["Install" "Not Now"]) "Install")]
           (when (= JOptionPane/YES_OPTION choice)
             (future (download-and-open parent latest)))))))
    (catch Throwable t
      (if (offline-error? t)
        (do (timbre/info "Update check skipped, no internet connection.")
            (message parent "No internet connection. Connect to the internet and try again." :info))
        (do (timbre/error t "Update check failed.")
            (message parent (str "Could not check for updates: " (.getMessage t)) :error))))
    (finally
      (reset! checking false))))

(defn check-for-updates
  "Entry point for the menu item. Runs the check in the background so
  the interface never stalls, and ignores repeat clicks while a check
  is under way."
  ([]
   ;; Remember the window the user picked the menu item from, so our
   ;; dialogs open in front of it rather than behind.
   (check-for-updates (.getActiveWindow (KeyboardFocusManager/getCurrentKeyboardFocusManager))))
  ([parent]
   (cond
     (not (apple-silicon-mac?))
     (message parent "Updates are only built for Apple Silicon Macs right now." :info)

     (compare-and-set! checking false true)
     (future (run-check parent)))))
