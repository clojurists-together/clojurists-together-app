(ns org.clojuriststogether.app.stripe-billing-test
  (:require [cljs.test :refer [deftest is async]]
            [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.html :as html]
            [org.clojuriststogether.app.pages.auth :as auth]
            [org.clojuriststogether.app.routes :as routes]
            [org.clojuriststogether.app.spec :as spec]
            [org.clojuriststogether.app.test-util :as tu]))

(def sys {:stripe {:secret-key "sk_test_local_only"} :profile :test})

(defn with-stripe
  "Answers Stripe API calls with (respond request), recording requests with decoded params."
  [respond run]
  (tu/with-fetch
    (fn [{:keys [url] :as request}]
      (let [url (js/URL. url)]
        {:body (respond {:path (.-pathname url)})}))
    (fn [requests]
      (run (fn []
             (mapv (fn [{:keys [url method headers body]}]
                     (let [url (js/URL. url)]
                       {:method method
                        :path (.-pathname url)
                        :query (dissoc (tu/decode-form (subs (.-search url) 1)) "limit")
                        :params (tu/decode-form body)
                        :api-version (get headers "Stripe-Version")}))
                   @requests))))))

(deftest checkout-creates-flexible-subscriptions-with-current-api
  (async done
         (tu/finish
          (with-stripe
            (constantly {:id "cs_test_membership" :object "checkout.session" :url "https://checkout.stripe.test/session"})
            (fn [requests]
              (p/do
                (p/doseq [price-id ["price_membership" "plan_legacy" "plan_legacy-monthly" "plan_legacy_monthly" "plan_x?expand[]=customer"]]
                  (p/let [session (auth/checkout-session sys "cus_member" price-id "https://example.test/success" "https://example.test/cancel")]
                    (is (= 303 (:status (auth/checkout-response session))))
                    (is (= "https://checkout.stripe.test/session" (get-in (auth/checkout-response session) [:headers "Location"])))
                    (is (= {:method "POST"
                            :path "/v1/checkout/sessions"
                            :query {}
                            :api-version "2026-11-18.endive"
                            :params {"customer" "cus_member"
                                     "mode" "subscription"
                                     "line_items[0][price]" price-id
                                     "line_items[0][quantity]" "1"
                                     "subscription_data[billing_mode][type]" "flexible"
                                     "success_url" "https://example.test/success"
                                     "cancel_url" "https://example.test/cancel"}}
                           (last (requests))))))
                (p/let [_ (auth/checkout-session sys "cus_member" "price_default")]
                  (is (= "https://www.clojuriststogether.org/signup-success/"
                         (get-in (last (requests)) [:params "success_url"])))
                  (is (= (get-in (last (requests)) [:params "success_url"])
                         (get-in (last (requests)) [:params "cancel_url"])))))))
          done)))

(defn recurring-price [id]
  {:id id :object "price" :active true :product "prod_membership"
   :billing_scheme "per_unit" :type "recurring" :unit_amount 4000 :currency "usd"
   :nickname "Monthly" :recurring {:interval "month" :interval_count 1 :usage_type "licensed"}})

(def product {:id "prod_membership" :object "product" :name "Developer membership"})

(def request (tu/request :get "/manage"))

