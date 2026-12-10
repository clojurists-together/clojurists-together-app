(ns org.clojuriststogether.app.pages.member-list
  (:require [ring.util.http-response :as response]
            [clojure.java.jdbc :as jdbc]
            [honey.sql :as sql]
            [cheshire.core :as cheshire])
  (:import (com.stripe.exception InvalidRequestException)
           (com.stripe.model Price)))

(def product-levels
  {;; Production
   "prod_HIgUxZANBBMys2" "contributing"
   "prod_HIgU7Wq65BuPjv" "contributing"
   "prod_HIgNMmS1r2IsPA" "contributing"
   "prod_GYML5XlU7a1yt8" "contributing"
   "prod_GYMGjReZIGzQsd" "reduce"
   "prod_GYMF3YqajOvvq1" "map"
   "prod_GYMFlO9xQOaKdP" "transduce"
   "prod_GYMDMFStAZohEV" "filter"
   "prod_GYMClhsrqsG2gA" "into"
   "prod_GYMBmAnfv11dv5" "cons"
   "prod_GYMAgCWqdvtEQB" "assoc"
   "prod_GYLzBjv8flp1qb" "developer"

   ;; Sandbox
   "prod_HGLEkx5EttZPn3" "contributing"
   "prod_GY8mYTV75Ha2fY" "developer"})

(def price-product
  (memoize
   (fn [price-id]
     (try (.getProduct (Price/retrieve price-id))
          (catch InvalidRequestException _ nil)))))

(defn plan-level [price-id]
  (when price-id
    (get product-levels (price-product price-id))))

(defn get-members [db]
  (->> {:select [:person_name :organization_name :organization_url
                 :founding_member :member_type :subscription_plan
                 :logo_slug :tagline]
        :from [:members]
        :order-by [:member_type :created_at :id]}
       ;; TODO: filter for only active members
       (sql/format)
       (jdbc/query db)
       (map (fn [member]
              (merge
               (if (= "company" (:member_type member))
                 {:name (:organization_name member)
                  :member_type (:member_type member)
                  :url (:organization_url member)
                  :logo (:logo_slug member)}
                 {:name (:person_name member)
                  :member_type (:member_type member)})
               {:level (plan-level (:subscription_plan member))
                :founding (:founding_member member)}
               (when-let [tagline (:tagline member)]
                 {:tagline tagline}))))
       ;; Don't think this removes all non-active members yet
       (filter :level)))

(defn get-member-stats [db]
  (->> {:select [:%count.* :member_type]
        :from [:members]
        :where [:<> :subscription_plan nil]
        :group-by [:member_type]}
       (sql/format)
       (jdbc/query db)
       (mapcat (fn [{:keys [member_type count]}]
                 (list member_type count)))
       (apply hash-map)))

(defn member-list-routes [db]
  [["/member-list"
    {:name :member-list
     :get {:handler (fn [_req]
                      (->
                       {:members (get-members db)
                        :member_stats (get-member-stats db)}
                       (cheshire/generate-string {:pretty true})
                       (response/ok)
                       (response/content-type "application/json")))}}]])
