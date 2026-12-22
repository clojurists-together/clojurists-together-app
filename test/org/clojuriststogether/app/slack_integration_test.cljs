(ns org.clojuriststogether.app.slack-integration-test
  (:require [cljs.test :refer [deftest is async]]
            [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.db :as db]
            [org.clojuriststogether.app.json :as json]
            [org.clojuriststogether.app.slack :as slack]
            [org.clojuriststogether.app.slack-test :as fixtures]
            [org.clojuriststogether.app.test-db :as test-db]))

(def hook "https://hooks.slack.com/services/T000/B000/secret")

(def corporate {:customers {:name "Corporate Customer" :email "billing@example.org"}
                :products {:name "Corporate membership"}})

(defn services [{:keys [fail? delivered stripe-calls slack-calls delay-ms]}]
  (fn [url ^js init]
    (cond
      (str/starts-with? url "https://api.stripe.com/")
      (do (swap! stripe-calls inc) ((fixtures/stripe-handler corporate) url init))

      (= url hook)
      (p/do (swap! slack-calls inc)
            (p/delay (or delay-ms 0))
            (if @fail?
              [500 "temporary failure"]
              (do (swap! delivered conj (json/parse (.-body init)))
                  [200 "ok"]))))))

(defn enqueue! [d event]
  (when-let [statement (slack/enqueue-statement event)]
    (db/batch! d [statement])))

(defn n [d sql]
  (:n (first (test-db/rows d sql))))

(defn fresh-system []
  (let [d (test-db/fresh-db)]
    (fixtures/insert-member! d {:person_name "Member" :email "member@example.org" :stripe_customer_id "cus_example"})
    {:db d :stripe fixtures/stripe}))

