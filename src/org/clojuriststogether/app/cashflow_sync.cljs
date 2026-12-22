(ns org.clojuriststogether.app.cashflow-sync
  (:require [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.cashflow :as cf]
            [org.clojuriststogether.app.db :as db]
            [org.clojuriststogether.app.json :as json]
            [org.clojuriststogether.app.stripe :as stripe]
            [org.clojuriststogether.app.time :as time]))

(def event-types
  #{"customer.subscription.created" "customer.subscription.updated" "customer.subscription.deleted"
    "subscription_schedule.updated" "subscription_schedule.released" "subscription_schedule.canceled"
    "subscription_schedule.completed" "customer.updated"
    "charge.succeeded" "charge.updated" "charge.refunded" "invoice.paid"})

(defn enqueue-statement [event]
  (when (event-types (:type event))
    (let [id (:id event) object-id (get-in event [:data :object :id])]
      (when-not (and (string? id) (not (str/blank? id))
                     (string? object-id) (not (str/blank? object-id)))
        (throw (ex-info "Invalid Stripe event identifiers" {})))
      ["INSERT INTO cashflow_stripe_events (id,event_type,object_id) VALUES (?,?,?) ON CONFLICT (id) DO NOTHING"
       id (:type event) object-id])))

(def ^:private state-sql "SELECT * FROM cashflow_stripe_snapshot WHERE id=1")

(defn state [db] (db/query-one db [state-sql]))

(defn history-start [start now]
  (let [fees (cf/plus-months (cf/current-month now) -12)]
    (if (neg? (compare start fees)) start fees)))

(defn- seconds-before [now seconds] (time/iso (- now (* 1000 seconds))))

