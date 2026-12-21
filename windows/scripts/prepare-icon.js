'use strict';
// Icon PNG is stored base64-encoded so it can travel through text-only pushes;
// decode it to assets/icon.png (256x256) before electron-builder converts to .ico.
const fs = require('fs');
const path = require('path');
const dir = path.join(__dirname, '..', 'assets');
const png = path.join(dir, 'icon.png');
const b64 = path.join(dir, 'icon.png.b64');
// icon.png.b64 is the source of truth (text-only pushes); always decode so a
// stale committed icon.png can never shadow a newer logo.
if (fs.existsSync(b64)) {
  fs.writeFileSync(png, Buffer.from(fs.readFileSync(b64, 'utf8'), 'base64'));
}
const buf = fs.readFileSync(png);
const isPng = buf.length > 24 && buf.toString('ascii', 1, 4) === 'PNG';
const w = isPng ? buf.readUInt32BE(16) : 0;
const h = isPng ? buf.readUInt32BE(20) : 0;
if (!isPng || w !== 256 || h !== 256) throw new Error(`Invalid icon.png: ${w}x${h}`);
console.log(`icon.png OK ${w}x${h} ${buf.length} bytes`);
