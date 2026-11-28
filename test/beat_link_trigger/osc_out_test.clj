(ns beat-link-trigger.osc-out-test
  (:require [clojure.test :refer [deftest is]]
            [beat-link-trigger.osc-out :as osc-out]))

(deftest parses-targets
  (is (= {:host "127.0.0.1" :port 7000} (osc-out/parse-target "127.0.0.1:7000")))
  (is (= {:host "lighting.local" :port 8000} (osc-out/parse-target " lighting.local:8000 ")))
  (is (nil? (osc-out/parse-target "")))
  (is (nil? (osc-out/parse-target nil)))
  (is (nil? (osc-out/parse-target "127.0.0.1")))
  (is (nil? (osc-out/parse-target "127.0.0.1:0")))
  (is (nil? (osc-out/parse-target "127.0.0.1:70000")))
  (is (nil? (osc-out/parse-target "my host:7000"))))

(deftest checks-addresses
  (is (osc-out/valid-address? "/blt/trigger/1"))
  (is (osc-out/valid-address? "/"))
  (is (not (osc-out/valid-address? "blt/trigger")))
  (is (not (osc-out/valid-address? "/has space")))
  (is (not (osc-out/valid-address? nil))))

(deftest send-never-throws-on-bad-input
  (is (false? (osc-out/send! "not a target" "/x" 1)))
  (is (false? (osc-out/send! "127.0.0.1:7000" "no-slash" 1))))
