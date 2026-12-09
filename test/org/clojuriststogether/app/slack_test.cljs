(ns org.clojuriststogether.app.slack-test
  (:require [cljs.test :refer [deftest is testing async]]
            [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.json :as json]
            [org.clojuriststogether.app.slack :as slack]
            [org.clojuriststogether.app.test-db :as test-db]))

(def subscription
  {:id "sub_example" :customer "cus_example" :status "active" :cancel_at_period_end false :cancel_at nil
   :items {:data [{:quantity 1 :current_period_end 1798761600
                   :price {:id "price_annual" :nickname "Annual" :product "prod_company"
                           :currency "usd" :unit_amount 120000 :recurring {:interval "year" :interval_count 1}}}]}})

(defn event [type object previous]
  {:id "evt_example" :type (str "customer.subscription." type) :livemode true
   :data {:object object :previous_attributes previous}})

(def stripe {:secret-key "sk_test_example"})

(defn test-async [done f]
  (-> (p/do (f))
      (p/catch (fn [e] (is (nil? e) (str (ex-message e)))))
      (p/finally (fn [& _] (done)))))

(defn with-fetch [handler f]
  (let [original (.-fetch js/globalThis)]
    (set! (.-fetch js/globalThis)
          (fn [url init]
            (p/let [[status body] (handler (str url) init)]
              (js/Response. (if (string? body) body (json/stringify body)) #js {:status status}))))
    (p/finally (p/do (f)) (fn [& _] (set! (.-fetch js/globalThis) original)))))

(defn stripe-handler [objects]
  (fn [url _]
    (let [[_ kind] (re-find #"^https://api\.stripe\.com/v1/(customers|prices|products)/" url)]
      (if-let [object (get objects (keyword kind))]
        [200 object]
        [404 {:error {:type "invalid_request_error" :message "No such object"}}]))))

(defn insert-member! [d {:keys [person_name organization_name email stripe_customer_id]}]
  (test-db/exec! d "INSERT INTO members (person_name,organization_name,email,member_type,stripe_customer_id) VALUES (?,?,?,?,?)"
                 person_name organization_name email "company" stripe_customer_id))

(def acme {:customers {:name "Acme Corporation" :email "billing@acme.example"}
           :products {:name "Corporate membership"}})

(def local-member {:person_name "Local Person" :organization_name "Local Company"
                   :email "local@example.org" :stripe_customer_id "cus_example"})

(defn rendered
  ([e] (rendered e acme [local-member]))
  ([e objects members]
   (let [d (test-db/fresh-db)]
     (doseq [member members] (insert-member! d member))
     (with-fetch (stripe-handler objects) #(slack/message {:db d :stripe stripe} e)))))

(def amount-cases
  [["usd" :unit_amount 120000 1 "USD 1,200.00" "USD 1200"]
   ["usd" :unit_amount 120000 3 "USD 3,600.00" "USD 3600 (quantity 3)"]
   ["usd" :unit_amount 120000 1000 "USD 1,200,000.00" "USD 1200000 (quantity 1000)"]
   ["usd" :unit_amount 0 1 "USD 0.00" "USD 0"]
   ["usd" :unit_amount 0 3 "USD 0.00" "USD 0 (quantity 3)"]
   ["usd" :unit_amount 0 1000 "USD 0.00" "USD 0 (quantity 1000)"]
   ["usd" :unit_amount 1 1 "USD 0.01" "USD 0.01"]
   ["usd" :unit_amount 1 3 "USD 0.03" "USD 0.03 (quantity 3)"]
   ["usd" :unit_amount 1 1000 "USD 10.00" "USD 10 (quantity 1000)"]
   ["usd" :unit_amount 99 1 "USD 0.99" "USD 0.99"]
   ["usd" :unit_amount 99 3 "USD 2.97" "USD 2.97 (quantity 3)"]
   ["usd" :unit_amount 99 1000 "USD 990.00" "USD 990 (quantity 1000)"]
   ["usd" :unit_amount 1234567 1 "USD 12,345.67" "USD 12345.67"]
   ["usd" :unit_amount 1234567 3 "USD 37,037.01" "USD 37037.01 (quantity 3)"]
   ["usd" :unit_amount 1234567 1000 "USD 12,345,670.00" "USD 12345670 (quantity 1000)"]
   ["usd" :unit_amount -500 1 "USD -5.00" "USD -5"]
   ["usd" :unit_amount -500 3 "USD -15.00" "USD -15 (quantity 3)"]
   ["usd" :unit_amount -500 1000 "USD -5,000.00" "USD -5000 (quantity 1000)"]
   ["usd" :amount 2500 1 "USD 25.00" "USD 25"]
   ["usd" :amount 2500 3 "USD 75.00" "USD 75 (quantity 3)"]
   ["usd" :amount 2500 1000 "USD 25,000.00" "USD 25000 (quantity 1000)"]
   ["usd" :unit_amount_decimal "120000" 1 "USD 1,200.00" "USD 1200"]
   ["usd" :unit_amount_decimal "120000" 3 "USD 3,600.00" "USD 3600 (quantity 3)"]
   ["usd" :unit_amount_decimal "120000" 1000 "USD 1,200,000.00" "USD 1200000 (quantity 1000)"]
   ["usd" :unit_amount_decimal "1.5" 1 "USD 0.015" "USD 0.015"]
   ["usd" :unit_amount_decimal "1.5" 3 "USD 0.045" "USD 0.045 (quantity 3)"]
   ["usd" :unit_amount_decimal "1.5" 1000 "USD 15.00" "USD 15 (quantity 1000)"]
   ["usd" :unit_amount_decimal "0.5" 1 "USD 0.005" "USD 0.005"]
   ["usd" :unit_amount_decimal "0.5" 3 "USD 0.015" "USD 0.015 (quantity 3)"]
   ["usd" :unit_amount_decimal "0.5" 1000 "USD 5.00" "USD 5 (quantity 1000)"]
   ["usd" :unit_amount_decimal "123.4567" 1 "USD 1.234567" "USD 1.234567"]
   ["usd" :unit_amount_decimal "123.4567" 3 "USD 3.703701" "USD 3.703701 (quantity 3)"]
   ["usd" :unit_amount_decimal "123.4567" 1000 "USD 1,234.567" "USD 1234.567 (quantity 1000)"]
   ["usd" :unit_amount_decimal "1000000.000" 1 "USD 10,000.00" "USD 10000"]
   ["usd" :unit_amount_decimal "1000000.000" 3 "USD 30,000.00" "USD 30000 (quantity 3)"]
   ["usd" :unit_amount_decimal "1000000.000" 1000 "USD 10,000,000.00" "USD 10000000 (quantity 1000)"]
   ["usd" :unit_amount_decimal "0.0001" 1 "USD 0.000001" "USD 0.000001"]
   ["usd" :unit_amount_decimal "0.0001" 3 "USD 0.000003" "USD 0.000003 (quantity 3)"]
   ["usd" :unit_amount_decimal "0.0001" 1000 "USD 0.001" "USD 0.001 (quantity 1000)"]
   ["usd" :unit_amount_decimal "12.300" 1 "USD 0.123" "USD 0.123"]
   ["usd" :unit_amount_decimal "12.300" 3 "USD 0.369" "USD 0.369 (quantity 3)"]
   ["usd" :unit_amount_decimal "12.300" 1000 "USD 123.00" "USD 123 (quantity 1000)"]
   ["usd" :unit_amount_decimal "1E+3" 1 "USD 10.00" "USD 10"]
   ["usd" :unit_amount_decimal "1E+3" 3 "USD 30.00" "USD 30 (quantity 3)"]
   ["usd" :unit_amount_decimal "1E+3" 1000 "USD 10,000.00" "USD 10000 (quantity 1000)"]
   ["usd" :unit_amount_decimal "1e2" 1 "USD 1.00" "USD 1"]
   ["usd" :unit_amount_decimal "1e2" 3 "USD 3.00" "USD 3 (quantity 3)"]
   ["usd" :unit_amount_decimal "1e2" 1000 "USD 1,000.00" "USD 1000 (quantity 1000)"]
   ["usd" :unit_amount_decimal "123456789012.123456789012" 1 "USD 1,234,567,890.12123456789012" "USD 1234567890.12123456789012"]
   ["usd" :unit_amount_decimal "123456789012.123456789012" 3 "USD 3,703,703,670.36370370367036" "USD 3703703670.36370370367036 (quantity 3)"]
   ["usd" :unit_amount_decimal "123456789012.123456789012" 1000 "USD 1,234,567,890,121.23456789012" "USD 1234567890121.23456789012 (quantity 1000)"]
   ["usd" :unit_amount_decimal "0" 1 "USD 0.00" "USD 0"]
   ["usd" :unit_amount_decimal "0" 3 "USD 0.00" "USD 0 (quantity 3)"]
   ["usd" :unit_amount_decimal "0" 1000 "USD 0.00" "USD 0 (quantity 1000)"]
   ["jpy" :unit_amount 120000 1 "JPY 120,000" "JPY 120000"]
   ["jpy" :unit_amount 120000 3 "JPY 360,000" "JPY 360000 (quantity 3)"]
   ["jpy" :unit_amount 120000 1000 "JPY 120,000,000" "JPY 120000000 (quantity 1000)"]
   ["jpy" :unit_amount 0 1 "JPY 0" "JPY 0"]
   ["jpy" :unit_amount 0 3 "JPY 0" "JPY 0 (quantity 3)"]
   ["jpy" :unit_amount 0 1000 "JPY 0" "JPY 0 (quantity 1000)"]
   ["jpy" :unit_amount 1 1 "JPY 1" "JPY 1"]
   ["jpy" :unit_amount 1 3 "JPY 3" "JPY 3 (quantity 3)"]
   ["jpy" :unit_amount 1 1000 "JPY 1,000" "JPY 1000 (quantity 1000)"]
   ["jpy" :unit_amount 99 1 "JPY 99" "JPY 99"]
   ["jpy" :unit_amount 99 3 "JPY 297" "JPY 297 (quantity 3)"]
   ["jpy" :unit_amount 99 1000 "JPY 99,000" "JPY 99000 (quantity 1000)"]
   ["jpy" :unit_amount 1234567 1 "JPY 1,234,567" "JPY 1234567"]
   ["jpy" :unit_amount 1234567 3 "JPY 3,703,701" "JPY 3703701 (quantity 3)"]
   ["jpy" :unit_amount 1234567 1000 "JPY 1,234,567,000" "JPY 1234567000 (quantity 1000)"]
   ["jpy" :unit_amount -500 1 "JPY -500" "JPY -500"]
   ["jpy" :unit_amount -500 3 "JPY -1,500" "JPY -1500 (quantity 3)"]
   ["jpy" :unit_amount -500 1000 "JPY -500,000" "JPY -500000 (quantity 1000)"]
   ["jpy" :amount 2500 1 "JPY 2,500" "JPY 2500"]
   ["jpy" :amount 2500 3 "JPY 7,500" "JPY 7500 (quantity 3)"]
   ["jpy" :amount 2500 1000 "JPY 2,500,000" "JPY 2500000 (quantity 1000)"]
   ["jpy" :unit_amount_decimal "120000" 1 "JPY 120,000" "JPY 120000"]
   ["jpy" :unit_amount_decimal "120000" 3 "JPY 360,000" "JPY 360000 (quantity 3)"]
   ["jpy" :unit_amount_decimal "120000" 1000 "JPY 120,000,000" "JPY 120000000 (quantity 1000)"]
   ["jpy" :unit_amount_decimal "1.5" 1 "JPY 1.5" "JPY 1.5"]
   ["jpy" :unit_amount_decimal "1.5" 3 "JPY 4.5" "JPY 4.5 (quantity 3)"]
   ["jpy" :unit_amount_decimal "1.5" 1000 "JPY 1,500" "JPY 1500 (quantity 1000)"]
   ["jpy" :unit_amount_decimal "0.5" 1 "JPY 0.5" "JPY 0.5"]
   ["jpy" :unit_amount_decimal "0.5" 3 "JPY 1.5" "JPY 1.5 (quantity 3)"]
   ["jpy" :unit_amount_decimal "0.5" 1000 "JPY 500" "JPY 500 (quantity 1000)"]
   ["jpy" :unit_amount_decimal "123.4567" 1 "JPY 123.4567" "JPY 123.4567"]
   ["jpy" :unit_amount_decimal "123.4567" 3 "JPY 370.3701" "JPY 370.3701 (quantity 3)"]
   ["jpy" :unit_amount_decimal "123.4567" 1000 "JPY 123,456.7" "JPY 123456.7 (quantity 1000)"]
   ["jpy" :unit_amount_decimal "1000000.000" 1 "JPY 1,000,000" "JPY 1000000"]
   ["jpy" :unit_amount_decimal "1000000.000" 3 "JPY 3,000,000" "JPY 3000000 (quantity 3)"]
   ["jpy" :unit_amount_decimal "1000000.000" 1000 "JPY 1,000,000,000" "JPY 1000000000 (quantity 1000)"]
   ["jpy" :unit_amount_decimal "0.0001" 1 "JPY 0.0001" "JPY 0.0001"]
   ["jpy" :unit_amount_decimal "0.0001" 3 "JPY 0.0003" "JPY 0.0003 (quantity 3)"]
   ["jpy" :unit_amount_decimal "0.0001" 1000 "JPY 0.1" "JPY 0.1 (quantity 1000)"]
   ["jpy" :unit_amount_decimal "12.300" 1 "JPY 12.3" "JPY 12.3"]
   ["jpy" :unit_amount_decimal "12.300" 3 "JPY 36.9" "JPY 36.9 (quantity 3)"]
   ["jpy" :unit_amount_decimal "12.300" 1000 "JPY 12,300" "JPY 12300 (quantity 1000)"]
   ["jpy" :unit_amount_decimal "1E+3" 1 "JPY 1,000" "JPY 1000"]
   ["jpy" :unit_amount_decimal "1E+3" 3 "JPY 3,000" "JPY 3000 (quantity 3)"]
   ["jpy" :unit_amount_decimal "1E+3" 1000 "JPY 1,000,000" "JPY 1000000 (quantity 1000)"]
   ["jpy" :unit_amount_decimal "1e2" 1 "JPY 100" "JPY 100"]
   ["jpy" :unit_amount_decimal "1e2" 3 "JPY 300" "JPY 300 (quantity 3)"]
   ["jpy" :unit_amount_decimal "1e2" 1000 "JPY 100,000" "JPY 100000 (quantity 1000)"]
   ["jpy" :unit_amount_decimal "123456789012.123456789012" 1 "JPY 123,456,789,012.123456789012" "JPY 123456789012.123456789012"]
   ["jpy" :unit_amount_decimal "123456789012.123456789012" 3 "JPY 370,370,367,036.370370367036" "JPY 370370367036.370370367036 (quantity 3)"]
   ["jpy" :unit_amount_decimal "123456789012.123456789012" 1000 "JPY 123,456,789,012,123.456789012" "JPY 123456789012123.456789012 (quantity 1000)"]
   ["jpy" :unit_amount_decimal "0" 1 "JPY 0" "JPY 0"]
   ["jpy" :unit_amount_decimal "0" 3 "JPY 0" "JPY 0 (quantity 3)"]
   ["jpy" :unit_amount_decimal "0" 1000 "JPY 0" "JPY 0 (quantity 1000)"]
   ["kwd" :unit_amount 120000 1 "KWD 120.000" "KWD 120"]
   ["kwd" :unit_amount 120000 3 "KWD 360.000" "KWD 360 (quantity 3)"]
   ["kwd" :unit_amount 120000 1000 "KWD 120,000.000" "KWD 120000 (quantity 1000)"]
   ["kwd" :unit_amount 0 1 "KWD 0.000" "KWD 0"]
   ["kwd" :unit_amount 0 3 "KWD 0.000" "KWD 0 (quantity 3)"]
   ["kwd" :unit_amount 0 1000 "KWD 0.000" "KWD 0 (quantity 1000)"]
   ["kwd" :unit_amount 1 1 "KWD 0.001" "KWD 0.001"]
   ["kwd" :unit_amount 1 3 "KWD 0.003" "KWD 0.003 (quantity 3)"]
   ["kwd" :unit_amount 1 1000 "KWD 1.000" "KWD 1 (quantity 1000)"]
   ["kwd" :unit_amount 99 1 "KWD 0.099" "KWD 0.099"]
   ["kwd" :unit_amount 99 3 "KWD 0.297" "KWD 0.297 (quantity 3)"]
   ["kwd" :unit_amount 99 1000 "KWD 99.000" "KWD 99 (quantity 1000)"]
   ["kwd" :unit_amount 1234567 1 "KWD 1,234.567" "KWD 1234.567"]
   ["kwd" :unit_amount 1234567 3 "KWD 3,703.701" "KWD 3703.701 (quantity 3)"]
   ["kwd" :unit_amount 1234567 1000 "KWD 1,234,567.000" "KWD 1234567 (quantity 1000)"]
   ["kwd" :unit_amount -500 1 "KWD -0.500" "KWD -0.5"]
   ["kwd" :unit_amount -500 3 "KWD -1.500" "KWD -1.5 (quantity 3)"]
   ["kwd" :unit_amount -500 1000 "KWD -500.000" "KWD -500 (quantity 1000)"]
   ["kwd" :amount 2500 1 "KWD 2.500" "KWD 2.5"]
   ["kwd" :amount 2500 3 "KWD 7.500" "KWD 7.5 (quantity 3)"]
   ["kwd" :amount 2500 1000 "KWD 2,500.000" "KWD 2500 (quantity 1000)"]
   ["kwd" :unit_amount_decimal "120000" 1 "KWD 120.000" "KWD 120"]
   ["kwd" :unit_amount_decimal "120000" 3 "KWD 360.000" "KWD 360 (quantity 3)"]
   ["kwd" :unit_amount_decimal "120000" 1000 "KWD 120,000.000" "KWD 120000 (quantity 1000)"]
   ["kwd" :unit_amount_decimal "1.5" 1 "KWD 0.0015" "KWD 0.0015"]
   ["kwd" :unit_amount_decimal "1.5" 3 "KWD 0.0045" "KWD 0.0045 (quantity 3)"]
   ["kwd" :unit_amount_decimal "1.5" 1000 "KWD 1.500" "KWD 1.5 (quantity 1000)"]
   ["kwd" :unit_amount_decimal "0.5" 1 "KWD 0.0005" "KWD 0.0005"]
   ["kwd" :unit_amount_decimal "0.5" 3 "KWD 0.0015" "KWD 0.0015 (quantity 3)"]
   ["kwd" :unit_amount_decimal "0.5" 1000 "KWD 0.500" "KWD 0.5 (quantity 1000)"]
   ["kwd" :unit_amount_decimal "123.4567" 1 "KWD 0.1234567" "KWD 0.1234567"]
   ["kwd" :unit_amount_decimal "123.4567" 3 "KWD 0.3703701" "KWD 0.3703701 (quantity 3)"]
   ["kwd" :unit_amount_decimal "123.4567" 1000 "KWD 123.4567" "KWD 123.4567 (quantity 1000)"]
   ["kwd" :unit_amount_decimal "1000000.000" 1 "KWD 1,000.000" "KWD 1000"]
   ["kwd" :unit_amount_decimal "1000000.000" 3 "KWD 3,000.000" "KWD 3000 (quantity 3)"]
   ["kwd" :unit_amount_decimal "1000000.000" 1000 "KWD 1,000,000.000" "KWD 1000000 (quantity 1000)"]
   ["kwd" :unit_amount_decimal "0.0001" 1 "KWD 0.0000001" "KWD 0.0000001"]
   ["kwd" :unit_amount_decimal "0.0001" 3 "KWD 0.0000003" "KWD 0.0000003 (quantity 3)"]
   ["kwd" :unit_amount_decimal "0.0001" 1000 "KWD 0.0001" "KWD 0.0001 (quantity 1000)"]
   ["kwd" :unit_amount_decimal "12.300" 1 "KWD 0.0123" "KWD 0.0123"]
   ["kwd" :unit_amount_decimal "12.300" 3 "KWD 0.0369" "KWD 0.0369 (quantity 3)"]
   ["kwd" :unit_amount_decimal "12.300" 1000 "KWD 12.300" "KWD 12.3 (quantity 1000)"]
   ["kwd" :unit_amount_decimal "1E+3" 1 "KWD 1.000" "KWD 1"]
   ["kwd" :unit_amount_decimal "1E+3" 3 "KWD 3.000" "KWD 3 (quantity 3)"]
   ["kwd" :unit_amount_decimal "1E+3" 1000 "KWD 1,000.000" "KWD 1000 (quantity 1000)"]
   ["kwd" :unit_amount_decimal "1e2" 1 "KWD 0.100" "KWD 0.1"]
   ["kwd" :unit_amount_decimal "1e2" 3 "KWD 0.300" "KWD 0.3 (quantity 3)"]
   ["kwd" :unit_amount_decimal "1e2" 1000 "KWD 100.000" "KWD 100 (quantity 1000)"]
   ["kwd" :unit_amount_decimal "123456789012.123456789012" 1 "KWD 123,456,789.012123456789012" "KWD 123456789.012123456789012"]
   ["kwd" :unit_amount_decimal "123456789012.123456789012" 3 "KWD 370,370,367.036370370367036" "KWD 370370367.036370370367036 (quantity 3)"]
   ["kwd" :unit_amount_decimal "123456789012.123456789012" 1000 "KWD 123,456,789,012.123456789012" "KWD 123456789012.123456789012 (quantity 1000)"]
   ["kwd" :unit_amount_decimal "0" 1 "KWD 0.000" "KWD 0"]
   ["kwd" :unit_amount_decimal "0" 3 "KWD 0.000" "KWD 0 (quantity 3)"]
   ["kwd" :unit_amount_decimal "0" 1000 "KWD 0.000" "KWD 0 (quantity 1000)"]])

(def date-cases
  [[1798761600 "2027-01-01 00:00 UTC"]
   [1801440000 "2027-02-01 00:00 UTC"]
   [0 "1970-01-01 00:00 UTC"]
   [-1 "1969-12-31 23:59 UTC"]
   [1.9 "1970-01-01 00:00 UTC"]
   [253402300799 "9999-12-31 23:59 UTC"]
   [253402300800 "+10000-01-01 00:00 UTC"]
   [-62135596800 "0001-01-01 00:00 UTC"]
   [-62135596801 "0001-12-31 23:59 UTC"]
   [-62198755200 "0002-01-01 00:00 UTC"]
   [951782400 "2000-02-29 00:00 UTC"]])

(deftest cancellation-notifies-when-requested-and-when-final
  (is (= :cancellation-scheduled (slack/notification-kind (event "updated" (assoc subscription :cancel_at_period_end true) {:cancel_at_period_end false}))))
  (is (= :cancellation-scheduled (slack/notification-kind (event "updated" (assoc subscription :cancel_at 1798761600) {:cancel_at nil}))))
  (is (= :cancellation-scheduled (slack/notification-kind (event "updated" (assoc subscription :cancel_at 1798761600) {:cancel_at 1798761500}))))
  (is (= :cancellation-reversed (slack/notification-kind (event "updated" subscription {:cancel_at_period_end true :cancel_at 1798761600}))))
  (is (= :cancelled (slack/notification-kind (event "deleted" (assoc subscription :status "canceled") {}))))
  (is (= :created (slack/notification-kind (event "created" subscription {}))))
  (is (= :updated (slack/notification-kind (event "updated" subscription {:items {:data []}}))))
  (is (nil? (slack/notification-kind (event "updated" subscription {:metadata {}}))))
  (is (nil? (slack/notification-kind (event "updated" (assoc subscription :cancel_at_period_end true) {:status "active"})))))

(deftest routine-renewals-do-not-notify
  (let [previous-item (assoc (get-in subscription [:items :data 0])
                             :id "si_example" :current_period_start 1796083200)
        renewed-item (assoc previous-item :current_period_start 1798761600 :current_period_end 1801440000)
        renewed (assoc-in subscription [:items :data] [renewed-item])
        previous {:items {:data [previous-item]} :latest_invoice "in_previous"}
        renewal (event "updated" renewed previous)]
    (is (nil? (slack/notification-kind renewal)))
    (testing "routine renewals never enter the Slack outbox"
      (is (nil? (slack/enqueue-statement renewal))))
    (testing "meaningful changes during a renewal still notify"
      (doseq [changed [(assoc-in renewed [:items :data 0 :quantity] 2)
                       (assoc-in renewed [:items :data 0 :price :id] "price_monthly")
                       (assoc-in renewed [:items :data 0 :discounts] ["di_example"])
                       (assoc-in renewed [:items :data] [])]]
        (is (= :updated (slack/notification-kind (event "updated" changed previous))))))
    (is (= :updated (slack/notification-kind (event "updated" (assoc renewed :status "past_due")
                                                    (assoc previous :status "active")))))
    (is (= :cancellation-scheduled
           (slack/notification-kind (event "updated" (assoc renewed :cancel_at_period_end true)
                                           (assoc previous :cancel_at_period_end false)))))
    (is (= :cancellation-reversed
           (slack/notification-kind (event "updated" renewed (assoc previous :cancel_at_period_end true)))))))

(deftest enqueue-statement-stores-the-event-snapshot
  (let [e (assoc (event "created" subscription {}) :created 1798761600 :api_version "2026-11-18.endive" :request {:id "req_x"})
        [sql id payload & more] (slack/enqueue-statement e)]
    (is (str/includes? sql "ON CONFLICT (event_id) DO NOTHING"))
    (is (= "evt_example" id))
    (is (nil? more))
    (is (= (select-keys e [:id :type :created :livemode :data]) (json/parse payload))))
  (is (thrown-with-msg? js/Error #"Invalid Stripe notification event ID"
                        (slack/enqueue-statement (assoc (event "created" subscription {}) :id "evt_bad id"))))
  (is (nil? (slack/enqueue-statement {:id "evt_charge" :type "charge.succeeded" :data {:object {:id "ch_example"}}}))))

(deftest payment-status-transitions-have-specific-headings
  (async done
         (test-async done
                     #(p/let [m (rendered (event "updated" (assoc subscription :status "past_due") {:status "active"}))
                              recovered (rendered (event "updated" subscription {:status "past_due"}))
                              trial-ended (rendered (event "updated" subscription {:status "trialing"}))
                              membership (rendered (event "updated" (assoc subscription :status "past_due") {:items {:data []}}))]
                        (is (= "*Payment failed — subscription past due*" (get-in m [:attachments 0 :blocks 0 :text :text])))
                        (is (str/starts-with? (get-in m [:attachments 0 :fallback]) "Payment failed — subscription past due\n"))
                        (is (= "*Payment recovered — subscription active*" (get-in recovered [:attachments 0 :blocks 0 :text :text])))
                        (is (str/starts-with? (get-in recovered [:attachments 0 :fallback]) "Payment recovered — subscription active\n"))
                        (is (= "*Trial ended — subscription active*" (get-in trial-ended [:attachments 0 :blocks 0 :text :text])))
                        (is (= "*Subscription membership changed*" (get-in membership [:attachments 0 :blocks 0 :text :text])))))))

(deftest corporate-message-separates-customer-product-and-plan
  (async done
         (test-async done
                     #(p/let [m (rendered (event "created" subscription {}))]
                        (doseq [text ["New subscription" "Acme Corporation" "billing@acme.example" "Corporate membership" "Annual" "USD 1200 per year"]]
                          (is (str/includes? (get-in m [:attachments 0 :fallback]) text)))
                        (is (= "rich_text" (get-in m [:attachments 0 :blocks 1 :type])))
                        (is (= "*Amount*\nUSD 1,200.00" (get-in m [:attachments 0 :blocks 2 :fields 2 :text])))
                        (is (str/includes? (get-in m [:attachments 0 :blocks 3 :elements 0 :text]) "https://dashboard.stripe.com/subscriptions/sub_example"))))))

(deftest scheduled-cancellation-includes-the-effective-date
  (async done
         (test-async done
                     #(p/let [m (rendered (event "updated" (assoc subscription :cancel_at_period_end true) {:cancel_at_period_end false}))]
                        (is (str/includes? (get-in m [:attachments 0 :fallback]) "Subscription cancellation scheduled"))
                        (is (str/includes? (get-in m [:attachments 0 :fallback]) "remains active until 2027-01-01 00:00 UTC"))
                        (is (= "#E59D23" (get-in m [:attachments 0 :color])))
                        (is (str/includes? (get-in m [:attachments 0 :blocks 3 :text :text]) "<!date^1798761600^{date_long_pretty} at {time}|"))))))

(deftest quantities-currencies-intervals-and-legacy-plans
  (async done
         (test-async done
                     #(p/do
                        (p/doseq [[currency amount qty recurring expected]
                                  [["usd" 500 2 {:interval "month" :interval_count 3} "USD 10 every 3 months (quantity 2)"]
                                   ["jpy" 1200 1 {:interval "month"} "JPY 1200 per month"]
                                   ["kwd" 1234 1 {:interval "year"} "KWD 1.234 per year"]]]
                          (p/let [s (assoc-in subscription [:items :data 0] {:quantity qty :price {:id "price_x" :product "prod_x" :currency currency
                                                                                                   :unit_amount amount :recurring recurring}})
                                  m (rendered (event "created" s {}))]
                            (is (str/includes? (get-in m [:attachments 0 :fallback]) expected))))
                        (p/let [s (-> subscription (dissoc :items) (assoc :plan {:id "legacy" :nickname "Monthly" :product "prod_x" :currency "usd" :unit_amount 500 :interval "month"}))
                                m (rendered (event "deleted" s {}))]
                          (is (str/includes? (get-in m [:attachments 0 :fallback]) "Monthly — USD 5 per month")))))))

(deftest amounts-match-the-java-formatting
  (async done
         (test-async done
                     #(p/doseq [[currency k amount quantity expected-amount expected-summary] amount-cases]
                        (p/let [s (assoc subscription
                                         :customer {:id "cus_example" :name "Customer"}
                                         :items {:data [{:quantity quantity
                                                         :price {:id "price_x" :product {:id "prod_x" :name "Product"} :currency currency k amount}}]})
                                m (rendered (event "created" s {}) {} [])]
                          (is (= (str "*Amount*\n" expected-amount) (get-in m [:attachments 0 :blocks 2 :fields 2 :text])))
                          (is (= (str "New subscription\nCustomer\nProduct — price_x — " expected-summary) (get-in m [:attachments 0 :fallback]))))))))

(deftest dates-match-the-java-formatting
  (async done
         (test-async done
                     #(p/doseq [[seconds expected] date-cases]
                        (p/let [changed (assoc-in subscription [:items :data 0 :current_trial] {:start_date seconds :end_date seconds})
                                m (rendered (event "updated" changed {:items (:items subscription)}))]
                          (is (str/includes? (get-in m [:attachments 0 :fallback]) (str "Trial: " expected " to " expected))))))))

(deftest display-names-cannot-inject-slack-mentions
  (async done
         (test-async done
                     #(p/let [m (rendered (event "created" subscription {}) {:customers {:name "<!channel>"} :products {:name "<evil>"}} [])]
                        (is (= "rich_text" (get-in m [:attachments 0 :blocks 1 :type])))
                        (is (= "<!channel>" (get-in m [:attachments 0 :blocks 1 :elements 0 :elements 0 :text])))))))

(deftest existing-new-customer-notification-is-preserved
  (async done
         (test-async done
                     #(let [e {:id "evt_customer" :type "customer.created" :livemode true
                               :data {:object {:id "cus_example" :name "Named Customer" :email "customer@example.org"}}}]
                        (p/let [m (rendered e)]
                          (is (= :customer-created (slack/notification-kind e)))
                          (is (str/includes? (get-in m [:attachments 0 :fallback]) "New customer\nNamed Customer (customer@example.org)"))
                          (is (str/includes? (get-in m [:attachments 0 :blocks 2 :elements 0 :text]) "customers/cus_example")))))))

