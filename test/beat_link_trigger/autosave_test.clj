(ns beat-link-trigger.autosave-test
  (:require [beat-link-trigger.autosave :as autosave]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]))

(deftest keeps-five-and-falls-back
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "blt-autosave" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (doseq [n (range 7)]
      (autosave/write-backup! dir (pr-str {:beat-link-trigger-version "x" :n n}))
      (Thread/sleep 5))
    (is (= 5 (count (autosave/backups dir))))
    (is (= 6 (:n (autosave/newest-valid dir))))
    (spit (first (autosave/backups dir)) "{broken")   ; newest damaged: use the one before
    (is (= 5 (:n (autosave/newest-valid dir))))
    (is (thrown? Exception (autosave/write-backup! dir "not a config")))
    (is (= 5 (count (autosave/backups dir))))))
