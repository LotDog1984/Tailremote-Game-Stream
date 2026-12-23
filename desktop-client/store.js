'use strict';
// Small JSON settings file in the app's user data folder: known PCs and the
// update the user chose to skip.
const fs = require('fs');
const path = require('path');

const { mergePc, pcsFromRecent } = require('./pcs');

function createStore(dir) {
  const file = path.join(dir, 'settings.json');
  let data = {};
  try {
    const parsed = JSON.parse(fs.readFileSync(file, 'utf8'));
    if (parsed && typeof parsed === 'object') data = parsed;
  } catch {}
  if (!Array.isArray(data.pcs)) data.pcs = pcsFromRecent(Array.isArray(data.recent) ? data.recent : []);
  delete data.recent;

  function save() {
    try {
      fs.mkdirSync(dir, { recursive: true });
      fs.writeFileSync(file + '.tmp', JSON.stringify(data, null, 2));
      fs.renameSync(file + '.tmp', file);
    } catch {}
  }

  return {
    pcs: () => data.pcs.slice(),
    addPc(pc, options) {
      const next = mergePc(data.pcs, pc, options);
      if (JSON.stringify(next) === JSON.stringify(data.pcs)) return;
      data.pcs = next;
      save();
    },
    get: (key) => data[key],
    set(key, value) {
      data[key] = value;
      save();
    },
  };
}

// Accepts what people paste: a full http(s) URL, or a bare host[:port].
function normalizeHostUrl(input) {
  let text = String(input || '').trim();
  if (!text) return null;
  if (!/^[a-z]+:\/\//i.test(text)) text = (/:7454(\/|$)/.test(text) ? 'http://' : 'https://') + text;
  let url;
  try {
    url = new URL(text);
  } catch {
    return null;
  }
  if (url.protocol !== 'https:' && url.protocol !== 'http:') return null;
  if (!url.hostname || url.username || url.password) return null;
  return url.toString();
}

module.exports = { createStore, normalizeHostUrl };
