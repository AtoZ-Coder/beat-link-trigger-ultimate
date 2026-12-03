(ns beat-link-trigger.log-limit-test
  (:require [clojure.test :refer [deftest is]]
            [beat-link-trigger.log-limit :as log-limit]))

(deftest first-occurrence-reports
  (let [[_ report? skipped] (log-limit/check {} :k 1000 10000)]
    (is report?)
    (is (= 0 skipped))))

(deftest repeats-in-window-are-skipped-then-counted
  (let [[s1]              (log-limit/check {} :k 1000 10000)
        [s2 r2]           (log-limit/check s1 :k 2000 10000)
        [s3 r3]           (log-limit/check s2 :k 3000 10000)
        [_ r4 skipped]    (log-limit/check s3 :k 11000 10000)]
    (is (not r2))
    (is (not r3))
    (is r4 "Reported again once the window passes")
    (is (= 2 skipped))))

(deftest keys-are-independent
  (let [[s1]     (log-limit/check {} :a 1000 10000)
        [_ r]    (log-limit/check s1 :b 1000 10000)]
    (is r)))

(deftest skipped-note-text
  (is (nil? (log-limit/skipped-note 0)))
  (is (= " (repeated 3 more times since the last report)" (log-limit/skipped-note 3))))
