(ns org.clojuriststogether.app.member-list-test
  (:require [cheshire.core :as json]
            [clojure.java.jdbc :as jdbc]
            [clojure.test :refer [deftest is]]
            [org.clojuriststogether.app.pages.member-list :as member-list]
            [org.clojuriststogether.app.stripe-billing-test :refer [with-stripe-server]]))

(def price-products
  {"plan_GYMBwMeoR5Ry8O" "prod_GYMAgCWqdvtEQB"
   "price_1KNjkRGYL0HLUlSLlJ6VD4It" "prod_GYMDMFStAZohEV"
   "plan_GYMNXYyH3HcN66" "prod_HIgUxZANBBMys2"
   "price_new_contributing" "prod_HIgNMmS1r2IsPA"
   "price_new_cons" "prod_GYMBmAnfv11dv5"
   "price_unknown_product" "prod_unknown"})

(defn- member [id plan & {:as attrs}]
  (merge {:person_name (str "Person " id) :organization_name (str "Org " id)
          :organization_url (str "https://" id ".example") :founding_member false
          :member_type "developer" :subscription_plan plan :logo_slug nil :tagline nil}
         attrs))

(def rows
  [(member 1 "plan_GYMBwMeoR5Ry8O" :member_type "company" :logo_slug "one" :tagline "Hi")
   (member 2 "price_1KNjkRGYL0HLUlSLlJ6VD4It" :member_type "company")
   (member 3 "plan_GYMNXYyH3HcN66" :founding_member true)
   (member 4 "price_new_contributing")
   (member 5 "price_new_cons" :member_type "company")
   (member 6 "price_unknown_product")
   (member 7 "price_deleted")
   (member 8 nil)])

(deftest member-list-levels-come-from-the-price-product
  (with-stripe-server
    (fn [{:keys [path]}]
      (let [price-id (last (.split ^String path "/"))]
        (if-let [product (price-products price-id)]
          {:id price-id :object "price" :product product}
          {:error {:type "invalid_request_error" :message "No such price"}})))
    (fn [_]
      (with-redefs [jdbc/query (fn [_ query]
                                 (if (re-find #"(?i)count" (first query))
                                   [{:member_type "company" :count 3} {:member_type "developer" :count 5}]
                                   rows))]
        (let [handler (get-in (first (member-list/member-list-routes ::db)) [1 :get :handler])
              response (handler {})
              body (json/parse-string (:body response))]
          (is (= "application/json" (get-in response [:headers "Content-Type"])))
          (is (= {"company" 3 "developer" 5} (get body "member_stats")))
          (is (= [{"name" "Org 1" "member_type" "company" "url" "https://1.example" "logo" "one"
                   "level" "assoc" "founding" false "tagline" "Hi"}
                  {"name" "Org 2" "member_type" "company" "url" "https://2.example" "logo" nil
                   "level" "filter" "founding" false}
                  {"name" "Person 3" "member_type" "developer" "level" "contributing" "founding" true}
                  {"name" "Person 4" "member_type" "developer" "level" "contributing" "founding" false}
                  {"name" "Org 5" "member_type" "company" "url" "https://5.example" "logo" nil
                   "level" "cons" "founding" false}]
                 (get body "members"))))))))