(deftest readable-bounded-private-change-details
  (async done
         (test-async done
                     #(p/let [e (event "updated" (assoc subscription :status "past_due" :future_setting {:secret "private-new"}
                                                        :cancellation_details {:comment "private-comment"})
                                       {:status "active" :future_setting {:secret "private-old"}
                                        :cancellation_details {:comment "old-comment"}})
                              m (rendered e)
                              text (pr-str m)
                              long-name (apply str (repeat 5000 "<&>"))
                              changed (-> subscription
                                          (assoc-in [:items :data 0 :price :nickname] long-name)
                                          (assoc-in [:items :data 0 :quantity] 2))
                              long-message (rendered (event "updated" changed {:items (:items subscription)})
                                                     {:customers {:name long-name} :products {:name long-name}} [])]
                        (doseq [expected ["What changed" "Status: Active → Past due" "future_setting: Changed (details withheld)" "View event in Stripe"]]
                          (is (str/includes? text expected)))
                        (doseq [private ["private-new" "private-old" "private-comment" "old-comment"]]
                          (is (not (str/includes? text private))))
                        (let [blocks (get-in long-message [:attachments 0 :blocks])]
                          (is (< (count blocks) 50))
                          (is (<= (count (get-in long-message [:attachments 0 :fallback])) 8000))
                          (doseq [block blocks]
                            (when-let [text (get-in block [:text :text])]
                              (is (<= (count text) 3000)))
                            (doseq [field (:fields block)] (is (<= (count (:text field)) 2000))))
                          (is (not (str/includes? (apply str (keep (fn [block] (get-in block [:text :text])) blocks)) "<&>"))))))))

