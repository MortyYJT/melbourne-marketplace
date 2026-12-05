// Static check of the motion rules (docs/design/m6-front-end.md, "Motion"): only transform-family properties and
// opacity are animated or transitioned (display/overlay/visibility may flip discretely), and every duration and
// delay is a --motion-* token. Reads web/base.css and web/app/app.css; exits 1 on a miss.
import {readFileSync} from 'node:fs';

const ANIMATED = new Set(['opacity', 'transform', 'translate', 'scale', 'rotate']);
const DISCRETE = new Set(['display', 'overlay', 'visibility']);
const files = ['web/base.css', 'web/app/app.css'];
const problems = [];

for (const file of files) {
  const css = readFileSync(file, 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');
  // transitions: every listed property must be allowed
  for (const [, value] of css.matchAll(/transition(?:-property)?\s*:\s*([^;}]+)/g)) {
    for (const item of value.split(',')) {
      const prop = item.trim().split(/\s+/)[0];
      if (prop && !ANIMATED.has(prop) && !DISCRETE.has(prop) && !/^var\(|^\d|^none$/.test(prop)) problems.push(`${file}: transition of "${prop}"`);
    }
  }
  // keyframes: only allowed properties inside
  for (const [, name, body] of css.matchAll(/@keyframes\s+([\w-]+)\s*\{((?:[^{}]*\{[^}]*\})*)[^{}]*\}/g)) {
    for (const [, prop] of body.matchAll(/([\w-]+)\s*:/g)) if (!ANIMATED.has(prop)) problems.push(`${file}: @keyframes ${name} animates "${prop}"`);
  }
  // durations and delays: tokens only (0.01ms in the reduced-motion override and 0s steps are fine)
  for (const [decl] of css.matchAll(/(?:transition|animation)(?:-duration|-delay)?\s*:[^;}]+/g)) {
    for (const [time] of decl.matchAll(/(?<![\w.(-])\d*\.?\d+m?s\b/g)) if (!['0.01ms', '0s'].includes(time)) problems.push(`${file}: literal time ${time} in "${decl.trim().slice(0, 60)}"`);
  }
}
if (problems.length) { console.error(problems.map(p => `FAIL ${p}`).join('\n')); process.exit(1); }
console.log(`PASS motion-css: ${files.join(', ')} animate only transform/opacity with --motion-* durations`);
