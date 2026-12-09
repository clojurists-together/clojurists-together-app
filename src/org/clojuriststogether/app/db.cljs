(ns org.clojuriststogether.app.db
  (:require [promesa.core :as p]))

(def now-sql "strftime('%Y-%m-%dT%H:%M:%fZ','now')")

(def ^:private boolean-columns #{:is_admin :founding_member :failed})

(defn- read-row [^js obj]
  (persistent!
   (reduce (fn [row k]
             (let [column (keyword k)
                   value (unchecked-get obj k)]
               (assoc! row column (if (and (boolean-columns column) (number? value)) (= 1 value) value))))
           (transient {})
           (js-keys obj))))

(defn- param [value]
  (cond (nil? value) nil
        (boolean? value) (if value 1 0)
        (keyword? value) (name value)
        :else value))

(defn statement [^js db [sql & params]]
  (let [stmt (.prepare db sql)]
    (if (seq params)
      (.apply (.-bind stmt) stmt (to-array (map param params)))
      stmt)))

(defn query
  "Rows for [sql & params], as maps with keyword columns."
  [db sql-params]
  (p/let [^js result (.all ^js (statement db sql-params))]
    (mapv read-row (.-results result))))

(defn query-one [db sql-params]
  (p/let [rows (query db sql-params)]
    (first rows)))

(defn execute!
  "Runs one write and returns the number of rows changed."
  [db sql-params]
  (p/let [^js result (.run ^js (statement db sql-params))]
    (.. result -meta -changes)))

(defn batch!
  "Runs every [sql & params] in one transaction. Returns each statement's rows."
  [^js db statements]
  (p/let [results (.batch db (to-array (map #(statement db %) statements)))]
    (mapv (fn [^js result] (mapv read-row (or (.-results result) #js []))) results)))
