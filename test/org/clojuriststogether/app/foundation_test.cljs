(ns org.clojuriststogether.app.foundation-test
  (:require [cljs.test :refer [deftest is async]]
            [promesa.core :as p]
            [org.clojuriststogether.app.db :as db]
            [org.clojuriststogether.app.html :as html]
            [org.clojuriststogether.app.stripe :as stripe]
            [org.clojuriststogether.app.test-db :as test-db]))

(deftest html-renders-hiccup-and-escapes-text
  (is (= "<div id=\"x\" class=\"a b c\" data-x=\"&quot;\"><p>&lt;b&gt;</p><input required><br>ok</div>"
         (html/render [:div#x.a.b {:class ["c"] :data-x "\"" :hidden false} [:p "<b>"] (list [:input {:required true}] [:br]) nil "ok"])))
  (is (= "<!DOCTYPE html>\n<html lang=\"en\"><style>a > b</style></html>"
         (html/html5 {:lang "en"} [:style (html/raw "a > b")]))))

(deftest stripe-form-encoding
  (is (= "line_items%5B0%5D%5Bprice%5D=price_1&line_items%5B0%5D%5Bquantity%5D=1&expand%5B%5D=a&expand%5B%5D=b"
         (stripe/form-encode {"line_items" [{"price" "price_1" "quantity" 1}] "expand[]" ["a" "b"]}))))

(deftest d1-adapter-round-trips-members
  (async done
         (let [d (test-db/fresh-db)]
           (-> (p/let [_ (db/execute! d ["INSERT INTO members (email, person_name, member_type, stripe_customer_id, is_admin) VALUES (?,?,?,?,?)" "A@Example.com" "A" "developer" "cus_1" true])
                       member (db/query-one d ["SELECT * FROM members WHERE email = ?" "a@example.COM"])
                       [[inserted]] (db/batch! d [["INSERT INTO login_links (id, member_id) VALUES (?,?) RETURNING id, expires_at > created_at AS later" "abc" (:id member)]])]
                 (is (= true (:is_admin member)))
                 (is (= false (:founding_member member)))
                 (is (= {:id "abc" :later 1} inserted))
                 (is (re-matches #"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z" (:created_at member))))
               (p/catch (fn [e] (is (nil? e))))
               (p/finally done)))))
