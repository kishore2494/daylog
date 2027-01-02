// The F-Droid edition on a phone, through the WebView's own debugging port: every screen opens, nothing is missing, nothing goes out by itself,
// nothing speaks of Google, and the plugins are there. Pictures go to out/.
import { open, READY } from './webview.mjs';
const p = await open(), errs = [], out = [], miss = [];
p.on('Runtime.exceptionThrown', e => errs.push(e.exceptionDetails.exception?.description || e.exceptionDetails.text));
p.on('Network.requestWillBeSent', r => { if (!/^(https:\/\/localhost|blob:|data:)/.test(r.request.url)) out.push(r.request.url); }); p.on('Network.responseReceived', r => { if (r.response.status >= 400) miss.push(r.response.status + ' ' + r.response.url); });
let bad = 0; const ok = (n, v, x = '') => { if (!v) bad++; console.log((v ? 'ok   ' : 'FAIL ') + n + (v ? '' : ' ' + JSON.stringify(x))); };
const shot = n => p.shot(`out/${n}.jpg`, 80);
await p.until(READY, 90000);
const first = await p.evaluate(() => ({ url: location.href, v: APP_VERSION, foss: FOSS, drive: !!window.Drive, sw: !!(navigator.serviceWorker && navigator.serviceWorker.controller), plugins: Object.keys(Capacitor.Plugins).filter(k => Capacitor.isPluginAvailable(k)).sort() }));
console.log(JSON.stringify(first)); await shot('1-first');
ok('pages come from inside the app', first.url.startsWith('https://localhost'), first.url); ok('it is the F-Droid edition, without Drive', first.foss && !first.drive && !first.sw, first);
for (const n of ['App', 'LocalNotifications', 'FullScreenAlarm', 'HealthConnect', 'DaylogShare', 'WidgetBridge', 'LongRecorder', 'DaylogTrip', 'Speech']) ok('plugin ' + n, first.plugins.includes(n), first.plugins);
for (const n of ['DaylogBilling', 'InAppReview', 'DriveAuth', 'DaylogMove', 'SpeechRecognition']) ok('no plugin ' + n, !first.plugins.includes(n));
await p.evaluate(() => { localStorage.setItem('dp.onboarded', '1'); localStorage.setItem('dp.toured', '1'); localStorage.setItem('dp.disc', JSON.stringify({ last: '', shown: {}, off: true })); localStorage.setItem('dp.whatsnew', WHATS_NEW.v); const e = DB.entries(); for (let i = 0; i <= 40; i++) { const d = addDays(todayStr(), -i); e[d] = { date: d, mood: 5 + i % 4, energy: 4 + i % 5, sleepHours: 6 + i % 3, journal: i % 2 ? 'A walk in the evening' : '', habits: {}, updatedAt: 1 }; } DB.saveEntries(e); });
await p.reload(); await p.until(READY);
const screens = await p.evaluate(() => [...document.querySelectorAll('.screen')].map(s => s.id.replace(/^s-/, '')).filter(k => typeof RENDER !== 'undefined' ? RENDER[k] : true)); console.log(screens.length, 'screens:', screens.join(' '));
const words = /Google|Play Store|Play services|\bDrive\b/; const said = {};
const text = () => p.evaluate(() => { const s = document.querySelector('.screen.on'); if (s && s.id === 's-focus') return document.body.innerText;   // the Focus space lies over the page
  return s ? s.innerText + ' ' + [...s.querySelectorAll('details:not([open])')].map(d => d.textContent).join(' ') : ''; });
