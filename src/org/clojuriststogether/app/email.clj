(ns org.clojuriststogether.app.email
  (:refer-clojure :exclude [send])
  (:require [integrant.core :as ig]
            [clj-http.client :as client]
            [clojure.spec.alpha :as s]))

(defprotocol EmailService
  (-send [this email]))

;; Resend

(defn- address [email name]
  (if name (str name " <" email ">") email))

(defn resend-body [email]
  {:from (address (:from email) (:from-name email))
   :to [(address (:to email) (:to-name email))]
   :subject (:subject email)
   (if (= "text/html" (:content-type email)) :html :text) (:body email)})

(defrecord ResendEmailService [api-key]
  EmailService
  (-send [_ email]
    (client/post "https://api.resend.com/emails"
                 {:as :json
                  :content-type :json
                  :accept :json
                  :headers {"Authorization" (str "Bearer " api-key)}
                  :form-params (resend-body email)})))

(defmethod ig/init-key ::resend [_ config]
  (map->ResendEmailService config))

(s/def ::api-key string?)

(s/def ::email-config (s/keys :req-un [::api-key]))

(defmethod ig/assert-key ::resend [_ config]
  (when-not (s/valid? ::email-config config)
    (throw (ex-info (s/explain-str ::email-config config) {}))))

(derive ::resend ::email-service)

;; Mock

(defrecord LoggingEmailService [config]
  EmailService
  (-send [_ email]
    (prn "SENT:" email)))

(defmethod ig/init-key ::logging [_ config]
  (map->LoggingEmailService config))

(derive ::logging ::email-service)

;; API

(defn send [email-service email]
  (-send email-service email))

(comment
  (send (integrant.repl.state/system ::resend)
        {:to "you@email.com"
         :from "hi@clojuriststogether.org"
         :subject "Test message"
         :body "This is a test"}))
