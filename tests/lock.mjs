// Switches the App lock on or off through the page, the way Settings does (a made-up PIN), for the check of the recent-apps picture in phone.sh.
import { open, READY } from './webview.mjs';
const p = await open(); await p.until(READY, 60000);
await p.evaluate(on => { if (on) lockSave({ v: 1, len: 4, it: 1000, salt: 'c2FsdA==', hash: 'x', rs: 'c2FsdA==', rh: 'x', after: 15 }); else { localStorage.removeItem('dp.lock'); bioOff(); lockHide(); } navigateTo('today'); }, process.argv[2] === 'on');
await p.sleep(1500); console.log('lock', process.argv[2], await p.evaluate(() => lockOn())); process.exit(0);
