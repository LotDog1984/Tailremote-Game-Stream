'use strict';
// The PCs this app knows. Each has up to two ways in: its home network address
// and its Tailscale address. The connection screen never shows the addresses;
// they are remembered here, so Tailscale also works away from home, where a PC
// can't be found by searching.

const MAX_PCS = 8;
const PROBE_TIMEOUT_MS = 4000;

function parse(url) {
  try {
    return new URL(url);
  } catch {
    return null;
  }
}

function originOf(url) {
  return parse(url)?.origin || null;
}

// 'tailscale' for HTTPS and for Tailscale's own names and addresses (100.64.0.0/10), else 'lan'.
function kindOf(url) {
  const u = parse(url);
  if (!u) return null;
  if (u.protocol === 'https:' || u.hostname.endsWith('.ts.net')) return 'tailscale';
  const ip = /^100\.(\d+)\.\d+\.\d+$/.exec(u.hostname);
  return ip && Number(ip[1]) >= 64 && Number(ip[1]) <= 127 ? 'tailscale' : 'lan';
}

const sameAddress = (a, b) => Boolean(a && b) && originOf(a) === originOf(b);

function samePc(a, b) {
  if (sameAddress(a.tailscale, b.tailscale)) return true;
  if (a.name && a.name === b.name) return true;
  // A home network address can move to another PC, so it only counts while
  // the Tailscale addresses don't say otherwise.
  return sameAddress(a.lan, b.lan) && !(a.tailscale && b.tailscale);
}

// A link with the passcode (/t/CODE) stays when the same address arrives without it.
function pickAddress(next, old) {
  if (!next) return old || null;
  return sameAddress(next, old) && new URL(next).pathname === '/' ? old : next;
}

// 'my-pc' for my-pc.tail1234.ts.net, or the address itself for a bare IP address.
function nameFromAddress(url) {
  const host = new URL(url).hostname;
  return host.endsWith('.ts.net') ? host.split('.')[0] : host;
}

// Adds a PC, or updates the one it already is. A new PC goes first; a known one
// keeps its place unless first is set.
function mergePc(list, pc, { first = false } = {}) {
  const same = list.filter((p) => samePc(p, pc));
  const merged = { name: pc.name || null, lan: pc.lan || null, tailscale: pc.tailscale || null };
  for (const old of same) {
    merged.name = merged.name || old.name;
    merged.lan = pickAddress(merged.lan, old.lan);
    merged.tailscale = pickAddress(merged.tailscale, old.tailscale);
  }
  merged.name = merged.name || nameFromAddress(merged.tailscale || merged.lan);
  const at = first || !same.length ? 0 : list.indexOf(same[0]);
  const next = list
    .filter((p) => !same.includes(p))
    .map((p) => (sameAddress(p.lan, merged.lan) ? { ...p, lan: null } : p))
    .filter((p) => p.lan || p.tailscale);
  next.splice(at, 0, merged);
  return next.slice(0, MAX_PCS);
}

function pcFromAddress(url, name = null) {
  const kind = kindOf(url);
  return kind ? { name, lan: null, tailscale: null, [kind]: url } : null;
}

// Versions up to 3.0 kept a list of addresses, newest first.
function pcsFromRecent(recent) {
  let list = [];
  for (const r of [...recent].reverse()) {
    const pc = r && pcFromAddress(r.url);
    if (!pc) continue;
    // Typed addresses were saved with the address as their name.
    const name = String(r.name || '').replace(/ \(home network\)$/, '');
    if (name !== r.url && name !== new URL(r.url).hostname) pc.name = name || null;
    list = mergePc(list, pc, { first: true });
  }
  return list;
}

// Whether the PC lets this computer in at an address, which is what the green
// light means. A PC that refuses (LAN mode off, or not signed in to the same
// Tailscale account) answers 403. The passcode is left out: wrong tries are counted.
async function probe(fetchFn, url) {
  if (!url) return false;
  const stop = new AbortController();
  const timer = setTimeout(() => stop.abort(), PROBE_TIMEOUT_MS);
  try {
    const res = await fetchFn(originOf(url) + '/', { cache: 'no-store', credentials: 'omit', signal: stop.signal });
    return res.status !== 403 && res.status < 500;
  } catch {
    return false;
  } finally {
    clearTimeout(timer);
    stop.abort(); // only the status matters, not the page
  }
}

module.exports = { MAX_PCS, kindOf, mergePc, pcFromAddress, pcsFromRecent, probe };
