(ns org.clojuriststogether.app.cashflow
  (:require [clojure.string :as str]))

(def assumptions
  "Actuals are successful Stripe subscription payments less recorded Stripe fees, by payment month in UTC. Forecast renewals deduct estimated fees and assume successful payment with unchanged plans and quantities. Annual payments appear in their payment or renewal month. Manual-collection renewals are expected on the renewal date plus the invoice payment terms. Refunds, disputes, payments outside Stripe, separately billed fees and expenses are excluded; payout timing is ignored.")

(def timing "Completed months show actuals. The current month is a full-month forecast: receipts collected so far plus upcoming renewals. Later months show forecast renewals. Cancellation scenarios only affect future receipts.")

(def fee-method "Future fees use each member's three most recent payments in the same currency from the last 12 months. Matching payment amounts use the average recorded fee; changed amounts use the weighted effective rate. Members without usable history use the fallback percentage and fixed fee. Actuals always use recorded fees.")

(def monthly-scale 100000000)

(defn- big [x] (js/BigInt x))

(defn- pow10 [n] (js/BigInt (str "1" (apply str (repeat n "0")))))

(defn- round-half-up [n d]
  (let [negative? (< n (big 0))
        n (if negative? (- n) n)
        q (/ (+ (* (big 2) n) d) (* (big 2) d))]
    (js/Number (if negative? (- q) q))))

