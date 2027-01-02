;; Shared counter with reitit, Datastar and brotli. Run: bb examples/datastar.clj
(ns datastar
  (:require [babashka.deps :as deps]))

(deps/add-deps '{:deps {org.babashka/brotli {:mvn/version "0.1.1"}
                        ;; reitit 0.11.0 does not load in bb, the master branch does
                        metosin/reitit-core {:git/url "https://github.com/metosin/reitit"
                                             :git/sha "d64885ad9441c0c941ebdcaa12150a748758615c"
                                             :deps/root "modules/reitit-core"
                                             :deps/manifest :deps}
                        metosin/reitit-ring {:git/url "https://github.com/metosin/reitit"
                                             :git/sha "d64885ad9441c0c941ebdcaa12150a748758615c"
                                             :deps/root "modules/reitit-ring"
                                             :deps/manifest :deps}
                        ;; dependencies of reitit, which bb does not read from its project.clj
                        meta-merge/meta-merge {:mvn/version "1.0.0"}
                        ring/ring-core {:mvn/version "1.15.6"}
                        dev.data-star.clojure/http-kit {:mvn/version "1.0.0-RC8"}}})

(require '[babashka.brotli :as brotli]
         '[clojure.string :as str]
         '[hiccup2.core :as h]
         '[org.httpkit.server :as http]
         '[reitit.ring :as reitit]
         '[starfederation.datastar.clojure.adapter.common :as ac]
         '[starfederation.datastar.clojure.adapter.http-kit :as hk]
         '[starfederation.datastar.clojure.api :as d*])

(def brotli-profile
  {ac/wrap-output-stream (fn [os] (-> os brotli/output-stream ac/->os-writer))
   ac/write! (ac/->write-with-temp-buffer!)
   ac/content-encoding "br"})

(def clicks (atom 0))
(def clients (atom #{}))

(defn counter []
  (h/html [:h1#counter "Clicks: " @clicks]))

(defn push! [sses]
  (locking clients
    (run! #(d*/patch-elements! % (str (counter))) sses)))

(add-watch clicks :push (fn [_ _ _ _] (push! @clients)))

(defn page [_]
  {:status 200
   :headers {"Content-Type" "text/html; charset=utf-8"}
   :body (str "<!DOCTYPE html>"
              (h/html [:html
                       [:head
                        [:title "Shared counter"]
                        [:script {:type "module" :src d*/CDN-url}]]
                       [:body {:data-init (d*/sse-get "/updates")}
                        (counter)
                        [:button {:data-on:click (d*/sse-post "/click")} "Click"]]]))})

(defn updates [req]
  (hk/->sse-response req
    {hk/write-profile (if (str/includes? (get-in req [:headers "accept-encoding"] "") "br")
                        brotli-profile
                        hk/basic-profile)
     hk/on-open (fn [sse]
                  (swap! clients conj sse)
                  (push! [sse]))
     hk/on-close (fn [sse _] (swap! clients disj sse))}))

(defn click [_]
  (swap! clicks inc)
  {:status 204})

(def app
  (reitit/ring-handler
   (reitit/router [["/" {:get page}]
                   ["/updates" {:get updates}]
                   ["/click" {:post click}]])
   (reitit/create-default-handler)))

(http/run-server app {:port 8080})
(println "http://localhost:8080")
@(promise)
