(ns beat-link-trigger.connection-test
  (:require [clojure.test :refer [deftest is testing]]
            [beat-link-trigger.connection :as connection]))

(defn- scripted
  "Returns a function that returns successive values from `values`,
  repeating the last one once they run out."
  [values]
  (let [remaining (atom values)]
    (fn []
      (let [[v & more] @remaining]
        (when more (reset! remaining more))
        v))))

(deftest waits-for-devices-then-goes-online
  (let [sleeps   (atom [])
        attempts (atom 0)
        result   (connection/reconnect-loop
                  {:devices-present? (scripted [false false true])
                   :try-online!      #(do (swap! attempts inc) true)
                   :keep-trying?     (constantly true)
                   :sleep!           #(swap! sleeps conj %)
                   :poll-ms          5
                   :retry-ms         50})]
    (is (true? result))
    (is (= 1 @attempts) "Only tries to go online once a device is seen")
    (is (= [5 5] @sleeps) "Polls at the poll interval while no devices are present")))

(deftest retries-after-failed-attempt
  (let [sleeps (atom [])
        result (connection/reconnect-loop
                {:devices-present? (constantly true)
                 :try-online!      (scripted [false true])
                 :keep-trying?     (constantly true)
                 :sleep!           #(swap! sleeps conj %)
                 :poll-ms          5
                 :retry-ms         50})]
    (is (true? result))
    (is (= [50] @sleeps) "Backs off by the retry interval after a failure")))

(deftest exceptions-do-not-escape
  (testing "A throwing go-online attempt counts as a failure and is retried"
    (let [calls  (atom 0)
          result (connection/reconnect-loop
                  {:devices-present? (constantly true)
                   :try-online!      #(if (= 1 (swap! calls inc))
                                        (throw (RuntimeException. "network blip"))
                                        true)
                   :keep-trying?     (constantly true)
                   :sleep!           (fn [_])})]
      (is (true? result))
      (is (= 2 @calls))))
  (testing "A throwing device check counts as no devices"
    (let [n      (atom 0)
          result (connection/reconnect-loop
                  {:devices-present? #(if (= 1 (swap! n inc))
                                        (throw (IllegalStateException. "socket in use"))
                                        true)
                   :try-online!      (constantly true)
                   :keep-trying?     (constantly true)
                   :sleep!           (fn [_])})]
      (is (true? result))
      (is (= 2 @n)))))

(deftest stops-when-user-gives-up
  (let [attempts (atom 0)
        result   (connection/reconnect-loop
                  {:devices-present? (constantly false)
                   :try-online!      #(swap! attempts inc)
                   :keep-trying?     (scripted [true true false])
                   :sleep!           (fn [_])})]
    (is (false? result))
    (is (zero? @attempts))))

(deftest status-text-for-each-state
  (is (re-find #"(?i)players offline" (connection/status-text :reconnecting)))
  (is (= "Offline." (connection/status-text :offline)))
  (is (nil? (connection/status-text :online))))
