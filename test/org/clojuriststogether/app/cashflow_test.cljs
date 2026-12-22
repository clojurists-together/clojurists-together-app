(ns org.clojuriststogether.app.cashflow-test
  (:require [cljs.test :refer [deftest is async]]
            [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.cashflow :as cf]
            [org.clojuriststogether.app.cashflow-xlsx :as xlsx]
            [org.clojuriststogether.app.db :as db]
            [org.clojuriststogether.app.pages.cashflow :as page]
            [org.clojuriststogether.app.stripe :as stripe]
            [org.clojuriststogether.app.test-db :as test-db]
            [org.clojuriststogether.app.zip :as zip]))

(defn epoch [s] (/ (js/Date.parse s) 1000))
(defn instant [s] (js/Date.parse s))
(def member {:id 1 :person_name "A Developer" :member_type "developer" :stripe_customer_id "cus_1"})
(def subscription
  {:id "sub_1" :customer "cus_1" :status "active"
   :current_period_end (epoch "2026-01-31T12:00:00Z")
   :billing_cycle_anchor (epoch "2025-12-31T12:00:00Z")
   :items {:data [{:quantity 2 :plan {:amount 1000 :currency "usd" :interval "month"
                                      :interval_count 1 :usage_type "licensed" :billing_scheme "per_unit"}}]}})

(defn values-for [s & [cancellations opts]]
  (-> (cf/forecast [member] [s] "2026-01" 24 (or cancellations {}) (or opts {})) :rows first :values))

(defn error-type [f]
  (try (f) nil (catch :default e (or (:type (ex-data e)) :error))))

(defn- unescape [s]
  (-> s (str/replace "&lt;" "<") (str/replace "&gt;" ">") (str/replace "&quot;" "\"") (str/replace "&amp;" "&")))

(defn unzip [^js bytes]
  (let [view (js/DataView. (.-buffer bytes) (.-byteOffset bytes) (.-byteLength bytes))
        decoder (js/TextDecoder.)]
    (loop [offset 0 files {}]
      (if (and (< offset (.-length bytes)) (= 0x04034b50 (.getUint32 view offset true)))
        (let [crc (.getUint32 view (+ offset 14) true)
              size (.getUint32 view (+ offset 18) true)
              name-length (.getUint16 view (+ offset 26) true)
              extra (.getUint16 view (+ offset 28) true)
              name (.decode decoder (.subarray bytes (+ offset 30) (+ offset 30 name-length)))
              start (+ offset 30 name-length extra)
              data (.subarray bytes start (+ start size))]
          (is (= crc (zip/crc32 data)) name)
          (recur (+ start size) (assoc files name (.decode decoder data))))
        files))))

