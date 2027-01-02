(ns babashka.brotli
  "Brotli compression.

  Compress and decompress a value:

      (require '[babashka.brotli :as brotli])
      (brotli/decompress (brotli/compress \"hello\"))

  Compress and decompress a stream:

      (require '[clojure.java.io :as io])
      (with-open [out (brotli/output-stream (io/output-stream \"data.br\"))]
        (io/copy (io/file \"data\") out))
      (with-open [in (brotli/input-stream (io/input-stream \"data.br\"))]
        (slurp in))"
  (:require
   [babashka.artifact :as artifact]
   [babashka.ffi :as ffi :refer [defcfn]])
  (:import
   [java.io ByteArrayOutputStream EOFException InputStream IOException OutputStream]
   [java.util Arrays]))

(def ^:private lib
  (delay
    (ffi/load-library (or (System/getProperty "babashka.brotli.native-lib")
                          (System/getenv "BABASHKA_BROTLI_NATIVE_LIB")
                          (artifact/file 'org.babashka/brotli)))))

(defcfn ^:private c-max-compressed-size {:library lib} "BrotliEncoderMaxCompressedSize"
  [:size_t] :size_t)
(defcfn ^:private c-compress {:library lib} "BrotliEncoderCompress"
  [:int :int :int :size_t :pointer :pointer :pointer] :int)
(defcfn ^:private c-create-encoder {:library lib} "BrotliEncoderCreateInstance"
  [:pointer :pointer :pointer] :pointer)
(defcfn ^:private c-free-encoder {:library lib} "BrotliEncoderDestroyInstance" [:pointer] :void)
(defcfn ^:private c-encoder-set {:library lib} "BrotliEncoderSetParameter"
  [:pointer :int :int] :int)
(defcfn ^:private c-compress-stream {:library lib} "BrotliEncoderCompressStream"
  [:pointer :int :pointer :pointer :pointer :pointer :pointer] :int)
(defcfn ^:private c-more-output {:library lib} "BrotliEncoderHasMoreOutput" [:pointer] :int)
(defcfn ^:private c-create-decoder {:library lib} "BrotliDecoderCreateInstance"
  [:pointer :pointer :pointer] :pointer)
(defcfn ^:private c-free-decoder {:library lib} "BrotliDecoderDestroyInstance" [:pointer] :void)
(defcfn ^:private c-decompress-stream {:library lib} "BrotliDecoderDecompressStream"
  [:pointer :pointer :pointer :pointer :pointer :pointer] :int)
(defcfn ^:private c-more-decoded {:library lib} "BrotliDecoderHasMoreOutput" [:pointer] :int)
(defcfn ^:private c-error-code {:library lib} "BrotliDecoderGetErrorCode" [:pointer] :int)
(defcfn ^:private c-error-string {:library lib} "BrotliDecoderErrorString" [:int] :string)

(def ^:private param-quality 1)
(def ^:private param-window 2)
(def ^:private mode-generic 0)
(def ^:private op-process 0)
(def ^:private op-flush 1)
(def ^:private op-finish 2)
(def ^:private result-error 0)
(def ^:private result-finished 1)
(def ^:private result-more-output 3)

(def ^:private default-quality 5)
(def ^:private default-window-log 22)
(def ^:private default-stream-window-log 18)
(def ^:private max-window-log 24)

(def ^:private stream-buffer-size 32768)
(def ^:private block-size 131072)
(def ^:private min-output-size 4096)

(defn- create-ctx [create]
  (let [ctx (create ffi/null ffi/null ffi/null)]
    (when (ffi/null? ctx)
      (throw (ex-info "brotli: cannot create a context" {})))
    ctx))

(defn- create-encoder [{:keys [quality window-log]}]
  (let [ctx (create-ctx c-create-encoder)]
    (c-encoder-set ctx param-quality (or quality default-quality))
    (c-encoder-set ctx param-window (or window-log default-stream-window-log))
    ctx))

(defn- create-decoder [] (create-ctx c-create-decoder))

(defn- error-name [ctx]
  (c-error-string (c-error-code ctx)))

(defn- buffers
  "Returns an input buffer src, an output buffer dst, and the sizes and pointers
  that a brotli call updates."
  [arena src dst]
  {:src src
   :dst dst
   :in-size (ffi/alloc arena :size_t)
   :in-next (ffi/alloc arena :pointer)
   :out-size (ffi/alloc arena :size_t)
   :out-next (ffi/alloc arena :pointer)})

(defn- native-state
  "Returns a brotli context with an input and output buffer.
  The :free! function releases them once.
  They are also released after :ctx is garbage collected."
  [create free]
  (let [arena (ffi/shared-arena)
        lock (Object.)
        live? (atom true)
        free! (fn [ctx]
                (locking lock
                  (when @live?
                    (reset! live? false)
                    (try (free ctx)
                         (finally (.close ^java.lang.AutoCloseable arena))))))
        ctx (try (ffi/reinterpret (create) 1 (ffi/auto-arena) free!)
                 (catch Throwable e
                   (.close ^java.lang.AutoCloseable arena)
                   (throw e)))]
    (try
      {:ctx ctx
       :bufs (buffers arena
                      (ffi/alloc arena stream-buffer-size)
                      (ffi/alloc arena stream-buffer-size))
       :lock lock :live? live? :free! (fn [] (free! ctx))}
      (catch Throwable e
        (free! ctx)
        (throw e)))))

(defn- set-input! [{:keys [src in-size in-next]} size]
  (ffi/write in-size :size_t size)
  (ffi/write in-next :pointer src))

(defn- input-left? [{:keys [in-size]}]
  (pos? (long (ffi/read in-size :size_t))))

(defn- set-output! [{:keys [dst out-size out-next]} size]
  (ffi/write out-size :size_t size)
  (ffi/write out-next :pointer dst))

(defn- output-count
  "Returns the number of bytes written to an output buffer of size bytes."
  [{:keys [out-size]} size]
  (- (long size) (long (ffi/read out-size :size_t))))

(defn- compress-step! [ctx op {:keys [in-size in-next out-size out-next]}]
  (c-compress-stream ctx op in-size in-next out-size out-next ffi/null))

(defn- decompress-step! [ctx {:keys [in-size in-next out-size out-next]}]
  (c-decompress-stream ctx in-size in-next out-size out-next ffi/null))

;; copies twice, see https://github.com/babashka/ffi/issues/62
(defn- write-slice! [src ^bytes bs off n]
  (let [off (int off)
        n (int n)]
    (ffi/write-array src :byte (if (and (zero? off) (= n (alength bs)))
                                 bs
                                 (Arrays/copyOfRange bs off (int (+ off n)))))))

(defn- check-range [^bytes bs off len]
  (when (or (neg? (long off)) (neg? (long len)) (> (+ (long off) (long len)) (alength bs)))
    (throw (IndexOutOfBoundsException.
            (str "offset " off ", length " len ", array length " (alength bs))))))

(defn- ->bytes ^bytes [data]
  (if (string? data)
    (.getBytes ^String data "UTF-8")
    data))

(defn compress
  "Returns `data` compressed with brotli in a byte array.
  `data` is a byte array, or a string that is encoded as UTF-8.

  Options:

  - `:quality`: the compression quality, from 0 to 11. 5 by default.
    A higher quality takes more time and usually returns fewer bytes.
    Use 11 for data that is compressed once and sent many times.
  - `:window-log`: the maximum window size as a power of 2, from 10 to 24.
    22 by default, which is 4 MB."
  ([data] (compress data nil))
  ([data {:keys [quality window-log]}]
   (let [bs (->bytes data)
         size (alength bs)]
     (with-open [arena (ffi/confined-arena)]
       (let [src (ffi/alloc-from arena [:array :byte] bs)
             bound (c-max-compressed-size size)
             dst (ffi/alloc arena bound)
             dst-size (ffi/alloc-from arena :size_t bound)]
         (when (zero? (long (c-compress (or quality default-quality)
                                        ;; brotli writes a non-standard format above 24
                                        (min (or window-log default-window-log) max-window-log)
                                        mode-generic size src dst-size dst)))
           (throw (ex-info "brotli: compression failed" {})))
         (ffi/read-array dst :byte (ffi/read dst-size :size_t)))))))

(defn output-stream
  "Returns a `java.io.OutputStream` that writes brotli compressed data to `out`.

  Flushing the stream writes everything so far to `out` and flushes `out`.
  The reader can decompress it without waiting for more.
  Later data still compresses against earlier data.
  Flush once per message, since each flush adds a few bytes.

  Closing the stream ends the brotli data, closes `out` and frees native memory.
  If another thread is writing to the stream, close waits for that write.
  Writing to a closed stream throws an `IOException`.

  An open stream with the default options takes up to 3 MB of native memory.

  Options:

  - `:quality`: the compression quality, from 0 to 11. 5 by default.
    A higher quality takes more time and memory and usually writes fewer bytes.
  - `:window-log`: the maximum window size as a power of 2, from 10 to 24.
    18 by default, which is 256 KB.
    A larger window finds repetition at a larger distance and takes more memory.
    An open stream with `:window-log` 22 takes up to 15 MB."
  (^OutputStream [out] (output-stream out nil))
  (^OutputStream [^OutputStream out opts]
   (let [{:keys [ctx bufs lock live? free!]} (native-state #(create-encoder opts) c-free-encoder)
         {:keys [src dst]} bufs
         failed? (atom false)
         step! (fn [op]
                 (loop []
                   (set-output! bufs stream-buffer-size)
                   (when (zero? (long (compress-step! ctx op bufs)))
                     (throw (IOException. "brotli: compression failed")))
                   (let [n (long (output-count bufs stream-buffer-size))]
                     (when (pos? n)
                       (.write out ^bytes (ffi/read-array dst :byte n) 0 (int n))))
                   (when (or (input-left? bufs) (pos? (long (c-more-output ctx))))
                     (recur))))
         run-op! (fn [op]
                   (set-input! bufs 0)
                   (step! op))
         attempt! (fn [f]
                    (locking lock
                      (when-not @live? (throw (IOException. "Stream closed")))
                      (when @failed? (throw (IOException. "An earlier write failed")))
                      (try (f)
                           (catch Throwable e
                             (reset! failed? true)
                             (throw e)))))
         write! (fn [^bytes bs off len]
                  (check-range bs off len)
                  (let [end (+ (long off) (long len))]
                    (attempt!
                     (fn []
                       (loop [off (long off)]
                         (when (< off end)
                           (let [n (min (- end off) (long stream-buffer-size))]
                             (write-slice! src bs off n)
                             (set-input! bufs n)
                             (step! op-process)
                             (recur (+ off n)))))))))]
     (proxy [OutputStream] []
       (write
         ([b]
          (if (bytes? b)
            (write! b 0 (alength ^bytes b))
            (write! (byte-array [(unchecked-byte (int b))]) 0 1)))
         ([b off len] (write! b off len)))
       (flush []
         (attempt! (fn []
                     (run-op! op-flush)
                     (.flush out))))
       (close []
         (locking lock
           (when @live?
             (try
               (when-not @failed? (run-op! op-finish))
               (finally
                 (try (free!)
                      (finally (.close out))))))))))))

(defn input-stream
  "Returns a `java.io.InputStream` that reads brotli compressed data from `in`.

  A read returns data as soon as it can be decompressed.
  Throws an `EOFException` if `in` ends before the end of the brotli data, after
  returning the data before it.
  Throws an `IOException` if the data is not valid, or if more data follows it.

  A small input can decompress to a very large output.
  The stream does not limit the output size.
  For data from an untrusted source, limit the number of bytes you read.

  Closing the stream closes `in` and frees native memory."
  ^InputStream [^InputStream in]
  (let [{:keys [ctx bufs lock live? free!]} (native-state create-decoder c-free-decoder)
        {:keys [src dst]} bufs
        buf (byte-array stream-buffer-size)
        finished? (atom false)
        pending? (atom false)
        fill! (fn []
                (let [n (.read in buf 0 (alength buf))]
                  (when (pos? n)
                    (write-slice! src buf 0 n)
                    (set-input! bufs n))
                  n))
        decode! (fn [b off len]
                  (let [size (min (long len) (long stream-buffer-size))]
                    (set-output! bufs size)
                    (let [result (decompress-step! ctx bufs)
                          n (long (output-count bufs size))]
                      (when (= result-error result)
                        (throw (IOException. (str "brotli: " (error-name ctx)))))
                      (reset! finished? (= result-finished result))
                      (reset! pending? (pos? (long (c-more-decoded ctx))))
                      (when (pos? n)
                        ;; copies twice, see https://github.com/babashka/ffi/issues/61
                        (System/arraycopy (ffi/read-array dst :byte n) 0 b (int off) (int n)))
                      n)))
        read! (fn [b off len]
                (check-range b off len)
                (locking lock
                  (when-not @live? (throw (IOException. "Stream closed")))
                  (if (zero? (long len))
                    0
                    (loop []
                      (cond @finished?
                            (if (or (input-left? bufs) (not (neg? (long (fill!)))))
                              (throw (IOException. "brotli: data after the end of the brotli data"))
                              -1)
                            (or @pending? (input-left? bufs))
                            (let [n (long (decode! b off len))]
                              (if (pos? n) n (recur)))
                            (not (neg? (long (fill!)))) (recur)
                            :else (throw (EOFException. "brotli: input ends before the end of the data")))))))]
    (proxy [InputStream] []
      (read
        ([] (let [b (byte-array 1)]
              (if (neg? (long (read! b 0 1)))
                -1
                (bit-and 0xff (aget b 0)))))
        ([b] (read! b 0 (alength ^bytes b)))
        ([b off len] (read! b off len)))
      (available [] 0)
      (close []
        ;; closing in first ends a read that blocks on another thread
        (try (.close in)
             (finally (free!)))))))

(defn decompress
  "Returns the decompressed content of `bs` in a byte array.
  `bs` is a byte array with brotli compressed data.
  Throws an `ex-info` if `bs` is not valid or not complete.

  A small input can decompress to a very large output.
  Set `:max-size` for data from an untrusted source.

  Options:

  - `:max-size`: the largest output to return, in bytes. No limit by default.
    Throws an `ex-info` if the output is larger."
  ([bs] (decompress bs nil))
  ([bs {:keys [max-size]}]
   (let [size (alength ^bytes bs)
         dst-size (-> (* 8 size) (max (long min-output-size)) (min (long block-size)))
         result (ByteArrayOutputStream.)
         ctx (create-decoder)]
     (try
       (with-open [arena (ffi/confined-arena)]
         (let [{:keys [dst] :as bufs} (buffers arena
                                               (ffi/alloc-from arena [:array :byte] bs)
                                               (ffi/alloc arena dst-size))]
           (set-input! bufs size)
           (loop []
             (set-output! bufs dst-size)
             (let [status (decompress-step! ctx bufs)
                   n (long (output-count bufs dst-size))]
               (when (= result-error status)
                 (let [message (error-name ctx)]
                   (throw (ex-info (str "brotli: " message) {:error message}))))
               (when (and max-size (> (+ (.size result) n) (long max-size)))
                 (throw (ex-info (str "brotli: output is larger than :max-size " max-size)
                                 {:max-size max-size})))
               (cond (= result-more-output status)
                     (do (.writeBytes result ^bytes (ffi/read-array dst :byte n))
                         (recur))
                     (not= result-finished status)
                     (throw (ex-info "brotli: input ends before the end of the data"
                                     {:error "Truncated input"}))
                     (input-left? bufs)
                     (throw (ex-info "brotli: data after the end of the brotli data"
                                     {:error "Trailing data"}))
                     (zero? (.size result))
                     (ffi/read-array dst :byte n)
                     :else
                     (do (.writeBytes result ^bytes (ffi/read-array dst :byte n))
                         (.toByteArray result)))))))
       (finally (c-free-decoder ctx))))))
