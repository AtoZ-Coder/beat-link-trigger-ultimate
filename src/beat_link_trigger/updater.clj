(ns beat-link-trigger.updater
  "Manual \"Check for Updates\" support. Nothing here runs unless the
  user picks the menu item, so the app stays fully offline otherwise.
  When asked, it looks at the mac-test-build prerelease on GitHub,
  compares the build commit there with the one baked into this app,
  and if they differ, downloads the Apple Silicon installer and opens
  it."
  (:require [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [seesaw.core :as seesaw]
            [taoensso.timbre :as timbre])
  (:import [java.awt Desktop]
           [java.io File]
           [java.net URI UnknownHostException ConnectException]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpResponse$BodyHandlers
            HttpTimeoutException]
           [java.time Duration]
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
  running from source (the build writes `build.edn` only for packaged
  builds)."
  []
  (when-let [resource (io/resource "beat_link_trigger/build.edn")]
    (try
      (:commit (edn/read-string (slurp resource)))
      (catch Exception e
        (timbre/warn e "Unable to read build information.")
        nil))))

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
  "Checks whether an exception means we could not reach the internet."
  [e]
  (some (fn [cause] (some #(instance? % cause) [UnknownHostException ConnectException HttpTimeoutException]))
        (take-while some? (iterate #(.getCause ^Throwable %) e))))

(defn- message
  "Shows a short message on the Swing thread."
  [parent text type]
  (seesaw/invoke-later
   (seesaw/alert parent text :title dialog-title :type type)))

(defn- latest-build
  "Asks GitHub for the newest Apple Silicon installer. Returns a map
  with `:commit`, `:name` and `:url`, or a keyword describing why
  there is none."
  []
  (let [response (.send (client) (request release-url "application/vnd.github+json" 10)
                        (HttpResponse$BodyHandlers/ofString))
        status   (.statusCode response)]
    (if (not= 200 status)
      (do (timbre/warn "Update check got HTTP status" status)
          :not-found)
      (let [assets (:assets (json/parse-string (.body response) true))]
        (or (some (fn [{:keys [name browser_download_url]}]
                    (when-let [[_ commit] (re-matches asset-pattern (str name))]
                      {:commit commit :name name :url browser_download_url}))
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

(defn- download-and-open
  "Downloads the installer to a temporary file and opens it, so macOS
  Installer takes over."
  [parent {:keys [name url]}]
  (let [dialog (progress-dialog parent (str "Downloading " name " ..."))]
    (seesaw/invoke-later (seesaw/show! dialog))
    (try
      (let [dir    (doto (File. (System/getProperty "java.io.tmpdir") "blt-ultimate-update") (.mkdirs))
            target (File. dir ^String name)]
        (.send (client) (request url "application/octet-stream" 600)
               (HttpResponse$BodyHandlers/ofFile (.toPath target)))
        (seesaw/invoke-later (seesaw/dispose! dialog))
        (.open (Desktop/getDesktop) target)
        (message parent (str "The installer is open.\n"
                             "Quit Beat Link Trigger Ultimate, then finish the install.")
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
          mine   (build-commit)]
      (cond
        (= :not-found latest)
        (message parent "No test build was found on GitHub." :warning)

        (= mine (:commit latest))
        (message parent (str "You have the newest build (" mine ").") :info)

        :else
        (seesaw/invoke-later
         (let [^JDialog ask (seesaw/dialog
                             :title dialog-title :type :question :option-type :ok-cancel
                             :content (str "A new build is available (" (:commit latest) ").\n"
                                           "This app is build " (or mine "unknown (run from source)") ".\n\n"
                                           "Download and install it now?"))]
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

(def check-action
  "Menu action that checks for a newer build when the user asks."
  (seesaw/action :handler (fn [_] (check-for-updates))
                 :name "Check for Updates..."))
