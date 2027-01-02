(ns babashka.brotli-test
  (:require
   [babashka.brotli :as brotli]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]])
  (:import
   [java.io ByteArrayInputStream ByteArrayOutputStream EOFException InputStream IOException
    OutputStream PipedInputStream PipedOutputStream]
   [java.util Arrays Random]))

(defn- utf8 ^bytes [^String s] (.getBytes s "UTF-8"))

(defn- text [^bytes bs] (String. bs "UTF-8"))

(defn- random-bytes ^bytes [n]
  (let [bs (byte-array n)]
    (.nextBytes (Random. 42) bs)
    bs))

(defn- same? [^bytes a ^bytes b] (Arrays/equals a b))

(defn- compress-stream ^bytes [^bytes bs opts]
  (let [baos (ByteArrayOutputStream.)]
    (with-open [out (brotli/output-stream baos opts)]
      (.write out bs))
    (.toByteArray baos)))

(defn- decompress-stream ^bytes [^bytes bs]
  (let [baos (ByteArrayOutputStream.)]
    (with-open [in (brotli/input-stream (ByteArrayInputStream. bs))]
      (io/copy in baos))
    (.toByteArray baos)))

(defn- take-bytes ^bytes [^bytes bs n] (Arrays/copyOf bs (int n)))

(defn- concat-bytes ^bytes [& arrays]
  (let [baos (ByteArrayOutputStream.)]
    (doseq [^bytes bs arrays] (.write baos bs 0 (alength bs)))
    (.toByteArray baos)))

