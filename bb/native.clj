(ns native
  (:require [babashka.artifact :as artifact]
            [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :refer [shell]]
            [clojure.pprint :as pprint]
            [clojure.string :as str]))

(def brotli-version "1.2.1")
(def source-sha256 "98d35d11a78dc453aebb7d10c3748f3f73ff78c8267c0dc697b8631f67bf7e8f")
;; the brotli version and a build number, increment it for each release
(def version (str brotli-version "-1"))
(def tag (str "native-" version))

(def source-url
  (str "https://github.com/google/brotli/archive/refs/tags/v" brotli-version ".tar.gz"))

(def repo "babashka/babashka.brotli")

(def manifest-dir "resources/META-INF/babashka/artifacts/org.babashka/brotli")

(def images
  "Images with an old libc, so the library runs on older Linux distributions."
  {:glibc "quay.io/pypa/manylinux_2_28_"
   :musl "quay.io/pypa/musllinux_1_2_"})

(defn- archive-name [{:keys [os arch libc]}]
  (str/join "-" (map name (remove nil? ["brotli" version os arch libc]))))

(defn- lib-name [{:keys [os]}]
  (case os
    :macos "libbrotli.dylib"
    :linux "libbrotli.so"
    :windows "brotli.dll"))

(defn- platform [opts]
  (let [{:keys [os arch]} (artifact/platform)]
    (cond-> {:os os :arch (or (:arch opts) arch)}
      (= :linux os) (assoc :libc (or (:libc opts) :glibc)))))

(defn- fetch-source
  "Downloads the brotli source to target/ and returns its directory."
  []
  (let [dir-name (str "brotli-" brotli-version)
        tar (fs/path "target" (str dir-name ".tar.gz"))]
    (fs/create-dirs "target")
    (when-not (fs/exists? tar)
      (fs/write-bytes tar (:body (http/get source-url {:as :bytes}))))
    (when-not (= source-sha256 (artifact/sha256 tar))
      (throw (ex-info (str "Unexpected SHA-256 of " tar) {:babashka/exit 1})))
    (shell {:dir "target"} "tar" "xzf" (str dir-name ".tar.gz"))
    (fs/path "target" dir-name)))

