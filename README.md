# minigraf-android

Use [Minigraf](https://github.com/project-minigraf/minigraf) in an Android app.
Store data in an embedded, single-file graph database and query it with bi-temporal
Datalog.

## Installation

```kotlin
dependencies {
    implementation("io.github.project-minigraf:minigraf-android:2.0.12")
}
```

Minimum SDK: 24 (Android 7.0). Supports arm64-v8a, armeabi-v7a, x86_64.

## Quick start

```kotlin
import uniffi.minigraf_ffi.MiniGrafDb

val db = MiniGrafDb.openInMemory()
val result = db.execute("""(transact [[:alice :name "Alice"]])""")
println(result)  // {"transacted":<tx id>}
```

## Building from source

Requires Rust stable toolchain, Android NDK, and JDK 17.

```bash
cargo install cargo-ndk --locked
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 build --release
for pair in arm64-v8a:aarch64-linux-android armeabi-v7a:armv7-linux-androideabi x86_64:x86_64-linux-android; do
  mkdir -p "android/jniLibs/${pair%%:*}"
  cp "target/${pair#*:}/release/libminigraf_ffi.so" "android/jniLibs/${pair%%:*}/"
done
cargo run --bin uniffi-bindgen -- generate \
  --library target/aarch64-linux-android/release/libminigraf_ffi.so \
  --language kotlin \
  --out-dir android/src/main/java/
cd android && ./gradlew assembleRelease
```

## Cascade release

When core publishes a 2.x release, its cascade sends this repository the full
tag in a `core-release` event. The workflow on `main` builds from `v2.x` for that
tag, uses the exact core crate version and builds the three supported JNI
libraries before publishing the AAR to Maven Central. See the [release guide on
`main`](https://github.com/project-minigraf/minigraf-android/blob/main/README.md#cascade-release)
for rehearsal and recovery instructions.

## License

MIT OR Apache-2.0
