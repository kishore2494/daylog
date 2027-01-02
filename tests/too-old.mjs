// A WebView that cannot run Daylog: the app says so, with what to update, instead of showing an empty screen.
import { open } from './webview.mjs';
const p = await open(); await p.sleep(3000); const t = await p.evaluate("(document.getElementById('too-old') || {}).innerText || ''"); console.log(t); process.exit(/needs one update/.test(t) && /Android System WebView/.test(t) ? 0 : 1);
