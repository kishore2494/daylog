// node tests/cores.mjs [folder]: the built engine/cores (engine/out/cores) against the same sums in plain JavaScript. No dependencies.
import { readFileSync } from 'node:fs'; import { fileURLToPath } from 'node:url';
const dir = process.argv[2] || fileURLToPath(new URL('../engine/out/cores', import.meta.url));
let bad = 0, seed = 7; const rnd = () => (seed = (seed * 1103515245 + 12345) & 0x7fffffff) / 0x7fffffff, upTo = n => 1 + Math.floor(rnd() * n);
const X = 65536, B = X + 0x200000, C = B + 0x300000, D = C + 0x200000, { fround } = Math;

for (const name of ['words', 'words-dot', 'eye', 'eye-dot']) {
  const mod = new WebAssembly.Module(readFileSync(`${dir}/${name}.wasm`)), x = new WebAssembly.Instance(mod).exports;   // it asks for nothing from outside
  x.memory.grow(200 - x.memory.buffer.byteLength / 65536);
  const i8 = new Int8Array(x.memory.buffer), u8 = new Uint8Array(x.memory.buffer), i32 = new Int32Array(x.memory.buffer), f32 = new Float32Array(x.memory.buffer);
  const whole = (at, n) => { for (let i = 0; i < n; i++) i8[at + i] = Math.floor(rnd() * 255) - 127; }, parts = (at, n, s = 3) => { for (let i = 0; i < n; i++) f32[(at >> 2) + i] = (rnd() - .5) * s; };
  const near = (at, want) => { for (let i = 0; i < want.length; i++) if (!(Math.abs(f32[(at >> 2) + i] - want[i]) <= 2e-4 * (1 + Math.abs(want[i])))) return false; return true; }, copy = (at, n) => f32.slice(at >> 2, (at >> 2) + n);
  const ok = (what, v) => { runs++; if (!v) { bad++; console.log(`FAILED ${name}: ${what}`); } }; let runs = 0, inexact = 0;
  for (let z = 0; z < 25; z++) {
    const n = upTo(40), d = 16 * upTo(24), o = 4 * upTo(20);

    // m2, m4: whole numbers, so every sum is exact. Relaxed SIMD (-dot) promises that only for weights that are not negative; with the others it depends
    // on the processor, and the pages try it out before they use it (photo-eye.js, words.js)
    for (const minus of [false, true]) {
      whole(X, n * d); whole(B, o * d); if (!minus) for (let i = 0; i < o * d; i++) i8[B + i] = Math.abs(i8[B + i]); const want = new Int32Array(n * o);
      for (let i = 0; i < n; i++) for (let j = 0; j < o; j++) { let s = 0; for (let k = 0; k < d; k++) s += i8[X + i * d + k] * i8[B + j * d + k]; want[i * o + j] = s; }
      for (const f of ['m2', 'm4']) { i32.fill(0, C >> 2, (C >> 2) + n * o); x[f](X, n, d, B, o, C); const same = want.every((v, i) => v === i32[(C >> 2) + i]); if (!same && minus && name.endsWith('-dot')) inexact++; else ok(`${f} ${n} x ${d} x ${o}`, same); }
    }
    if (!name.startsWith('eye')) continue;

    // row: 4 bits a weight and one scale for 32 of them -> 8 bits and one scale for all
    const m = 32 * upTo(24); whole(X, m / 2); for (let b = 0; b < m / 32; b++) u8[B + b] = upTo(255);
    const four = i => { const v = u8[X + (i >> 1)], c = i & 1 ? v >> 4 : v & 15; return c > 7 ? c - 16 : c; }, real = i => Math.max(four(i), -7) * u8[B + (i >> 5)];
    const one = x.row(X, B, m, 32, C); let most = 0, off = 0; for (let i = 0; i < m; i++) { most = Math.max(most, Math.abs(four(i) * u8[B + (i >> 5)])); off = Math.max(off, Math.abs(i8[C + i] * one - real(i))); }
    ok(`row ${m}`, Math.abs(one - most / 127) < 1e-4 * one && off <= one * .501);

    // q8 and back (dq)
    parts(X, n * d); const a = copy(X, n * d); x.q8(X, n, d, C, D); let err = 0, peak = true;
    for (let i = 0; i < n; i++) { const s = f32[(D >> 2) + i], r = a.subarray(i * d, i * d + d), t = r.reduce((p, v) => Math.max(p, Math.abs(v)), 0); peak &&= Math.abs(s - t / 127) < 1e-6; for (let k = 0; k < d; k++) err = Math.max(err, Math.abs(i8[C + i * d + k] * s - r[k]) / s); }
    ok(`q8 ${n} x ${d}`, peak && err <= .501);
    for (let i = 0; i < n * o; i++) i32[(C >> 2) + i] = Math.floor((rnd() - .5) * 2e6); parts(D, n, .01); parts(B, o, .01); parts(B + 65536, o);
    const back = Array.from({ length: n * o }, (_, i) => i32[(C >> 2) + i] * f32[(D >> 2) + Math.floor(i / o)] * f32[(B >> 2) + i % o] + f32[((B + 65536) >> 2) + i % o]);
    x.dq(C, n, o, D, B, B + 65536); ok(`dq ${n} x ${o}`, near(C, back));

    // norm: each row to mean 0 and spread 1, then times g plus b
    parts(X, n * d); parts(B, d); parts(B + 65536, d); const even = [];
    for (let i = 0; i < n; i++) { const r = copy(X + i * d * 4, d); let s = 0, v = 0; for (const q of r) s += q; s /= d; for (const q of r) v += (q - s) ** 2; for (let k = 0; k < d; k++) even.push((r[k] - s) / Math.sqrt(v / d + 1e-6) * f32[(B >> 2) + k] + f32[((B + 65536) >> 2) + k]); }
    x.norm(X, C, n, d, B, B + 65536, 1e-6); ok(`norm ${n} x ${d}`, near(C, even));

    // add
    parts(X, n * d); parts(C, n * d); const p = copy(X, n * d), q = copy(C, n * d); x.add(X, C, n * d); ok(`add ${n * d}`, near(X, p.map((v, i) => fround(v + q[i]))));

    // look and mix: one head of attention, its rows lie w numbers apart
    const w = 3 * d, h = 16 * upTo(d / 16), K = B + 4 * d; parts(B, n * w + d); const see = []; for (let j = 0; j < n; j++) { let s = 0; for (let c = 0; c < h; c++) s += f32[(B >> 2) + c] * f32[(K >> 2) + j * w + c]; see.push(s * .125); }
    const top = x.look(B, K, n, w, h, .125, D); ok(`look ${n} x ${h}`, near(D, see) && Math.abs(top - Math.max(...see)) < 1e-3);
    parts(D, n, 1); const mix = new Array(h).fill(0); for (let j = 0; j < n; j++) for (let c = 0; c < h; c++) mix[c] += f32[(D >> 2) + j] * f32[(K >> 2) + j * w + c];
    x.mix(D, K, n, w, h, C); ok(`mix ${n} x ${h}`, near(C, mix));
  }
  console.log(`${name}: ${WebAssembly.Module.exports(mod).filter(e => e.kind === 'function').map(e => e.name).join(' ')}; ${runs} comparisons${inexact ? '; not exact on this processor, so the pages take the one without -dot here' : ''}`);
}
console.log(bad ? bad + ' FAILED' : 'ALL OK'); process.exit(bad ? 1 : 0);