(deftest item-settings-are-visible-and-private-data-are-omitted
  (async done
         (test-async done
                     #(p/let [changed (assoc-in subscription [:items :data 0 :discounts] [{:id "di_new" :metadata {:secret "private-discount"}}])
                              m (rendered (event "updated" changed {:items (:items subscription)}))]
                        (is (str/includes? (get-in m [:attachments 0 :fallback]) "di_new"))
                        (is (not (str/includes? (pr-str m) "private-discount")))))))

(deftest routine-private-updates-never-enter-outbox
  (doseq [[field value] [[:metadata {:private "x"}] [:default_payment_method "pm_new"]
                         [:cancellation_details {:comment "private"}] [:latest_invoice "in_new"]]]
    (is (nil? (slack/enqueue-statement (event "updated" (assoc subscription field value) {field nil}))))))

(deftest malformed-item-settings-never-dump-values
  (async done
         (test-async done
                     #(p/let [changed (-> subscription
                                          (assoc-in [:items :data 0 :discounts] [{:id "private-token" :metadata {:secret "private-metadata"}}])
                                          (assoc-in [:items :data 0 :billing_thresholds] {:usage_gte 10 :secret "private-threshold"}))
                              m (rendered (event "updated" changed {:items (:items subscription)}))]
                        (doseq [private ["private-token" "private-metadata" "private-threshold"]]
                          (is (not (str/includes? (pr-str m) private))))
                        (is (str/includes? (pr-str m) "usage_gte"))))))

