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
  (:import (com.starkbank.ellipticcurve Ecdsa PrivateKey PublicKey)
           (java.security KeyPairGenerator)
           (java.security.spec ECGenParameterSpec)
           (java.util Base64)))

(def ^:private content "{\"event\": {\"id\": \"5656565656565656\"}}")

(def ^:private project
  (delay (user/project "sandbox" "5656565656565656" (:private-pem (key/create)))))

(use-fixtures :each (fn [test]
                      (reset! @#'parse/public-keys {})
                      (test)
                      (reset! @#'parse/public-keys {})))


(defn- public-pem [private-key]
  (.toPem (.publicKey private-key)))

(defn- new-key
  "starkbank-ecdsa 1.0.2 cannot read back about 0.4% of its own public keys (a
  coordinate with a leading zero byte), so those are drawn again."
  []
  (let [private-key (PrivateKey/fromPem (:private-pem (key/create)))]
    (try
      (PublicKey/fromPem (public-pem private-key))
      private-key
      (catch RuntimeException _
        (new-key)))))

(defn- pem-of-body [body]
  (str "-----BEGIN PUBLIC KEY-----\n" body "\n-----END PUBLIC KEY-----\n"))

(def ^:private unreadable-pem (pem-of-body "AAAA"))

;; Well-formed DER of the wrong shape: an INTEGER where a SEQUENCE is expected.
(def ^:private wrong-structure-pem (pem-of-body "AgEB"))

(defn- generated-pem
  "SPKI PEM of a freshly generated key pair of another algorithm or curve."
  [algorithm curve]
  (let [generator (KeyPairGenerator/getInstance algorithm)]
    (when curve
      (.initialize generator (ECGenParameterSpec. curve)))
    (pem-of-body (.encodeToString (Base64/getMimeEncoder 64 (.getBytes "\n"))
                                  (.getEncoded (.getPublic (.generateKeyPair generator)))))))

(defn- sign [private-key]
  (str (.toBase64 (Ecdsa/sign content private-key))))

(defn- listed
  "A served key: a private key lists its public pem, a string is listed as it
  is and a map is a raw list entry."
  [served-key]
  (cond
    (map? served-key) served-key
    (string? served-key) {:content served-key}
    :else {:content (public-pem served-key)}))

(defn- reply [private-keys]
  {:status 200
   :body (cheshire/generate-string {:publicKeys (mapv listed private-keys)})})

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

(defn- failure
  "The ex-data of the error `verify` throws, nil when it verifies."
  [signature]
  (try
    (parse/verify content signature @project)
    nil
    (catch clojure.lang.ExceptionInfo exception
      (ex-data exception))))

(defn- verify-listed
  "Verifies a signature by `signer` against a cold cache and a list of `listed` keys."
  [listed-keys signer]
  (reset! @#'parse/public-keys {})
  (let [[_ _ handler] (server listed-keys)]
    (with-redefs [client/request handler]
      (verify (sign signer)))))

(defn- cached-pem []
  (some-> (get @@#'parse/public-keys (:environment @project)) .toPem))

(def ^:private unsorted-content "{\"b\": 1, \"a\": 2}")

(deftest a-signature-from-the-second-key-is-accepted-after-one-fetch-of-ten-keys
  (let [signers [(new-key) (new-key)]
        [sent _ handler] (server signers)]
    (with-redefs [client/request handler]
      (is (= content (verify (sign (second signers)))))
      (is (= 1 (count @sent)))
      (is (re-find #"[?&]limit=10(&|$)" (:url (first @sent)))))))

(deftest the-cached-key-verifies-without-a-request
  (let [signers [(new-key)]
        [sent _ handler] (server signers)]
    (with-redefs [client/request handler]
      (verify (sign (first signers)))
      (is (= content (verify (sign (first signers)))))
      (is (= 1 (count @sent))))))

(deftest a-key-the-api-stopped-listing-is-rejected-once-the-cache-misses
  (let [signers [(new-key) (new-key)]
        [_ served handler] (server signers)]
    (with-redefs [client/request handler]
      (verify (sign (second signers)))
      (reset! served [(first signers)])
      (is (= "invalidSignature" (verify (sign (second signers))))))))

(deftest an-unlisted-key-fetches-once-and-fails
  (let [[sent _ handler] (server [(new-key)])]
    (with-redefs [client/request handler]
      (is (= "invalidSignature" (verify (sign (new-key)))))
      (is (= 1 (count @sent))))))

(deftest an-empty-list-or-one-without-a-usable-key-discards-the-cached-key
  (doseq [listed-keys [[] [unreadable-pem (generated-pem "RSA" nil)]]]
    (let [signers [(new-key)]
          [_ served handler] (server signers)]
      (with-redefs [client/request handler]
        (verify (sign (first signers)))
        (reset! served listed-keys)
        (is (= "invalidSignature" (verify (sign (new-key)))))
        (is (= "invalidSignature" (verify (sign (first signers)))))))))

(deftest a-transport-error-keeps-the-cached-key
  (let [signers [(new-key)]
        [sent _ handler] (server signers)]
    (with-redefs [client/request handler]
      (verify (sign (first signers))))
    (with-redefs [client/request (fn [_] {:status 500 :body "{}"})]
      (is (= 500 (:status (failure (sign (new-key)))))))
    (with-redefs [client/request (fn [_] (throw (java.io.IOException. "boom")))]
      (is (= 0 (:status (failure (sign (new-key)))))))
    (with-redefs [client/request handler]
      (is (= content (verify (sign (first signers)))))
      (is (= 1 (count @sent))))))

(deftest a-200-without-a-list-of-public-keys-is-a-typed-error-that-keeps-the-cache
  (let [signers [(new-key)]
        [sent _ handler] (server signers)]
    (with-redefs [client/request handler]
      (verify (sign (first signers))))
    (doseq [body ["{}" "{\"publicKeys\": null}" "not json"]]
      (with-redefs [client/request (fn [_] {:status 200 :body body})]
        (let [data (failure (sign (new-key)))]
          (is (= "unknownError" (-> data :errors first :code)))
          (is (not= "invalidSignature" (:code data))))))
    (with-redefs [client/request handler]
      (is (= content (verify (sign (first signers)))))
      (is (= 1 (count @sent))))))

(deftest unreadable-and-non-secp256k1-keys-are-skipped
  (let [signer (new-key)]
    (doseq [unusable [unreadable-pem wrong-structure-pem (generated-pem "RSA" nil)
                      (generated-pem "EC" "secp256r1") (generated-pem "Ed25519" nil)
                      {} {:content nil}]]
      (is (= content (verify-listed [unusable signer] signer)))
      (is (= (public-pem signer) (cached-pem))))))

(deftest only-the-first-usable-key-is-cached
  (let [keys [(new-key) (new-key)]]
    (is (= content (verify-listed [(generated-pem "EC" "secp256r1") (first keys) (second keys)] (second keys))))
    (is (= (public-pem (first keys)) (cached-pem)))))

(deftest a-malformed-signature-is-an-invalid-signature-without-a-request
  (let [[sent _ handler] (server [(new-key)])]
    (with-redefs [client/request handler]
      (doseq [signature ["AgEB" "MAQwADAA" "MAYCAQEGASo=" "MEUCIQA=" "" nil "lixo!!"]]
        (testing (pr-str signature)
          (is (= "invalidSignature" (verify signature)))))
      (is (= 0 (count @sent))))))

(deftest a-signature-over-the-canonical-form-of-the-content-verifies
  (let [signer (new-key)
        [_ _ handler] (server [(new-key) signer])
        signature (str (.toBase64 (Ecdsa/sign "{\"a\": 2, \"b\": 1}" signer)))]
    (with-redefs [client/request handler]
      (is (= unsorted-content (parse/verify unsorted-content signature @project))))))

(deftest fifty-concurrent-verifications-with-a-cold-cache-all-succeed
  (let [signers [(new-key) (new-key)]
        [_ _ handler] (server signers)
        signature (sign (second signers))]
    (with-redefs [client/request handler]
      (let [results (mapv (fn [_] (future (verify signature))) (range 50))]
        (is (every? #(= content @%) results))))))