(defn- sources [src]
  (sort (map str (mapcat #(fs/glob (fs/path src "c" %) "*.c") ["common" "enc" "dec"]))))

(defn- compile-command [{:keys [os arch] :as platform} src out]
  (concat (if (= :windows os)
            ["clang" (str "--target=" (name arch) "-pc-windows-msvc")]
            ["cc" "-fPIC" "-fvisibility=hidden"])
          ["-O3" "-shared"
           "-DBROTLI_SHARED_COMPILATION" "-DBROTLICOMMON_SHARED_COMPILATION"
           "-DBROTLIENC_SHARED_COMPILATION" "-DBROTLIDEC_SHARED_COMPILATION"
           "-I" (str (fs/path src "c" "include"))
           "-o" (str (fs/path out "lib" (lib-name platform)))]
          (case os
            :macos ["-install_name" "@rpath/libbrotli.dylib"]
            :linux ["-s" "-Wl,-soname,libbrotli.so" "-Wl,-z,noexecstack"]
            :windows [])
          (sources src)
          (when (= :linux os) ["-lm"])))

(def ^:private platform-spec
  {:libc {:coerce :keyword :desc "glibc or musl, on Linux"}
   :arch {:coerce :keyword :desc "aarch64 or x86_64, the architecture of bb by default"}})

(defn build
  "Builds libbrotli for this platform into a zip file in target/.
  On Linux, compiles in a container for :libc."
  {:org.babashka/cli {:spec platform-spec}}
  [opts]
  (let [{:keys [os arch libc] :as platform} (platform opts)
        src (fetch-source)
        archive (archive-name platform)
        out (fs/path "target" archive)
        zip (fs/path "target" (str archive ".zip"))
        command (compile-command platform src out)]
    (fs/delete-tree out)
    (fs/create-dirs (fs/path out "lib"))
    (if (= :linux os)
      (let [dir (str (fs/absolutize "."))]
        (apply shell "docker" "run" "--rm" "-v" (str dir ":" dir) "-w" dir
               (str (images libc) (name arch))
               command))
      (apply shell {:extra-env {"MACOSX_DEPLOYMENT_TARGET" "11.0"}} command))
    ;; clang writes an import library next to the DLL
    (run! fs/delete (fs/glob (fs/path out "lib") "*.{lib,exp}"))
    (fs/copy (fs/path src "LICENSE") out)
    (fs/delete-if-exists zip)
    (fs/zip zip [(str out)] {:root "target"})
    (println (str zip))))

(defn- unzipped-lib [platform]
  (let [archive (archive-name platform)
        dir (fs/path "target" "test")]
    (fs/delete-tree dir)
    (fs/unzip (fs/path "target" (str archive ".zip")) dir)
    (str (fs/absolutize (fs/path dir archive "lib" (lib-name platform))))))

(defn run-tests
  "Runs the tests with the archive for this platform.
  With :libc :musl, runs them on the JVM in an Alpine container."
  {:org.babashka/cli {:spec (assoc platform-spec
                                   :jvm {:coerce :boolean :desc "Run on the JVM"})}}
  [{:keys [jvm] :as opts}]
  (let [{:keys [libc] :as platform} (platform opts)
        env {"BABASHKA_BROTLI_NATIVE_LIB" (unzipped-lib platform)}]
    (if (= :musl libc)
      (let [dir (str (fs/absolutize "."))
            home (str (fs/home))
            cp (str/trim (:out (shell {:out :string} "clojure" "-Spath" "-A:test")))]
        (shell "docker" "run" "--rm" "-v" (str dir ":" dir) "-v" (str home ":" home ":ro") "-w" dir
               "-e" (str "BABASHKA_BROTLI_NATIVE_LIB=" (get env "BABASHKA_BROTLI_NATIVE_LIB"))
               "eclipse-temurin:25-alpine" "java" "--enable-native-access=ALL-UNNAMED"
               "-cp" cp "clojure.main" "-m" "cognitect.test-runner"))
      (shell {:extra-env env} "bb" (if jvm "test:jvm" "test:bb")))))

(def platforms
  [{:os :macos :arch :aarch64}
   {:os :macos :arch :x86_64}
   {:os :linux :arch :aarch64 :libc :glibc}
   {:os :linux :arch :x86_64 :libc :glibc}
   {:os :linux :arch :aarch64 :libc :musl}
   {:os :linux :arch :x86_64 :libc :musl}
   {:os :windows :arch :aarch64}
   {:os :windows :arch :x86_64}])

(defn manifest
  "Prints the babashka.artifact manifest for the archives in dir.
  Throws if tag is not native- and the version."
  {:org.babashka/cli {:spec {:tag {:require true :desc "Release tag"}
                             :dir {:default "target" :desc "Directory with the archives"}}}}
  [{:keys [tag dir]}]
  (when-not (= native/tag tag)
    (throw (ex-info (str "Expected tag " native/tag ", got " tag) {:babashka/exit 1})))
  (pprint/pprint
   {:artifacts
    (vec (for [platform platforms
               :let [archive (archive-name platform)]]
           (assoc platform
                  :url (str "https://github.com/" repo "/releases/download/" tag "/" archive ".zip")
                  :sha256 (artifact/sha256 (fs/path dir (str archive ".zip")))
                  :file (str archive "/lib/" (lib-name platform)))))}))

(defn release
  "Tags the current commit with the version of the binaries and pushes the tag."
  [_]
  (shell "git" "tag" tag)
  (shell "git" "push" "origin" tag))

(defn download-manifest
  "Writes the manifest of the release for tag to resources/."
  [_]
  (fs/create-dirs manifest-dir)
  (shell "gh" "release" "download" tag "-R" repo "-p" "manifest.edn" "--clobber" "-D" manifest-dir))