(deftest modern-item-trial-dates-are-readable
  (async done
         (test-async done
                     #(p/let [changed (assoc-in subscription [:items :data 0 :current_trial]
                                                {:start_date 1798761600 :end_date 1801440000 :metadata {:secret "private-trial"}})
                              m (rendered (event "updated" changed {:items (:items subscription)}))]
                        (is (str/includes? (get-in m [:attachments 0 :fallback]) "Subscription item trial changed"))
                        (is (str/includes? (get-in m [:attachments 0 :fallback]) "Trial: 2027-01-01 00:00 UTC to 2027-02-01 00:00 UTC"))
                        (is (not (str/includes? (pr-str m) "private-trial")))))))

(deftest item-trial-offer-changes-are-visible
  (async done
         (test-async done
                     #(p/let [before (assoc-in subscription [:items :data 0 :current_trial]
                                               {:start_date 1798761600 :end_date 1801440000 :trial_offer "offer_a"})
                              after (assoc-in before [:items :data 0 :current_trial :trial_offer] "offer_b")
                              m (rendered (event "updated" after {:items (:items before)}))]
                        (is (str/includes? (get-in m [:attachments 0 :fallback]) "offer_a"))
                        (is (str/includes? (get-in m [:attachments 0 :fallback]) "offer_b"))))))

