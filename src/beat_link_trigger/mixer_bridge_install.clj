(ns beat-link-trigger.mixer-bridge-install
  "Installs, updates and removes the DJM OSC bridge on an OpenWrt
  router over SSH, so the only thing the user types is the router's
  address and password. The bridge files ship inside the app (in
  `resources/bridge/openwrt`). The bridge sends to the LAN broadcast
  address, so it never needs the laptop's IP and keeps working when
  the laptop's address changes.

  The router needs the Internet once, the first time, to download
  three small packages. After that it runs offline."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [taoensso.timbre :as timbre])
  (:import [com.jcraft.jsch ChannelExec JSch Session]
           [java.io ByteArrayInputStream ByteArrayOutputStream]))

(def ^:private connect-timeout-ms 8000)

(defn- resource-text
  [file]
  (slurp (io/resource (str "bridge/openwrt/" file))))

(defn config-text
  "The router-side config file for an OSC `port`."
  [port]
  (str "config bridge 'main'\n"
       "\t# Written by Beat Link Trigger Ultimate. auto = the LAN broadcast address.\n"
       "\toption targets 'auto'\n"
       "\toption port '" (long port) "'\n"))

(def package-script
  "Installs whichever of the needed packages are missing, with apk
  (OpenWrt 25 and newer) or opkg (older OpenWrt). Exits 3 when they can
  not be downloaded, 4 when the router has neither package manager."
  (str/join "\n"
            ["missing=''"
             "command -v lua >/dev/null 2>&1 || missing=\"$missing lua\""
             "lua -e 'require \"posix.fcntl\"' >/dev/null 2>&1 || missing=\"$missing luaposix\""
             "[ -d /sys/module/snd_usb_audio ] || missing=\"$missing kmod-usb-audio\""
             "if [ -z \"$missing\" ]; then echo 'Packages already installed.'; exit 0; fi"
             "echo \"Installing:$missing\""
             "if command -v apk >/dev/null 2>&1; then echo 'Using apk.'; apk update && apk add $missing || exit 3"
             "elif command -v opkg >/dev/null 2>&1; then echo 'Using opkg.'; opkg update && opkg install $missing || exit 3"
             "else echo 'No apk or opkg on this router.'; exit 4; fi"
             "[ -d /sys/module/snd_usb_audio ] || modprobe snd-usb-audio 2>/dev/null"
             "echo 'Packages installed.'"]))

(def start-script
  "Makes the bridge start on boot and (re)starts it now, then reports
  whether a DJM is plugged in."
  (str/join "\n"
            ["chmod +x /usr/bin/djm-osc-bridge.lua /etc/init.d/djm-osc-bridge"
             "/etc/init.d/djm-osc-bridge enable"
             "/etc/init.d/djm-osc-bridge restart"
             "if grep -q DJM /proc/asound/cards 2>/dev/null; then"
             "  if ls /dev/snd/midiC* >/dev/null 2>&1; then echo 'MIXER-OK'; else echo 'MIXER-NO-MIDI'; fi"
             "else echo 'MIXER-NOT-PLUGGED'; fi"]))

(def remove-script
  (str/join "\n"
            ["/etc/init.d/djm-osc-bridge stop 2>/dev/null"
             "/etc/init.d/djm-osc-bridge disable 2>/dev/null"
             "rm -f /etc/init.d/djm-osc-bridge /usr/bin/djm-osc-bridge.lua /etc/config/djm-osc-bridge"
             "echo 'Removed.'"]))

(defn- connect
  ^Session [host user password]
  (let [session (.getSession (JSch.) (or (not-empty user) "root") host 22)]
    ;; A router on the local network: accept its host key without asking.
    (.setConfig session "StrictHostKeyChecking" "no")
    (.setPassword session (str password))
    (.connect session connect-timeout-ms)
    session))

(defn- exec!
  "Runs `command` on the router, feeding it `input` (a string or `nil`)
  on standard input. Returns `{:exit n :out text}`."
  [^Session session ^String command input]
  (let [^ChannelExec channel (.openChannel session "exec")
        out                  (ByteArrayOutputStream.)]
    (.setCommand channel command)
    (.setInputStream channel (ByteArrayInputStream. (.getBytes (str input) "UTF-8")))
    (.setOutputStream channel out)
    (.setErrStream channel out)
    (.connect channel connect-timeout-ms)
    (loop [waited 0]
      (when (and (not (.isClosed channel)) (< waited 600000))
        (Thread/sleep 100)
        (recur (+ waited 100))))
    (let [result {:exit (.getExitStatus channel) :out (str/trim (.toString out "UTF-8"))}]
      (.disconnect channel)
      result)))

