# The engines

## Speech

"Write down what I say" turns a recording into text on the phone. The recognizer is [tinyasr](https://github.com/dkaraush/tinyasr) by the
Telegram team, Apache 2.0.

- `tinyasr/`: its source at commit `c2e03f26`, unchanged: `src`, `include`, `Cargo.toml`, `LICENSE`. The language files in that repository are left out.
- `web/`: its small wrapper for browsers (`web/wasm` there). Changed: only the path to `tinyasr/`.
- `speech_jni.c`: Daylog's own bridge to Java (`SpeechEngine.java`).
- `Cargo.toml`, `Cargo.lock`: one workspace for all crates, so the result is the same file whatever folder it is built in.
- `build.sh`: builds everything into `out/`. The Android build takes it from there. Nothing built is kept in this repository.

The language files (20 to 40 MB for each group of languages) are downloaded by the app after a tap, from
[daylog-models](https://github.com/kishore2494/daylog-models). They are data, under Apache 2.0.

## Search by meaning and photo to calories

The two small engines themselves are plain JavaScript: `web/words.js` and `web/photo-eye.js`. Only their heavy sums are here:

- `cores/`: Daylog's own Rust, WebAssembly with SIMD, no dependencies. `build.sh` makes four files of 3 to 7 KB in `out/cores`: `words` and `eye`,
  each with and without relaxed SIMD (`-dot`). The pages take the quickest one that is exact on the phone's processor.

In `web/` the line `const CORES = ['', ''];` stays empty. The Android build puts the four files there as text. Without them the search by meaning
works with the same results but slowly, and photo to calories says that the phone cannot do it.

`node tests/cores.mjs` compares the built files with the same sums in plain JavaScript.