(defn- parse-data [rows] (mapv #(json/parse (:data %)) rows))

(defn snapshot [{:keys [db]} start]
  (p/let [now (time/now-ms)
          required (str (history-start start now) "-01")
          [[{stored-as-of :as_of :keys [requested_start history_start synced_at failed]}] subscriptions receipts]
          (db/batch! db [[state-sql]
                         ["SELECT data FROM cashflow_stripe_subscriptions ORDER BY rowid"]
                         ["SELECT data FROM cashflow_stripe_receipts ORDER BY created, charge_id"]])
          _ (when (neg? (compare required requested_start))
              (db/execute! db ["UPDATE cashflow_stripe_snapshot SET requested_start=MIN(requested_start,?) WHERE id=1" required]))]
    (when (or (nil? stored-as-of) (pos? (compare history_start required)))
      (throw (ex-info (if failed "Stripe sync failed; it will retry automatically."
                          "Importing Stripe history. This page will refresh automatically.")
                      {:type ::stripe/loading})))
    (let [as-of (time/parse-ms stored-as-of)
          since (cf/month-start start)
          fee-since (cf/month-start (cf/plus-months (cf/current-month as-of) -12))
          history (parse-data receipts)]
      {:as-of as-of :subscriptions (parse-data subscriptions)
       :actuals (filterv #(>= (:created %) since) history)
       :fee-history (filterv #(>= (:created %) fee-since) history)
       :refresh-failed? failed
       :refreshing? (neg? (compare synced_at (seconds-before now 300)))})))

(defn charges-since [stripe since until]
  (stripe/forecast-list stripe "charges" {"created[gte]" since "created[lt]" (time/epoch-seconds until)
                                          "expand[]" ["data.invoice" "data.balance_transaction" "data.customer"]}))

(defn merge-receipts [old charges]
  (vec (vals
        (reduce (fn [receipts charge]
                  (if-let [receipt (stripe/charge-receipt charge)]
                    (assoc receipts (:id charge) (assoc receipt :charge-id (:id charge)))
                    (dissoc receipts (:id charge))))
                (into {} (map (juxt :charge-id identity)) old) charges))))

(defn due? [{:keys [as_of requested_start history_start synced_at retry_at]} events now]
  (let [now-iso (time/iso now)]
    (and (or (nil? retry_at) (not (neg? (compare now-iso retry_at))))
         (or (nil? as_of) (seq events) (neg? (compare requested_start history_start))
             (neg? (compare synced_at (seconds-before now 300)))))))

(defn sync-data [{:keys [db stripe]} current events]
  (p/let [began (time/now-ms)
          full? (or (nil? (:as_of current))
                    (neg? (compare (:requested_start current) (:history_start current)))
                    (nil? (:reconciled_at current))
                    (neg? (compare (:reconciled_at current) (seconds-before began 86400))))
          subscriptions (stripe/subscriptions stripe)
          as-of (time/now-ms)
          start (cf/month-start (subs (:requested_start current) 0 7))
          since (if full? start (max start (- (time/epoch-seconds (time/parse-ms (:synced_at current))) 604800)))
          charges (charges-since stripe since as-of)
          listed (set (map :id charges))
          changed (distinct (for [{:keys [event_type object_id]} events
                                  :when (and (str/starts-with? event_type "charge.") (not (listed object_id)))] object_id))
          charges (p/loop [charges charges changed changed]
                    (if-let [[id & more] (seq changed)]
                      (p/let [charge (stripe/forecast-request stripe (str "charges/" id)
                                                              {"expand[]" ["invoice" "balance_transaction" "customer"]})]
                        (p/recur (conj charges charge) more))
                      charges))
          old (when-not full? (p/let [rows (db/query db ["SELECT data FROM cashflow_stripe_receipts ORDER BY created, charge_id"])]
                                (parse-data rows)))]
    {:subscriptions subscriptions
     :history (merge-receipts old charges)
     :as-of as-of
     :coverage (if full? (:requested_start current) (:history_start current))
     :reconciled-at (if full? (time/iso as-of) (:reconciled_at current))}))

(def ^:private chunk-bytes 500000)

(def ^:private encoder (js/TextEncoder.))

(defn- json-chunks [items]
  (let [flush (fn [chunks chunk] (if (seq chunk) (conj chunks (str "[" (str/join "," chunk) "]")) chunks))]
    (loop [items items chunk [] size 0 chunks []]
      (if-let [[item & more] (seq items)]
        (let [text (json/stringify item)
              n (inc (.-length (.encode encoder text)))]
          (if (and (seq chunk) (> (+ size n) chunk-bytes))
            (recur more [text] n (flush chunks chunk))
            (recur more (conj chunk text) (+ size n) chunks)))
        (flush chunks chunk)))))

(defn- publish-statements [{:keys [subscriptions history as-of coverage reconciled-at]} events]
  (concat
   [["DELETE FROM cashflow_stripe_subscriptions"]]
   (for [chunk (json-chunks subscriptions)]
     ["INSERT INTO cashflow_stripe_subscriptions (id,data) SELECT json_extract(value,'$.id'), value FROM json_each(?)" chunk])
   [["DELETE FROM cashflow_stripe_receipts"]]
   (for [chunk (json-chunks history)]
     ["INSERT INTO cashflow_stripe_receipts (charge_id,created,data) SELECT json_extract(value,'$.\"charge-id\"'), json_extract(value,'$.created'), value FROM json_each(?)" chunk])
   [["UPDATE cashflow_stripe_snapshot SET as_of=?, history_start=?, synced_at=?, reconciled_at=?, retry_at=NULL, failed=0 WHERE id=1"
     (time/iso as-of) coverage (time/iso as-of) reconciled-at]]
   (when (seq events)
     [[(str "UPDATE cashflow_stripe_events SET processed_at=" db/now-sql " WHERE id IN (SELECT value FROM json_each(?))")
       (json/stringify (map :id events))]])))

(defn- sync-due! [{:keys [db] :as sys} current]
  (p/let [events (db/query db ["SELECT id,event_type,object_id FROM cashflow_stripe_events WHERE processed_at IS NULL ORDER BY received_at LIMIT 500"])]
    (when (due? current events (time/now-ms))
      (p/let [began (time/now-ms)
              data (sync-data sys current events)
              _ (db/batch! db (publish-statements data events))]
        (js/console.log "Cashflow Stripe sync complete"
                        (pr-str {:milliseconds (- (time/now-ms) began)
                                 :subscriptions (count (:subscriptions data)) :receipts (count (:history data))
                                 :events (count events)}))))))

(defn sync-once! [{:keys [db] :as sys}]
  (p/let [current (db/query-one db [(str "UPDATE cashflow_stripe_snapshot SET lease_until=strftime('%Y-%m-%dT%H:%M:%fZ','now','+5 minutes')"
                                         " WHERE id=1 AND (lease_until IS NULL OR lease_until < " db/now-sql ") RETURNING *")])]
    (when current
      (-> (sync-due! sys current)
          (p/catch (fn [e]
                     (p/do
                       (db/execute! db ["UPDATE cashflow_stripe_snapshot SET failed=1, retry_at=strftime('%Y-%m-%dT%H:%M:%fZ','now','+60 seconds') WHERE id=1"])
                       (js/console.warn "Cashflow Stripe sync failed; retaining previous data and retrying in 60 seconds"
                                        (pr-str {:message (ex-message e) :type (:type (ex-data e))})))))
          (p/handle (fn [_ e]
                      (p/let [_ (db/execute! db ["UPDATE cashflow_stripe_snapshot SET lease_until=NULL WHERE id=1 AND lease_until=?"
                                                 (:lease_until current)])]
                        (when e (throw e)))))))))
