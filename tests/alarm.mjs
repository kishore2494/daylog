// Plans one full-screen alarm through the page, the way a reminder is planned: node tests/alarm.mjs <seconds from now> [a tone's address, or "phone" for the phone's own]. For alarm.sh.
import { open, READY } from './webview.mjs';
const p = await open(); await p.until(READY, 60000);
if (process.argv[3]) await p.evaluate(u => Capacitor.Plugins.FullScreenAlarm.setAlarmSound({ uri: u === 'phone' ? '' : u, name: '' }), process.argv[3]);
console.log('alarm in', process.argv[2], 's', JSON.stringify(await p.evaluate(s => Capacitor.Plugins.FullScreenAlarm.schedule({ alarms: [{ id: 5, at: Date.now() + s * 1000, title: '⏰ Stretch', body: 'Reminder: Stretch' }] }), +process.argv[2]))); process.exit(0);
