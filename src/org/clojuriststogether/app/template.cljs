(ns org.clojuriststogether.app.template
  (:require [org.clojuriststogether.app.html :as html]
            [org.clojuriststogether.app.session :as session]))

(def nav-link ["block" "py-1" "text-gray-700" "hover:text-blue-700"])

(def base-styles
  "main h1 { font-size: 1.25rem; font-weight: 600; margin-bottom: 0.5rem; }
   main p { margin-bottom: 0.25rem; }")

(defn template [req & body]
  (html/html5 {:lang "en"}
              [:head
               [:meta {:charset "utf-8"}]
               [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
               [:title "Clojurists Together Members"]
               [:link {:href "https://unpkg.com/tailwindcss@^1.0/dist/tailwind.min.css" :rel "stylesheet"}]
               [:style (html/raw base-styles)]]
              [:body.flex.flex-col.min-h-screen.bg-gray-100.text-gray-800.antialiased
               [:nav.bg-white.border-b.border-gray-200 {:role "navigation"}
                [:div.container.mx-auto.px-4.py-3.flex.flex-wrap.items-center.justify-between
                 [:a.font-semibold.text-lg.text-gray-900 {:href "/" :rel "home"}
                  "Clojurists Together"]
                 [:ul.flex.items-center.space-x-6.text-sm
                  [:li
                   [:a {:class nav-link :href "https://clojuriststogether.org" :title "clojuriststogether.org"} "clojuriststogether.org"]]
                  (if (session/member-id req)
                    [:li
                     [:form {:method "POST" :action "/logout"
                             :style "margin-block-end: 0;"}
                      (session/anti-forgery-field req)
                      [:button {:class nav-link} "Logout"]]]
                    [:li
                     [:a {:class nav-link :href "/login" :title "Login"} "Login"]])]]]
               [:main.flex-grow.flex.justify-center.px-4.py-10
                [:div.w-full.max-w-md
                 body]]
               [:footer.bg-white.border-t.border-gray-200
                [:div.container.mx-auto.px-4.py-4.flex.flex-wrap.justify-between.text-sm.text-gray-600
                 [:span "© Clojurists Together Foundation"]
                 [:a.hover:text-blue-700 {:href "mailto:hi@clojuriststogether.org"} "hi@clojuriststogether.org"]]]]))
