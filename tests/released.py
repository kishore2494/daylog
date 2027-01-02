"""The signed files as people get them: install the release before, finish the welcome with a mood, install the new release over it. The day must still be there.
   released.py <old> <new>   (with one emulator connected; pictures and screen texts in out/)"""
import os, re, subprocess, sys, time, xml.etree.ElementTree as ET
OLD, NEW = sys.argv[1], sys.argv[2]; PK = 'io.github.kishore2494.dailypulse'; os.makedirs('out', exist_ok=True); bad = []
def adb(*a, **k): return subprocess.run(['adb', *a], capture_output=True, timeout=120, **k).stdout
def sh(c): return adb('shell', c).decode('utf-8', 'replace')
API = int(sh('getprop ro.build.version.sdk'))
def nodes():
    sh('rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml')
    try: root = ET.fromstring(adb('exec-out', 'cat', '/sdcard/ui.xml'))
    except ET.ParseError: return []
    return [((n.get('text') or n.get('content-desc') or '').strip(), [int(x) for x in re.findall(r'-?\d+', n.get('bounds'))]) for n in root.iter('node')]
def texts(secs=40):   # a page tells its texts only some seconds after it was first asked
    end = time.time() + secs
    while True:
        l = [t for t, _ in nodes() if t]
        if len(l) >= 8 or time.time() > end: return l
        time.sleep(2)
def shot(n): open(f'out/{API}-{n}.png', 'wb').write(adb('exec-out', 'screencap', '-p'))
def tap(want, secs=20):
    end = time.time() + secs
    while time.time() < end:
        for t, b in nodes():
            if re.fullmatch(want, t) and b[3] > b[1]: sh(f'input tap {(b[0] + b[2]) // 2} {(b[1] + b[3]) // 2}'); time.sleep(2); return t
        time.sleep(1)
def start(): sh(f'monkey -p {PK} -c android.intent.category.LAUNCHER 1'); time.sleep(20)
def install(v, *a):
    r = subprocess.run(['adb', 'install', *a, f'Daylog-{v}.apk'], capture_output=True, text=True); print('install', v, *a, r.stdout.strip()[-60:], r.stderr.strip()[-200:])
    if r.returncode: bad.append('install ' + v)
def welcome():
    m = tap(r'Great', 30); print('mood:', m)
    if not m: return False
    for _ in range(8):
        t = tap(r'(Continue|Next|Start logging|Skip|Not now|Later)', 6); print('tapped', t)
        if not t: return True
    return True
def version(): return re.search(r'versionName=(\S+)', sh(f'dumpsys package {PK}')).group(1)
sh('settings put global hide_error_dialogs 1'); install(OLD); start(); shot('1-old'); blank = 'Great' not in texts(25)
print('Android API', API, '| old release shows the welcome:', not blank)
if not blank:
    blank = not welcome(); shot('2-old-after'); print('OLD:', texts()[:40]); time.sleep(8)
    if blank: print('the old release shows its welcome where nobody can tap it (Android 11 with its first WebView)')
sh('input keyevent 3'); time.sleep(3); install(NEW, '-r'); print('now version', version()); adb('logcat', '-c'); start(); shot('3-new'); t = texts()
if version() != NEW: bad.append('version')
if blank:
    if 'Great' not in t: bad.append('the new release shows no welcome')
    if not welcome(): bad.append('no mood could be tapped in the new release')
    shot('4-new-after'); sh(f'am force-stop {PK}'); start(); shot('5-new-again'); t = texts()
print('NEW:', t[:40])
if len(t) < 8: bad.append('the screen looks empty')
if any('How is today?' in x for x in t): bad.append('the welcome is asked again: the day is lost')
log = adb('logcat', '-d').decode('utf-8', 'replace')
for l in log.splitlines():
    if re.search(r'AndroidRuntime.*FATAL(?!.*UiAutomation)|SyntaxError', l): bad.append(l[:200])
print('BAD: ' + '; '.join(bad) if bad else 'ALL OK'); sys.exit(1 if bad else 0)
