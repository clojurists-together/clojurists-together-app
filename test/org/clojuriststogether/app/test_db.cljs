(ns org.clojuriststogether.app.test-db
  "An in-memory SQLite database behind the subset of the D1 binding API the app uses,
  with the real migrations applied."
  (:require ["fs" :as fs]
            ["path" :as path]))

(def ^:private sqlite (js/require "node:sqlite"))

(defn- statement [^js conn sql params]
  #js {:bind (fn [& args] (statement conn sql (vec args)))
       :rows (fn [] (.apply (.-all (.prepare conn sql)) (.prepare conn sql) (to-array params)))
       :all (fn [] (js/Promise.resolve
                    #js {:results (let [stmt (.prepare conn sql)] (.apply (.-all stmt) stmt (to-array params)))
                         :meta #js {}}))
       :run (fn [] (js/Promise.resolve
                    (let [stmt (.prepare conn sql)
                          result (.apply (.-run stmt) stmt (to-array params))]
                      #js {:results #js []
                           :meta #js {:changes (.-changes result) :last_row_id (js/Number (.-lastInsertRowid result))}})))})

(defn- migrations []
  (let [dir (path/join (js/process.cwd) "migrations")]
    (for [file (sort (fs/readdirSync dir))
          :when (.endsWith file ".sql")]
      (fs/readFileSync (path/join dir file) "utf8"))))

(defn fresh-db
  "A new empty database. `conn` is the underlying node:sqlite connection for assertions."
  []
  (let [conn (new (.-DatabaseSync sqlite) ":memory:")]
    (doseq [sql (migrations)] (.exec conn sql))
    #js {:conn conn
         :prepare (fn [sql] (statement conn sql []))
         :batch (fn [statements]
                  (js/Promise.
                   (fn [resolve reject]
                     (.exec conn "BEGIN")
                     (try
                       (let [results (.map statements (fn [^js s] #js {:results (.rows s) :meta #js {}}))]
                         (.exec conn "COMMIT")
                         (resolve results))
                       (catch :default e
                         (.exec conn "ROLLBACK")
                         (reject e))))))}))

(defn rows
  "Synchronous query for test assertions."
  [^js db sql & params]
  (let [stmt (.prepare (.-conn db) sql)]
    (mapv (fn [row] (into {} (map (fn [k] [(keyword k) (unchecked-get row k)])) (js-keys row)))
          (.apply (.-all stmt) stmt (to-array params)))))

(defn exec! [^js db sql & params]
  (let [stmt (.prepare (.-conn db) sql)]
    (.apply (.-run stmt) stmt (to-array params))))
