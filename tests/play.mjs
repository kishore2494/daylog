// The Google Play edition with the pages of web/ as they will stand on the website: every screen opens, the Content-Security-Policy stops nothing of ours,
// Daylog's plugins answer, and with the server gone it opens from what the service worker kept. Pictures go to out/.
import { execSync } from 'node:child_process';
import { open, READY } from './webview.mjs';
const p = await open(), errs = [], stopped = [];
let late = 0;   // Capacitor's answer to a call of the page before a reload: it arrives in the new page before the bridge is there. Nothing of ours, and the page asks again.
p.on('Runtime.exceptionThrown', e => { const t = e.exceptionDetails.exception?.description || e.exceptionDetails.text; if (/reading 'fromNative'/.test(t)) late++; else errs.push(t); });
p.on('Runtime.consoleAPICalled', m => { if (m.type === 'debug' && m.args[0]?.value === 'csp') stopped.push(m.args[1].value); });
let bad = 0; const ok = (n, v, x = '') => { if (!v) bad++; console.log((v ? 'ok   ' : 'FAIL ') + n + (v ? '' : ' ' + JSON.stringify(x))); };
await p.send('Page.addScriptToEvaluateOnNewDocument', { source: "document.addEventListener('securitypolicyviolation', e => console.debug('csp', e.violatedDirective + ' ' + e.blockedURI + ' ' + e.sourceFile + ':' + e.lineNumber))" });
await p.until(READY, 90000); await p.reload(); await p.until(READY);
const first = await p.evaluate(() => ({ url: location.href, v: APP_VERSION, foss: FOSS, native: Capacitor.isNativePlatform(), plugins: Object.keys(Capacitor.Plugins).filter(k => Capacitor.isPluginAvailable(k)).sort() })); console.log(JSON.stringify(first)); await p.shot('out/1-first.jpg');
ok('the pages of this computer, in the Play edition', first.url.startsWith('http://127.0.0.1:8077') && !first.foss && first.native, first);
for (const n of ['App', 'LocalNotifications', 'FullScreenAlarm', 'HealthConnect', 'DaylogShare', 'WidgetBridge', 'LongRecorder', 'DaylogTrip', 'Speech', 'DaylogBilling', 'InAppReview', 'DriveAuth', 'DaylogMove', 'SpeechRecognition']) ok('plugin ' + n, first.plugins.includes(n), first.plugins);
const said = await p.evaluate(async () => { const r = {}; const call = async (n, f) => { try { r[n] = JSON.stringify(await Promise.race([f(), new Promise((a, b) => setTimeout(() => b(new Error('no answer')), 8000))])).slice(0, 120); } catch (e) { r[n] = 'ERR ' + (e.message || e); } };
  await call('app', () => Capacitor.Plugins.App.getInfo()); await call('notes', () => Capacitor.Plugins.LocalNotifications.checkPermissions()); return r; }); console.log(JSON.stringify(said)); ok('plugins answer the page', !Object.values(said).some(v => v.startsWith('ERR')), said);
await p.evaluate(() => { localStorage.setItem('dp.onboarded', '1'); localStorage.setItem('dp.toured', '1'); localStorage.setItem('dp.disc', JSON.stringify({ last: '', shown: {}, off: true })); localStorage.setItem('dp.whatsnew', WHATS_NEW.v); const e = DB.entries(); for (let i = 0; i <= 40; i++) { const d = addDays(todayStr(), -i); e[d] = { date: d, mood: 5 + i % 4, energy: 4 + i % 5, sleepHours: 6 + i % 3, journal: 'A walk', habits: {}, updatedAt: 1 }; } DB.saveEntries(e); });
await p.reload(); await p.until(READY);
const screens = await p.evaluate(() => [...document.querySelectorAll('.screen')].map(s => s.id.replace(/^s-/, '')).filter(k => RENDER[k]));
for (const s of screens) { await p.evaluate(k => navigateTo(k), s); await p.sleep(450); const n = await p.evaluate(() => { const s = document.querySelector('.screen.on'); return (s && s.id === 's-focus' ? document.body : s).innerText.length; }); if (n < 20) ok(s + ' shows something', false, n); }
ok('all screens opened', screens.length > 20, screens.length);
for (const pg of ['widgets', 'reminders', 'tracking', 'ai', 'data', 'drive', 'storage', 'lock', 'wipe', 'feedback']) { await p.evaluate(k => { navigateTo('settings'); settingsPage = k; renderSettings(); }, pg); await p.sleep(400); const n = await p.evaluate(() => document.querySelector('.screen.on').innerText.length); if (n < 20) ok('Settings ▸ ' + pg, false, n); if (pg === 'drive') await p.shot('out/2-drive.jpg'); }
await p.evaluate(() => { settingsPage = null; navigateTo('today'); }); await p.sleep(800); await p.shot('out/3-log.jpg');
ok('the policy stopped nothing of ours', !stopped.length, stopped); ok('no errors', !errs.length, errs);
// offline: the service worker has the pages
await p.until(() => navigator.serviceWorker.controller || navigator.serviceWorker.ready.then(() => true), 60000); await p.sleep(4000);
execSync('adb reverse --remove tcp:8077'); await p.reload(); await p.until(READY, 60000);
ok('it opens without the server, days and all', await p.evaluate(() => Object.keys(DB.entries()).length === 41)); await p.shot('out/4-offline.jpg');
ok('and still nothing was stopped', !stopped.length, stopped);
console.log(late + ' late answers around a reload'); console.log(bad ? bad + ' FAILED' : 'ALL OK'); process.exit(bad ? 1 : 0);
