(ns beat-link-trigger.connection
  "Keeps track of our connection to the DJ Link network, and contains
  the background reconnect loop. When every player drops off the
  network, we stay running with all windows open, show that players
  are offline, and go back online as soon as a player reappears. The
  loop takes its side effects as functions so it can be tested without
  a network."
  (:require [taoensso.timbre :as timbre]))

(defonce ^{:doc "The current connection state, one of `:online`,
  `:offline` (the user chose to be offline), or `:reconnecting` (we are
  waiting for players to appear so we can go online)."}
  state
  (atom :offline))

(defn status-text
  "Returns the text to show in the status bar for a connection state,
  or `nil` when nothing needs to be shown."
  [connection-state]
  (case connection-state
    :reconnecting "Players offline. Reconnecting automatically when a player appears."
    :offline      "Offline."
    nil))

(defn reconnect-loop
  "Waits for DJ Link devices to appear, then tries to go online, until
  that succeeds or `keep-trying?` returns false. Never throws. Returns
  `true` if we went online, `false` if we stopped trying.

  The `opts` map holds:

  `:devices-present?` called with no arguments, truthy when at least
  one DJ Link device is visible.

  `:try-online!` called with no arguments to go online, truthy on
  success. Exceptions are logged and treated as failure.

  `:keep-trying?` called with no arguments before each attempt.

  `:sleep!` called with a number of milliseconds to wait.

  `:poll-ms` how long to wait between checks for devices (default 250).

  `:retry-ms` how long to wait after a failed attempt (default 1000)."
  [{:keys [devices-present? try-online! keep-trying? sleep! poll-ms retry-ms]
    :or   {poll-ms 250 retry-ms 1000}}]
  (loop []
    (if-not (try (keep-trying?) (catch Throwable t (timbre/error t "Problem checking reconnect state") false))
      false
      (let [present? (try (devices-present?)
                          (catch Throwable t
                            (timbre/warn t "Problem checking for DJ Link devices")
                            false))]
        (if-not present?
          (do (sleep! poll-ms) (recur))
          (if (try (try-online!)
                   (catch Throwable t
                     (timbre/warn t "Problem going back online, will retry")
                     false))
            true
            (do (sleep! retry-ms) (recur))))))))
