(ns org.clojuriststogether.app.pages.auth
  (:require [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.db :as db]
            [org.clojuriststogether.app.email :as email]
            [org.clojuriststogether.app.html :as html]
            [org.clojuriststogether.app.http :as http]
            [org.clojuriststogether.app.session :as session]
            [org.clojuriststogether.app.spec :as spec]
            [org.clojuriststogether.app.stripe :as stripe]
            [org.clojuriststogether.app.template :as template]))

(def sample-email "john@clojurelover.com")
(def link-blue ["inline-block" "align-baseline" "font-bold" "text-blue-500" "hover:text-blue-800"])

(def developer-member [:a {:class link-blue
                           :href "https://www.clojuriststogether.org/developers/"} "Developer"])
(def company-member [:a {:class link-blue
                         :href "https://www.clojuriststogether.org/companies/"} "Company"])

(defn login-page [req]
  (template/template req
                     [:form.bg-white.shadow-md.rounded.px-8.pt-6.pb-8.mb-4
                      {:method "POST"}
                      [:div.mb-4
                       [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "email"} "Email"]
                       [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
                        {:type "email" :name "email" :placeholder sample-email :required true}]]
                      (session/anti-forgery-field req)
                      [:div.flex.items-center.justify-between
                       [:button.bg-blue-500.hover:bg-blue-700.text-white.font-bold.py-2.px-4.rounded.focus:outline-none.focus:shadow-outline "Sign In"]]
                      [:p.mt-4.text-sm "Not a member yet? Sign up as a " developer-member " or " company-member " member."]]))

(defn checkout-response [session]
  (http/see-other (:url session)))

(defn checkout-session
  ([sys customer-id plan-id]
   (checkout-session sys customer-id plan-id
                     "https://www.clojuriststogether.org/signup-success/"
                     "https://www.clojuriststogether.org/signup-success/"))
  ([sys customer-id plan-id success-url cancel-url]
   (stripe/request (:stripe sys) :post "checkout/sessions"
                   {"customer" customer-id
                    "mode" "subscription"
                    "line_items" [{"price" plan-id "quantity" 1}]
                    "subscription_data" {"billing_mode" {"type" "flexible"}}
                    "success_url" success-url
                    "cancel_url" cancel-url})))

(defn self-serve-session [sys customer-id]
  (stripe/request (:stripe sys) :post "billing_portal/sessions" {"customer" customer-id}))

(defn member-by-email [sys email]
  (db/query-one (:db sys) ["SELECT * FROM members WHERE email = ?" email]))

(defn get-member [sys id]
  (db/query-one (:db sys) ["SELECT * FROM members WHERE id = ?" id]))

(defn membership-price? [price]
  (and (map? (:recurring price))
       (= "licensed" (get-in price [:recurring :usage_type]))
       (= "per_unit" (:billing_scheme price))
       (some? (:unit_amount price))))

(defn- unprocessable [message]
  {:status 422 :headers {"Content-Type" "text/html; charset=utf-8"} :body (html/render [:h1 message])})

(defn- stripe-object [sys path id not-found]
  (-> (stripe/request (:stripe sys) :get (str path (js/encodeURIComponent id)) {})
      (p/catch (fn [e]
                 (if (stripe/invalid-request? e)
                   (http/throw-response! (unprocessable not-found))
                   (throw e))))))

(defn retrieve-price [sys price-id]
  (p/let [price (stripe-object sys "prices/" price-id "Plan not found")]
    (if (membership-price? price)
      price
      (http/throw-response! (unprocessable "Plan not found")))))

(defn retrieve-product [sys product-id]
  (stripe-object sys "products/" product-id "Product not found"))

(defn- memoize-promise [f]
  (let [cache (atom {})]
    (fn [sys id]
      (if (contains? @cache id)
        (p/resolved (get @cache id))
        (p/let [value (f sys id)]
          (swap! cache assoc id value)
          value)))))

(def retrieve-price-memo (memoize-promise retrieve-price))
(def retrieve-product-memo (memoize-promise retrieve-product))

(defn already-a-member [email]
  (unprocessable (str "Email " email " is already a member. Try logging in.")))

(defn unauthenticated!
  "Members who are already logged in go to their account page instead."
  [req]
  (when (session/member-id req)
    (http/throw-response! (http/found "/manage"))))

