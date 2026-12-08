(ns starkinfra.parse-public-keys-test
  "Offline suite for signature verification against every Stark Infra public
  key. `clj-http.client/request` is stubbed with the /public-key replies, so key
  parsing and signature checks run for real with no credentials or network."
  (:require [cheshire.core :as cheshire]
            [clj-http.client :as client]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [starkinfra.key :as key]
            [starkinfra.user :as user]
            [starkinfra.utils.parse :as parse])
  (:import (com.starkbank.ellipticcurve Ecdsa PrivateKey)))

(def ^:private content "{\"event\": {\"id\": \"5656565656565656\"}}")

(def ^:private project
  (delay (user/project "sandbox" "5656565656565656" (:private-pem (key/create)))))

(use-fixtures :each (fn [test]
                      (reset! @#'parse/public-keys {})
                      (test)
                      (reset! @#'parse/public-keys {})))


(defn- new-key []
  (PrivateKey/fromPem (:private-pem (key/create))))

(defn- public-pem [private-key]
  (.toPem (.publicKey private-key)))

(defn- sign [private-key]
  (str (.toBase64 (Ecdsa/sign content private-key))))

(defn- reply [private-keys]
  {:status 200
   :body (cheshire/generate-string {:publicKeys (mapv (fn [k] {:content (public-pem k)}) private-keys)})})

(defn- server
  "Returns the sent-requests atom, the served-keys atom and a
  `clj-http.client/request` stand-in that lists the served keys."
  [private-keys]
  (let [sent (atom [])
        served (atom private-keys)]
    [sent served (fn [request]
                   (swap! sent conj request)
                   (reply @served))]))

(defn- verify [signature]
  (try
    (parse/verify content signature @project)
    (catch clojure.lang.ExceptionInfo exception
      (:code (ex-data exception)))))


(deftest a-signature-from-the-second-key-is-accepted
  (let [signers [(new-key) (new-key)]
        [sent _ handler] (server signers)]
    (with-redefs [client/request handler]
      (testing "one fetch, the second key verifies"
        (is (= content (verify (sign (second signers)))))
        (is (= 1 (count @sent))))
      (testing "the request asks for ten keys"
        (is (re-find #"[?&]limit=10(&|$)" (:url (first @sent))))))))

(deftest the-newest-key-verifies-from-the-cache
  (let [signers [(new-key) (new-key)]
        [sent _ handler] (server signers)]
    (with-redefs [client/request handler]
      (verify (sign (first signers)))
      (is (= content (verify (sign (first signers)))))
      (is (= 1 (count @sent))))))

(deftest an-older-key-is-checked-against-a-fresh-list
  (let [signers [(new-key) (new-key)]
        [sent _ handler] (server signers)]
    (with-redefs [client/request handler]
      (verify (sign (second signers)))
      (is (= content (verify (sign (second signers)))))
      (is (= 2 (count @sent))))))

(deftest an-older-key-removed-from-the-api-is-rejected
  (let [signers [(new-key) (new-key)]
        [_ served handler] (server signers)]
    (with-redefs [client/request handler]
      (verify (sign (second signers)))
      (reset! served [(first signers)])
      (is (= "invalidSignature" (verify (sign (second signers))))))))

(deftest no-matching-key-refetches-once-and-fails
  (let [[sent _ handler] (server [(new-key) (new-key)])]
    (with-redefs [client/request handler]
      (is (= "invalidSignature" (verify (sign (new-key)))))
      (is (= 2 (count @sent))))))

(deftest an-empty-list-keeps-the-cached-key
  (let [signers [(new-key)]
        [_ served handler] (server signers)]
    (with-redefs [client/request handler]
      (verify (sign (first signers)))
      (reset! served [])
      (is (= "invalidSignature" (verify (sign (new-key)))))
      (is (= content (verify (sign (first signers))))))))
