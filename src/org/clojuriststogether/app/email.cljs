(ns org.clojuriststogether.app.email
  (:require [promesa.core :as p]
            [org.clojuriststogether.app.json :as json]))

(defn- address [email name]
  (if name (str name " <" email ">") email))

(defn resend-body [email]
  {:from (address (:from email) (:from-name email))
   :to [(address (:to email) (:to-name email))]
   :subject (:subject email)
   (if (= "text/html" (:content-type email)) :html :text) (:body email)})

(defn send!
  "Sends through Resend for {:type :resend :api-key ...}; {:type :logging} only logs."
  [{:keys [type api-key]} email]
  (case type
    :resend (p/let [^js response (js/fetch "https://api.resend.com/emails"
                                           #js {:method "POST"
                                                :headers #js {"Authorization" (str "Bearer " api-key)
                                                              "Content-Type" "application/json"
                                                              "Accept" "application/json"}
                                                :body (json/stringify (resend-body email))})
                    body (.text response)]
              (when-not (.-ok response)
                (throw (ex-info "Resend rejected the email" {:status (.-status response)})))
              (json/parse body))
    :logging (do (js/console.log "SENT:" (pr-str email))
                 (p/resolved nil))))
