# babashka.brotli

[![Clojars Project](https://img.shields.io/clojars/v/org.babashka/brotli.svg)](https://clojars.org/org.babashka/brotli)
[![bb compatible](https://raw.githubusercontent.com/babashka/babashka/master/logo/badge.svg)](https://book.babashka.org#badges)

[Brotli](https://github.com/google/brotli) compression for
[babashka](https://github.com/babashka/babashka) and Clojure on the JVM, built on
[babashka.ffi](https://github.com/babashka/ffi).

## Install

Add the library to `bb.edn` or `deps.edn`:

```clojure
{:deps {org.babashka/brotli {:mvn/version "0.1.0"}}}
```

This library requires babashka 1.13.233 or newer, or JDK 25 or newer. On the
JVM, start with `--enable-native-access=ALL-UNNAMED`.

On first use, [babashka.artifact](https://github.com/babashka/babashka.artifact)
downloads the brotli library for your platform. To use another build of brotli, set
the `BABASHKA_BROTLI_NATIVE_LIB` environment variable or the
`babashka.brotli.native-lib` system property to the path of the library.

[API.md](API.md) lists every public var with its arities and docstring.

## Compressing a value

```clojure
(require '[babashka.brotli :as brotli])

(def bs (brotli/compress "hello"))
(String. (brotli/decompress bs) "UTF-8")
;;=> "hello"
```

The `compress` function accepts a byte array or a string. Both functions return
a byte array.

To get smaller output, use a higher quality. The default is 5 and the highest is
11:

```clojure
(brotli/compress "hello" {:quality 11})
```

To decompress data from an untrusted source, set a limit on the output size. A
small input can decompress to a very large output:

```clojure
(brotli/decompress bs {:max-size 10000000})
```

## Compressing a file

```clojure
(require '[clojure.java.io :as io])

(with-open [out (brotli/output-stream (io/output-stream "data.json.br"))]
  (io/copy (io/file "data.json") out))

(with-open [in (brotli/input-stream (io/input-stream "data.json.br"))]
  (slurp in))
```

## Streaming responses

To send events to a client as they happen, write each event to an
`output-stream` and flush it. Each event compresses against the earlier ones.

Send brotli only if the `Accept-Encoding` header of the request contains `br`.
Browsers usually request it over HTTPS only. Set the `Content-Encoding` header of
the response to `br`, so the client decompresses it.

On a server that gives you an `OutputStream`, wrap it:

```clojure
(with-open [out (brotli/output-stream response-stream)]
  (doseq [event events]
    (.write out (.getBytes event "UTF-8"))
    (.flush out)))
```

With [http-kit](https://github.com/http-kit/http-kit), compress into a
`ByteArrayOutputStream` and send its bytes after the headers:

```clojure
(let [baos (java.io.ByteArrayOutputStream.)
      out (brotli/output-stream baos)
      send! (fn []
              (http/send! ch (.toByteArray baos) false)
              (.reset baos))]
  (http/send! ch {:headers {"Content-Type" "text/event-stream"
                            "Content-Encoding" "br"}}
              false)
  (doseq [event events]
    (.write out (.getBytes event "UTF-8"))
    (.flush out)
    (send!))
  (.close out)
  (send!)
  (http/close ch))
```

With the [Datastar SDK](https://github.com/starfederation/datastar-clojure), use
a write profile:

```clojure
(require '[starfederation.datastar.clojure.adapter.common :as ac])

(def brotli-profile
  {ac/wrap-output-stream (fn [os] (-> os brotli/output-stream ac/->os-writer))
   ac/write! (ac/->write-with-temp-buffer!)
   ac/content-encoding "br"})
```

## Memory use

An open stream with the default options takes up to 3 MB of native memory. To
get smaller output for large files or events, use a larger window. This stream
takes up to 15 MB:

```clojure
(brotli/output-stream out {:window-log 22})
```

Close each stream to free its memory. The memory of a stream that is not closed
is freed after garbage collection.

## Test

```shell
bb test:bb
bb test:jvm
```

## License

MIT License. See [LICENSE](LICENSE).

The brotli library is distributed under the
[MIT license](https://github.com/google/brotli/blob/master/LICENSE).
