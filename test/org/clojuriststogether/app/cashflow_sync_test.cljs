(ns org.clojuriststogether.app.cashflow-sync-test
  (:require [cljs.test :refer [deftest is async]]
            [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.cashflow :as cf]
            [org.clojuriststogether.app.cashflow-sync :as sync]
            [org.clojuriststogether.app.db :as db]
            [org.clojuriststogether.app.pages.cashflow :as page]
            [org.clojuriststogether.app.stripe :as stripe]
            [org.clojuriststogether.app.test-db :as test-db]
            [org.clojuriststogether.app.time :as time]))

(defn charge [id created fee]
  {:id id :paid true :status "succeeded" :created created :currency "usd"
   :customer {:id "cus_1" :name "Company"} :invoice {:subscription "sub_1"}
   :balance_transaction {:currency "usd" :amount 1000 :net (- 1000 fee) :fee fee}})

(defn- respond [body]
  (js/Promise.resolve
   (if (= ::fail body)
     (js/Response. "{\"error\":{\"message\":\"down\"}}" #js {:status 500})
     (js/Response. (js/JSON.stringify (clj->js body)) #js {:status 200}))))

(defn- list-of [items] {:data items :has_more false})

(defn stub-stripe! [handler]
  (let [original js/globalThis.fetch]
    (set! js/globalThis.fetch
          (fn [url _]
            (let [url (js/URL. url)]
              (p/let [body (handler (str/replace (.-pathname url) "/v1/" "") (.-searchParams url))]
                (respond body)))))
    #(set! js/globalThis.fetch original)))

(defn- run [done f]
  (let [restore (atom nil)]
    (-> (p/do (f restore))
        (p/catch (fn [e] (is (nil? e) (str e (some-> (ex-data e) pr-str)))))
        (p/finally (fn [_ _] (when @restore (@restore)) (done))))))

(defn- rejection-type [promise]
  (-> promise
      (p/then (fn [_] nil))
      (p/catch (fn [e] (or (:type (ex-data e)) :error)))))

(defn- count-rows [d sql & params]
  (:n (first (apply test-db/rows d sql params))))

(deftest receipt-upserts-do-not-double-count-and-fail-on-pending-fees
  (let [c (charge "ch_1" 123 30)
        old (sync/merge-receipts [] [c c])]
    (is (= 1 (count old)))
    (is (= 950 (:net (first (sync/merge-receipts old [(charge "ch_1" 123 50)])))))
    (is (empty? (sync/merge-receipts old [(assoc c :paid false)])))
    (is (thrown? ExceptionInfo
                 (sync/merge-receipts old [(assoc c :balance_transaction nil)])))))

(deftest webhook-events-enqueue
  (let [event {:id "evt_1" :type "charge.updated" :data {:object {:id "ch_1"}}}]
    (is (= ["INSERT INTO cashflow_stripe_events (id,event_type,object_id) VALUES (?,?,?) ON CONFLICT (id) DO NOTHING"
            "evt_1" "charge.updated" "ch_1"]
           (sync/enqueue-statement event)))
    (is (nil? (sync/enqueue-statement (assoc event :type "product.updated"))))
    (is (nil? (sync/enqueue-statement {:type "product.updated"})))
    (doseq [bad [(assoc event :id "") (assoc event :id nil) (assoc-in event [:data :object :id] " ")
                 (assoc-in event [:data :object :id] 7)]]
      (is (thrown-with-msg? ExceptionInfo #"Invalid Stripe event identifiers" (sync/enqueue-statement bad))))))

(deftest loading-response-does-not-export-partial-data
  (async done
         (let [sys {:db (test-db/fresh-db)}]
           (-> (p/let [page (page/handler sys false {:query-params {}})
                       export (page/handler sys true {:query-params {}})]
                 (is (= 202 (:status page)))
                 (is (= "5" (get-in page [:headers "Refresh"])))
                 (is (str/includes? (:body page) "Importing Stripe history"))
                 (is (= 503 (:status export)))
                 (is (nil? (get-in export [:headers "Content-Disposition"])))
                 (is (nil? (get-in export [:headers "Refresh"])))
                 (is (str/includes? (:body export) "retry the export")))
               (p/catch (fn [e] (is (nil? e) (str e))))
               (p/finally done)))))

(deftest persistent-sync-integration
  (async done
         (run done
              (fn [restore]
                (let [d (test-db/fresh-db)
                      sys {:db d :stripe {:secret-key "sk_test"}}
                      now (time/now-ms)
                      start (cf/plus-months (cf/current-month now) -1)
                      payment (charge "ch_1" (- (time/epoch-seconds now) 100) 30)
                      event {:id "evt_1" :type "charge.updated" :data {:object {:id "ch_1"}}}
                      stub! (fn [handler] (reset! restore (stub-stripe! handler)))]
                  (p/do
                    (p/let [type (rejection-type (sync/snapshot sys start))]
                      (is (= ::stripe/loading type)))
                    (stub! (fn [path _] (case path "subscriptions" (list-of [{:id "sub_1"}]) "charges" (list-of [payment]))))
                    (sync/sync-once! sys)
                    (p/let [snapshot (sync/snapshot sys start)
                            state (sync/state d)]
                      (is (= 970 (:net (first (:actuals snapshot)))))
                      (is (= (time/parse-ms (:as_of state)) (:as-of snapshot)))
                      (is (< (- now 5000) (:as-of snapshot) (+ now 5000)))
                      (is (= [{:id "sub_1" :customer nil :customer-name nil :items {:data nil}}] (:subscriptions snapshot)))
                      (is (false? (:failed state)))
                      (is (nil? (:lease_until state))))
                    (db/execute! d (sync/enqueue-statement event))
                    (db/execute! d (sync/enqueue-statement event))
                    (is (= 1 (count-rows d "SELECT count(*) AS n FROM cashflow_stripe_events")))
                    (stub! (fn [path _] (case path
                                          "subscriptions" (list-of [{:id "sub_1" :status "canceled"}])
                                          "charges" (list-of [])
                                          "charges/ch_1" (charge "ch_1" (:created payment) 50))))
                    (sync/sync-once! sys)
                    (p/let [snapshot (sync/snapshot sys start)]
                      (is (= 950 (:net (first (:actuals snapshot)))))
                      (is (= "canceled" (:status (first (:subscriptions snapshot)))))
                      (is (some? (:processed_at (first (test-db/rows d "SELECT processed_at FROM cashflow_stripe_events"))))))
                    (db/execute! d (sync/enqueue-statement (assoc event :id "evt_2")))
                    (p/let [before [(test-db/rows d "SELECT * FROM cashflow_stripe_subscriptions")
                                    (test-db/rows d "SELECT * FROM cashflow_stripe_receipts")
                                    (:as_of (first (test-db/rows d "SELECT as_of FROM cashflow_stripe_snapshot")))]
                            _ (stub! (fn [_ _] ::fail))
                            _ (sync/sync-once! sys)
                            snapshot (sync/snapshot sys start)
                            state (sync/state d)]
                      (is (= before [(test-db/rows d "SELECT * FROM cashflow_stripe_subscriptions")
                                     (test-db/rows d "SELECT * FROM cashflow_stripe_receipts")
                                     (:as_of (first (test-db/rows d "SELECT as_of FROM cashflow_stripe_snapshot")))]))
                      (is (:refresh-failed? snapshot))
                      (is (= 950 (:net (first (:actuals snapshot)))))
                      (is (= 1 (count-rows d "SELECT count(*) AS n FROM cashflow_stripe_events WHERE processed_at IS NULL")))
                      (is (not (sync/due? state [event] (time/now-ms))))
                      (is (nil? (:lease_until state))))
                    (test-db/exec! d "UPDATE cashflow_stripe_snapshot SET retry_at=NULL")
                    (let [earlier (cf/plus-months start -36)]
                      (p/do
                        (stub! (fn [path _]
                                 (case path
                                   "subscriptions" (list-of [{:id "sub_1"}])
                                   "charges" (p/let [_ (db/execute! d (sync/enqueue-statement (assoc event :id "evt_3")))
                                                     type (rejection-type (sync/snapshot sys earlier))]
                                               (is (= ::stripe/loading type))
                                               (list-of [(charge "ch_1" (:created payment) 50)])))))
                        (sync/sync-once! sys)
                        (p/let [state (sync/state d)]
                          (is (nil? (:processed_at (first (test-db/rows d "SELECT processed_at FROM cashflow_stripe_events WHERE id='evt_3'")))))
                          (is (= (str earlier "-01") (:requested_start state)))
                          (is (false? (:failed state)))
                          (is (sync/due? state [] (time/now-ms))))))))))))

(deftest daily-reconciliation-replaces-history-and-incremental-sync-retains-it
  (async done
         (run done
              (fn [restore]
                (let [d (test-db/fresh-db)
                      sys {:db d :stripe {:secret-key "sk_test"}}
                      now (time/now-ms)
                      month (cf/plus-months (cf/current-month now) -12)
                      coverage (str month "-01")
                      old-receipt (assoc (stripe/charge-receipt (charge "ch_old" (cf/month-start month) 30)) :charge-id "ch_old")
                      current {:as_of (time/iso now) :requested_start coverage :history_start coverage
                               :synced_at (time/iso now) :reconciled_at (time/iso now)}
                      ranges (atom [])]
                  (test-db/exec! d "INSERT INTO cashflow_stripe_receipts (charge_id, created, data) VALUES (?,?,?)"
                                 "ch_old" (:created old-receipt) (js/JSON.stringify (clj->js old-receipt)))
                  (reset! restore (stub-stripe! (fn [path params]
                                                  (case path
                                                    "subscriptions" (list-of [])
                                                    "charges" (do (swap! ranges conj (js/parseInt (.get params "created[gte]") 10))
                                                                  (list-of []))))))
                  (p/let [incremental (sync/sync-data sys current [])
                          full (sync/sync-data sys (assoc current :reconciled_at (time/iso (- now 86401000))) [])]
                    (is (= [old-receipt] (:history incremental)))
                    (is (= coverage (:coverage incremental)))
                    (is (= (:reconciled_at current) (:reconciled-at incremental)))
                    (is (= (- (time/epoch-seconds now) 604800) (first @ranges)))
                    (is (empty? (:history full)))
                    (is (= (time/iso (:as-of full)) (:reconciled-at full)))
                    (is (= (cf/month-start month) (last @ranges)))))))))

(defn- counting-stripe [calls subscriptions]
  (fn [path _]
    (swap! calls conj path)
    (case path "subscriptions" (list-of subscriptions) "charges" (list-of []))))

(deftest lease-allows-one-sync-at-a-time
  (async done
         (run done
              (fn [restore]
                (let [d (test-db/fresh-db)
                      sys {:db d :stripe {:secret-key "sk_test"}}
                      calls (atom [])
                      lease #(:lease_until (first (test-db/rows d "SELECT lease_until FROM cashflow_stripe_snapshot")))]
                  (reset! restore (stub-stripe! (counting-stripe calls [{:id "sub_1"}])))
                  (p/do
                    (p/all [(sync/sync-once! sys) (sync/sync-once! sys)])
                    (is (= ["subscriptions" "charges"] @calls))
                    (is (nil? (lease)))
                    (test-db/exec! d "UPDATE cashflow_stripe_snapshot SET synced_at='2000-01-01T00:00:00.000Z', lease_until='2999-01-01T00:00:00.000Z'")
                    (reset! calls [])
                    (sync/sync-once! sys)
                    (is (= [] @calls))
                    (is (= "2999-01-01T00:00:00.000Z" (lease)))
                    (test-db/exec! d "UPDATE cashflow_stripe_snapshot SET lease_until='2000-01-01T00:00:00.000Z'")
                    (sync/sync-once! sys)
                    (is (= ["subscriptions" "charges"] @calls))
                    (is (nil? (lease)))
                    (test-db/exec! d "UPDATE cashflow_stripe_snapshot SET synced_at='2000-01-01T00:00:00.000Z'")
                    (reset! restore (stub-stripe! (fn [_ _] ::fail)))
                    (sync/sync-once! sys)
                    (is (nil? (lease)))
                    (is (= 1 (:failed (first (test-db/rows d "SELECT failed FROM cashflow_stripe_snapshot")))))))))))

(deftest large-snapshots-insert-in-chunks
  (async done
         (run done
              (fn [restore]
                (let [d (test-db/fresh-db)
                      sys {:db d :stripe {:secret-key "sk_test"}}
                      padding (apply str (repeat 5000 "x"))
                      subscriptions (mapv #(hash-map :id (str "sub_" %) :status "active" :padding padding) (range 400))
                      now (time/now-ms)
                      charges (mapv #(assoc (charge (str "ch_" %) (- (time/epoch-seconds now) %) 30) :description padding) (range 300))
                      prepare (.-prepare d)
                      inserts (atom [])]
                  (set! (.-prepare d)
                        (fn [sql]
                          (let [^js stmt (prepare sql)
                                bind (.-bind stmt)]
                            (when (str/starts-with? sql "INSERT INTO cashflow_stripe_")
                              (set! (.-bind stmt) (fn [& args]
                                                    (swap! inserts conj [(re-find #"cashflow_stripe_\w+" sql)
                                                                         (.-length (.encode (js/TextEncoder.) (first args)))])
                                                    (.apply bind stmt (to-array args)))))
                            stmt)))
                  (reset! restore (stub-stripe! (fn [path _] (case path "subscriptions" (list-of subscriptions) "charges" (list-of charges)))))
                  (p/let [_ (sync/sync-once! sys)
                          snapshot (sync/snapshot sys (cf/plus-months (cf/current-month now) -1))]
                    (let [by-table (group-by first @inserts)]
                      (is (< 2 (count (by-table "cashflow_stripe_subscriptions"))))
                      (is (< 0 (count (by-table "cashflow_stripe_receipts"))))
                      (is (every? #(< (second %) 1000000) @inserts)))
                    (is (= (map :id subscriptions) (map :id (:subscriptions snapshot))))
                    (is (every? #(= padding (:padding %)) (:subscriptions snapshot)))
                    (is (= 300 (count (:actuals snapshot))))
                    (is (= 300 (count-rows d "SELECT count(DISTINCT charge_id) AS n FROM cashflow_stripe_receipts")))))))))
