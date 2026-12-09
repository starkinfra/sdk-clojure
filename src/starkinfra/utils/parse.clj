(ns starkinfra.utils.parse
  "Signature verification and hydration of content posted to your endpoints.

  Mirrors core-python's `starkcore/utils/parse.py`: the signature is checked
  against the raw content first and against python's canonical rendering of the
  same JSON second, because the API signs one or the other depending on the
  route. The cached key (the first usable key of the list) is tried first; on
  a miss both checks are repeated once against every key of a freshly fetched
  list, so a key rotation costs one extra request instead of a rejected webhook."
  (:require [cheshire.core :as cheshire]
            [starkinfra.utils.case :refer [cast-keys-to-kebab]]
            [starkinfra.utils.json :as json]
            [starkinfra.utils.rest :as rest])
  (:import (com.starkbank.ellipticcurve Ecdsa PublicKey Signature)
           (com.starkbank.ellipticcurve.utils ByteString)))

;; Keyed by environment so a process that talks to both sandbox and production
;; never verifies a sandbox payload against the production key.
(def ^:private public-keys (atom {}))


(defn- invalid-signature [message]
  (ex-info message {:code "invalidSignature" :message message}))

(defn- decode-signature [signature]
  (try
    (Signature/fromBase64 (ByteString. (.getBytes ^String signature "UTF-8")))
    (catch Exception _
      (throw (invalid-signature "The provided signature is not valid")))))

(defn- parse-key
  "The key `pem` holds, or nil when unreadable: starkbank-ecdsa 1.0.2 knows
  secp256k1 only and raises generic RuntimeExceptions (NPE for a nil PEM) for
  anything else. java.lang.Error is not caught."
  [pem]
  (try
    (PublicKey/fromPem pem)
    (catch Exception _
      nil)))

(defn- canonical
  "`json.dumps(json.loads(content), sort_keys=True)`, the form the API signs on
  the routes that do not sign the raw body. nil when the content is not JSON."
  [content]
  (try
    (json/dumps (cheshire/parse-string content) true)
    (catch Exception _
      nil)))

(defn- key-verifies?
  "The content as received against `public-key`, then its canonical form, which
  is rendered at most once for all keys."
  [content normalized signature public-key]
  (boolean (or (Ecdsa/verify ^String content signature public-key)
               (when-let [rendered @normalized]
                 (Ecdsa/verify ^String rendered signature public-key)))))

(defn- listed-key-verifies?
  "Reads the listed PEMs one at a time until a key verifies. The first readable
  key replaces the cached one; a list with none drops it; a failed fetch throws
  before the cache is touched."
  [user verifies?]
  (let [environment (:environment user)
        outcome (reduce (fn [cached? pem]
                          (if-let [public-key (parse-key pem)]
                            (do (when-not cached?
                                  (swap! public-keys assoc environment public-key))
                                (if (verifies? public-key) (reduced :verified) true))
                            cached?))
                        false
                        (rest/get-public-keys user))]
    (when (false? outcome)
      (swap! public-keys dissoc environment))
    (= :verified outcome)))

(defn verify
  "Checks that `content` was signed by Stark Infra and returns it unchanged.
  Throws an ex-info carrying `:code \"invalidSignature\"` otherwise.

  ## Parameters (required):
    - `content` [string]: response content from the request received at your endpoint (not parsed)
    - `signature` [string]: base-64 digital signature received at response header \"Digital-Signature\"
    - `user` [map]: Project or Organization map returned from starkinfra.user/project or starkinfra.user/organization

  ## Return:
    - the verified content string"
  [content signature user]
  (let [decoded (decode-signature signature)
        normalized (delay (canonical content))
        verifies? #(key-verifies? content normalized decoded %)
        cached (get @public-keys (:environment user))]
    (if (or (and cached (verifies? cached))
            (listed-key-verifies? user verifies?))
      content
      (throw (invalid-signature
              "The provided signature and content do not match the Stark Infra public key")))))

(defn parse-and-verify
  "Verifies `content` and hydrates it as a kebab-keyed map.

  ## Parameters (required):
    - `content` [string]: response content from the request received at your endpoint (not parsed)
    - `signature` [string]: base-64 digital signature received at response header \"Digital-Signature\"
    - `user` [map]: Project or Organization map returned from starkinfra.user/project or starkinfra.user/organization
    - `key` [string or nil]: envelope key to unwrap after parsing. `starkinfra.event/parse`
      passes \"event\"; every other resource's parse passes nil, because the API posts
      those payloads unwrapped.

  ## Return:
    - map with kebab-case keys"
  [content signature user key]
  (let [verified (verify content signature user)
        parsed (cheshire/parse-string verified true)]
    (cast-keys-to-kebab (if key (get parsed (keyword key)) parsed))))
