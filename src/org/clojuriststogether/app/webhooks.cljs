(ns org.clojuriststogether.app.webhooks
  (:require [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.cashflow-sync :as cashflow-sync]
            [org.clojuriststogether.app.db :as db]
            [org.clojuriststogether.app.http :as http]
            [org.clojuriststogether.app.json :as json]
            [org.clojuriststogether.app.slack :as slack]
            [org.clojuriststogether.app.spec :as spec]
            [org.clojuriststogether.app.stripe :as stripe]))

(defn- invalid-subscription! []
  (throw (ex-info "Invalid Stripe subscription identifiers"
                  {:type ::invalid-subscription})))

(defn- subscription-price [object]
  (let [items (:items object)
        data (:data items)
        legacy-id (get-in object [:plan :id])]
    (when (and (contains? object :items)
               (not (and (map? items)
                         (vector? data)
                         (= 1 (count data))
                         (map? (first data))
                         (not (:has_more items)))))
      (invalid-subscription!))
    (let [item (first data)
          modern? (contains? item :price)
          price-id (if modern? (get-in item [:price :id]) legacy-id)]
      (when-not (and (spec/price-id? price-id)
                     (or (nil? legacy-id)
                         (and (spec/price-id? legacy-id)
                              (= legacy-id price-id))))
        (invalid-subscription!))
      {:id price-id
       :product (stripe/customer-id (:product (if modern? (:price item) (:plan object))))})))

(defn subscription-statement
  "The membership update for a subscription event."
  [payload]
  (let [object (get-in payload [:data :object])
        customer-id (:customer object)]
    (when-not (and (string? customer-id)
                   (re-matches #"cus_[A-Za-z0-9]+" customer-id))
      (invalid-subscription!))
    (if (= (:type payload) "customer.subscription.deleted")
      ["UPDATE members SET subscription_plan = NULL, subscription_product = NULL WHERE stripe_customer_id = ?" customer-id]
      (let [{:keys [id product]} (subscription-price object)]
        ["UPDATE members SET subscription_plan = ?, subscription_product = ? WHERE stripe_customer_id = ?" id product customer-id]))))

(defn statements
  "Every write for one event, committed together: the membership change and both outboxes."
  [payload]
  (let [webhook-type (:type payload)]
    (vec (remove nil? (concat
                       (when (slack/event-types webhook-type)
                         [(when (not= webhook-type "customer.created")
                            (subscription-statement payload))
                          (slack/enqueue-statement payload)])
                       [(cashflow-sync/enqueue-statement payload)])))))

(defn- verified-payload
  "The parsed body, or nil unless the signature is valid for it with one of the secrets."
  [body signature secrets]
  (p/let [now (js/Math.floor (/ (js/Date.now) 1000))
          valid (p/all (map #(stripe/valid-signature? body signature % now) secrets))]
    (when (some true? valid)
      (try (json/parse body) (catch :default _ nil)))))

(defn handler [sys req]
  (let [signature (get-in req [:headers "stripe-signature"])]
    (if (str/blank? signature)
      (http/json-response 400 {:error "Missing Stripe signature"})
      (p/let [payload (verified-payload (:body req) signature (:webhook-secrets sys))]
        (if (nil? payload)
          (http/json-response 400 {:error "Invalid Stripe signature"})
          (let [webhook-type (:type payload)]
            (js/console.log "Handling" webhook-type)
            (-> (p/let [writes (statements payload)
                        _ (when (seq writes) (db/batch! (:db sys) writes))]
                  (when-let [deliver! (:after-webhook sys)] (deliver!))
                  (http/json-response 200 {:type webhook-type :id (:id payload) :status "accepted"}))
                (p/catch (fn [e]
                           (if (= ::invalid-subscription (:type (ex-data e)))
                             (http/json-response 400 {:error "Invalid Stripe subscription identifiers"})
                             (throw e)))))))))))

(def routes
  [[:post "/webhook/stripe" {:handler handler}]])