(defn- error-data [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest round-trip-test
  (doseq [size [0 1 1000 4095 4096 4097 32767 32768 32769 131071 131072 131073 500000]
          [kind bs] {:random (random-bytes size)
                     :repeated (byte-array size (byte 7))}]
    (testing (str kind " " size)
      (is (same? bs (brotli/decompress (brotli/compress bs))))
      (is (same? bs (decompress-stream (brotli/compress bs))))
      (is (same? bs (brotli/decompress (compress-stream bs nil))))
      (is (same? bs (decompress-stream (compress-stream bs nil)))))))

(deftest compress-test
  (testing "a string is encoded as UTF-8"
    (is (= "h\u00e9llo" (text (brotli/decompress (brotli/compress "h\u00e9llo"))))))
  (testing ":quality 11 returns fewer bytes than :quality 1"
    (let [data (str/join " " (map #(* % %) (range 20000)))]
      (is (< (alength (brotli/compress data {:quality 11}))
             (alength (brotli/compress data {:quality 1}))))))
  (testing "random data round-trips at every quality"
    (let [bs (random-bytes 100000)]
      (doseq [quality (range 12)]
        (is (same? bs (brotli/decompress (brotli/compress bs {:quality quality}))) quality)
        (is (same? bs (brotli/decompress (compress-stream bs {:quality quality}))) quality))))
  (testing ":window-log 10 misses a repetition at a larger distance"
    (let [bs (random-bytes 50000)
          data (concat-bytes bs bs)]
      (doseq [compress [brotli/compress compress-stream]]
        (is (< (alength (compress data {:window-log 18})) 51000))
        (is (> (alength (compress data {:window-log 10})) 99000)))))
  (testing ":window-log 25 and 30 produce the same bytes as :window-log 24"
    (let [bs (utf8 "hello")]
      (doseq [compress [brotli/compress compress-stream]
              window-log [25 30]]
        (is (same? (compress bs {:window-log 24}) (compress bs {:window-log window-log})) window-log)))))

(deftest stream-window-test
  (let [window-bits #(bit-and 15 (aget (compress-stream (utf8 "hello") %) 0))]
    (testing "the default window is the same as :window-log 18"
      (is (= (window-bits {:window-log 18}) (window-bits nil))))
    (testing ":window-log 22 changes the window"
      (is (not= (window-bits {:window-log 22}) (window-bits nil))))))

(deftest decompress-test
  (let [compressed (brotli/compress (byte-array 300000))]
    (testing ":max-size allows output of that size"
      (is (= 300000 (alength (brotli/decompress compressed {:max-size 300000})))))
    (testing ":max-size throws on larger output"
      (is (= {:max-size 299999} (error-data #(brotli/decompress compressed {:max-size 299999}))))))
  (testing "data after the end throws"
    (is (= {:error "Trailing data"}
           (error-data #(brotli/decompress (concat-bytes (brotli/compress "a") (brotli/compress "b")))))))
  (testing "invalid input throws"
    (is (:error (error-data #(brotli/decompress (utf8 "this is not brotli"))))))
  (testing "truncated input throws"
    (let [compressed (brotli/compress (random-bytes 1000))]
      (doseq [n [0 3 10 (dec (alength compressed))]]
        (is (= {:error "Truncated input"} (error-data #(brotli/decompress (take-bytes compressed n)))) n)))))

(deftest flush-test
  (let [baos (ByteArrayOutputStream.)
        out (brotli/output-stream baos)
        event (utf8 (str/join " " (range 300)))
        sizes (vec (for [_ (range 3)]
                     (do (.write out event)
                         (.flush out)
                         (.size baos))))]
    (testing "flush makes all data readable while the stream is open"
      (let [in (brotli/input-stream (ByteArrayInputStream. (.toByteArray baos)))
            bs (byte-array (* 3 (alength event)))]
        (is (= (alength bs) (.readNBytes ^InputStream in bs 0 (alength bs))))
        (is (same? (concat-bytes event event event) bs))
        (is (thrown? EOFException (.read ^InputStream in)))))
    (testing "a repeated event takes fewer bytes than the first"
      (is (< (- (sizes 1) (sizes 0)) (quot (sizes 0) 10))))
    (testing "a flush without new data writes nothing"
      (.flush out)
      (is (= (sizes 2) (.size baos))))
    (.close out)))

(deftest read-does-not-wait-for-more-input-test
  (let [pipe-in (PipedInputStream. 65536)
        pipe-out (PipedOutputStream. pipe-in)
        out (brotli/output-stream pipe-out)
        in (brotli/input-stream pipe-in)
        buf (byte-array 100)]
    (doseq [message ["one" "two"]]
      (.write out (utf8 message))
      (.flush out)
      (let [n (deref (future (.read ^InputStream in buf)) 5000 :timeout)]
        (is (= 3 n))
        (is (= message (text (take-bytes buf 3))))))
    (.close out)
    (is (= -1 (.read ^InputStream in)))
    (.close in)))

(deftest small-read-test
  (let [baos (ByteArrayOutputStream.)
        out (brotli/output-stream baos)
        data (str/join " " (range 30000))]
    (.write out (utf8 data))
    (.flush out)
    (doseq [size [1 4 1000]]
      (testing (str "reads of " size " bytes return all flushed data before the EOFException")
        (let [in (brotli/input-stream (ByteArrayInputStream. (.toByteArray baos)))
              buf (byte-array size)
              result (ByteArrayOutputStream.)]
          (is (thrown? EOFException
                       (loop []
                         (.write result buf 0 (.read ^InputStream in buf))
                         (recur))))
          (is (= data (text (.toByteArray result)))))))
    (.close out))
  (testing "reads of 4 bytes return available data while the input is open"
    (let [pipe-in (PipedInputStream. 65536)
          out (brotli/output-stream (PipedOutputStream. pipe-in))
          in (brotli/input-stream pipe-in)
          buf (byte-array 4)]
      (.write out (utf8 "hello world"))
      (.flush out)
      (is (= [4 4 3] (vec (repeatedly 3 #(deref (future (.read ^InputStream in buf)) 5000 :timeout)))))
      (.close out)
      (.close in))))

(deftest output-stream-test
  (testing "single bytes and slices"
    (let [baos (ByteArrayOutputStream.)]
      (with-open [out (brotli/output-stream baos)]
        (.write out (int 104))
        (.write out (utf8 "xxellox") 2 4))
      (is (= "hello" (text (brotli/decompress (.toByteArray baos)))))))
  (testing "a writer on top"
    (let [baos (ByteArrayOutputStream.)]
      (with-open [w (io/writer (brotli/output-stream baos))]
        (.write w "hello"))
      (is (= "hello" (text (brotli/decompress (.toByteArray baos)))))))
  (testing "a range outside the array throws"
    (with-open [out (brotli/output-stream (ByteArrayOutputStream.))]
      (is (thrown? IndexOutOfBoundsException (.write out (byte-array 3) 2 2)))))
  (testing "close ends an empty stream"
    (is (= 0 (alength (brotli/decompress (compress-stream (byte-array 0) nil))))))
  (testing "a second close does nothing, write and flush after close throw"
    (let [baos (ByteArrayOutputStream.)
          out (brotli/output-stream baos)]
      (.close out)
      (let [size (.size baos)]
        (.close out)
        (is (= size (.size baos))))
      (is (thrown? IOException (.write out (byte-array 1))))
      (is (thrown? IOException (.flush out))))))

(deftest failing-output-test
  (let [closed (atom 0)
        target (proxy [OutputStream] []
                 (write
                   ([_] (throw (IOException. "broken pipe")))
                   ([_ _ _] (throw (IOException. "broken pipe"))))
                 (flush [])
                 (close [] (swap! closed inc)))
        out (brotli/output-stream target)]
    (.write out (utf8 "hello"))
    (is (thrown-with-msg? IOException #"broken pipe" (.flush out)))
    (testing "later writes throw"
      (is (thrown? IOException (.write out (utf8 "hello")))))
    (testing "close closes the target once"
      (.close out)
      (.close out)
      (is (= 1 @closed)))))

(deftest failing-close-test
  (let [closed (atom 0)
        target (proxy [OutputStream] []
                 (write
                   ([_] (throw (IOException. "broken pipe")))
                   ([_ _ _] (throw (IOException. "broken pipe"))))
                 (flush [])
                 (close [] (swap! closed inc)))
        out (brotli/output-stream target)]
    (.write out (utf8 "hello"))
    (is (thrown-with-msg? IOException #"broken pipe" (.close out)))
    (is (= 1 @closed))
    (is (thrown-with-msg? IOException #"closed" (.write out (utf8 "hello"))))))

(deftest input-stream-test
  (testing "single bytes, with values above 127"
    (with-open [in (brotli/input-stream (ByteArrayInputStream. (brotli/compress (byte-array [1 -1]))))]
      (is (= [1 255 -1 -1] (vec (repeatedly 4 #(.read ^InputStream in)))))))
  (testing "data after the end throws an IOException"
    (is (thrown-with-msg? IOException #"after the end"
                          (decompress-stream (concat-bytes (brotli/compress "a") (brotli/compress "b"))))))
  (testing "invalid input throws an IOException"
    (is (thrown? IOException (decompress-stream (utf8 "this is not brotli")))))
  (testing "empty input throws an EOFException"
    (is (thrown? EOFException (decompress-stream (byte-array 0)))))
  (testing "read after close throws"
    (let [in (brotli/input-stream (ByteArrayInputStream. (brotli/compress "a")))]
      (.close in)
      (.close in)
      (is (thrown? IOException (.read ^InputStream in))))))

(deftest native-memory-test
  (let [freed (atom 0)
        free (fn [ctx] (#'brotli/c-free-decoder ctx) (swap! freed inc))
        create #(#'brotli/native-state @#'brotli/create-decoder free)]
    (testing ":free! frees once"
      (let [{:keys [free!]} (create)]
        (free!)
        (free!)
        (is (= 1 @freed))))
    (testing "garbage collection frees the rest"
      (dotimes [_ 20] (create))
      (loop [i 0]
        (when (and (< i 100) (< @freed 21))
          (System/gc)
          (Thread/sleep 20)
          (recur (inc i))))
      (is (= 21 @freed)))))

(deftest close-on-another-thread-test
  (testing "close during writes ends the writer with an IOException"
    (let [bs (random-bytes 50000)]
      (dotimes [i 50]
        (let [out (brotli/output-stream (ByteArrayOutputStream.))
              writer (future (try (loop []
                                    (.write out bs)
                                    (.flush out)
                                    (recur))
                                  (catch IOException e (ex-message e))))]
          (Thread/sleep (long (mod i 3)))
          (.close out)
          (is (= "Stream closed" (deref writer 5000 :timeout))))))))
