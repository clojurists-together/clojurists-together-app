(ns org.clojuriststogether.app.pages.member-list
  (:require [promesa.core :as p]
            [org.clojuriststogether.app.db :as db]
            [org.clojuriststogether.app.json :as json]
            [org.clojuriststogether.app.stripe :as stripe]))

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

(def ^:private price-products (atom {}))

(defn- price-product [sys price-id]
  (if (contains? @price-products price-id)
    (p/resolved (get @price-products price-id))
    (p/let [product (-> (stripe/request (:stripe sys) :get (str "prices/" (js/encodeURIComponent price-id)) {})
                        (p/then :product)
                        (p/catch (fn [e] (if (stripe/invalid-request? e) nil (throw e)))))]
      (swap! price-products assoc price-id product)
      product)))

(defn- plan-levels [sys price-ids]
  (p/let [price-ids (vec (distinct (remove nil? price-ids)))
          products (p/all (map #(price-product sys %) price-ids))]
    (zipmap price-ids (map product-levels products))))

(defn get-members [sys]
  (p/let [rows (db/query (:db sys) ["SELECT person_name, organization_name, organization_url, founding_member, member_type, subscription_plan, logo_slug, tagline FROM members ORDER BY member_type, created_at, id"])
          levels (plan-levels sys (map :subscription_plan rows))]
    (->> rows
         (map (fn [member]
                (merge
                 (if (= "company" (:member_type member))
                   {:name (:organization_name member)
                    :member_type (:member_type member)
                    :url (:organization_url member)
                    :logo (:logo_slug member)}
                   {:name (:person_name member)
                    :member_type (:member_type member)})
                 {:level (get levels (:subscription_plan member))
                  :founding (:founding_member member)}
                 (when-let [tagline (:tagline member)]
                   {:tagline tagline}))))
         (filter :level)
         vec)))

(defn get-member-stats [sys]
  (p/let [rows (db/query (:db sys) ["SELECT COUNT(*) AS count, member_type FROM members WHERE subscription_plan IS NOT NULL GROUP BY member_type"])]
    (into {} (map (juxt :member_type :count)) rows)))

(def routes
  [[:get "/member-list"
    {:handler (fn [sys _req]
                (p/let [members (get-members sys)
                        stats (get-member-stats sys)]
                  {:status 200
                   :headers {"Content-Type" "application/json; charset=utf-8"}
                   :body (json/stringify {:members members :member_stats stats} 2)}))}]])