(defn- decimal-parts [x]
  (let [[match sign whole fraction exponent] (re-matches #"([+-]?)(\d*)(?:\.(\d*))?(?:[eE]([+-]?\d+))?" (str x))
        digits (str whole fraction)]
    (when (or (nil? match) (empty? digits))
      (throw (ex-info (str "Invalid decimal " x) {})))
    (let [scale (- (count fraction) (if exponent (js/parseInt exponent 10) 0))
          unscaled (cond-> (big digits) (= "-" sign) (-))]
      (if (neg? scale)
        {:unscaled (* unscaled (pow10 (- scale))) :scale 0}
        {:unscaled unscaled :scale scale}))))

(defn decimal [x]
  (let [{:keys [unscaled scale]} (decimal-parts x)
        negative? (< unscaled (big 0))
        digits (str (if negative? (- unscaled) unscaled))
        digits (str (apply str (repeat (- (inc scale) (count digits)) "0")) digits)
        point (- (count digits) scale)]
    (str (when negative? "-") (subs digits 0 point) (when (pos? scale) (str "." (subs digits point))))))

(defn decimal-compare [a b]
  (let [a (decimal-parts a) b (decimal-parts b)
        scale (max (:scale a) (:scale b))
        x (* (:unscaled a) (pow10 (- scale (:scale a))))
        y (* (:unscaled b) (pow10 (- scale (:scale b))))]
    (cond (< x y) -1 (> x y) 1 :else 0)))

(defn- pad [n width] (.padStart (str n) width "0"))

(defn month [year month-value] (str (pad year 4) "-" (pad month-value 2)))

(defn month-year [ym] (js/parseInt (subs ym 0 4) 10))

(defn month-value [ym] (js/parseInt (subs ym 5 7) 10))

(defn plus-months [ym n]
  (let [total (+ (* 12 (month-year ym)) (dec (month-value ym)) n)]
    (month (js/Math.floor (/ total 12)) (inc (mod total 12)))))

(defn month-start [ym]
  (/ (js/Date.UTC (month-year ym) (dec (month-value ym)) 1) 1000))

(defn month-of [seconds] (subs (.toISOString (js/Date. (* 1000 seconds))) 0 7))

(defn current-month [ms] (month-of (js/Math.floor (/ ms 1000))))

(defn utc-date [seconds] (subs (.toISOString (js/Date. (* 1000 seconds))) 0 10))

(defn instant-str [ms]
  (str/replace (.toISOString (js/Date. ms)) ".000Z" "Z"))

(defn- length-of-month [year month-value]
  (.getUTCDate (js/Date. (js/Date.UTC year month-value 0))))

(defn- day-of-month [seconds] (.getUTCDate (js/Date. (* 1000 seconds))))

(defn- plus-days [seconds n] (+ seconds (* 86400 n)))

(defn- with-day-of-month [seconds day]
  (+ seconds (* 86400 (- day (day-of-month seconds)))))

(defn- plus-calendar-months [seconds n]
  (let [d (js/Date. (* 1000 seconds))
        time (mod seconds 86400)
        total (+ (* 12 (.getUTCFullYear d)) (.getUTCMonth d) n)
        year (js/Math.floor (/ total 12))
        month-value (inc (mod total 12))
        day (min (.getUTCDate d) (length-of-month year month-value))]
    (+ (/ (js/Date.UTC year (dec month-value) day) 1000) time)))

(defn continuing-schedule? [s]
  (let [schedule (:schedule s)
        final-end (:end_date (last (:phases schedule)))
        current-end (get-in schedule [:current_phase :end_date])]
    (and (map? schedule) (= "active" (:status schedule))
         (= "release" (:end_behavior schedule))
         (number? final-end) (= final-end current-end)
         (number? (:current_period_end s)) (<= final-end (:current_period_end s)))))

(defn unsupported [s]
  (cond
    (not (#{"active" "trialing"} (:status s))) (str "status " (:status s))
    (:pause_collection s) "paused collection"
    (and (:schedule s) (not (continuing-schedule? s))) "subscription schedule with future or unknown changes"
    (:pending_update s) "pending plan change"
    (seq (get-in s [:discount :coupon :applies_to :products])) "product-specific coupon"
    (= "once" (get-in s [:discount :coupon :duration])) "one-time coupon requires invoice review"
    (:billing_thresholds s) "billing thresholds"
    (nil? (:current_period_end s)) "missing next renewal"
    (empty? (get-in s [:items :data])) "missing subscription items"
    (some (fn [item]
            (let [p (:plan item)]
              (or (nil? (:amount p))
                  (not (#{"day" "week" "month" "year"} (:interval p)))
                  (not (pos? (or (:interval_count p) 0)))
                  (not= "licensed" (:usage_type p))
                  (not= "per_unit" (:billing_scheme p))
                  (:transform_usage p) (:billing_thresholds item))))
          (get-in s [:items :data])) "unsupported usage or pricing"
    (> (count (set (map #(select-keys (:plan %) [:interval :interval_count :currency])
                        (get-in s [:items :data])))) 1) "mixed billing intervals or currencies"
    (and (:discount s) (nil? (get-in s [:discount :coupon]))) "missing coupon details"))

(defn renewal-date [s n]
  (let [start (if (= "trialing" (:status s))
                (or (:trial_end s) (:current_period_end s))
                (:current_period_end s))
        p (get-in s [:items :data 0 :plan])
        step (* n (:interval_count p))
        anchor (or (:billing_cycle_anchor s) start)
        date (case (:interval p)
               "day" (plus-days start step)
               "week" (plus-days start (* 7 step))
               "month" (plus-calendar-months start step)
               "year" (plus-calendar-months start (* 12 step)))]
    (if (or (zero? n) (#{"day" "week"} (:interval p)))
      date
      (let [d (js/Date. (* 1000 date))]
        (with-day-of-month date (min (day-of-month anchor)
                                     (length-of-month (.getUTCFullYear d) (inc (.getUTCMonth d)))))))))

(defn charge [s date]
  (let [gross (reduce + (map #(* (get-in % [:plan :amount]) (or (:quantity %) 1))
                             (get-in s [:items :data])))
        {:keys [coupon start end]} (:discount s)
        applies? (and coupon (or (nil? start) (<= start date))
                      (or (nil? end) (< date end))
                      (not= "once" (:duration coupon)))
        currency (get-in s [:items :data 0 :plan :currency])]
    (if applies?
      (max 0 (if-let [percent (:percent_off coupon)]
               (let [{:keys [unscaled scale]} (decimal-parts percent)
                     d (* (big 100) (pow10 scale))]
                 (round-half-up (* (big gross) (- d unscaled)) d))
               (- gross (if (= currency (:currency coupon)) (or (:amount_off coupon) 0) 0))))
      gross)))

(defn- seconds [ms] (js/Math.floor (/ ms 1000)))

(defn monthly-amount [s now]
  (let [plans (map :plan (get-in s [:items :data]))
        p (first plans)
        intervals (set (map #(select-keys % [:interval :interval_count :currency]) plans))
        divisor (when (pos? (or (:interval_count p) 0))
                  (some-> (case (:interval p) "month" 1 "year" 12
                                "week" (/ 84.0 365.2425) "day" (/ 12.0 365.2425) nil)
                          (* (:interval_count p))))]
    (when (and (= 1 (count intervals)) divisor
               (every? #(and (number? (:amount %)) (not= "metered" (:usage_type %))) plans)
               (not (seq (get-in s [:discount :coupon :applies_to :products]))))
      (let [{:keys [unscaled scale]} (decimal-parts divisor)]
        {:currency (:currency p)
         :amount (round-half-up (* (big (charge s (seconds now))) (big monthly-scale) (pow10 scale)) unscaled)}))))

(defn billing-details [s now]
  (let [invoice (:latest_invoice s)
        outstanding? (and (#{"open" "uncollectible"} (:status invoice)) (pos? (or (:amount_remaining invoice) 0)))
        renewal (or (when (= "trialing" (:status s)) (:trial_end s)) (:current_period_end s))
        cancelled? (or (:cancel_at_period_end s) (and (:cancel_at s) renewal (<= (:cancel_at s) renewal)))
        due (when (and renewal (not cancelled?) (#{"active" "trialing"} (:status s))
                       (not (:pause_collection s)) (or (nil? (:schedule s)) (continuing-schedule? s)))
              (+ renewal (* 86400 (if (= "send_invoice" (:collection_method s)) (or (:days_until_due s) 0) 0))))]
    (if outstanding?
      {:amount (:amount_remaining invoice) :currency (:currency invoice) :amount-label "Latest unpaid invoice"
       :due (some-> (:due_date invoice) utc-date)
       :due-label "Due" :next-attempt (some-> (:next_payment_attempt invoice) utc-date)
       :invoice-date (some-> (:created invoice) utc-date)}
      {:amount (when (monthly-amount s now) (charge s (or renewal (seconds now))))
       :currency (get-in s [:items :data 0 :plan :currency]) :amount-label "Billing amount"
       :due (some-> due utc-date) :due-label "Expected due"
       :due-note (when cancelled? "No further renewal scheduled")})))

(defn warning [s member reason now]
  {:name (or (not-empty (:customer-name s)) (not-empty (:organization_name member))
             (not-empty (:person_name member)) "Unnamed Stripe customer")
   :url (str "https://dashboard.stripe.com/" (when (false? (:livemode s)) "test/") "subscriptions/" (:id s))
   :monthly (monthly-amount s now)
   :billing (billing-details s now)
   :reason reason})

(def zero-decimal-currencies #{"bif" "clp" "djf" "gnf" "jpy" "kmf" "krw" "mga" "pyg" "rwf" "ugx" "vnd" "vuv" "xaf" "xof" "xpf"})

(defn- minor-digits [currency] (if (zero-decimal-currencies currency) 0 2))

(defn fee-models [history]
  (into {} (for [[key payments] (group-by (juxt :customer :currency)
                                          (filter #(and (pos? (or (:gross %) 0))
                                                        (number? (:fee %)) (not (neg? (:fee %)))
                                                        (= (:currency %) (:charge-currency %))) history))]
             [key (vec (take 3 (sort-by :created > payments)))])))

(defn estimated-fee [s currency gross opts]
  (let [samples (get (:fee-models opts) [(:customer s) currency])
        matching (filter #(= gross (:gross %)) samples)]
    (cond
      (zero? gross) 0
      (seq matching) (round-half-up (big (reduce + (map :fee matching))) (big (count matching)))
      (seq samples) (round-half-up (* (big gross) (big (reduce + (map :fee samples))))
                                   (big (reduce + (map :gross samples))))
      :else (let [percent (decimal-parts (or (:fee-percent opts) 0))
                  fixed (decimal-parts (or (:fee-fixed opts) 0))
                  minor (pow10 (minor-digits currency))
                  percent-scale (pow10 (:scale percent))
                  fixed-scale (pow10 (:scale fixed))]
              (round-half-up (+ (* (big gross) (:unscaled percent) fixed-scale)
                                (* (:unscaled fixed) minor (big 100) percent-scale))
                             (* (big 100) percent-scale fixed-scale))))))

(defn receipts [s months cancel-month opts]
  (let [end (month-start (plus-months (last months) 1))
        month-set (set months)
        cutoffs (keep identity [(:cancel_at s) (when (:cancel_at_period_end s) (:current_period_end s))])
        cutoff (when (seq cutoffs) (apply min cutoffs))
        dates (take-while #(< % end) (map #(renewal-date s %) (range)))
        amounts (reduce (fn [acc date]
                          (let [receipt-date (if (= "send_invoice" (:collection_method s))
                                               (plus-days date (or (:days_until_due s) 0))
                                               date)
                                month (month-of receipt-date)]
                            (if (and (month-set month)
                                     (or (nil? (:as-of opts)) (>= (* 1000 date) (:as-of opts)))
                                     (or (nil? cutoff) (< date cutoff))
                                     (or (nil? cancel-month) (neg? (compare month cancel-month))))
                              (let [gross (charge s date)
                                    currency (get-in s [:items :data 0 :plan :currency])
                                    fee (estimated-fee s currency gross opts)]
                                (update acc month (fnil + 0) (- gross fee))) acc))) {} dates)]
    (mapv #(get amounts % 0) months)))

(defn ended-subscription? [subscription]
  (contains? #{"canceled" "incomplete_expired"} (:status subscription)))

(defn subscription-state [subscriptions]
  (let [current (remove ended-subscription? subscriptions)
        relevant (if (seq current) current subscriptions)
        labels (mapcat (fn [s]
                         (cond-> []
                           (and (:status s) (not= "active" (:status s)))
                           (conj (str/capitalize (str/replace (:status s) "_" " ")))
                           (and (not (ended-subscription? s))
                                (or (:cancel_at_period_end s) (:cancel_at s)))
                           (conj "Cancellation scheduled"))) relevant)]
    (when (seq labels) (str/join ", " (sort (distinct labels))))))

(defn- before-month? [ym ms] (neg? (compare ym (current-month ms))))

(defn forecast
  ([members subscriptions start horizon cancellations]
   (forecast members subscriptions start horizon cancellations {}))
  ([members subscriptions start horizon cancellations opts]
   (let [months (mapv #(plus-months start %) (range horizon))
         now (or (:as-of opts) (js/Date.now))
         by-customer (group-by :stripe_customer_id members)
         states (into {} (for [[key subscriptions] (group-by (fn [s]
                                                               [(:customer s) (get-in s [:items :data 0 :plan :currency])]) subscriptions)]
                           [key (subscription-state subscriptions)]))
         classified (mapv (fn [s]
                            (let [matches (get by-customer (:customer s))
                                  member (first matches)]
                              {:subscription s :member member
                               :reason (or (when (not= 1 (count matches)) "customer has no unique member match")
                                           (when-not (#{"developer" "company"} (:member_type member)) "unknown member type")
                                           (unsupported s))})) (remove ended-subscription? subscriptions))
         mrr (into {} (for [[key items] (group-by (fn [{:keys [subscription member]}]
                                                    [(:id member) (get-in subscription [:items :data 0 :plan :currency])])
                                                  (filter :member classified))
                            :let [amounts (map #(some-> (monthly-amount (:subscription %) now) :amount) items)]]
                        [key (when (every? some? amounts) (reduce + amounts))]))
         usable (remove :reason classified)
         rows (for [[[member currency] items]
                    (sort-by (fn [[[m c] _]] [c (or (:organization_name m) (:person_name m)) (:id m)])
                             (group-by (fn [{:keys [subscription member]}]
                                         [member (get-in subscription [:items :data 0 :plan :currency])]) usable))]
                {:id (:id member) :type (:member_type member) :currency currency :customer (:stripe_customer_id member)
                 :name (if (= "company" (:member_type member))
                         (or (not-empty (:organization_name member)) (:person_name member)) (:person_name member))
                 :subscription-state (get states [(:stripe_customer_id member) currency])
                 :mrr (get mrr [(:id member) currency] 0)
                 :cancel-month (get cancellations (:id member))
                 :baseline (apply mapv + (map #(receipts (:subscription %) months nil opts) items))
                 :values (apply mapv + (map #(receipts (:subscription %) months (get cancellations (:id member)) opts) items))})
         mask-past (fn [values] (mapv (fn [month value]
                                        (when-not (and (:as-of opts) (before-month? month (:as-of opts))) value)) months values))]
     {:months months :options opts :mrr mrr :subscription-states states
      :rows (mapv #(-> % (update :baseline mask-past) (update :values mask-past)) rows)
      :warnings (mapv (fn [{:keys [subscription member reason]}]
                        (warning subscription member reason now))
                      (filter :reason classified))})))

(defn month-kind [forecast month]
  (if-let [now (get-in forecast [:options :as-of])]
    (if (before-month? month now) "Actual" "Forecast")
    "Forecast"))

(defn with-actuals [forecast members receipts]
  (let [months (:months forecast)
        by-customer (group-by :stripe_customer_id members)
        historical (for [[[customer currency] payments] (group-by (juxt :customer :currency) receipts)]
                     (let [matches (get by-customer customer)
                           member (when (= 1 (count matches)) (first matches))
                           amounts (reduce (fn [m p] (update m (month-of (:created p)) (fnil + 0) (:net p))) {} payments)]
                       {:id (or (:id member) customer) :currency currency :customer customer
                        :type (if (#{"developer" "company"} (:member_type member)) (:member_type member) "other")
                        :name (or (not-empty (:organization_name member)) (:person_name member)
                                  (:customer-name (first payments)) "Unmatched Stripe customer")
                        :subscription-state (get (:subscription-states forecast) [customer currency])
                        :actuals (mapv #(get amounts % 0) months)}))
        existing (into {} (map (juxt (juxt :id :currency) identity) (:rows forecast)))
        combined (reduce (fn [rows row]
                           (update rows [(:id row) (:currency row)]
                                   #(if % (assoc % :actuals (:actuals row)) row))) existing historical)
        zeros (vec (repeat (count months) 0))]
    (assoc forecast :rows
           (->> (vals combined)
                (map (fn [row]
                       (let [actuals (or (:actuals row) zeros)
                             merge-values (fn [values]
                                            (mapv (fn [month actual projected]
                                                    (if (= "Actual" (month-kind forecast month)) actual
                                                        (+ actual (or projected 0)))) months actuals (or values zeros)))]
                         (-> row (assoc :actuals actuals :mrr (get (:mrr forecast) [(:id row) (:currency row)] 0))
                             (update :baseline merge-values) (update :values merge-values)))))
                (sort-by (juxt :currency :name)) vec))))

(defn total [rows field n]
  (reduce #(mapv (fn [a b] (when (some? b) (+ (or a 0) b))) %1 (field %2)) (vec (repeat n 0)) rows))

(defn major [currency amount]
  (when (some? amount)
    (/ amount (if (zero-decimal-currencies currency) 1 100))))

(defn major-str [currency amount]
  (if (zero-decimal-currencies currency)
    (str amount)
    (let [cents (js/Math.abs amount)
          fraction (str/replace (pad (mod cents 100) 2) #"0$" "")]
      (str (when (neg? amount) "-") (quot cents 100) (when-not (= "0" fraction) (str "." fraction))))))

(defn- fixed [unscaled scale places grouped?]
  (let [q (if (>= scale places)
            (round-half-up (big unscaled) (pow10 (- scale places)))
            (* unscaled (js/Math.pow 10 (- places scale))))
        digits (pad (js/Math.abs q) (inc places))
        point (- (count digits) places)
        whole (subs digits 0 point)]
    (str (when (neg? q) "-")
         (if grouped? (str/replace whole #"\B(?=(\d{3})+(?!\d))" ",") whole)
         (when (pos? places) (str "." (subs digits point))))))

(defn format-major
  ([currency amount] (format-major currency amount true))
  ([currency amount grouped?] (fixed amount (minor-digits currency) 2 grouped?)))

(defn format-monthly
  ([currency amount] (format-monthly currency amount true))
  ([currency amount grouped?] (fixed amount (+ 8 (minor-digits currency)) 2 grouped?)))

(defn format-monthly-whole [currency amount]
  (fixed amount (+ 8 (minor-digits currency)) 0 true))
