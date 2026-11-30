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
  (:import [java.awt Desktop]
           [java.io File]
           [java.net URI SocketException UnknownHostException]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpResponse$BodyHandlers
            HttpTimeoutException]
           [java.nio.channels UnresolvedAddressException]
           [java.nio.file Files OpenOption StandardCopyOption StandardOpenOption]
           [java.time Duration]
           [javax.net.ssl SSLException]
           [javax.swing JDialog JProgressBar]))

(def ^:private release-url
  "Where the newest test build is published."
  "https://api.github.com/repos/AtoZ-Coder/beat-link-trigger-ultimate/releases/tags/mac-test-build")

(def ^:private asset-pattern
  "Matches the Apple Silicon installer name and captures its commit."
  #"^Beat-Link-Trigger-Ultimate-([0-9a-f]+)-Apple-Silicon\.pkg$")

(def ^:private dialog-title "Check for Updates")

(defonce ^:private checking
  (atom false))

(defn build-commit
  "Returns the short git commit this app was built from, or `nil` when
  running from source or a hand-made build (only the Mac build
  workflow writes `build.edn`)."
  []
  (:commit (util/get-build-info)))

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
        (or (some (fn [{:keys [name browser_download_url size updated_at]}]
                    (when-let [[_ commit] (re-matches asset-pattern (str name))]
                      {:commit commit :name name :url browser_download_url
                       :size size :built updated_at}))
                  assets)
            :not-found)))))

(defn- progress-dialog
  "Creates a small window showing that a download is under way."
  ^JDialog [parent text]
  (let [bar    (doto (JProgressBar.) (.setIndeterminate true))
        dialog (doto (JDialog.)
                 (.setTitle dialog-title)
                 (.setContentPane (seesaw/vertical-panel :border 12 :items [text bar])))]
    (.pack dialog)
    (.setLocationRelativeTo dialog parent)
    dialog))

(defn- download
  "Downloads the installer to a temporary file, checking that GitHub
  sent the whole thing. Writes to a partial file first so a dropped
  connection never leaves a broken installer behind. Returns the
  finished file."
  ^File [{:keys [name url size]}]
  (let [dir     (doto (File. (System/getProperty "java.io.tmpdir") "blt-ultimate-update") (.mkdirs))
        target  (File. dir ^String name)
        partial (File. dir (str name ".part"))
        opts    (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE
                                        StandardOpenOption/TRUNCATE_EXISTING])
        resp    (.send (client) (request url "application/octet-stream" 600)
                       (HttpResponse$BodyHandlers/ofFile (.toPath partial) opts))
        status  (.statusCode resp)]
    (when (not= 200 status)
      (.delete partial)
      (throw (ex-info (str "GitHub answered with HTTP status " status ".") {:status status})))
    (when (and (number? size) (not= (long size) (.length partial)))
      (.delete partial)
      (throw (ex-info (str "The download was incomplete (" (.length partial) " of " size " bytes).")
                      {:expected size :received (.length partial)})))
    (Files/move (.toPath partial) (.toPath target)
                (into-array StandardCopyOption [StandardCopyOption/REPLACE_EXISTING]))
    target))

(defn- download-and-open
  "Downloads the installer and opens it, so macOS Installer takes over."
  [parent {:keys [name] :as latest}]
  (let [dialog (progress-dialog parent (str "Downloading " name " ..."))]
    (seesaw/invoke-later (seesaw/show! dialog))
    (try
      (let [target (download latest)]
        (seesaw/invoke-later (seesaw/dispose! dialog))
        (.open (Desktop/getDesktop) target)
        (timbre/info "Opened update installer" (str target))
        (message parent (str "The installer is open.\n"
                             "Quit Beat Link Trigger Ultimate, then finish the install.\n"
                             "The new build starts the next time you open the app.")
                 :info))
      (catch Throwable t
        (seesaw/invoke-later (seesaw/dispose! dialog))
        (timbre/error t "Unable to download update.")
        (message parent (if (offline-error? t)
                          "The internet connection dropped. Try again when you are online."
                          (str "The download failed: " (.getMessage t)))
                 :error)))))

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
         (let [^JDialog ask (seesaw/dialog
                             :title dialog-title :type :question :option-type :ok-cancel
                             :content (str "A new build is available: " (:commit latest)
                                           (when-let [d (day (:built latest))] (str ", built " d)) ".\n"
                                           "This app is build "
                                           (if mine
                                             (str (:commit mine)
                                                  (when-let [d (day (:built mine))] (str ", built " d)))
                                             "unknown (run from source or built by hand)")
                                           ".\n\nDownload and install it now?"))]
           (.pack ask)
           (.setLocationRelativeTo ask parent)
           (when (= :success (seesaw/show! ask))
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
   (check-for-updates nil))
  ([parent]
   (cond
     (not (apple-silicon-mac?))
     (message parent "Updates are only built for Apple Silicon Macs right now." :info)

     (compare-and-set! checking false true)
     (future (run-check parent)))))