(defn event-id [message]
  (second (re-find #"events/(evt_[A-Za-z0-9]+)" (json/stringify message))))

(deftest durable-slack-delivery
  (async done
         (fixtures/test-async done
                              #(let [{d :db :as sys} (fresh-system)
                                     state {:fail? (atom true) :delivered (atom []) :stripe-calls (atom 0) :slack-calls (atom 0)}
                                     delivered (:delivered state)
                                     count-rows (fn [] (n d "SELECT count(*) AS n FROM stripe_slack_notifications"))
                                     created (fixtures/event "created" fixtures/subscription {})
                                     scheduled (-> (fixtures/event "updated" (assoc fixtures/subscription :cancel_at_period_end true) {:cancel_at_period_end false})
                                                   (assoc :id "evt_scheduled"))
                                     renewal (-> (fixtures/event "updated"
                                                                 (assoc-in fixtures/subscription [:items :data 0 :current_period_end] 1801440000)
                                                                 {:items (:items fixtures/subscription) :latest_invoice "in_previous"})
                                                 (assoc :id "evt_renewal"))]
                                 (fixtures/with-fetch (services state)
                                   (fn []
                                     (p/do
                                       (enqueue! d created)
                                       (enqueue! d created)
                                       (is (= 1 (count-rows)))
                                       (enqueue! d scheduled)
                                       (is (= 2 (count-rows)))
                                       (is (nil? (enqueue! d {:id "evt_cashflow_charge" :type "charge.succeeded" :data {:object {:id "ch_example"}}})))
                                       (is (nil? (enqueue! d (assoc-in (assoc scheduled :id "evt_metadata") [:data :previous_attributes] {:metadata {}}))))
                                       (is (nil? (enqueue! d renewal)) "Date-only renewal does not queue a Slack message")
                                       (is (= 2 (count-rows)))

                                       (slack/deliver-once! sys hook)
                                       (is (empty? @delivered))
                                       (is (= 2 @(:slack-calls state)))
                                       (is (= 2 (n d "SELECT count(*) AS n FROM stripe_slack_notifications WHERE delivered_at IS NULL AND attempts=1 AND message IS NOT NULL AND last_error='ExceptionInfo HTTP 500'")))
                                       (is (= 2 (n d "SELECT count(*) AS n FROM stripe_slack_notifications WHERE retry_at > strftime('%Y-%m-%dT%H:%M:%fZ','now','+59 seconds')")))

                                       (reset! (:fail? state) false)
                                       (slack/deliver-once! sys hook)
                                       (is (= 2 @(:slack-calls state)) "Failed sends wait a minute before retrying")

                                       (let [stripe-calls @(:stripe-calls state)]
                                         (p/do
                                           (test-db/exec! d "UPDATE stripe_slack_notifications SET retry_at=strftime('%Y-%m-%dT%H:%M:%fZ','now')")
                                           (slack/deliver-once! sys hook)
                                           (slack/deliver-once! sys hook)
                                           (is (= stripe-calls @(:stripe-calls state)) "Retries send the cached message")))
                                       (is (= 2 (count @delivered)))
                                       (is (some (fn [m] (str/includes? (get-in m [:attachments 0 :fallback]) "Subscription cancellation scheduled")) @delivered))
                                       (is (every? (fn [m] (str/includes? (get-in m [:attachments 0 :fallback]) "Corporate membership — Annual — USD 1200 per year")) @delivered))
                                       (is (= 2 (n d "SELECT count(*) AS n FROM stripe_slack_notifications WHERE delivered_at IS NOT NULL AND attempts=2 AND last_error IS NULL")))

                                       (test-db/exec! d "UPDATE stripe_slack_notifications SET retry_at=strftime('%Y-%m-%dT%H:%M:%fZ','now')")
                                       (enqueue! d (assoc (fixtures/event "deleted" fixtures/subscription {}) :id "evt_deleted"))
                                       (slack/deliver-once! sys hook)
                                       (is (= 3 (count @delivered)) "Successful sends are not repeated")
                                       (is (= "evt_deleted" (event-id (last @delivered)))))))))))

(deftest deliveries-follow-received-order
  (async done
         (fixtures/test-async done
                              #(let [{d :db :as sys} (fresh-system)
                                     state {:fail? (atom false) :delivered (atom []) :stripe-calls (atom 0) :slack-calls (atom 0)}]
                                 (fixtures/with-fetch (services state)
                                   (fn []
                                     (p/do
                                       (p/doseq [[id received-at] [["evt_third" "2026-01-03T00:00:00.000Z"]
                                                                   ["evt_first" "2026-01-01T00:00:00.000Z"]
                                                                   ["evt_second" "2026-01-02T00:00:00.000Z"]]]
                                         (p/do (enqueue! d (assoc (fixtures/event "created" fixtures/subscription {}) :id id))
                                               (test-db/exec! d "UPDATE stripe_slack_notifications SET received_at=? WHERE event_id=?" received-at id)))
                                       (slack/deliver-once! sys hook)
                                       (is (= ["evt_first" "evt_second" "evt_third"] (mapv event-id @(:delivered state)))))))))))

(deftest concurrent-deliveries-never-send-a-row-twice
  (async done
         (fixtures/test-async done
                              #(let [{d :db :as sys} (fresh-system)
                                     state {:fail? (atom false) :delivered (atom []) :stripe-calls (atom 0) :slack-calls (atom 0) :delay-ms 10}
                                     ids ["evt_one" "evt_two" "evt_three"]]
                                 (fixtures/with-fetch (services state)
                                   (fn []
                                     (p/do
                                       (p/doseq [id ids]
                                         (enqueue! d (assoc (fixtures/event "created" fixtures/subscription {}) :id id)))
                                       (p/all [(slack/deliver-once! sys hook) (slack/deliver-once! sys hook)])
                                       (is (= 3 @(:slack-calls state)))
                                       (is (= (sort ids) (sort (map event-id @(:delivered state)))))
                                       (is (= 3 (n d "SELECT count(*) AS n FROM stripe_slack_notifications WHERE delivered_at IS NOT NULL AND attempts=1"))))))))))
