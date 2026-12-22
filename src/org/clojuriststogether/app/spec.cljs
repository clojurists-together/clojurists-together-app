(ns org.clojuriststogether.app.spec
  (:require [clojure.string :as str]))

(defn email? [s]
  (and (string? s)
       (some? (re-matches #".+@.+\..+" s))))

(defn price-id? [id]
  (and (string? id)
       (not (str/blank? id))))

(defn plan-id? [id]
  (and (price-id? id)
       (boolean (some (fn [prefix]
                        (and (str/starts-with? id prefix)
                             (not (str/blank? (subs id (count prefix))))))
                      ["price_" "plan_"]))))

(defn optional-email? [s]
  (or (str/blank? s) (email? s)))

(defrecord Opt [key])

(defn opt [key] (->Opt key))

(defn problems
  "Each param that fails its predicate, or is required and missing."
  [spec params]
  (vec (for [[k pred] spec
             :let [optional? (instance? Opt k)
                   key (if optional? (:key k) k)
                   present? (contains? params key)
                   value (get params key)]
             :when (if present? (not (pred value)) (not optional?))]
         {:path [key] :val value})))
