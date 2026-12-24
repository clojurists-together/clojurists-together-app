(ns org.clojuriststogether.app.webhooks-test
  (:require ["fs" :as fs]
            [cljs.test :refer [deftest is testing async]]
            [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.json :as json]
            [org.clojuriststogether.app.routes :as routes]
            [org.clojuriststogether.app.test-db :as test-db]
            [org.clojuriststogether.app.test-util :as tu]
            [org.clojuriststogether.app.webhooks :as webhooks]))

(def secret "whsec_test_secret")
(def secondary-secret "whsec_secondary_test_secret")
(def customer-id "cus_HGNGsBYlu1rIJB")
(def plan-id "plan_GY8ntpqaHEUlza")
(def product-id "prod_GY8mYTV75Ha2fY")
(def created-event (fs/readFileSync "resources/webhooks/customer.subscription.created.json" "utf8"))
(def deleted-event (str/replace created-event "customer.subscription.created" "customer.subscription.deleted"))
(def forged-event (str/replace created-event plan-id "forged-plan"))

(defn now-seconds [] (js/Math.floor (/ (js/Date.now) 1000)))

(defn hmac-sha256-hex [key message]
  (p/let [k (js/crypto.subtle.importKey "raw" (.encode (js/TextEncoder.) key) #js {:name "HMAC" :hash "SHA-256"} false #js ["sign"])
          signed (js/crypto.subtle.sign "HMAC" k (.encode (js/TextEncoder.) message))]
    (apply str (map #(.padStart (.toString % 16) 2 "0") (js/Uint8Array. signed)))))

(defn signature-header
  ([body key] (signature-header body key (now-seconds)))
  ([body key timestamp]
   (p/let [mac (hmac-sha256-hex key (str timestamp "." body))]
     (str "t=" timestamp ",v1=" mac))))

(defn- recording-db [writes]
  (letfn [(stmt [sql args] #js {:sql sql :args args :bind (fn [& args] (stmt sql (vec args)))})]
    #js {:prepare (fn [sql] (stmt sql []))
         :batch (fn [statements]
                  (swap! writes into (map (fn [^js s] (into [(.-sql s)] (.-args s))) statements))
                  (js/Promise.resolve (to-array (map (constantly #js {:results #js []}) statements))))}))

(defn post-webhook
  "POSTs through the app's real route table. Returns the status, error and membership writes."
  [{:keys [body signature webhook-secret webhook-secondary-secret]}]
  (p/let [signature signature
          writes (atom [])
          sys {:db (recording-db writes)
               :profile :test
               :webhook-secrets (filterv (complement str/blank?) [webhook-secret webhook-secondary-secret])}
          response (routes/handle sys (tu/request :post "/webhook/stripe"
                                                  :headers (cond-> {} signature (assoc "stripe-signature" signature))
                                                  :body body))]
    {:status (:status response)
     :error (:error (json/parse (:body response)))
     :writes (filterv #(str/starts-with? (first %) "UPDATE members") @writes)}))

(defn- check [cases done]
  (tu/finish (p/doseq [[description params expected] cases]
               (p/let [actual (post-webhook params)]
                 (testing description (is (= expected actual)))))
             done))

(deftest correctly-signed-events-update-the-subscription-plan
  (async done
         (p/let [created-sig (signature-header created-event secret)
                 deleted-sig (signature-header deleted-event secret)]
           (check [["a created event sets the plan"
                    {:body created-event :signature created-sig :webhook-secret secret}
                    {:status 200 :error nil
                     :writes [["UPDATE members SET subscription_plan = ?, subscription_product = ? WHERE stripe_customer_id = ?" plan-id product-id customer-id]]}]
                   ["a deleted event clears the plan"
                    {:body deleted-event :signature deleted-sig :webhook-secret secret}
                    {:status 200 :error nil
                     :writes [["UPDATE members SET subscription_plan = NULL, subscription_product = NULL WHERE stripe_customer_id = ?" customer-id]]}]]
                  done))))

(def unsigned-requests
  [["no signature header" forged-event nil]
   ["empty signature header" forged-event ""]
   ["blank signature header" forged-event "  "]
   ["unsigned malformed JSON" "not json" nil]])

(defn wrongly-signed-requests []
  [["garbage signature header" forged-event "nonsense"]
   ["non-numeric timestamp" forged-event "t=abc,v1=deadbeef"]
   ["timestamp key with no value" forged-event "t"]
   ["signature key with no value" forged-event "t=1,v1"]
   ["signed with the wrong secret" forged-event (signature-header forged-event "whsec_wrong")]
   ["signature for a different body" forged-event (signature-header created-event secret)]
   ["timestamp outside the replay window" forged-event (signature-header forged-event secret (- (now-seconds) 3600))]
   ["wrongly signed malformed JSON" "not json" (signature-header "not json" "whsec_wrong")]
   ["wrongly signed JSON with trailing garbage" "{} trailing" (signature-header "{} trailing" "whsec_wrong")]
   ["correctly signed malformed JSON" "not json" (signature-header "not json" secret)]])

(deftest unsigned-requests-get-a-missing-signature-400-and-change-nothing
  (async done
         (check (for [[description body signature] unsigned-requests]
                  [description {:body body :signature signature :webhook-secret secret}
                   {:status 400 :error "Missing Stripe signature" :writes []}])
                done)))

(deftest wrongly-signed-requests-get-an-invalid-signature-400-and-change-nothing
  (async done
         (check (for [[description body signature] (wrongly-signed-requests)]
                  [description {:body body :signature signature :webhook-secret secret}
                   {:status 400 :error "Invalid Stripe signature" :writes []}])
                done)))

(deftest an-unconfigured-secret-rejects-every-request-and-changes-nothing
  (async done
         (check (for [webhook-secret [nil "" " \t"]
                      webhook-secondary-secret [nil "" " \t"]
                      signing-secret ["whsec_guess" " " "\t"]]
                  [(pr-str [webhook-secret webhook-secondary-secret signing-secret])
                   {:body forged-event
                    :signature (signature-header forged-event signing-secret)
                    :webhook-secret webhook-secret
                    :webhook-secondary-secret webhook-secondary-secret}
                   {:status 400 :error "Invalid Stripe signature" :writes []}])
                done)))

(defn subscription-event [object]
  (-> (json/parse created-event)
      (assoc :api_version "2026-11-18.endive")
      (assoc-in [:data :object] (merge {:id "sub_legacy" :object "subscription"} object))))

(defn signed [event]
  (let [body (json/stringify event)]
    {:body body :signature (signature-header body secret) :webhook-secret secret}))

(def modern-subscription
  {:id "sub_modern" :object "subscription" :customer customer-id
   :status "active"
   :items {:object "list" :data [{:id "si_member" :object "subscription_item"
                                  :price {:id "price_member" :object "price" :product "prod_member"}}]
           :has_more false}})

(defn- set-plan [id product] ["UPDATE members SET subscription_plan = ?, subscription_product = ? WHERE stripe_customer_id = ?" id product customer-id])

(deftest signed-modern-subscriptions-store-the-price-with-either-billing-mode
  (async done
         (check (concat
                 (for [mode ["classic" "flexible"]
                       type ["customer.subscription.created" "customer.subscription.updated"]]
                   [(str mode " " type " updates membership")
                    (signed (assoc (subscription-event (assoc modern-subscription :billing_mode {:type mode})) :type type))
                    {:status 200 :error nil :writes [(set-plan "price_member" "prod_member")]}])
                 [["modern items preserve a legacy Price id and existing membership mapping"
                   (signed (subscription-event (assoc-in modern-subscription [:items :data 0 :price :id] plan-id)))
                   {:status 200 :error nil :writes [(set-plan plan-id "prod_member")]}]])
                done)))

(deftest signed-events-preserve-custom-legacy-identifiers
  (async done
         (check (for [id ["plan_legacy-monthly" "plan_legacy_monthly" "custom-monthly" "custom'; --"]
                      object [{:customer customer-id :plan {:id id :product "prod_member"}}
                              (assoc-in modern-subscription [:items :data 0 :price :id] id)]
                      type ["customer.subscription.created" "customer.subscription.updated"]]
                  [(str id " " type " " (if (:items object) "modern item" "legacy Plan"))
                   (signed (assoc (subscription-event object) :type type))
                   {:status 200 :error nil :writes [(set-plan id "prod_member")]}])
                done)))

(deftest signed-invalid-subscriptions-fail-without-changing-membership
  (async done
         (check (for [[description object]
                      [["nil legacy Plan id" {:customer customer-id :plan {:id nil}}]
                       ["empty legacy Plan id" {:customer customer-id :plan {:id ""}}]
                       ["blank legacy Plan id" {:customer customer-id :plan {:id " \t"}}]
                       ["legacy Plan id is a collection" {:customer customer-id :plan {:id ["custom-monthly"]}}]
                       ["missing Price and legacy Plan" (dissoc modern-subscription :items)]
                       ["no items" (assoc-in modern-subscription [:items :data] [])]
                       ["several items" (update-in modern-subscription [:items :data] conj {:price {:id "price_second"}})]
                       ["truncated items" (assoc-in modern-subscription [:items :has_more] true)]
                       ["item is not an object" (assoc-in modern-subscription [:items :data] ["price_member"])]
                       ["missing modern Price id" (assoc-in modern-subscription [:items :data 0 :price] {})]
                       ["Price is a scalar" (assoc-in modern-subscription [:items :data 0 :price] "price_member")]
                       ["Price id is SQL" (assoc-in modern-subscription [:items :data 0 :price :id] {:raw "'price_member'"})]
                       ["Price id is a collection" (assoc-in modern-subscription [:items :data 0 :price :id] ["price_member"])]
                       ["empty Price id" (assoc-in modern-subscription [:items :data 0 :price :id] "")]
                       ["blank Price id" (assoc-in modern-subscription [:items :data 0 :price :id] " \t")]
                       ["conflicting legacy id" (assoc modern-subscription :plan {:id plan-id})]
                       ["nil modern id cannot fall back to legacy" (-> modern-subscription
                                                                       (assoc :plan {:id plan-id})
                                                                       (assoc-in [:items :data 0 :price :id] nil))]
                       ["blank modern id cannot fall back to legacy" (-> modern-subscription
                                                                         (assoc :plan {:id plan-id})
                                                                         (assoc-in [:items :data 0 :price :id] " "))]
                       ["malformed modern Price cannot fall back to legacy" (-> modern-subscription
                                                                                (assoc :plan {:id plan-id})
                                                                                (assoc-in [:items :data 0 :price] "custom-monthly"))]
                       ["missing customer" (dissoc modern-subscription :customer)]
                       ["customer is SQL" (assoc modern-subscription :customer {:raw "'cus_member'"})]
                       ["malformed customer" (assoc modern-subscription :customer "cus_")]]]
                  [description (signed (subscription-event object))
                   {:status 400 :error "Invalid Stripe subscription identifiers" :writes []}])
                done)))

(deftest signed-deletion-clears-without-requiring-subscription-items
  (async done
         (check [["deletion" (signed (assoc (subscription-event (dissoc modern-subscription :items))
                                            :type "customer.subscription.deleted"))
                  {:status 200 :error nil
                   :writes [["UPDATE members SET subscription_plan = NULL, subscription_product = NULL WHERE stripe_customer_id = ?" customer-id]]}]]
                done)))

(deftest overlapping-signing-secrets-preserve-legacy-and-modern-membership-events
  (async done
         (check (for [signing-secret [secret secondary-secret]
                      template [(json/parse created-event) (subscription-event modern-subscription)]
                      type ["customer.subscription.created" "customer.subscription.updated" "customer.subscription.deleted"]
                      :let [event (assoc template :type type)
                            body (json/stringify event)]]
                  [(str type " " (:api_version template) " " (if (= secret signing-secret) "primary" "secondary"))
                   {:body body :signature (signature-header body signing-secret)
                    :webhook-secret secret :webhook-secondary-secret secondary-secret}
                   {:status 200 :error nil
                    :writes [(if (= type "customer.subscription.deleted")
                               ["UPDATE members SET subscription_plan = NULL, subscription_product = NULL WHERE stripe_customer_id = ?" customer-id]
                               (if (= "sub_modern" (get-in template [:data :object :id]))
                                 (set-plan "price_member" "prod_member")
                                 (set-plan plan-id product-id)))]}])
                done)))

(deftest overlapping-signing-secrets-reject-unsigned-and-invalid-requests
  (async done
         (check (for [[requests error] [[unsigned-requests "Missing Stripe signature"]
                                        [(conj (wrongly-signed-requests)
                                               ["expired secondary signature" forged-event
                                                (signature-header forged-event secondary-secret (- (now-seconds) 3600))]
                                               ["forged body with secondary signature" forged-event
                                                (signature-header created-event secondary-secret)])
                                         "Invalid Stripe signature"]]
                      [description body signature] requests]
                  [description {:body body :signature signature :webhook-secret secret :webhook-secondary-secret secondary-secret}
                   {:status 400 :error error :writes []}])
                done)))

(def accepted
  {:status 200 :error nil :writes [["UPDATE members SET subscription_plan = ?, subscription_product = ? WHERE stripe_customer_id = ?" plan-id product-id customer-id]]})

(deftest blank-secondary-secret-preserves-primary-verification
  (async done
         (check (mapcat (fn [blank-secret]
                          [[(str (pr-str blank-secret) " primary")
                            {:body created-event :signature (signature-header created-event secret)
                             :webhook-secret secret :webhook-secondary-secret blank-secret}
                            accepted]
                           [(str (pr-str blank-secret) " blank signing")
                            {:body forged-event :signature (signature-header forged-event " ")
                             :webhook-secret secret :webhook-secondary-secret blank-secret}
                            {:status 400 :error "Invalid Stripe signature" :writes []}]])
                        [nil "" " \t"])
                done)))

(deftest secondary-signature-is-accepted-without-a-primary-secret
  (async done
         (check [["secondary only" {:body created-event :signature (signature-header created-event secondary-secret)
                                    :webhook-secondary-secret secondary-secret}
                  accepted]]
                done)))

(defn event [type customer plan-id]
  {:type type :data {:object {:customer customer :plan {:id plan-id :product "prod_1"}}}})

(deftest subscription-statements
  (is (= ["UPDATE members SET subscription_plan = ?, subscription_product = ? WHERE stripe_customer_id = ?" "plan_1" "prod_1" "cus_1"]
         (webhooks/subscription-statement (event "customer.subscription.updated" "cus_1" "plan_1"))))
  (is (= ["UPDATE members SET subscription_plan = NULL, subscription_product = NULL WHERE stripe_customer_id = ?" "cus_1"]
         (webhooks/subscription-statement (event "customer.subscription.deleted" "cus_1" "plan_1"))))
  (doseq [[customer plan-id] [[{:raw "'cus_1'"} "plan_1"]
                              ["cus_1" {:raw "'plan_1'"}]
                              [["cus_1" "cus_2"] "plan_1"]
                              ["cus_1" ["plan_1" "plan_2"]]]]
    (is (thrown-with-msg? js/Error #"Invalid Stripe subscription identifiers"
                          (webhooks/subscription-statement (event "customer.subscription.updated" customer plan-id))))))

(deftest signed-event-commits-membership-and-both-outboxes-together
  (async done
         (let [db (test-db/fresh-db)
               delivered (atom 0)]
           (test-db/exec! db "INSERT INTO members (email, person_name, member_type, stripe_customer_id) VALUES ('a@example.test', 'A', 'developer', ?)" customer-id)
           (tu/finish
            (p/let [signature (signature-header created-event secret)
                    sys {:db db :profile :test :webhook-secrets [secret] :after-webhook #(swap! delivered inc)}
                    first-response (routes/handle sys (tu/request :post "/webhook/stripe" :headers {"stripe-signature" signature} :body created-event))
                    again (routes/handle sys (tu/request :post "/webhook/stripe" :headers {"stripe-signature" signature} :body created-event))]
              (is (= 200 (:status first-response) (:status again)))
              (is (= [{:subscription_plan plan-id :subscription_product product-id}]
                     (test-db/rows db "SELECT subscription_plan, subscription_product FROM members")))
              (is (= [{:event_id "evt_1GhqWAGYL0HLUlSLrxDUV2YW" :delivered_at nil}]
                     (test-db/rows db "SELECT event_id, delivered_at FROM stripe_slack_notifications")))
              (is (= [{:id "evt_1GhqWAGYL0HLUlSLrxDUV2YW" :event_type "customer.subscription.created"}]
                     (test-db/rows db "SELECT id, event_type FROM cashflow_stripe_events")))
              (is (= 2 @delivered)))
            done))))