(defn- upload-script
  "A shell script that writes each `[path text]` file with a here-document,
  so it runs through `sh -s` the same way on every SSH server."
  [files]
  (str/join (for [[path text] files]
              (str "mkdir -p \"$(dirname " path ")\"\n"
                   "cat > " path " <<'DJM_BRIDGE_EOF'\n"
                   (str/replace text #"\n$" "")
                   "\nDJM_BRIDGE_EOF\n"))))

(defn- upload!
  [session files]
  (let [{:keys [exit out]} (exec! session "sh -s" (str "set -e\n" (upload-script files)))]
    (when-not (zero? exit)
      (throw (ex-info (str "Could not copy the bridge to the router: " out) {:handled true})))))

(defn- friendly-error
  [^Throwable t]
  (let [msg (str (.getMessage t))]
    (cond
      (re-find #"(?i)auth" msg)             "Wrong password, or SSH login is turned off on the router."
      (re-find #"(?i)timeout|timed out" msg) "No answer from that address. Check the router's IP and that the laptop is on its network."
      (re-find #"(?i)refused" msg)          "The router refused SSH. Turn on SSH (Dropbear) in the router's System > Administration page."
      (re-find #"(?i)UnknownHost" msg)      "Unknown address. Type the router's IP, for example 192.168.1.1."
      :else                                 msg)))

(defn install!
  "Installs or updates the bridge on the router at `host`, configured to
  send to OSC `port`. Calls `progress` with a line of text after each
  step. Returns `{:ok? bool :mixer :ok|:no-midi|:not-plugged :error text}`.
  Never throws."
  [{:keys [host user password port]} progress]
  (let [session (atom nil)]
    (try
      (progress (str "Connecting to " host "..."))
      (reset! session (connect host user password))
      (progress "Connected. Checking packages (the first time this downloads about 1 MB)...")
      (let [{:keys [exit out]} (exec! @session "sh -s" package-script)]
        (when (seq out) (progress out))
        (case (int exit)
          0 nil
          4 (throw (ex-info (str "This router has no package manager (apk or opkg), so it is probably not "
                                 "running OpenWrt. The bridge needs OpenWrt 22.03 or newer.") {:handled true}))
          (throw (ex-info (str "The router could not download its packages. Connect the router to the "
                               "Internet once, then press Install again.") {:handled true}))))
      (progress "Copying the bridge...")
      (upload! @session [["/usr/bin/djm-osc-bridge.lua" (resource-text "djm-osc-bridge.lua")]
                         ["/etc/init.d/djm-osc-bridge" (resource-text "djm-osc-bridge.init")]
                         ["/etc/config/djm-osc-bridge" (config-text port)]])
      (progress "Starting the bridge and turning on start at boot...")
      (let [{:keys [out]} (exec! @session "sh -s" start-script)
            mixer         (cond (str/includes? out "MIXER-OK")      :ok
                                (str/includes? out "MIXER-NO-MIDI") :no-midi
                                :else                               :not-plugged)]
        (progress (case mixer
                    :ok          "Done. The bridge is running and sees the mixer."
                    :no-midi     "Done, but the router sees the mixer without a MIDI port. This router's kernel may not support the A9's MIDI."
                    :not-plugged "Done. The bridge is running. Plug the A9 into the router's USB port and it connects by itself."))
        {:ok? true :mixer mixer})
      (catch Throwable t
        (let [text (if (:handled (ex-data t)) (.getMessage t) (friendly-error t))]
          (timbre/warn t "Mixer bridge install failed")
          (progress (str "Failed: " text))
          {:ok? false :error text}))
      (finally
        (when-let [^Session s @session] (.disconnect s))))))

(defn remove!
  "Stops and removes the bridge from the router. Packages stay installed.
  Returns `{:ok? bool :error text}`. Never throws."
  [{:keys [host user password]} progress]
  (let [session (atom nil)]
    (try
      (progress (str "Connecting to " host "..."))
      (reset! session (connect host user password))
      (progress (:out (exec! @session "sh -s" remove-script)))
      {:ok? true}
      (catch Throwable t
        (let [text (friendly-error t)]
          (progress (str "Failed: " text))
          {:ok? false :error text}))
      (finally
        (when-let [^Session s @session] (.disconnect s))))))
