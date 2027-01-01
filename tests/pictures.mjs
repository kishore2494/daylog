// The pictures for fastlane/, taken in the F-Droid edition itself on the emulator, with the made-up days of sample-data.js. They go to out/pictures.
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs'; import { execSync } from 'node:child_process';
import { open, READY } from './webview.mjs';
const p = await open(); mkdirSync('out/pictures', { recursive: true });
await p.go('index.html'); await p.until(READY);
await p.evaluate(() => localStorage.clear()); console.log(await p.evaluate(readFileSync(new URL('sample-data.js', import.meta.url), 'utf8')));
await p.evaluate(() => localStorage.setItem('dp.disc', JSON.stringify({ last: '', shown: {}, off: true })));   // no tips in the pictures
await p.reload(); await p.until(READY); await p.sleep(1500);
const shot = async (n, go) => { await p.evaluate(go); await p.sleep(1400); await p.evaluate(() => { document.querySelectorAll('.toast, #toast, #wn-pop, #disc-pop').forEach(x => x.remove()); }); await p.shot(`out/pictures/${n}.jpg`, 88); console.log(n); };
await shot('log', () => { navigateTo('today'); scrollTo(0, 0); });
await shot('stats', () => { navigateTo('dash'); scrollTo(0, 0); });
await shot('patterns', () => { const h = [...document.querySelectorAll('.screen.on h2')].find(x => /Your patterns/.test(x.textContent)); if (h) { h.closest('.card').scrollIntoView(); scrollBy(0, -90); } });
const to = re => `(() => { const h = [...document.querySelectorAll('.screen.on h2')].find(x => ${re}.test(x.textContent)); if (h) { h.closest('.card').scrollIntoView(); scrollBy(0, -90); } })()`;
await shot('time', () => navigateTo('time')); await p.evaluate(to('/24h scale/')); await p.sleep(900); await p.shot('out/pictures/time.jpg', 88);
await shot('pixels', () => navigateTo('dash')); await p.evaluate(to('/in pixels/')); await p.sleep(900); await p.shot('out/pictures/pixels.jpg', 88);
await shot('history', () => { navigateTo('history'); scrollTo(0, 0); });
await shot('screen', () => { navigateTo('screen'); scrollTo(0, 0); });
await shot('focus', () => { navigateTo('focus'); scrollTo(0, 0); });
await shot('trips', () => { navigateTo('trips'); scrollTo(0, 0); });
await shot('ai', () => { navigateTo('settings'); settingsPage = 'ai'; renderSettings(); scrollTo(0, 0); });
await shot('settings', () => { settingsPage = null; renderSettings(); scrollTo(0, 0); });
// The guide (web/guide/img): the same days, dark like the page they stand on. The page uses them as WebP, quality 80, same size.
mkdirSync('out/guide', { recursive: true });
await p.evaluate(() => { const s = DB.settings(); s.mode = 'navy'; DB.saveSettings(s); }); await p.reload(); await p.until(READY); await p.sleep(1500);
const page = async (n, go, re) => { await p.evaluate(go); await p.sleep(n === 'gym' ? 9000 : 1200); await p.evaluate(re ? to(re) : 'scrollTo(0, 0)'); await p.sleep(700); await p.evaluate(() => { document.querySelectorAll('.toast, #toast, #wn-pop, #disc-pop').forEach(x => x.remove()); }); await p.shot(`out/guide/${n}.jpg`, 88); console.log('guide', n); };
await page('today', () => navigateTo('today'), '/How do you feel/'); await page('time', () => navigateTo('time'), '/Activities/'); await page('habits', () => navigateTo('habits'));
await page('gym', () => navigateTo('gym'));
/* The body is drawn with WebGL, which this way of taking a picture leaves out. So: a photo of the display itself (out/gym-display.png), and for the guide one frame as an image, with a count of what is on it. */
try { writeFileSync('out/gym-display.png', execSync('adb exec-out screencap -p', { maxBuffer: 3e7 })); } catch (e) { console.log('no photo of the display', e.message); }
console.log('gym body', JSON.stringify(await p.evaluate(() => new Promise(done => {
  if (typeof _bm === 'undefined' || !_bm) return done('no figure'); const cv = _bm.cv; if (!_bm.view) return done('drawn flat, without WebGL');
  _bm.view.setTheme(); requestAnimationFrame(() => { const c = document.createElement('canvas'); c.width = cv.width; c.height = cv.height; c.className = cv.className; const g = c.getContext('2d'); g.drawImage(cv, 0, 0);
    const d = g.getImageData(0, 0, c.width, c.height).data; let n = 0; for (let i = 3; i < d.length; i += 4) if (d[i]) n++; const r = cv.getBoundingClientRect(); const im = new Image(); im.className = cv.className; im.src = c.toDataURL(); cv.replaceWith(im); done({ size: [cv.width, cv.height], shown: [r.width, r.height], painted: +(n / (c.width * c.height)).toFixed(3) }); });
}))));
await p.sleep(400); await p.shot('out/guide/gym.jpg', 88);
await page('cal', () => navigateTo('cal')); await page('write', () => navigateTo('write')); await page('dash', () => navigateTo('dash')); await page('custom', () => navigateTo('custom')); await page('patterns', () => navigateTo('dash'), '/Your patterns/');
await page('autotrack', () => navigateTo('screen')); await page('menu', () => { saveNavCfg(navCfg().map(n => Object.assign(n, { hidden: false }))); navigateTo('more'); });   // all screens, as after a while
 await page('more', () => { navigateTo('settings'); settingsPage = 'data'; renderSettings(); });
process.exit(0);