(deftest slack-must-answer-ok
  (async done
         (test-async done
                     #(let [requests (atom [])
                            reply (atom [200 "ok\n"])
                            url "https://hooks.slack.com/services/T000/B000/secret"
                            outcome (fn [] (-> (slack/send-message! url {:text "hi"}) (p/then (constantly :sent)) (p/catch ex-data)))]
                        (with-fetch (fn [url init] (swap! requests conj [url init]) @reply)
                          (fn []
                            (p/let [sent (outcome)
                                    _ (reset! reply [200 "invalid_payload"])
                                    rejected (outcome)
                                    _ (reset! reply [302 "ok"])
                                    redirected (outcome)
                                    _ (reset! reply [500 "ok"])
                                    failed (outcome)]
                              (is (= :sent sent))
                              (is (= {:status 200} rejected))
                              (is (= {:status 302} redirected))
                              (is (= {:status 500} failed))
                              (let [[sent-url ^js init] (first @requests)]
                                (is (= url sent-url))
                                (is (= "POST" (.-method init)))
                                (is (= "manual" (.-redirect init)))
                                (is (instance? js/AbortSignal (.-signal init)))
                                (is (= "application/json" (aget (.-headers init) "Content-Type")))
                                (is (= {:text "hi"} (json/parse (.-body init))))))))))))

(deftest only-slack-incoming-webhook-urls-are-valid
  (is (slack/valid-webhook-url? "https://hooks.slack.com/services/T000/B000/secret"))
  (doseq [url [nil "" "http://hooks.slack.com/services/T000/B000/secret"
               "https://hooks.slack.com/services/T000/B000/secret?x=1"
               "https://hooks.slack.com/services/T000/B000/secret/extra"
               "https://hooks.slack.com.evil.example/services/T000/B000/secret"
               "https://hooks.slack.com/services/T000/B000"]]
    (is (false? (slack/valid-webhook-url? url)) (pr-str url))))
