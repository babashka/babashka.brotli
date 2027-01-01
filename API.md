# Table of contents
-  [`babashka.brotli`](#babashka.brotli)  - Brotli compression.
    -  [`compress`](#babashka.brotli/compress) - Returns <code>data</code> compressed with brotli in a byte array.
    -  [`decompress`](#babashka.brotli/decompress) - Returns the decompressed content of <code>bs</code> in a byte array.
    -  [`input-stream`](#babashka.brotli/input-stream) - Returns a <code>java.io.InputStream</code> that reads brotli compressed data from <code>in</code>.
    -  [`output-stream`](#babashka.brotli/output-stream) - Returns a <code>java.io.OutputStream</code> that writes brotli compressed data to <code>out</code>.

-----
# <a name="babashka.brotli">babashka.brotli</a>


Brotli compression.

  Compress and decompress a value:

      (require '[babashka.brotli :as brotli])
      (brotli/decompress (brotli/compress "hello"))

  Compress and decompress a stream:

      (require '[clojure.java.io :as io])
      (with-open [out (brotli/output-stream (io/output-stream "data.br"))]
        (io/copy (io/file "data") out))
      (with-open [in (brotli/input-stream (io/input-stream "data.br"))]
        (slurp in))




## <a name="babashka.brotli/compress">`compress`</a>
``` clojure
(compress data)
(compress data {:keys [quality window-log]})
```
Function.

Returns `data` compressed with brotli in a byte array.
  `data` is a byte array, or a string that is encoded as UTF-8.

  Options:

  - `:quality`: the compression quality, from 0 to 11. 5 by default.
    A higher quality takes more time and usually returns fewer bytes.
    Use 11 for data that is compressed once and sent many times.
  - `:window-log`: the maximum window size as a power of 2, from 10 to 24.
    22 by default, which is 4 MB.
<p><sub><a href="https://github.com/babashka/babashka.brotli/blob/main/src/babashka/brotli.clj#L164-L189">Source</a></sub></p>

## <a name="babashka.brotli/decompress">`decompress`</a>
``` clojure
(decompress bs)
(decompress bs {:keys [max-size]})
```
Function.

Returns the decompressed content of `bs` in a byte array.
  `bs` is a byte array with brotli compressed data.
  Throws an `ex-info` if `bs` is not valid or not complete.

  A small input can decompress to a very large output.
  Set `:max-size` for data from an untrusted source.

  Options:

  - `:max-size`: the largest output to return, in bytes. No limit by default.
    Throws an `ex-info` if the output is larger.
<p><sub><a href="https://github.com/babashka/babashka.brotli/blob/main/src/babashka/brotli.clj#L339-L386">Source</a></sub></p>

## <a name="babashka.brotli/input-stream">`input-stream`</a>
``` clojure
(input-stream in)
```
Function.

Returns a `java.io.InputStream` that reads brotli compressed data from `in`.

  A read returns data as soon as it can be decompressed.
  Throws an `EOFException` if `in` ends before the end of the brotli data, after
  returning the data before it.
  Throws an `IOException` if the data is not valid, or if more data follows it.

  A small input can decompress to a very large output.
  The stream does not limit the output size.
  For data from an untrusted source, limit the number of bytes you read.

  Closing the stream closes `in` and frees native memory.
<p><sub><a href="https://github.com/babashka/babashka.brotli/blob/main/src/babashka/brotli.clj#L271-L337">Source</a></sub></p>

## <a name="babashka.brotli/output-stream">`output-stream`</a>
``` clojure
(output-stream out)
(output-stream out opts)
```
Function.

Returns a `java.io.OutputStream` that writes brotli compressed data to `out`.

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
    An open stream with `:window-log` 22 takes up to 15 MB.
<p><sub><a href="https://github.com/babashka/babashka.brotli/blob/main/src/babashka/brotli.clj#L191-L269">Source</a></sub></p>