for (const s of screens) {
  await p.evaluate(k => navigateTo(k), s); await p.sleep(450); const t = await text(), wide = await p.evaluate(() => document.documentElement.scrollWidth - innerWidth);
  if (t.length < 20) ok(s + ' shows something', false, t); if (wide > 2) ok(s + ' fits', false, wide); const m = t.match(new RegExp('.{0,60}(' + words.source + ').{0,60}')); if (m && !(s === 'trips' && m[1] === 'Drive')) said[s] = m[0]   // a trip by car is called Drive
   .replace(/\n/g, ' ');
}
for (const pg of ['widgets', 'reminders', 'tracking', 'ai', 'data', 'storage', 'lock', 'wipe', 'feedback']) {
  await p.evaluate(k => { navigateTo('settings'); settingsPage = k; renderSettings(); }, pg); await p.sleep(350); const t = await text(); if (t.length < 20) ok('Settings ▸ ' + pg, false, t); const m = t.match(new RegExp('.{0,60}(' + words.source + ').{0,60}')); if (m) said['settings/' + pg] = m[0].replace(/\n/g, ' '); if (pg === 'ai' || pg === 'tracking') await shot('settings-' + pg);
}
ok('all screens opened', screens.length > 20, screens.length); ok('no screen speaks of Google', !Object.keys(said).length, said);
await p.evaluate(() => { settingsPage = null; navigateTo('settings'); }); await p.sleep(400); await shot('2-settings'); await p.evaluate(() => navigateTo('today')); await p.sleep(600); await shot('3-log'); await p.evaluate(() => navigateTo('dash')); await p.sleep(900); await shot('4-stats');
ok('nothing went out by itself', !out.length, out);
// one real download of the smallest file from the project's own page, across origins
const j = await p.evaluate(async () => { const r = await fetch('https://kishore2494.github.io/daylog-models/models.json'); return r.ok ? Object.keys(await r.json()).length : r.status; }).catch(e => e.message); ok('the list of AI files can be read from here', typeof j === 'number' && j > 0 && j < 100, j);
// the three AI files, downloaded for real with the button on their page
out.length = 0; await p.evaluate(() => { navigateTo('settings'); settingsPage = 'ai'; renderSettings(); }); await p.sleep(800);
const old = await p.evaluate(() => !WebAssembly.validate(new Uint8Array([0, 97, 115, 109, 1, 0, 0, 0, 1, 5, 1, 96, 0, 1, 123, 3, 2, 1, 0, 10, 10, 1, 8, 0, 65, 0, 253, 15, 253, 98, 11])));   // a WebView from before 2021: no photo reader, and the voice goes through the phone's own engine
const older = await p.evaluate(() => typeof DecompressionStream !== 'function');   // a WebView from before 2020 (Android 9 as it was sold): no voice either, the app does not offer it
const want = older ? '001' : old ? '011' : '111';
const t0 = Date.now(); let got = ''; await p.evaluate(() => document.querySelector('[data-ai-all]').click());
while (Date.now() - t0 < 240000 && got !== want) { const s = await p.evaluate(() => ['photo', 'voice', 'words'].map(k => +!!AiFiles.of(k).got).join('')); if (s !== got) console.log('     ' + Math.round((Date.now() - t0) / 1000) + ' s: ' + s); got = s; await p.sleep(700); }
ok(old ? 'the AI files an old phone can use are ready' : 'all three AI files downloaded and ready', got === want, got + ' ' + await p.evaluate(() => document.getElementById('ai-page').innerText.slice(0, 900))); await shot('6-ai-ready');
ok('they came from the page of this project and nowhere else', out.length > 0 && out.every(u => u.startsWith('https://kishore2494.github.io/daylog-models/')), out);
const eng = old ? null : await p.evaluate(async () => { const src = await (await fetch('speech.js')).text(), m = src.match(/'(speech-engine\.wasm)': \[(\d+), '([0-9a-f]{64})'\]/), b = await (await fetch(m[1])).arrayBuffer(), h = [...new Uint8Array(await crypto.subtle.digest('SHA-256', b))].map(x => x.toString(16).padStart(2, '0')).join(''); return { size: b.byteLength === +m[2], hash: h === m[3], opens: !!(await WebAssembly.compile(b)) }; }).catch(e => e.message); if (!old) ok('the speech engine is the one speech.js names, and opens', eng && eng.size && eng.hash && eng.opens, eng);
await p.go('guide.html'); ok('the guide is inside', await p.evaluate(() => document.body.innerText.length > 1500 && [...document.images].slice(0, 3).every(i => i.naturalWidth > 0))); await shot('5-guide');
await p.go('privacy.html'); ok('the privacy policy is inside', await p.evaluate(() => document.body.innerText.length > 1500));
ok('no missing file', !miss.length, miss); // without document-start scripts (an old WebView) the shell can speak to a page that is still loading: that one message is lost, nothing else
const real = older ? errs.filter(e => !/Cannot read property 'fromNative' of undefined\s+at <anonymous>:1/.test(e)) : errs; ok('no errors', !real.length, real);
console.log(bad ? bad + ' FAILED' : 'ALL OK'); process.exit(bad ? 1 : 0);
