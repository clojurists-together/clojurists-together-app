(ns org.clojuriststogether.app.member-list-test
  (:require [cljs.test :refer [deftest is async]]
            [promesa.core :as p]
            [org.clojuriststogether.app.json :as json]
            [org.clojuriststogether.app.pages.member-list :as member-list]
            [org.clojuriststogether.app.test-db :as test-db]
            [org.clojuriststogether.app.test-util :as tu]))

(def price-products
  {"plan_GYMBwMeoR5Ry8O" "prod_GYMAgCWqdvtEQB"
   "price_1KNjkRGYL0HLUlSLlJ6VD4It" "prod_GYMDMFStAZohEV"
   "plan_GYMNXYyH3HcN66" "prod_HIgUxZANBBMys2"
   "price_new_contributing" "prod_HIgNMmS1r2IsPA"
   "price_new_cons" "prod_GYMBmAnfv11dv5"
   "price_unknown_product" "prod_unknown"})

(defn- add-member! [db id plan & {:keys [member-type founding logo tagline]
                                  :or {member-type "developer" founding 0}}]
  (test-db/exec! db (str "INSERT INTO members (id, email, person_name, organization_name, organization_url, member_type,"
                         " stripe_customer_id, subscription_plan, founding_member, logo_slug, tagline)"
                         " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                 id (str id "@example.test") (str "Person " id) (str "Org " id) (str "https://" id ".example")
                 member-type (str "cus_" id) plan founding logo tagline))

(deftest member-list-levels-come-from-the-price-product
  (async done
         (let [db (test-db/fresh-db)
               handler (get-in member-list/routes [0 2 :handler])]
           (add-member! db 1 "plan_GYMBwMeoR5Ry8O" :member-type "company" :logo "one" :tagline "Hi")
           (add-member! db 2 "price_1KNjkRGYL0HLUlSLlJ6VD4It" :member-type "company")
           (add-member! db 3 "plan_GYMNXYyH3HcN66" :founding 1)
           (add-member! db 4 "price_new_contributing")
           (add-member! db 5 "price_new_cons" :member-type "company")
           (add-member! db 6 "price_unknown_product")
           (add-member! db 7 "price_deleted")
           (add-member! db 8 nil)
           (tu/finish
            (tu/with-fetch
              (fn [{:keys [url]}]
                (let [price-id (last (.split (.-pathname (js/URL. url)) "/"))]
                  (if-let [product (price-products price-id)]
                    {:body {:id price-id :object "price" :product product}}
                    {:status 404 :body {:error {:type "invalid_request_error" :message "No such price"}}})))
              (fn [requests]
                (p/let [response (handler {:db db :stripe {:secret-key "sk_test_local_only"}} (tu/request :get "/member-list"))
                        body (json/parse (:body response))]
                  (is (= "application/json; charset=utf-8" (get-in response [:headers "Content-Type"])))
                  (is (= {:company 3 :developer 4} (:member_stats body)))
                  (is (= [{:name "Org 1" :member_type "company" :url "https://1.example" :logo "one"
                           :level "assoc" :founding false :tagline "Hi"}
                          {:name "Org 2" :member_type "company" :url "https://2.example" :logo nil
                           :level "filter" :founding false}
                          {:name "Org 5" :member_type "company" :url "https://5.example" :logo nil
                           :level "cons" :founding false}
                          {:name "Person 3" :member_type "developer" :level "contributing" :founding true}
                          {:name "Person 4" :member_type "developer" :level "contributing" :founding false}]
                         (:members body)))
                  (is (= 7 (count @requests))))))
            done))))