(deftest legacy-and-modern-prices-render-in-all-membership-views
  (async done
         (tu/finish
          (with-stripe
            (fn [{:keys [path]}]
              (cond
                (= path "/v1/products/prod_membership") product
                (= path "/v1/products") {:object "list" :data [product] :has_more false :url "/v1/products"}
                (= path "/v1/prices") {:object "list" :data [(recurring-price "plan_legacy") (assoc (recurring-price "price_modern") :metadata {"public" "true"})
                                                             (assoc (recurring-price "price_private") :metadata {"public" "false"})
                                                             (assoc (recurring-price "price_metered") :recurring {:usage_type "metered"})
                                                             (assoc (recurring-price "price_tiered") :billing_scheme "tiered" :unit_amount nil)]
                                       :has_more false :url "/v1/prices"}
                :else (recurring-price (last (str/split path #"/")))))
            (fn [requests]
              (p/do
                (p/doseq [price-id ["plan_legacy" "price_modern"]]
                  (p/let [price (auth/retrieve-price sys price-id)
                          product (auth/retrieve-product sys "prod_membership")
                          current (auth/current-plan sys price-id)]
                    (is (= {:id price-id :interval "month" :interval-count 1 :amount 4000 :currency "usd" :product "prod_membership"}
                           (auth/price->map price)))
                    (is (str/includes? (html/render (auth/selected-plan-summary price product)) "every month"))
                    (is (str/includes? (html/render current) "Developer membership"))
                    (is (str/includes? (html/render current) "$40"))))
                (p/let [rendered (p/then (auth/display-plans sys request) html/render)]
                  (is (str/includes? rendered "plan_legacy"))
                  (is (str/includes? rendered "price_modern"))
                  (is (not (str/includes? rendered "price_private")))
                  (is (not (str/includes? rendered "price_metered")))
                  (is (not (str/includes? rendered "price_tiered")))
                  (is (= {"active" "true" "type" "recurring"} (:query (last (requests)))))
                  (is (every? #(str/starts-with? (:path %) "/v1/pr") (requests)))))))
          done)))

(deftest unsupported-price-shapes-are-rejected-before-rendering
  (async done
         (tu/finish
          (p/doseq [price [(assoc (recurring-price "price_oneoff") :recurring nil)
                           (assoc (recurring-price "price_tiered") :unit_amount nil :billing_scheme "tiered")
                           (assoc-in (recurring-price "price_metered") [:recurring :usage_type] "metered")]]
            (with-stripe
              (constantly price)
              (fn [_]
                (-> (auth/retrieve-price sys (:id price))
                    (p/then (fn [_] (is false "accepted an unsupported price")))
                    (p/catch (fn [e] (is (= 422 (get-in (ex-data e) [:response :status])))))))))
          done)))

(deftest unknown-prices-are-not-found
  (async done
         (tu/finish
          (tu/with-fetch
            (constantly {:status 404 :body {:error {:type "invalid_request_error" :message "No such price"}}})
            (fn [_]
              (-> (auth/retrieve-price sys "price_missing")
                  (p/then (fn [_] (is false)))
                  (p/catch (fn [e]
                             (is (= 422 (get-in (ex-data e) [:response :status])))
                             (is (= "<h1>Plan not found</h1>" (get-in (ex-data e) [:response :body]))))))))
          done)))

(deftest registration-and-subscribe-identifiers-accept-prices-and-legacy-plans
  (doseq [id ["price_123abc" "plan_123abc" "plan_legacy-monthly" "plan_legacy_monthly"
              "price_a/b" "plan_x?expand[]=customer"]]
    (is (spec/plan-id? id)))
  (doseq [id [nil "" "  " "price_" "plan_" "price_  " "plan_\t" "prod_abc" "custom-monthly"
              ["price_abc"] {:raw "price_abc"}]]
    (is (not (spec/plan-id? id)))))

(deftest registration-routes-preserve-custom-legacy-plan-ids
  (async done
         (tu/finish
          (with-stripe
            (fn [{:keys [path]}]
              (if (= path "/v1/products/prod_membership")
                product
                (recurring-price (js/decodeURIComponent (last (str/split path #"/"))))))
            (fn [requests]
              (p/doseq [[path id] (for [path ["/register/developer" "/register/company"]
                                         id ["plan_legacy-monthly2" "plan_legacy_monthly2" "plan_x?expand[]=customer"]]
                                     [path id])]
                (p/let [response (routes/handle (assoc sys :db nil)
                                                (tu/request :get path :query (str "plan=" (js/encodeURIComponent id))))]
                  (is (= 200 (:status response)))
                  (is (str/includes? (:body response) (str "value=\"" (html/escape id) "\"")))
                  (is (some #(= (str "/v1/prices/" (js/encodeURIComponent id)) (:path %)) (requests)))))))
          done)))

(deftest membership-picker-groups-and-orders-by-monthly-cost
  (async done
         (let [products [{:id "prod_company" :object "product" :name "Company tier" :metadata {"member_type" "company"}}
                         {:id "prod_high" :object "product" :name "Higher developer tier" :metadata {"member_type" "developer"}}
                         {:id "prod_low" :object "product" :name "Lower developer tier" :metadata {"member_type" "developer"}}
                         {:id "prod_unknown" :object "product" :name "Unclassified tier"}]
               prices [(assoc (recurring-price "price_company") :product "prod_company" :unit_amount 5000)
                       (assoc (recurring-price "price_high") :product "prod_high" :unit_amount 2000)
                       (-> (recurring-price "price_annual")
                           (assoc :product "prod_low" :unit_amount 12000)
                           (assoc-in [:recurring :interval] "year"))
                       (assoc (recurring-price "price_monthly") :product "prod_low" :unit_amount 1000)
                       (assoc (recurring-price "price_hidden") :product "prod_high" :unit_amount 1 :metadata {"public" "false"})
                       (assoc (recurring-price "price_unknown") :product "prod_unknown")]]
           (tu/finish
            (with-stripe
              (fn [{:keys [path]}]
                {:object "list" :data (if (= path "/v1/products") products prices) :has_more false :url path})
              (fn [_]
                (p/let [rendered (p/then (auth/display-plans sys request) html/render)]
                  (let [labels ["Developer memberships" "Lower developer tier" "price_monthly" "price_annual"
                                "Higher developer tier" "Company memberships" "Company tier" "Other memberships" "Unclassified tier"]
                        positions (mapv #(.indexOf rendered %) labels)]
                    (is (every? #(<= 0 %) positions))
                    (is (apply < positions))
                    (is (not (str/includes? rendered "price_hidden")))))))
            done))))
