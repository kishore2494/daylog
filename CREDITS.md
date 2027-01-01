# Parts made by others

Daylog's own code, the Rust in `engine/cores` included, is under the GNU General Public License, version 3 ([LICENSE](LICENSE)). These parts keep their own licences, all of them compatible with it.

| Part | From | Licence |
|---|---|---|
| `engine/tinyasr`, `engine/web` | [tinyasr](https://github.com/dkaraush/tinyasr) by the Telegram team, commit `c2e03f26` | Apache 2.0 (`engine/tinyasr/LICENSE`) |
| `web/libs/jspdf.min.js` | [jsPDF 2.5.1](https://github.com/parallax/jsPDF/tree/v2.5.1) by James Hall, yWorks and others. Inside it: a JPEG encoder © 2008 Adobe Systems Incorporated, [omggif](https://github.com/deanm/omggif) by Dean McNamee, a [colour reader](http://www.phpied.com/rgb-color-parser-in-javascript/) by Stoyan Stefanov ("Use it if you like it"), [MD5](http://www.myersdaily.org/joseph/javascript/md5.js) by Joseph Myers, parts of FPDF and others | MIT; the JPEG encoder BSD 3-clause ([text](web/licences/bsd-3-adobe.txt)). Every notice is in the file |
| `web/libs/qrcode.js` | [QR Code Generator](https://github.com/kazuhikoarase/qrcode-generator) by Kazuhiko Arase | MIT |
| `web/fonts/twemoji.woff2` | [Twemoji Mozilla 0.7.0](https://github.com/mozilla/twemoji-colr): the Twemoji graphics, © Twitter, Inc. and other contributors, made into a font by Mozilla | CC BY 4.0 (graphics), Apache 2.0 (font) |
| `web/fonts/self/*.woff2` | DM Sans, Sora, Unbounded, Newsreader, Cormorant, Bricolage Grotesque, Fredoka, Fraunces and Doto, from [Google Fonts](https://github.com/google/fonts), cut to the characters needed | SIL Open Font License 1.1 |
| Line icons in `web/app.js` | [Lucide](https://lucide.dev) and [Feather](https://feathericons.com) by Cole Bemis, some of them redrawn | ISC, MIT |
| `web/site/focus/` | photos and sounds of the Focus scenes | see [web/site/focus/CREDITS.md](web/site/focus/CREDITS.md) |
| Numbers in `web/food-table.js` | [FNDDS 2021-2023](https://www.ars.usda.gov/nea/bhnrc/fsrg) of the US Department of Agriculture | public domain |
| Twenty questions in `web/mirror.js` | the [Mini-IPIP](https://ipip.ori.org) | public domain |
| `android/.../speechrecognition` (Google Play edition only) | [speech-recognition](https://github.com/capacitor-community/speech-recognition) by the Capacitor community | MIT |

From Maven Central and Google's Maven, as libraries: [Capacitor](https://github.com/ionic-team/capacitor) (MIT), Apache Cordova (Apache 2.0),
AndroidX and Health Connect (Apache 2.0), Kotlin and kotlinx-coroutines (Apache 2.0). Only the Google Play edition also has Google's Play Billing, Play Review and
Play services, which are not free software.

## Downloaded after a tap, not part of this repository

| File | From | Licence |
|---|---|---|
| Voice to text | [TinyASR language files](https://huggingface.co/TelegramMessenger/TinyASR), [Silero VAD](https://github.com/snakers4/silero-vad) | Apache 2.0, MIT |
| Search by meaning | made from [bekko-embedding-v1-a8m](https://huggingface.co/hotchpotch/bekko-embedding-v1-a8m) by Yuichi Tateno, trained further on public text | MIT |
| Photo to calories | made from [SigLIP 2](https://huggingface.co/google/siglip2-base-patch32-256) by Google | Apache 2.0 |

Details, and what they learned from: [daylog-models](https://github.com/kishore2494/daylog-models).