(defn sheet-xml [workbook name]
  (let [files (unzip workbook)
        names (map (comp unescape second) (re-seq #"<sheet name=\"([^\"]*)\"" (get files "xl/workbook.xml")))]
    (get files (str "xl/worksheets/sheet" (inc (.indexOf (to-array names) name)) ".xml"))))

(defn sheet-names [workbook]
  (map (comp unescape second) (re-seq #"<sheet name=\"([^\"]*)\"" (get (unzip workbook) "xl/workbook.xml"))))

(defn cell [sheet ref]
  (when-let [[_ attrs body] (re-find (re-pattern (str "<c r=\"" ref "\"([^>]*)>(.*?)</c>")) sheet)]
    (if (str/includes? attrs "inlineStr")
      (unescape (second (re-find #"<t[^>]*>(.*?)</t>" body)))
      {:formula (second (re-find #"<f>(.*?)</f>" body))
       :value (js/parseFloat (second (re-find #"<v>(.*?)</v>" body)))})))

(defn row-attrs [sheet n]
  (second (re-find (re-pattern (str "<row r=\"" n "\"([^>]*)>")) sheet)))

(deftest renewal-dates-and-amounts
  (is (= (epoch "2026-02-28T12:00:00Z") (cf/renewal-date subscription 1)))
  (is (= (epoch "2026-03-31T12:00:00Z") (cf/renewal-date subscription 2)))
  (is (= (repeat 24 2000) (values-for subscription)))
  (let [annual (assoc-in subscription [:items :data 0 :plan :interval] "year")]
    (is (= [2000 2000] (keep-indexed #(when (pos? %2) %2) (values-for annual))))
    (is (= [0 12] (keep-indexed #(when (pos? %2) %1) (values-for annual)))))
  (is (= [2000 0 0] (take 3 (values-for (assoc-in subscription [:items :data 0 :plan :interval_count] 3))))))

(deftest calendar-arithmetic-matches-java-time
  (let [leap (assoc subscription :current_period_end (epoch "2028-02-29T06:30:15Z")
                    :billing_cycle_anchor (epoch "2028-02-29T06:30:15Z"))
        annual (assoc-in leap [:items :data 0 :plan :interval] "year")
        weekly (assoc-in subscription [:items :data 0 :plan :interval] "week")
        daily (assoc-in subscription [:items :data 0 :plan :interval] "day")]
    (is (= (epoch "2028-03-29T06:30:15Z") (cf/renewal-date leap 1)))
    (is (= (epoch "2029-02-28T06:30:15Z") (cf/renewal-date annual 1)))
    (is (= (epoch "2032-02-29T06:30:15Z") (cf/renewal-date annual 4)))
    (is (= (epoch "2026-02-14T12:00:00Z") (cf/renewal-date weekly 2)))
    (is (= (epoch "2026-02-03T12:00:00Z") (cf/renewal-date daily 3)))
    (is (= (epoch "2026-01-31T12:00:00Z") (cf/renewal-date subscription 0)))
    (is (= (epoch "2027-01-31T12:00:00Z") (cf/renewal-date subscription 12)))
    (is (= "2025-11" (cf/plus-months "2026-01" -2)))
    (is (= "2027-12" (cf/plus-months "2026-01" 23)))
    (is (= (epoch "2026-03-01T00:00:00Z") (cf/month-start "2026-03")))
    (is (= "2026-03-15T00:00:00Z" (cf/instant-str (instant "2026-03-15T00:00:00Z"))))
    (is (= "2026-03-15T00:00:00.120Z" (cf/instant-str (instant "2026-03-15T00:00:00.120Z"))))))

(deftest cancellations-trials-and-fees
  (is (every? zero? (values-for (assoc subscription :cancel_at_period_end true))))
  (is (= [2000 0 0] (take 3 (values-for (assoc subscription :cancel_at (epoch "2026-02-01T00:00:00Z"))))))
  (is (= [2000 2000 0] (take 3 (values-for subscription {1 "2026-03"}))))
  (is (= 1870 (first (values-for subscription {} {:fee-percent "5" :fee-fixed "0.30"}))))
  (is (= [nil nil 2000] (take 3 (values-for subscription {} {:as-of (instant "2026-03-01T00:00:00Z")}))))
  (is (= [0 0 2000] (take 3 (values-for (assoc subscription :status "trialing" :trial_end (epoch "2026-03-01T00:00:00Z")))))))

(deftest discounts-and-unsupported
  (is (= 1500 (first (values-for (assoc subscription :discount {:coupon {:duration "forever" :percent_off 25}})))))
  (is (= [1500 2000] (take 2 (values-for (assoc subscription :discount {:end (epoch "2026-02-01T00:00:00Z") :coupon {:duration "repeating" :amount_off 500 :currency "usd"}})))))
  (doseq [s [(assoc subscription :status "past_due")
             (assoc subscription :pause_collection {:behavior "void"})
             (assoc subscription :schedule "sched_1")
             (assoc-in subscription [:items :data 0 :plan :usage_type] "metered")]]
    (let [f (cf/forecast [member] [s] "2026-01" 12 {})]
      (is (empty? (:rows f))) (is (= 1 (count (:warnings f)))))))

(deftest decimal-arithmetic-matches-bigdecimal
  (let [percent (fn [gross p] (cf/charge (-> subscription
                                             (assoc-in [:items :data 0 :quantity] 1)
                                             (assoc-in [:items :data 0 :plan :amount] gross)
                                             (assoc :discount {:coupon {:duration "forever" :percent_off p}}))
                                         (epoch "2026-01-01T00:00:00Z")))
        fallback (fn [gross fee fixed] (cf/estimated-fee subscription "usd" gross {:fee-percent fee :fee-fixed fixed}))
        weekly (fn [amount count interval]
                 (:amount (cf/monthly-amount (-> subscription
                                                 (assoc-in [:items :data 0 :quantity] 1)
                                                 (assoc-in [:items :data 0 :plan :amount] amount)
                                                 (assoc-in [:items :data 0 :plan :interval] interval)
                                                 (assoc-in [:items :data 0 :plan :interval_count] count))
                                             (instant "2026-01-01T00:00:00Z"))))]
    (is (= 876 (percent 1001 12.5)))
    (is (= 2 (percent 2 25)))
    (is (= 7 (percent 10 33.5)))
    (is (= 666 (percent 999 33.333)))
    (is (= 88 (fallback 1999 "2.9" "0.30")))
    (is (= 1 (fallback 10 "5" "0")))
    (is (= 51 (fallback 2001 "2.5" "0.005")))
    (is (= 1 (cf/estimated-fee subscription "jpy" 10 {:fee-percent "5" :fee-fixed "0.4"})))
    (is (= 434812500000 (weekly 1000 1 "week")))
    (is (= 434812500000 (weekly 2000 2 "week")))
    (is (= 3043687500 (weekly 7 1 "week")))
    (is (= 3043687500 (weekly 1 1 "day")))
    (is (= 48264187500 (weekly 333 3 "week")))
    (is (= 16666666667 (weekly 2000 12 "month")))
    (is (= "0.30" (cf/decimal "0.30")))
    (is (= "5" (cf/decimal "05")))
    (is (= "0.5" (cf/decimal ".5")))
    (is (= "-1.50" (cf/decimal "-1.50")))
    (is (= "100" (cf/decimal "1e2")))
    (is (= 1 (cf/decimal-compare "100.0000000000000001" "100")))
    (is (= 0 (cf/decimal-compare "100.00" 100)))
    (is (= "1,234,567.89" (cf/format-major "usd" 123456789)))
    (is (= "-1.50" (cf/format-major "usd" -150)))
    (is (= "1,500.00" (cf/format-major "jpy" 1500)))
    (is (= "1500.00" (cf/format-major "jpy" 1500 false)))
    (is (= "20.01" (cf/format-monthly "usd" (* 2000.5 cf/monthly-scale))))
    (is (= "166.67" (cf/format-monthly "usd" 1666666666667)))
    (is (= "60" (cf/major-str "usd" 6000)))
    (is (= "60.5" (cf/major-str "usd" 6050)))
    (is (= "60.05" (cf/major-str "usd" 6005)))
    (is (= "-0.3" (cf/major-str "usd" -30)))
    (is (= "6000" (cf/major-str "jpy" 6000)))))

(deftest forecast-input-validation
  (let [now (instant "2026-01-01T00:00:00Z")
        options (page/options {"fee" "2.90" "fixed" ".3" "cancel-7" "2026-05"} now)]
    (is (= 24 (:horizon (page/options {} now))))
    (is (= "2026-01" (:start (page/options {} now))))
    (is (= {:fee-percent "2.90" :fee-fixed "0.3" :cancellations {7 "2026-05"}}
           (select-keys options [:fee-percent :fee-fixed :cancellations])))
    (doseq [params [{"years" "0"} {"year" "not-a-year"} {"fee" "101"} {"fixed" "-1"}
                    {"cancel-1" "2026-99"} {"cancel-1" "2028-01"} {"cancel-x" "2026-02"}
                    {"fee" "100.0000001"} {"year" "2026.5"}]]
      (is (= ::page/invalid (error-type #(page/options params now))) (pr-str params)))))

(defn- seed-snapshot! [d subscriptions as-of]
  (test-db/exec! d "UPDATE cashflow_stripe_snapshot SET requested_start='2025-01-01', history_start='2025-01-01', as_of=?, synced_at=?, reconciled_at=? WHERE id=1"
                 as-of as-of as-of)
  (doseq [s subscriptions]
    (test-db/exec! d "INSERT INTO cashflow_stripe_subscriptions (id, data) VALUES (?, ?)" (:id s) (js/JSON.stringify (clj->js s)))))

(deftest page-and-export
  (async done
         (let [d (test-db/fresh-db)
               sys {:db d}]
           (test-db/exec! d "INSERT INTO members (id, person_name, organization_name, member_type, stripe_customer_id) VALUES (1, 'A Person', 'Example & Co', 'company', 'cus_1')")
           (seed-snapshot! d [subscription] "2026-03-15T00:00:00.000Z")
           (-> (p/let [result (page/handler sys false {:query-params {"year" "2026"}})
                       export (page/handler sys true {:query-params {"year" "2026"}})
                       invalid (page/handler sys false {:query-params {"years" "9"}})]
                 (is (= 200 (:status result)))
                 (is (= "text/html; charset=utf-8" (get-in result [:headers "Content-Type"])))
                 (is (str/starts-with? (:body result) "<html lang=\"en\">"))
                 (is (str/includes? (:body result) "href=\"https://dashboard.stripe.com/customers/cus_1\""))
                 (is (str/includes? (:body result) "Example &amp; Co"))
                 (is (str/includes? (:body result) "$20 MRR"))
                 (is (str/includes? (:body result) "Stripe snapshot: 2026-03-15T00:00:00Z"))
                 (is (str/includes? (:body result) "<th class=\"month-current\" scope=\"col\">Mar<br><small>Current forecast</small></th>"))
                 (is (str/includes? (:body result) "<input id=\"cancel-1\" type=\"month\" name=\"cancel-1\" aria-label=\"First month without receipts for Example &amp; Co\" min=\"2026-03\" max=\"2027-12\" value=\"\">"))
                 (is (= 200 (:status export)))
                 (is (= "attachment; filename=clojurists-together-cashflow.xlsx" (get-in export [:headers "Content-Disposition"])))
                 (is (instance? js/Uint8Array (:body export)))
                 (is (= ["Cashflow" "Assumptions"] (sheet-names (:body export))))
                 (is (= "2026-03-15T00:00:00Z" (cell (sheet-xml (:body export) "Assumptions") "B2")))
                 (is (= 400 (:status invalid)))
                 (is (str/starts-with? (:body invalid) "Use a valid year")))
               (p/catch (fn [e] (is (nil? e) (str e))))
               (p/finally done)))))

(deftest actuals-and-current-month-projection
  (let [now (instant "2026-03-15T00:00:00Z")
        opts {:as-of now :fee-percent "5"}
        receipt (fn [date net customer]
                  {:created (epoch date) :net net :currency "usd" :customer customer :customer-name "Former company"})
        history [(receipt "2026-01-20T00:00:00Z" 1800 "cus_1")
                 (receipt "2026-02-01T00:00:00Z" 1810 "cus_1")
                 (receipt "2026-03-10T00:00:00Z" 1820 "cus_1")
                 (receipt "2026-01-10T00:00:00Z" 9000 "cus_former")]
        f (-> (cf/forecast [member] [subscription] "2026-01" 5 {1 "2026-03"} opts)
              (cf/with-actuals [member] history))
        developer (first (filter #(= 1 (:id %)) (:rows f)))
        other (first (filter #(= "other" (:type %)) (:rows f)))]
    (is (= [1800 1810 3720 1900 1900] (:baseline developer)))
    (is (= [1800 1810 1820 0 0] (:values developer)))
    (is (= [9000 0 0 0 0] (:values other)))
    (is (= "Actual" (cf/month-kind f "2026-02")))
    (is (= "Forecast" (cf/month-kind f "2026-03")))
    (is (= [10800 1810 1820 0 0] (cf/total (:rows f) :values 5)))
    (let [workbook (xlsx/workbook f now)
          sheet (sheet-xml workbook "Cashflow")
          assumptions (sheet-xml workbook "Assumptions")]
      (is (= "2026-01 Actual" (cell sheet "C1")))
      (is (= "2026-03 Forecast" (cell sheet "E1")))
      (is (= {:formula "SUM(C4:C5)" :value 108} (cell sheet "C3")))
      (is (= "Developer members" (cell sheet "A4")))
      (is (= "Other subscription receipts" (cell sheet "A5")))
      (is (= {:formula nil :value 18} (cell sheet "C4")))
      (is (= {:formula nil :value 90} (cell sheet "C5")))
      (is (str/includes? (row-attrs sheet 4) "outlineLevel=\"1\""))
      (is (str/includes? (row-attrs sheet 5) "outlineLevel=\"1\""))
      (is (not (str/includes? (row-attrs sheet 3) "outlineLevel")))
      (is (str/includes? sheet "<pane xSplit=\"2\" ySplit=\"1\" topLeftCell=\"C2\" activePane=\"bottomRight\" state=\"frozen\"/>"))
      (is (str/includes? sheet "<outlinePr summaryBelow=\"0\"/>"))
      (is (= "2026-03-15T00:00:00Z" (cell assumptions "B2")))
      (is (= {:formula nil :value 5} (cell assumptions "B5")))
      (is (= "A Developer (member 1)" (cell assumptions "A10")))
      (is (= "2026-03" (cell assumptions "B10"))))))

(deftest stripe-actual-payment-normalization
  (let [charge {:paid true :status "succeeded" :created 100 :currency "usd"
                :customer {:id "cus_1" :name "Customer"}
                :invoice {:subscription "sub_old"}
                :balance_transaction {:currency "usd" :amount 1000 :net 970 :fee 30}}]
    (is (= {:customer "cus_1" :customer-name "Customer" :subscription "sub_old"
            :created 100 :currency "usd" :net 970 :gross 1000 :fee 30 :charge-currency "usd"} (stripe/charge-receipt charge)))
    (is (nil? (stripe/charge-receipt (assoc charge :paid false))))
    (is (nil? (stripe/charge-receipt (assoc charge :invoice nil))))
    (is (thrown-with-msg? ExceptionInfo #"no recorded Stripe fee"
                          (stripe/charge-receipt (assoc charge :balance_transaction nil))))))

(deftest named-linked-subscription-warnings
  (let [s (-> subscription
              (assoc :status "past_due" :customer-name "Company & Co" :livemode true)
              (assoc-in [:items :data 0 :plan :interval] "year")
              (assoc-in [:items :data 0 :plan :amount] 12000))
        now (instant "2026-01-01T00:00:00Z")
        f (cf/forecast [member] [s] "2026-01" 12 {} {:as-of now})
        warning (first (:warnings f))
        html (page/page f {:start "2026-01" :horizon 12} now)]
    (is (= "Company & Co" (:name warning)))
    (is (= (* 2000 cf/monthly-scale) (get-in warning [:monthly :amount])))
    (is (= "https://dashboard.stripe.com/subscriptions/sub_1" (:url warning)))
    (is (str/includes? html "Company &amp; Co"))
    (is (str/includes? html "USD 20.00/month"))
    (is (str/includes? html "href=\"https://dashboard.stripe.com/subscriptions/sub_1\""))
    (is (nil? (cf/monthly-amount (assoc-in s [:items :data 0 :plan :amount] nil) now)))
    (is (str/includes? (cell (sheet-xml (xlsx/workbook f now) "Assumptions") "B10")
                       "status past_due; USD 20.00/month before fees; Billing amount: USD 240; Expected due: No due date set; https://dashboard.stripe.com/subscriptions/sub_1"))))

(deftest member-fee-estimates
  (let [payment (fn [created gross fee] {:customer "cus_1" :created created :gross gross :fee fee :currency "usd" :charge-currency "usd"})
        models (cf/fee-models [(payment 1 2000 150) (payment 2 2000 60)
                               (payment 3 2000 70) (payment 4 4000 100)
                               (assoc (payment 5 2000 90) :charge-currency "eur")])
        opts {:fee-models models :fee-percent "5" :fee-fixed "0.30"}]
    (is (= 3 (count (get models ["cus_1" "usd"]))))
    (is (= 65 (cf/estimated-fee subscription "usd" 2000 opts)))
    (is (= 100 (cf/estimated-fee subscription "usd" 4000 opts)))
    (is (= 173 (cf/estimated-fee subscription "usd" 6000 opts)))
    (is (= 130 (cf/estimated-fee (assoc subscription :customer "new") "usd" 2000 opts)))
    (is (= 130 (cf/estimated-fee subscription "eur" 2000 opts)))
    (is (= 0 (cf/estimated-fee subscription "usd" 0 opts)))
    (is (= 1935 (first (values-for subscription {} opts))))
    (let [assumptions (sheet-xml (xlsx/workbook (cf/forecast [member] [subscription] "2026-01" 3 {} opts) 0) "Assumptions")]
      (is (= "A Developer fee history (USD)" (cell assumptions "A10")))
      (is (= "3 payments; gross 80; fees 2.3" (cell assumptions "B10")))
      (is (= {:formula nil :value 0.3} (cell assumptions "B6"))))))

(deftest excluded-billing-amounts-and-dates
  (let [now (instant "2026-01-01T00:00:00Z")
        manual (assoc subscription :collection_method "send_invoice" :days_until_due 30)
        billing (cf/billing-details manual now)
        unpaid (assoc subscription :status "past_due" :latest_invoice
                      {:status "open" :amount_due 2000 :amount_remaining 500 :currency "usd"
                       :created (epoch "2025-12-01T12:00:00Z")
                       :due_date (epoch "2025-12-31T12:00:00Z")
                       :next_payment_attempt (epoch "2026-01-05T12:00:00Z")})]
    (is (= 2000 (:amount billing)))
    (is (= "2026-03-02" (:due billing)))
    (is (= "Expected due" (:due-label billing)))
    (is (= {:amount 500 :currency "usd" :amount-label "Latest unpaid invoice"
            :due "2025-12-31" :due-label "Due" :next-attempt "2026-01-05" :invoice-date "2025-12-01"}
           (cf/billing-details unpaid now)))
    (is (nil? (:due (cf/billing-details (assoc-in unpaid [:latest_invoice :due_date] nil) now))))
    (is (= "No further renewal scheduled" (:due-note (cf/billing-details (assoc manual :cancel_at_period_end true) now))))
    (is (nil? (:due (cf/billing-details (assoc manual :schedule "sched_1") now))))))

(deftest manual-collection-renewals
  (let [s (-> subscription
              (assoc :collection_method "send_invoice" :days_until_due 30
                     :current_period_end (epoch "2027-06-20T00:00:00Z")
                     :billing_cycle_anchor (epoch "2026-06-20T00:00:00Z")
                     :latest_invoice {:status "void" :amount_remaining 1200000})
              (assoc-in [:items :data 0 :quantity] 1)
              (assoc-in [:items :data 0 :plan :amount] 1200000)
              (assoc-in [:items :data 0 :plan :interval] "year"))
        opts {:as-of (instant "2026-11-25T00:00:00Z") :fee-percent "5"}
        f (cf/forecast [member] [s] "2026-01" 24 {} opts)
        row (first (:rows f))]
    (is (empty? (:warnings f)))
    (is (= 0 (nth (:values row) 17)))
    (is (= 1140000 (nth (:values row) 18)))
    (is (= 1140000 (reduce + (keep identity (:values row)))))
    (is (= 0 (nth (values-for s {1 "2027-07"} opts) 18)))
    (is (= 0 (reduce + (keep identity (values-for (assoc s :cancel_at_period_end true) {} opts)))))
    (is (= 1140000 (nth (values-for (assoc s :days_until_due 0) {} opts) 17)))
    (let [december (assoc s :current_period_end (epoch "2026-12-20T00:00:00Z"))]
      (is (= 1140000 (nth (values-for december {} opts) 12)))
      (is (zero? (nth (values-for december {} opts) 11))))))

(deftest terminal-release-schedules-continue-renewing
  (let [end (:current_period_end subscription)
        schedule {:status "active" :end_behavior "release"
                  :current_phase {:start_date (- end 1000) :end_date end}
                  :phases [{:start_date (- end 1000) :end_date end}]}
        s (assoc subscription :schedule schedule)]
    (is (= (values-for subscription) (values-for s)))
    (is (= "2026-01-31" (:due (cf/billing-details s (instant "2026-01-01T00:00:00Z")))))
    (is (empty? (:rows (cf/forecast [member] [(assoc-in s [:schedule :end_behavior] "cancel")]
                                    "2026-01" 12 {}))))
    (is (empty? (:rows (cf/forecast [member] [(update-in s [:schedule :phases] conj {:start_date end :end_date (+ end 1000)})]
                                    "2026-01" 12 {}))))
    (is (= [2000 0 0] (take 3 (values-for s {1 "2026-02"}))))))

(deftest member-monthly-recurring-revenue
  (let [annual (-> subscription
                   (assoc-in [:items :data 0 :plan :interval] "year")
                   (assoc-in [:items :data 0 :plan :amount] 600000)
                   (assoc-in [:items :data 0 :quantity] 1))
        f (cf/forecast [member] [annual subscription] "2026-01" 24 {1 "2026-02"} {})]
    (is (= (* 52000 cf/monthly-scale) (:mrr (first (:rows f)))))
    (is (= "$520 MRR" (page/mrr-label "usd" (:mrr (first (:rows f))))))
    (is (= (* 39000 cf/monthly-scale)
           (:mrr (first (:rows (cf/forecast [member]
                                            (map #(assoc % :discount {:coupon {:duration "forever" :percent_off 25}}) [annual subscription])
                                            "2026-01" 24 {})))))))
  (is (= "$501 MRR" (page/mrr-label "usd" (* 50050 cf/monthly-scale))))
  (is (= "$500 MRR" (page/mrr-label "usd" (dec (* 50050 cf/monthly-scale)))))
  (is (= "$1,235 MRR" (page/mrr-label "usd" (* 123456 cf/monthly-scale))))
  (is (= "EUR 12 MRR" (page/mrr-label "eur" (* 1200 cf/monthly-scale))))
  (is (= "$0 MRR" (page/mrr-label "usd" 0)))
  (is (= "MRR unavailable" (page/mrr-label "usd" nil)))
  (let [f (-> (cf/forecast [member] [] "2026-01" 12 {})
              (cf/with-actuals [member] [{:customer "cus_1" :created (epoch "2026-01-01T00:00:00Z") :currency "usd" :net 2000}]))]
    (is (= 0 (:mrr (first (:rows f)))))))

(deftest subscription-state-on-historical-rows
  (let [company (assoc member :member_type "company" :organization_name "Example company")
        now (instant "2026-03-15T00:00:00Z")
        opts {:as-of now :start "2026-01" :horizon 3}
        history [{:customer "cus_1" :created (epoch "2026-01-20T00:00:00Z") :currency "usd" :net 1800}]]
    (doseq [[status label] [["active" nil] ["past_due" "Past due"] ["canceled" "Canceled"]
                            ["unpaid" "Unpaid"] ["trialing" "Trialing"]]]
      (let [s (assoc subscription :status status :trial_end (epoch "2026-03-31T12:00:00Z"))
            f (-> (cf/forecast [company] [s] (:start opts) 3 {} opts)
                  (cf/with-actuals [company] history))
            row (first (:rows f))
            html (page/page f opts now)]
        (is (= label (:subscription-state row)))
        (is (= 1800 (first (:values row))))
        (is (= (boolean label) (str/includes? html "class=\"member-status\"")))
        (when label (is (str/includes? html (str ">" label "</small>"))))
        (when (= status "canceled")
          (is (= [1800 0 0] (:values row)))
          (is (zero? (:mrr row)))
          (is (empty? (:warnings f))))
        (is (= (str "Example company" (when label (str " — " label)))
               (cell (sheet-xml (xlsx/workbook f now) "Cashflow") "A5")))))))

(deftest subscription-state-prefers-current-subscriptions
  (let [canceled (assoc subscription :id "sub_old" :status "canceled")]
    (is (nil? (cf/subscription-state [canceled subscription])))
    (is (= "Past due" (cf/subscription-state [canceled (assoc subscription :status "past_due")])))
    (is (= "Past due" (cf/subscription-state [subscription (assoc subscription :status "past_due")])))
    (is (= "Cancellation scheduled" (cf/subscription-state [(assoc subscription :cancel_at_period_end true)])))
    (is (= "Cancellation scheduled" (cf/subscription-state [(assoc subscription :cancel_at 1800000000)])))
    (is (= "Canceled" (cf/subscription-state [(assoc canceled :cancel_at_period_end true)])))))

(deftest stripe-loads-ended-subscriptions-for-status
  (async done
         (let [original js/globalThis.fetch]
           (set! js/globalThis.fetch
                 (fn [url _]
                   (let [url (js/URL. url)]
                     (is (= "/v1/subscriptions" (.-pathname url)))
                     (is (= "all" (.get (.-searchParams url) "status")))
                     (js/Promise.resolve
                      (js/Response. (js/JSON.stringify (clj->js {:data [(assoc subscription :status "canceled")] :has_more false})))))))
           (-> (p/let [subscriptions (stripe/subscriptions {:secret-key "sk_test"})]
                 (is (= "canceled" (:status (first subscriptions)))))
               (p/catch (fn [e] (is (nil? e) (str e))))
               (p/finally (fn [_ _] (set! js/globalThis.fetch original) (done)))))))

(deftest zip-crc
  (is (= 0xCBF43926 (zip/crc32 (.encode (js/TextEncoder.) "123456789")))))
