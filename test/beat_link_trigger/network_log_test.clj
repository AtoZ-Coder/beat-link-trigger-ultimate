(ns beat-link-trigger.network-log-test
  (:require [beat-link-trigger.network-log :as nl]
            [clojure.test :refer [deftest is testing]]))

(def ^:private addresses
  [{:port "en5" :address (nl/parse-ipv4 "10.0.0.2") :prefix 8}
   {:port "en0" :address (nl/parse-ipv4 "192.168.1.20") :prefix 24}])

(deftest masks
  (is (= "255.255.255.0" (nl/prefix->mask 24)))
  (is (= "255.0.0.0" (nl/prefix->mask 8)))
  (is (= "255.255.255.255" (nl/prefix->mask 32))))

(deftest parsing
  (is (= "10.0.0.5" (.getHostAddress (nl/parse-ipv4 " 10.0.0.5 "))))
  (is (= "2.0.0.1" (.getHostAddress (nl/parse-ipv4 "2.0.0.1"))))
  (is (nil? (nl/parse-ipv4 "256.1.1.1")))
  (is (nil? (nl/parse-ipv4 "cdj.local"))))

(deftest any-subnet-matches
  (testing "10.x and 2.x subnets work like any other"
    (is (= "en5" (:port (nl/matching-local-address (nl/parse-ipv4 "10.4.3.2") addresses))))
    (is (nil? (nl/matching-local-address (nl/parse-ipv4 "2.0.0.9") addresses)))
    (is (= "en0" (:port (nl/matching-local-address (nl/parse-ipv4 "192.168.1.77") addresses))))))

(deftest diagnosis
  (is (re-find #"No network port" (nl/diagnose-manual-address "2.0.0.9" addresses [] nil)))
  (is (re-find #"no DJ Link announcements" (nl/diagnose-manual-address "10.0.0.9" addresses [] true)))
  (is (re-find #"no reply to a ping" (nl/diagnose-manual-address "10.0.0.9" addresses [] false)))
  (is (= "Not a valid IPv4 address." (nl/diagnose-manual-address "x" addresses [] nil))))

(deftest network-filter
  (is (nl/network-source? "org.deepsymmetry.beatlink.VirtualCdj"))
  (is (nl/network-source? "beat-link-trigger.triggers"))
  (is (not (nl/network-source? "beat-link-trigger.show"))))
