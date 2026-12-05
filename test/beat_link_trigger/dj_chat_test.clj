(ns beat-link-trigger.dj-chat-test
  (:require [beat-link-trigger.dj-chat :as chat]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest only-local-network
  (let [local? #'chat/local?]
    (is (every? local? ["127.0.0.1" "192.168.1.20" "10.0.0.5" "172.20.1.1" "169.254.3.4" "0:0:0:0:0:0:0:1"]))
    (is (not-any? local? ["8.8.8.8" "100.64.1.1" "" nil "not-an-ip"]))))

(deftest room-code-from-query
  (let [room-from #'chat/room-from]
    (is (= "1234" (room-from "room=1234")))
    (is (= "0042" (room-from "x=1&room=0042")))
    (is (nil? (room-from "myroom=1234")))
    (is (nil? (room-from nil)))))

(deftest messages-delivered-then-seen
  (reset! chat/state {:messages [] :next-id 1})
  (is (nil? (chat/add-message! "op" "   " false)))
  (let [m (chat/add-message! "op" (str "  " (str/join (repeat 400 "x")) " ") true)]
    (is (= chat/max-length (count (:text m))))
    (is (:urgent? m)))
  (#'chat/on-receive "{\"t\":\"got\"}")
  (is (:delivered? (first (:messages @chat/state))))
  (is (not (:seen? (first (:messages @chat/state)))))
  (#'chat/on-receive "not json")
  (#'chat/on-receive "{\"t\":\"send\",\"text\":\"OK / Got it\"}")
  (is (:seen? (first (:messages @chat/state))))
  (is (= ["op" "dj"] (map :from (:messages @chat/state))))
  (reset! chat/state {:messages [] :next-id 1}))
