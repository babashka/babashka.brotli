# ADR 0001: Same API as babashka.zstd

## Status

Accepted 2027-01-01.

## Context

babashka.brotli binds the brotli C library with babashka.ffi and downloads the
binary with babashka.artifact. The uses are the same as for babashka.zstd:
one-shot compression and server-sent events. See ADR 0001 of babashka.zstd for
the stream, thread and memory decisions.

## Decision

The namespace has the same four functions as babashka.zstd. These points differ:

- The default `:quality` is 5. The C library defaults to 11, which is slow for
  responses made per request. hyper and the Datastar SDK also use 5.
- The default `:window-log` of `compress` is 22, as in the C library. The default
  of `output-stream` is 18, as in hyper, since the encoder keeps a buffer of
  twice the window for each open stream.
- There is no `:window-log-max`. RFC 7932 limits the window to 16 MB, and the
  decoder rejects larger windows by default.
- Data after the end of the brotli data throws. The format does not define
  concatenated streams.
- An input stream reads until the end of `in` before it returns -1, to detect
  such data.
- CI builds all binaries, also for Windows. The Windows release of brotli splits
  the library into three DLLs, and babashka.ffi loads one library.

## Measurements

Resident memory per open stream on macOS arm64, after 10 MB of random text with
a flush per MB, over 20 streams:

| Quality | Window | MB |
|---|---|---|
| 1 | 256 KB | 0.2 |
| 5 | 256 KB | 2.8 |
| 5 | 4 MB | 14 |
| 11 | 4 MB | 44 |

After 60 HTML events of 103 KB, with about 2% changed rows per event, a stream at
quality 5 takes 2.2 MB with a 256 KB window and 7.8 MB with a 4 MB window.
