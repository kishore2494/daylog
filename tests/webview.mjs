// A small client for the debugging port of an Android WebView (adb forward tcp:9222 localabstract:webview_devtools_remote_<pid>). No package needed: Node 22 or newer.
import { writeFileSync } from 'node:fs';
export async function open(port = 9222) {
  let t; for (let i = 0; i < 30 && !t; i++) { try { t = (await (await fetch(`http://127.0.0.1:${port}/json`)).json()).find(x => x.type === 'page'); } catch { } if (!t) await new Promise(r => setTimeout(r, 1000)); }
  if (!t) throw new Error('no page behind port ' + port);
  const ws = new WebSocket(t.webSocketDebuggerUrl), wait = new Map(), on = {}; let n = 0;
  await new Promise((r, x) => { ws.onopen = r; ws.onerror = () => x(new Error('the page does not answer')); });
  ws.onmessage = m => { const d = JSON.parse(m.data); if (d.id) { const [r, x] = wait.get(d.id); wait.delete(d.id); d.error ? x(new Error(d.error.message)) : r(d.result); } else (on[d.method] || []).forEach(f => f(d.params)); };
  const send = (method, params = {}) => new Promise((r, x) => { const id = ++n; const late = setTimeout(() => { wait.delete(id); x(new Error(method + ' took too long')); }, 60000); wait.set(id, [v => { clearTimeout(late); r(v); }, e => { clearTimeout(late); x(e); }]); ws.send(JSON.stringify({ id, method, params })); });
  const sleep = ms => new Promise(r => setTimeout(r, ms));
  const evaluate = async (f, a) => { const r = await send('Runtime.evaluate', { expression: typeof f === 'string' ? f : `(${f})(${JSON.stringify(a) ?? ''})`, awaitPromise: true, returnByValue: true, userGesture: true }); if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || r.exceptionDetails.text); return r.result.value; };
  const until = async (f, ms = 60000) => { for (const end = Date.now() + ms; Date.now() < end; await sleep(300)) { try { if (await evaluate(f)) return; } catch { } } throw new Error('waited in vain for ' + String(f).slice(0, 80)); };
  const shot = async (file, quality = 85) => { try { writeFileSync(file, Buffer.from((await send('Page.captureScreenshot', { format: 'jpeg', quality })).data, 'base64')); } catch (e) { console.log('no picture of', file, e.message); } };
  await send('Runtime.enable'); await send('Page.enable'); await send('Network.enable');
  return { send, on: (m, f) => (on[m] ||= []).push(f), evaluate, until, sleep, shot, reload: async () => { await send('Page.reload'); await sleep(1500); }, go: async u => { await evaluate(`location.href = ${JSON.stringify(u)}`); await sleep(2500); } };
}
export const READY = () => typeof APP_VERSION === 'string' && !document.getElementById('splash');
