(ns org.clojuriststogether.app.member-list-test
  (:require [cljs.test :refer [deftest is async]]
            [promesa.core :as p]
            [org.clojuriststogether.app.json :as json]
            [org.clojuriststogether.app.routes :as routes]
            [org.clojuriststogether.app.test-db :as test-db]
            [org.clojuriststogether.app.test-util :as tu]))

(deftest members-are-listed-by-their-product-whatever-price-they-pay
  (async done
         (let [db (test-db/fresh-db)]
           (doseq [[org plan product] [["Standard" "plan_GYMBnWZmbhqcHx" "prod_GYMAgCWqdvtEQB"]
                                       ["Custom" "price_custom" "prod_GYMAgCWqdvtEQB"]
                                       ["Other tier" "price_custom_2" "prod_GYMBmAnfv11dv5"]
                                       ["Sandbox" "plan_GY8ntpqaHEUlza" "prod_sandbox"]
                                       ["Unknown product" "price_custom_3" "prod_unknown"]
                                       ["Lapsed" nil nil]]]
             (test-db/exec! db "INSERT INTO members (person_name, member_type, stripe_customer_id, organization_name, subscription_plan, subscription_product) VALUES ('P', 'company', 'cus_1', ?, ?, ?)" org plan product))
           (tu/finish
            (p/let [response (routes/handle {:db db :profile :test} (tu/request :get "/member-list"))]
              (is (= [["Standard" "assoc"] ["Custom" "assoc"] ["Other tier" "cons"] ["Sandbox" "developer"]]
                     (map (juxt :name :level) (:members (json/parse (:body response)))))))
            done))))