(defn preferred-name-input [value]
  [:div.mb-4
   [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "preferred-name"} "Preferred Name (first name)"]
   [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
    {:name "preferred-name" :type "text" :placeholder "John" :required true :autocomplete "name"
     :value value}]])

(defn full-name-input [value]
  [:div.mb-4
   [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "name"} "Full Name (first and last name)"]
   [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
    {:name "name" :type "text" :placeholder "John Smith" :required true :autocomplete "name"
     :value value}]])

(defn format-interval [interval-count interval]
  (if (= 1 interval-count)
    (str "every " interval)
    (str "every " interval-count " " interval "s")))

(def currency-formatter
  (js/Intl.NumberFormat. "en-US" #js {:style "currency" :currency "USD" :minimumFractionDigits 0}))

(def section-heading-class "text-lg font-semibold text-gray-900 mt-8 mb-3")
(def eyebrow-class "text-xs font-semibold uppercase tracking-wide text-gray-600")
(def card-class "bg-white shadow-md rounded")
(def small-button-class "bg-blue-500 hover:bg-blue-700 text-white text-sm font-bold py-1 px-3 rounded focus:outline-none focus:shadow-outline")

(defn plan-price
  "Large price with a smaller currency and interval after it."
  [{:keys [amount currency interval interval-count]}]
  [:div
   [:span.text-2xl.font-bold.text-gray-900 (.format currency-formatter (/ amount 100.0))]
   [:span.ml-1.text-sm.text-gray-600 (str/upper-case currency) " " (format-interval interval-count interval)]])

(defn price->map [price]
  {:id (:id price)
   :interval (get-in price [:recurring :interval])
   :interval-count (get-in price [:recurring :interval_count])
   :amount (:unit_amount price)
   :currency (:currency price)
   :product (stripe/customer-id (:product price))})

(defn monthly-price
  "Each interval is one exact division, so equal monthly costs compare equal."
  [{:keys [amount interval interval-count]}]
  (case interval
    "year" (/ amount (* interval-count 12))
    "month" (/ amount interval-count)
    "week" (/ (* amount 52) (* interval-count 12))
    "day" (/ (* amount 365) (* interval-count 12))))

(defn display-plans [sys req]
  (p/let [products (stripe/list-all (:stripe sys) "products" {})
          prices (stripe/list-all (:stripe sys) "prices" {"active" true "type" "recurring"})]
    (let [grouped-plans (->> prices
                             (filter membership-price?)
                             (remove #(= "false" (get-in % [:metadata :public])))
                             (map price->map)
                             (group-by :product))
          memberships (for [product products
                            :let [plans (sort-by (juxt monthly-price :amount :id)
                                                 (get grouped-plans (:id product)))
                                  member-type (get-in product [:metadata :member_type])]
                            :when (seq plans)]
                        {:name (:name product)
                         :member-type (if (#{"developer" "company"} member-type) member-type "other")
                         :plans plans})
          groups (group-by :member-type memberships)]
      [:div.space-y-8
       (for [[member-type heading] [["developer" "Developer memberships"]
                                    ["company" "Company memberships"]
                                    ["other" "Other memberships"]]
             :let [memberships (get groups member-type)]
             :when (seq memberships)]
         [:section
          [:h2 {:class section-heading-class} heading]
          [:div.space-y-4
           (for [{:keys [name plans]} (sort-by (juxt #(monthly-price (first (:plans %))) :name) memberships)]
             [:div {:class card-class}
              [:h3.px-6.pt-4.font-semibold.text-gray-900 name]
              [:div.px-6.divide-y.divide-gray-200
               (for [plan plans]
                 [:form.flex.items-center.justify-between.py-3
                  {:method "POST" :action "/manage/subscribe"}
                  (plan-price plan)
                  [:input {:type "hidden" :name "plan" :value (:id plan)}]
                  (session/anti-forgery-field req)
                  [:button {:class small-button-class} "Subscribe"]])]])]])])))

(defn selected-plan-summary
  "Shown on the sign-up forms so people can see what they're about to pay for."
  [plan product]
  [:div.my-6.rounded.bg-gray-100.px-4.py-3
   [:p {:class eyebrow-class} "Your plan"]
   [:p.font-semibold.text-gray-900 (:name product)
    (when-let [nickname (:nickname plan)] [:span.font-normal.text-gray-700 " – " nickname])]
   (plan-price (price->map plan))
   [:p.text-sm.text-gray-600.mt-2 "You'll enter your card details on the next screen."]])

(defn form-section-heading [title description]
  [:div.mb-4
   [:h2.text-base.font-semibold.text-gray-900 title]
   (when description [:p.text-sm.text-gray-600 description])])

(defn current-plan [sys subscription-plan]
  (if subscription-plan
    (p/let [plan (retrieve-price-memo sys subscription-plan)
            product (retrieve-product-memo sys (stripe/customer-id (:product plan)))]
      [:div
       [:p.font-semibold.text-gray-900 (:name product)]
       (plan-price (price->map plan))])
    [:p.text-gray-700 "You don't have a plan yet. Choose one below."]))

(defn email-input [value]
  [:div.mb-4
   [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "email"} "Email Address"]
   [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
    {:name "email" :type "email" :placeholder sample-email :required true
     :value value}]])

(defn organization-inputs [member]
  (list
   [:div.mb-4
    [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "org-name"} "Organization Name"]
    [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
     {:name "org-name" :type "text" :placeholder "Acme" :autocomplete "organization" :required true
      :value (:organization_name member)}]]
   [:div.mb-4
    [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "org-url"} "URL"]
    [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
     {:name "org-url" :type "url" :placeholder "https://www.acme.com" :required true
      :value (:organization_url member)}]]))

(defn contact-email-inputs [member]
  (list
   [:div.mb-4
    [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "invoicing-email"} "Invoicing Email"
     [:span.text-gray-600.text-sm.ml-2 "Optional"]]
    [:p.text-gray-700.text-sm.mb-1 "Where we send invoices."]
    [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
     {:name "invoicing-email" :type "email" :placeholder "accounts@acme.com"
      :value (:invoicing_email member)}]]
   [:div.mb-4
    [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "updates-email"} "News and Surveys email"
     [:span.text-gray-600.text-sm.ml-2 "Optional"]]
    [:p.text-gray-700.text-sm.mb-1 "Where we send news updates and surveys."]
    [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
     {:name "updates-email" :type "email" :placeholder "dev-team@acme.com"
      :value (:updates_email member)}]]))

(defn blank->nil [s]
  (when-not (str/blank? s) s))

(defn- page [req & body]
  (http/ok-html (apply template/template req body)))

(defn- login-post [sys req]
  (p/let [member (member-by-email sys (get-in req [:form-params "email"]))]
    (if member
      (p/let [login-id (js/crypto.randomUUID)
              _ (db/execute! (:db sys) ["INSERT INTO login_links (id, member_id) VALUES (?, ?)" login-id (:id member)])
              _ (email/send! (:email-service sys)
                             {:to (:email member)
                              :from "hi@clojuriststogether.org"
                              :subject "Log in to Clojurists Together"
                              :body (str "<p>Hello,</p>"
                                         "<p>We received a request to log in to your Clojurists Together membership account. "
                                         "Use the link below to log in and manage your subscription and membership details. No password is needed.</p>"
                                         "<p><a href='" (:app-url sys) "/magic?token=" login-id "'>Log in to Clojurists Together</a></p>"
                                         "<p>This link expires in 10 minutes and can only be used once. "
                                         "If it expires, you can request a new link from the "
                                         "<a href='" (:app-url sys) "/login'>login page</a>.</p>"
                                         "<p>If you didn't request this email, you can safely ignore it.</p>"
                                         "<p>Thank you for supporting the Clojure community,<br>The Clojurists Together team</p>")
                              :content-type "text/html"})]
        (page req
              [:h1 "Login success"]
              [:p "Check your email for a link to manage your subscription"]))
      (page req
            [:h1 "Login failed"]
            [:p "No membership for this email. Sign up for a " developer-member " or " company-member " membership"]))))

(defn- link-failure [req title message]
  (http/html 403 (template/template req
                                    [:h1 title]
                                    [:p message [:a {:href "/login" :class link-blue} "login"] " again."])))

(defn- magic-link [sys req]
  (let [token (str/lower-case (get-in req [:query-params "token"]))]
    (if-not (re-matches #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" token)
      (link-failure req "Link not found" "Couldn't find this login link. Please ")
      (p/let [[used] (db/query (:db sys) [(str "DELETE FROM login_links WHERE id = ? AND expires_at > " db/now-sql " RETURNING member_id") token])
              expired (when-not used (db/query-one (:db sys) ["SELECT id FROM login_links WHERE id = ?" token]))]
        (cond
          used (assoc (http/found "/manage") :session {:member-id (:member_id used)})
          expired (link-failure req "Link expired" "Your login link has expired. Please ")
          :else (link-failure req "Link not found" "Couldn't find this login link. Please "))))))

(defn- manage-page [sys req]
  (p/let [member (some->> (session/member-id req) (get-member sys))]
    (if-not member
      (http/found "/login")
      (p/let [plan (current-plan sys (:subscription_plan member))
              plans (when (nil? (:subscription_plan member)) (display-plans sys req))]
        (page req
              [:h1 {:class "block text-2xl font-semibold text-gray-900 mb-2"} "Manage your account"]
              (when (:is_admin member)
                [:p.mb-4 [:a {:class link-blue :href "/admin/cashflow"} "Cashflow forecast"]])

              [:h2 {:class section-heading-class} "Your details"]
              [:form.bg-white.shadow-md.rounded.px-8.pt-6.pb-8
               {:method "POST"}
               (preferred-name-input (:preferred_name member))
               (full-name-input (:person_name member))
               (email-input (:email member))
               (when (= "company" (:member_type member))
                 [:div.border-t.border-gray-200.pt-6.mt-6
                  (form-section-heading "Organization" nil)
                  (organization-inputs member)])
               [:div.border-t.border-gray-200.pt-6.mt-6
                (form-section-heading "Contact emails" "Optional. If left blank, these go to your email address above.")
                (contact-email-inputs member)]
               (session/anti-forgery-field req)
               [:div.flex.items-center.justify-between
                [:button.bg-blue-500.hover:bg-blue-700.text-white.font-bold.py-2.px-4.rounded.focus:outline-none.focus:shadow-outline "Update Details"]]]

              [:h2 {:class section-heading-class} "Billing"]
              [:div {:class (str card-class " px-6 py-4")}
               [:p {:class (str eyebrow-class " mb-1")} "Current plan"]
               plan
               [:form.mt-3.pt-3.border-t.border-gray-200
                {:method "POST" :action "/manage/billing"}
                (session/anti-forgery-field req)
                [:button {:class link-blue} "Manage billing details"]]]

              (when plans
                (list [:h2 {:class section-heading-class} "Choose a plan"]
                      plans)))))))

(defn- manage-post [sys req]
  (p/let [member (some->> (session/member-id req) (get-member sys))]
    (if-not member
      (http/found "/login")
      (let [{:strs [preferred-name name email org-name org-url invoicing-email updates-email]} (:form-params req)]
        (p/let [email-owner (member-by-email sys email)]
          (when (and email-owner (not= (:id email-owner) (:id member)))
            (http/throw-response! (already-a-member email)))
          (p/let [company? (= "company" (:member_type member))
                  _ (db/execute! (:db sys)
                                 (if company?
                                   ["UPDATE members SET preferred_name = ?, person_name = ?, email = ?, invoicing_email = ?, updates_email = ?, organization_name = ?, organization_url = ? WHERE id = ?"
                                    preferred-name name email (blank->nil invoicing-email) (blank->nil updates-email) org-name org-url (:id member)]
                                   ["UPDATE members SET preferred_name = ?, person_name = ?, email = ?, invoicing_email = ?, updates_email = ? WHERE id = ?"
                                    preferred-name name email (blank->nil invoicing-email) (blank->nil updates-email) (:id member)]))]
            (assoc-in (http/found "/manage") [:headers "Content-Type"] "text/html; charset=utf-8")))))))

(defn- manage-billing [sys req]
  (if-let [member-id (session/member-id req)]
    (p/let [member (get-member sys member-id)
            portal (self-serve-session sys (:stripe_customer_id member))]
      (http/found (:url portal)))
    (http/found "/login")))

(defn- manage-subscribe [sys req]
  (if-let [member-id (session/member-id req)]
    (p/let [member (get-member sys member-id)
            redirect-url (str (:app-url sys) "/manage")
            checkout (checkout-session sys (:stripe_customer_id member) (get-in req [:form-params "plan"])
                                       redirect-url redirect-url)]
      (checkout-response checkout))
    (http/found "/login")))

(defn- register-page [sys req company?]
  (unauthenticated! req)
  (p/let [plan-id (get-in req [:query-params "plan"])
          plan (retrieve-price-memo sys plan-id)
          product (retrieve-product-memo sys (stripe/customer-id (:product plan)))]
    (page req
          (if company?
            [:form.bg-white.shadow-md.rounded.px-8.pt-6.pb-8.mb-4
             {:method "POST"}
             (form-section-heading "Primary contact" "The person we'll contact about your membership.")
             (preferred-name-input nil)
             (full-name-input nil)
             (email-input nil)
             [:div.border-t.border-gray-200.pt-6.mt-6
              (form-section-heading "Organization" nil)]
             (organization-inputs nil)
             [:div.border-t.border-gray-200.pt-6.mt-6
              (form-section-heading "Contact emails" "Optional. If left blank, these go to the primary contact.")]
             (contact-email-inputs nil)
             [:input {:type "hidden" :name "plan" :value plan-id}]
             (session/anti-forgery-field req)
             (selected-plan-summary plan product)
             [:div.flex.items-center.justify-between
              [:button.bg-blue-500.hover:bg-blue-700.text-white.font-bold.py-2.px-4.rounded.focus:outline-none.focus:shadow-outline "Sign Up"]]]
            [:form.bg-white.shadow-md.rounded.px-8.pt-6.pb-8.mb-4
             {:method "POST"}
             (preferred-name-input nil)
             (full-name-input nil)
             (email-input nil)
             [:input {:type "hidden" :name "plan" :value plan-id}]
             (session/anti-forgery-field req)
             (selected-plan-summary plan product)
             [:div.flex.items-center.justify-between
              [:button.bg-blue-500.hover:bg-blue-700.text-white.font-bold.py-2.px-4.rounded.focus:outline-none.focus:shadow-outline "Sign Up"]]]))))

(defn- register [sys req company?]
  (let [{:strs [email name preferred-name org-name org-url invoicing-email updates-email plan]} (:form-params req)]
    (p/let [existing (member-by-email sys email)
            _ (when existing (http/throw-response! (already-a-member email)))
            customer (stripe/request (:stripe sys) :post "customers"
                                     {"email" email "name" (if company? org-name name)})
            member (db/query-one (:db sys)
                                 (if company?
                                     ["INSERT INTO members (email, preferred_name, person_name, member_type, stripe_customer_id, organization_name, organization_url, invoicing_email, updates_email) VALUES (?, ?, ?, 'company', ?, ?, ?, ?, ?) RETURNING id"
                                      email preferred-name name (:id customer) org-name org-url (blank->nil invoicing-email) (blank->nil updates-email)]
                                     ["INSERT INTO members (email, person_name, preferred_name, member_type, stripe_customer_id) VALUES (?, ?, ?, 'developer', ?) RETURNING id"
                                      email name preferred-name (:id customer)]))
            price (retrieve-price-memo sys plan)
            checkout (checkout-session sys (:id customer) (:id price))]
      (assoc (checkout-response checkout) :session {:member-id (:id member)}))))

(def plan-query {"plan" spec/plan-id?})

(def routes
  [[:get "/login" {:handler (fn [_sys req] (unauthenticated! req) (http/ok-html (login-page req)))}]
   [:post "/login" {:form {"email" spec/email?}
                    :handler login-post}]
   [:post "/logout" {:handler (fn [_sys _req] (assoc (http/found "/") :session nil))}]
   [:get "/magic" {:query {"token" string?}
                   :handler magic-link}]
   [:get "/manage" {:handler manage-page}]
   [:post "/manage" {:form {"name" string?
                            "email" spec/email?
                            (spec/opt "org-name") string?
                            (spec/opt "org-url") string?
                            (spec/opt "invoicing-email") spec/optional-email?
                            (spec/opt "updates-email") spec/optional-email?}
                     :handler manage-post}]
   [:post "/manage/billing" {:handler manage-billing}]
   [:post "/manage/subscribe" {:form {"plan" spec/plan-id?}
                               :handler manage-subscribe}]
   [:get "/register/developer" {:query plan-query
                                :handler #(register-page %1 %2 false)}]
   [:post "/register/developer" {:form {"name" string? "email" spec/email? "plan" spec/plan-id?}
                                 :handler #(register %1 %2 false)}]
   [:get "/register/company" {:query plan-query
                              :handler #(register-page %1 %2 true)}]
   [:post "/register/company" {:form {"name" string?
                                      "email" spec/email?
                                      "org-name" string?
                                      "org-url" string?
                                      "plan" spec/plan-id?
                                      (spec/opt "invoicing-email") spec/optional-email?
                                      (spec/opt "updates-email") spec/optional-email?}
                               :handler #(register %1 %2 true)}]])
