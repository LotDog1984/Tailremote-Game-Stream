'use strict';
// Small JSON settings file in the app's user data folder: recent PCs and the
// update the user chose to skip.
const fs = require('fs');
const path = require('path');

const MAX_RECENT = 8;

function createStore(dir) {
  const file = path.join(dir, 'settings.json');
  let data = { recent: [] };
  try {
    const parsed = JSON.parse(fs.readFileSync(file, 'utf8'));
    if (parsed && typeof parsed === 'object') data = { ...data, ...parsed };
  } catch {}
  if (!Array.isArray(data.recent)) data.recent = [];

  function save() {
    try {
      fs.mkdirSync(dir, { recursive: true });
      fs.writeFileSync(file + '.tmp', JSON.stringify(data, null, 2));
      fs.renameSync(file + '.tmp', file);
    } catch {}
  }

  return {
    recent: () => data.recent.slice(),
    addRecent(url, name) {
      data.recent = [{ url, name: name || url }, ...data.recent.filter((r) => r && r.url !== url)].slice(0, MAX_RECENT);
      save();
    },
    removeRecent(url) {
      data.recent = data.recent.filter((r) => r && r.url !== url);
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

module.exports = { createStore, normalizeHostUrl, MAX_RECENT };
