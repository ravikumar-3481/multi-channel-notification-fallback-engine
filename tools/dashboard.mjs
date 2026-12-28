#!/usr/bin/env node
/**
 * Interactive Terminal UI Dashboard for the Multi-Channel Notification Fallback Engine.
 * Zero external dependencies — runs on Node.js 20+ (native fetch + ANSI TUI).
 *
 * Usage:
 *   node tools/dashboard.mjs
 *   node tools/dashboard.mjs --url http://localhost:8080
 *   node tools/dashboard.mjs --once          # render a single snapshot and exit
 */

import readline from 'node:readline';

// ── CLI options ──────────────────────────────────────────────────────────────
const args = process.argv.slice(2);
let BASE_URL = (process.env.ENGINE_URL || 'http://localhost:8080').replace(/\/+$/, '');
let ONCE = false;
let REFRESH_MS = 1500;

for (let i = 0; i < args.length; i++) {
  if ((args[i] === '--url' || args[i] === '-u') && args[i + 1]) {
    BASE_URL = args[++i].replace(/\/+$/, '');
  } else if (args[i] === '--once') {
    ONCE = true;
  } else if (args[i] === '--interval' && args[i + 1]) {
    REFRESH_MS = Math.max(500, Number(args[++i]) || 1500);
  } else if (args[i] === '--help' || args[i] === '-h') {
    console.log(`Notification Fallback Engine — Terminal Dashboard

Usage:
  node tools/dashboard.mjs [--url http://localhost:8080] [--interval 1500] [--once]

Env:
  ENGINE_URL   Target engine base URL (default: http://localhost:8080)`);
    process.exit(0);
  }
}

// ── ANSI helpers ─────────────────────────────────────────────────────────────
const ESC = '\x1b[';
const C = {
  reset: `${ESC}0m`,
  bold: `${ESC}1m`,
  dim: `${ESC}2m`,
  italic: `${ESC}3m`,
  inverse: `${ESC}7m`,
  red: `${ESC}31m`,
  green: `${ESC}32m`,
  yellow: `${ESC}33m`,
  blue: `${ESC}34m`,
  magenta: `${ESC}35m`,
  cyan: `${ESC}36m`,
  white: `${ESC}37m`,
  gray: `${ESC}90m`,
  brightRed: `${ESC}91m`,
  brightGreen: `${ESC}92m`,
  brightYellow: `${ESC}93m`,
  brightBlue: `${ESC}94m`,
  brightMagenta: `${ESC}95m`,
  brightCyan: `${ESC}96m`,
  brightWhite: `${ESC}97m`,
  bgBlue: `${ESC}44m`,
  bgSlate: `${ESC}48;5;236m`,
  bgSel: `${ESC}48;5;24m`,
  bgDark: `${ESC}48;5;234m`,
  hideCursor: `${ESC}?25l`,
  showCursor: `${ESC}?25h`,
  altOn: `${ESC}?1049h`,
  altOff: `${ESC}?1049l`,
  clear: `${ESC}2J${ESC}H`,
  home: `${ESC}H`,
};

const ANSI_RE = /\x1b\[[0-9;]*m/g;
const visLen = (s) => String(s ?? '').replace(ANSI_RE, '').length;

function pad(str, width, align = 'left') {
  const s = String(str ?? '');
  const len = visLen(s);
  if (len >= width) return trunc(s, width);
  const gap = ' '.repeat(width - len);
  return align === 'right' ? gap + s : s + gap;
}

function trunc(str, width) {
  const s = String(str ?? '');
  if (width <= 0) return '';
  if (visLen(s) <= width) return s;
  // Strip ANSI for safe truncation when exceeding width
  const plain = s.replace(ANSI_RE, '');
  if (width <= 1) return plain.slice(0, width);
  return plain.slice(0, width - 1) + '…';
}

function boxLine(content, width, borderColor = C.gray) {
  const inner = Math.max(0, width - 4);
  return `${borderColor}│${C.reset} ${pad(content, inner)} ${borderColor}│${C.reset}`;
}

function boxTop(title, width, borderColor = C.gray) {
  const t = title ? ` ${title} ` : '';
  const fill = Math.max(0, width - 3 - visLen(t));
  return `${borderColor}╭─${C.reset}${t}${borderColor}${'─'.repeat(fill)}╮${C.reset}`;
}

function boxBottom(width, borderColor = C.gray) {
  return `${borderColor}╰${'─'.repeat(Math.max(0, width - 2))}╯${C.reset}`;
}

function hRule(width, borderColor = C.gray) {
  return `${borderColor}├${'─'.repeat(Math.max(0, width - 2))}┤${C.reset}`;
}

// ── Domain styling ───────────────────────────────────────────────────────────
const STATUS_FILTERS = [
  'ALL',
  'QUEUED',
  'AWAITING_RECEIPT',
  'SUCCEEDED',
  'FAILED',
  'CANCELLED',
  'SUPPRESSED',
];

function statusBadge(status) {
  switch (status) {
    case 'SUCCEEDED': return `${C.brightGreen}● OK    ${C.reset}`;
    case 'QUEUED': return `${C.brightCyan}◔ QUEUED${C.reset}`;
    case 'AWAITING_RECEIPT': return `${C.brightYellow}◷ AWAIT ${C.reset}`;
    case 'FAILED': return `${C.brightRed}✖ FAILED${C.reset}`;
    case 'CANCELLED': return `${C.gray}⊘ CANCEL${C.reset}`;
    case 'SUPPRESSED': return `${C.magenta}◌ SUPPR ${C.reset}`;
    default: return pad(status || '-', 8);
  }
}

function statusColor(status) {
  switch (status) {
    case 'SUCCEEDED':
    case 'DELIVERED':
    case 'CLOSED':
    case 'UP':
      return C.brightGreen;
    case 'QUEUED':
    case 'SENDING':
    case 'OPEN':
    case 'FAILED':
      return status === 'QUEUED' ? C.brightCyan : C.brightRed;
    case 'AWAITING_RECEIPT':
    case 'ACCEPTED':
    case 'HALF_OPEN':
    case 'TIMED_OUT':
      return C.brightYellow;
    case 'SUPPRESSED':
      return C.magenta;
    case 'SKIPPED':
    case 'CANCELLED':
    default:
      return C.gray;
  }
}

function prioTag(p) {
  switch (p) {
    case 'CRITICAL': return `${C.brightRed}${C.bold}CRIT${C.reset}`;
    case 'HIGH': return `${C.brightYellow}HIGH${C.reset}`;
    case 'NORMAL': return `${C.cyan}NORM${C.reset}`;
    case 'LOW': return `${C.gray}LOW ${C.reset}`;
    default: return pad(p || '-', 4);
  }
}

function channelTag(ch) {
  if (!ch) return `${C.gray}-${C.reset}`;
  switch (ch) {
    case 'PUSH': return `${C.brightMagenta}PUSH ${C.reset}`;
    case 'SMS': return `${C.brightCyan}SMS  ${C.reset}`;
    case 'EMAIL': return `${C.brightBlue}EMAIL${C.reset}`;
    default: return pad(ch, 5);
  }
}

function shortTime(iso) {
  if (!iso) return '-';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return String(iso);
  return d.toISOString().slice(11, 19);
}

function relAge(iso) {
  if (!iso) return '-';
  const diff = Math.max(0, Math.round((Date.now() - new Date(iso).getTime()) / 1000));
  if (diff < 60) return `${diff}s`;
  if (diff < 3600) return `${Math.floor(diff / 60)}m`;
  if (diff < 86400) return `${Math.floor(diff / 3600)}h`;
  return `${Math.floor(diff / 86400)}d`;
}

// ── State ────────────────────────────────────────────────────────────────────
const state = {
  tab: 1, // 1=Live, 2=Recipients, 3=Catalog, 4=Metrics
  filterIdx: 0,
  selectedIdx: 0,
  scrollOffset: 0,
  recipientIdx: 0,
  paused: false,
  health: null,
  providers: {},
  notifications: [],
  total: 0,
  statusCounts: {},
  selectedDetail: null,
  recipients: [],
  policies: [],
  templates: [],
  prometheus: '',
  lastFetchAt: null,
  lastError: null,
  modal: null, // null | 'scenarios' | 'receipt' | 'send' | 'recipient'
  toast: { text: 'Press [d] for demo scenarios, [n] to send, [?] for help', color: C.brightCyan, at: Date.now() },
  inputMode: false,
  refreshing: false,
  showHelp: false,
  lastReplayKey: null,
  lastReplayPayload: null,
};

function setToast(text, color = C.brightCyan) {
  state.toast = { text, color, at: Date.now() };
}

// ── HTTP API helpers ─────────────────────────────────────────────────────────
async function api(path, options = {}) {
  const url = `${BASE_URL}${path}`;
  const res = await fetch(url, {
    ...options,
    headers: {
      Accept: 'application/json, application/problem+json, text/plain',
      ...(options.headers || {}),
    },
    signal: AbortSignal.timeout(4000),
  });
  const ct = res.headers.get('content-type') || '';
  let body;
  if (ct.includes('json')) {
    body = await res.json().catch(() => null);
  } else {
    body = await res.text().catch(() => '');
  }
  return { ok: res.ok, status: res.status, body, headers: res.headers };
}

async function fetchAll() {
  if (state.refreshing) return;
  state.refreshing = true;
  try {
    const filter = STATUS_FILTERS[state.filterIdx];
    const query = filter === 'ALL' ? '?limit=50&offset=0' : `?status=${filter}&limit=50&offset=0`;

    const [healthR, provR, listR, allListR, recR] = await Promise.all([
      api('/actuator/health'),
      api('/api/v1/providers'),
      api(`/api/v1/notifications${query}`),
      api('/api/v1/notifications?limit=100&offset=0'),
      api('/api/v1/recipients'),
    ]);

    state.health = healthR.body;
    state.providers = provR.ok && provR.body ? provR.body : {};
    state.notifications = listR.ok && listR.body?.items ? listR.body.items : [];
    state.total = listR.ok && typeof listR.body?.total === 'number' ? listR.body.total : state.notifications.length;
    state.recipients = recR.ok && Array.isArray(recR.body) ? recR.body : [];

    // Status summary counts from recent 100
    const counts = {};
    for (const s of STATUS_FILTERS.slice(1)) counts[s] = 0;
    if (allListR.ok && Array.isArray(allListR.body?.items)) {
      for (const n of allListR.body.items) {
        counts[n.status] = (counts[n.status] || 0) + 1;
      }
    }
    state.statusCounts = counts;

    if (state.selectedIdx >= state.notifications.length) {
      state.selectedIdx = Math.max(0, state.notifications.length - 1);
    }
    if (state.recipientIdx >= state.recipients.length) {
      state.recipientIdx = Math.max(0, state.recipients.length - 1);
    }

    const sel = state.notifications[state.selectedIdx];
    if (sel) {
      const detR = await api(`/api/v1/notifications/${sel.id}`);
      state.selectedDetail = detR.ok ? detR.body : null;
    } else {
      state.selectedDetail = null;
    }

    if (state.tab === 3 && (state.policies.length === 0 || state.templates.length === 0)) {
      const [polR, tplR] = await Promise.all([api('/api/v1/policies'), api('/api/v1/templates')]);
      state.policies = polR.ok && Array.isArray(polR.body) ? polR.body : [];
      state.templates = tplR.ok && Array.isArray(tplR.body) ? tplR.body : [];
    }
    if (state.policies.length === 0 || state.templates.length === 0) {
      const [polR, tplR] = await Promise.all([api('/api/v1/policies'), api('/api/v1/templates')]);
      if (polR.ok && Array.isArray(polR.body)) state.policies = polR.body;
      if (tplR.ok && Array.isArray(tplR.body)) state.templates = tplR.body;
    }

    if (state.tab === 4 || ONCE) {
      const promR = await api('/actuator/prometheus');
      state.prometheus = promR.ok && typeof promR.body === 'string' ? promR.body : '';
    }

    state.lastError = null;
    state.lastFetchAt = new Date();
  } catch (err) {
    state.lastError = err?.message || String(err);
    state.health = { status: 'DOWN' };
  } finally {
    state.refreshing = false;
  }
}

// ── Sample variable builder ──────────────────────────────────────────────────
function defaultVarsFor(templateKey) {
  switch (templateKey) {
    case 'otp-code':
      return { name: 'Tester', code: String(Math.floor(100000 + Math.random() * 900000)), purpose: 'login' };
    case 'payment-failed':
      return { name: 'Tester', amount: '$49.00', invoiceId: `INV-${Math.floor(1000 + Math.random() * 9000)}` };
    case 'order-shipped':
      return {
        name: 'Tester',
        orderId: `ORD-${Math.floor(1000 + Math.random() * 9000)}`,
        trackingUrl: 'https://track.example/demo',
      };
    case 'weekly-digest':
      return { name: 'Tester', highlights: '3 new updates & 1 reply', unsubscribeUrl: 'https://example.com/unsub' };
    default:
      return { name: 'Tester' };
  }
}

function problemText(res) {
  if (res.body && typeof res.body === 'object') {
    const code = res.body.code ? `${res.body.code}: ` : '';
    const detail = res.body.detail || res.body.title || JSON.stringify(res.body);
    return `${res.status} ${code}${detail}`;
  }
  return `${res.status} ${String(res.body || '').slice(0, 120)}`;
}

// ── Engine actions ───────────────────────────────────────────────────────────
async function sendNotification(payload, idemKey = `dash-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`) {
  const res = await api('/api/v1/notifications', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'Idempotency-Key': idemKey },
    body: JSON.stringify(payload),
  });
  state.lastReplayKey = idemKey;
  state.lastReplayPayload = payload;
  if (res.ok) {
    const label = res.status === 201 ? 'CREATED' : 'REPLAYED';
    setToast(`${res.status} ${label} id=${res.body.id.slice(0, 8)} status=${res.body.status} (${payload.recipientId}/${payload.templateKey})`, C.brightGreen);
    state.selectedIdx = 0;
  } else {
    setToast(problemText(res), C.brightRed);
  }
  await fetchAll();
  return res;
}

async function cancelSelected() {
  const sel = state.notifications[state.selectedIdx];
  if (!sel) return setToast('No notification selected', C.yellow);
  const res = await api(`/api/v1/notifications/${sel.id}/cancel`, { method: 'POST' });
  if (res.ok) {
    setToast(`200 CANCELLED id=${sel.id.slice(0, 8)} → ${res.body.status}`, C.brightGreen);
  } else {
    setToast(problemText(res), C.brightRed);
  }
  await fetchAll();
}

function findReceiptCandidate(detail) {
  if (!detail || !Array.isArray(detail.attempts)) return null;
  // Prefer ACCEPTED attempt, then TIMED_OUT (for late delivery demo!)
  const accepted = [...detail.attempts].reverse().find((a) => a.status === 'ACCEPTED' && a.providerMessageId);
  if (accepted) return accepted;
  return [...detail.attempts].reverse().find((a) => a.status === 'TIMED_OUT' && a.providerMessageId) || null;
}

async function sendReceipt(status) {
  const det = state.selectedDetail;
  const candidate = findReceiptCandidate(det);
  if (!candidate) {
    return setToast('Selected notification has no ACCEPTED/TIMED_OUT attempt with a providerMessageId', C.yellow);
  }
  const body =
    status === 'DELIVERED'
      ? { providerMessageId: candidate.providerMessageId, status: 'DELIVERED' }
      : {
          providerMessageId: candidate.providerMessageId,
          status: 'FAILED',
          errorCode: `${candidate.channel}_UNDELIVERABLE`,
          errorMessage: 'Simulated delivery failure from terminal dashboard',
        };
  const res = await api(`/api/v1/receipts/${candidate.channel}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
  if (res.ok) {
    const r = res.body;
    setToast(`200 RECEIPT ${r.channel} ${r.receiptStatus}: applied=${r.applied} reason=${r.reason} → ${r.notificationStatus}`, C.brightGreen);
  } else {
    setToast(problemText(res), C.brightRed);
  }
  await fetchAll();
}

async function ensureRecipient(id, data) {
  return api(`/api/v1/recipients/${id}`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(data),
  });
}

// ── Demo scenarios ───────────────────────────────────────────────────────────
const SCENARIOS = [
  {
    key: '1',
    name: 'Fallback + Retry (demo-fallback)',
    desc: 'PUSH invalid → SMS fails once (5s retry) → SMS delivered',
    run: () => sendNotification({
      recipientId: 'demo-fallback',
      templateKey: 'order-shipped',
      variables: defaultVarsFor('order-shipped'),
    }),
  },
  {
    key: '2',
    name: 'Async OTP Receipt (demo-accepted)',
    desc: 'CRITICAL bypasses quiet hours; SMS ACCEPTED awaiting [r] receipt',
    run: () => sendNotification({
      recipientId: 'demo-accepted',
      templateKey: 'otp-code',
      variables: defaultVarsFor('otp-code'),
    }),
  },
  {
    key: '3',
    name: 'Quiet Hours vs Critical (demo-user)',
    desc: 'Sends order-shipped (NORMAL) — deferred during 22:00–08:00 IST',
    run: () => sendNotification({
      recipientId: 'demo-user',
      templateKey: 'order-shipped',
      variables: defaultVarsFor('order-shipped'),
    }),
  },
  {
    key: '4',
    name: 'Suppressed (demo-unreachable)',
    desc: 'All channels opted out & missing → SUPPRESSED immediately',
    run: () => sendNotification({
      recipientId: 'demo-unreachable',
      templateKey: 'order-shipped',
      variables: defaultVarsFor('order-shipped'),
    }),
  },
  {
    key: '5',
    name: 'Idempotency Replay & Conflict',
    desc: 'Same key+payload (201 → 200), then changed payload (409)',
    run: async () => {
      const key = `idem-demo-${Date.now()}`;
      const p1 = { recipientId: 'demo-fallback', templateKey: 'order-shipped', variables: defaultVarsFor('order-shipped') };
      const r1 = await api('/api/v1/notifications', { method: 'POST', headers: { 'Content-Type': 'application/json', 'Idempotency-Key': key }, body: JSON.stringify(p1) });
      const r2 = await api('/api/v1/notifications', { method: 'POST', headers: { 'Content-Type': 'application/json', 'Idempotency-Key': key }, body: JSON.stringify(p1) });
      const p3 = { ...p1, variables: { ...p1.variables, orderId: 'ORD-CONFLICT' } };
      const r3 = await api('/api/v1/notifications', { method: 'POST', headers: { 'Content-Type': 'application/json', 'Idempotency-Key': key }, body: JSON.stringify(p3) });
      setToast(`Idempotency check: first=${r1.status}, replay=${r2.status} (sameId=${r1.body?.id === r2.body?.id}), conflict=${r3.status} ${r3.body?.code || ''}`, C.brightCyan);
      await fetchAll();
    },
  },
  {
    key: '6',
    name: 'Priority Escalation Rejected (422)',
    desc: 'Requests weekly-digest (LOW) as CRITICAL → blocked',
    run: () => sendNotification({
      recipientId: 'demo-fallback',
      templateKey: 'weekly-digest',
      priority: 'CRITICAL',
      variables: defaultVarsFor('weekly-digest'),
    }),
  },
  {
    key: '7',
    name: 'Missing Template Variables (422)',
    desc: 'Omits required vars → ProblemDetail with field errors',
    run: () => sendNotification({
      recipientId: 'demo-fallback',
      templateKey: 'order-shipped',
      variables: { orderId: 'ORD-ONLY' },
    }),
  },
  {
    key: '8',
    name: 'Trip SMS Circuit Breaker (OPEN)',
    desc: 'Upserts cb-flaky recipient & sends 3 msgs (6 SMS failures → OPEN)',
    run: async () => {
      await ensureRecipient('cb-flaky', {
        name: 'Circuit Breaker Lab',
        email: 'cb-lab@example.com',
        phone: '+15550000002', // always retryable SMS failure
        pushToken: null,
        timezone: 'UTC',
      });
      for (let i = 1; i <= 3; i++) {
        await api('/api/v1/notifications', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', 'Idempotency-Key': `cb-${Date.now()}-${i}` },
          body: JSON.stringify({
            recipientId: 'cb-flaky',
            templateKey: 'order-shipped',
            variables: defaultVarsFor('order-shipped'),
          }),
        });
      }
      setToast('Fired 3 flaky-SMS notifications; watch SMS breaker trip OPEN in ~6s!', C.brightYellow);
      await fetchAll();
    },
  },
];

// ── Prometheus parser ────────────────────────────────────────────────────────
function parsePrometheus(text) {
  const groups = {
    intake: [],
    completed: [],
    attempts: [],
    retries: [],
    fallbacks: [],
    skipped: [],
    receipts: [],
    other: [],
  };
  if (!text) return groups;
  for (const raw of text.split(/\r?\n/)) {
    if (!raw || raw.startsWith('#')) continue;
    const match = raw.match(/^([a-zA-Z0-9_:]+)(?:\{([^}]*)\})?\s+([0-9eE.+-]+)$/);
    if (!match) continue;
    const [, name, labelStr = '', valStr] = match;
    if (!name.startsWith('notifications_')) continue;
    const val = Number(valStr);
    if (!Number.isFinite(val) || val === 0) continue;
    const labels = labelStr.replace(/"/g, '').replace(/,/g, ' ');
    const item = { name, labels, val };
    if (name === 'notifications_intake_total') groups.intake.push(item);
    else if (name === 'notifications_completed_total') groups.completed.push(item);
    else if (name === 'notifications_attempts_total') groups.attempts.push(item);
    else if (name === 'notifications_retries_total') groups.retries.push(item);
    else if (name === 'notifications_fallbacks_total') groups.fallbacks.push(item);
    else if (name === 'notifications_skipped_steps_total') groups.skipped.push(item);
    else if (name === 'notifications_receipts_total') groups.receipts.push(item);
    else if (name === 'notifications_lease_lost_total' || name === 'notifications_processing_errors_total') {
      groups.other.push(item);
    }
  }
  return groups;
}

// ── Rendering ────────────────────────────────────────────────────────────────
function renderHeader(cols) {
  const lines = [];
  const up = state.health?.status === 'UP';
  const db = state.health?.components?.db?.details?.database || '?';
  const healthBadge = up
    ? `${C.brightGreen}${C.bold}● UP${C.reset} ${C.gray}(${db})${C.reset}`
    : `${C.brightRed}${C.bold}● DOWN${C.reset}`;
  const pauseBadge = state.paused ? ` ${C.bgSlate}${C.brightYellow} PAUSED ${C.reset}` : '';

  const titleLeft = `${C.bold}${C.brightCyan}◆ NOTIFICATION ENGINE${C.reset} ${C.gray}${BASE_URL}${C.reset}`;
  const rightMeta = `${healthBadge}${pauseBadge}  ${C.gray}${state.lastFetchAt ? shortTime(state.lastFetchAt.toISOString()) : '--:--:--'}${C.reset}`;
  const gap = Math.max(2, cols - visLen(titleLeft) - visLen(rightMeta) - 4);
  lines.push(boxTop(`${C.bold}${C.white}TUI Dashboard${C.reset}`, cols, C.cyan));
  lines.push(boxLine(`${titleLeft}${' '.repeat(gap)}${rightMeta}`, cols, C.cyan));

  // Tabs + circuit breakers + counts
  const tabs = [
    [1, '1 Live'],
    [2, '2 Recipients'],
    [3, '3 Catalog'],
    [4, '4 Metrics'],
  ].map(([id, label]) =>
    state.tab === id ? `${C.bgBlue}${C.brightWhite}${C.bold} ${label} ${C.reset}` : `${C.gray} ${label} ${C.reset}`
  ).join(' ');

  const breakers = ['PUSH', 'SMS', 'EMAIL'].map((ch) => {
    const st = state.providers[ch] || '?';
    return `${ch}:${statusColor(st)}${st}${C.reset}`;
  }).join(` ${C.gray}·${C.reset} `);

  const c = state.statusCounts;
  const stats = `${C.brightCyan}Q:${c.QUEUED ?? 0}${C.reset} ${C.brightYellow}A:${c.AWAITING_RECEIPT ?? 0}${C.reset} ${C.brightGreen}OK:${c.SUCCEEDED ?? 0}${C.reset} ${C.brightRed}F:${c.FAILED ?? 0}${C.reset} ${C.gray}C:${c.CANCELLED ?? 0}${C.reset} ${C.magenta}S:${c.SUPPRESSED ?? 0}${C.reset}`;
  const gap2 = Math.max(2, cols - visLen(tabs) - visLen(breakers) - 4);
  lines.push(boxLine(`${tabs}${' '.repeat(gap2)}${breakers}`, cols, C.cyan));
  const filterInfo = `${C.gray}Filter:${C.reset} ${C.brightWhite}${STATUS_FILTERS[state.filterIdx]}${C.reset} ${C.gray}(total ${state.total})${C.reset}`;
  const gap3 = Math.max(2, cols - visLen(filterInfo) - visLen(stats) - 4);
  lines.push(boxLine(`${filterInfo}${' '.repeat(gap3)}${stats}`, cols, C.cyan));
  lines.push(boxBottom(cols, C.cyan));
  return lines;
}

function renderLiveTab(cols, bodyRows) {
  const lines = [];
  const leftW = Math.max(46, Math.floor(cols * 0.48));
  const rightW = cols - leftW - 1;
  const innerL = leftW - 4;
  const innerR = rightW - 4;

  // Build left pane: notifications list
  const left = [];
  left.push(boxTop(`${C.bold}Notifications${C.reset}`, leftW, C.gray));
  left.push(boxLine(`${C.gray}${pad('STATUS', 9)}${pad('PRIO', 5)}${pad('TEMPLATE', 15)}${pad('RECIPIENT', 14)}${pad('CH/ST', 6)}${pad('AGE', 4, 'right')}${C.reset}`, leftW, C.gray));

  const listRows = Math.max(3, bodyRows - 4);
  if (state.selectedIdx < state.scrollOffset) state.scrollOffset = state.selectedIdx;
  if (state.selectedIdx >= state.scrollOffset + listRows) state.scrollOffset = state.selectedIdx - listRows + 1;

  if (state.notifications.length === 0) {
    left.push(boxLine(`${C.gray}${state.lastError ? `Connection error: ${state.lastError}` : 'No notifications match filter. Press [d] to run demos!'}${C.reset}`, leftW, C.gray));
  } else {
    const slice = state.notifications.slice(state.scrollOffset, state.scrollOffset + listRows);
    for (let i = 0; i < slice.length; i++) {
      const idx = state.scrollOffset + i;
      const n = slice[i];
      const ch = n.winningChannel
        || (n.status === 'QUEUED' || n.status === 'AWAITING_RECEIPT'
          ? `${Math.min(n.currentStepIndex + 1, n.totalSteps)}/${n.totalSteps}`
          : '-');
      const rowText = `${statusBadge(n.status)} ${prioTag(n.priority)} ${pad(trunc(n.templateKey, 14), 15)}${pad(trunc(n.recipientId, 13), 14)}${pad(trunc(ch, 5), 6)}${pad(relAge(n.createdAt), 4, 'right')}`;
      if (idx === state.selectedIdx) {
        left.push(`${C.gray}│${C.reset}${C.bgSel} ${pad(rowText, innerL)} ${C.reset}${C.gray}│${C.reset}`);
      } else {
        left.push(boxLine(rowText, leftW, C.gray));
      }
    }
  }
  while (left.length < bodyRows - 1) left.push(boxLine('', leftW, C.gray));
  left.push(boxBottom(leftW, C.gray));

  // Build right pane: selected notification detail
  const right = [];
  const d = state.selectedDetail;
  right.push(boxTop(d ? `${C.bold}Detail ${C.brightCyan}${d.id.slice(0, 8)}${C.reset}` : `${C.bold}Detail${C.reset}`, rightW, C.gray));

  if (!d) {
    right.push(boxLine(`${C.gray}Select a notification to inspect its plan, attempts, and events.${C.reset}`, rightW, C.gray));
  } else {
    right.push(boxLine(`${C.bold}${d.templateKey}${C.reset} → ${C.brightWhite}${d.recipientId}${C.reset}  ${statusBadge(d.status)} ${prioTag(d.priority)}`, rightW, C.gray));
    right.push(boxLine(`${C.gray}Policy:${C.reset} ${d.policyKey} v${d.policyVersion}  ${C.gray}Step:${C.reset} ${Math.min(d.currentStepIndex + 1, d.totalSteps)}/${d.totalSteps}  ${C.gray}Next:${C.reset} ${shortTime(d.nextRunAt)}  ${C.gray}Exp:${C.reset} ${shortTime(d.expiresAt)}`, rightW, C.gray));
    if (d.failureCode) {
      right.push(boxLine(`${C.brightRed}${d.failureCode}${C.reset}: ${trunc(d.failureMessage || '', innerR - d.failureCode.length - 2)}`, rightW, C.gray));
    } else if (d.winningChannel) {
      right.push(boxLine(`${C.brightGreen}Delivered via ${d.winningChannel}${C.reset} at ${shortTime(d.completedAt)}`, rightW, C.gray));
    }

    // Plan pipeline
    const planStr = (d.plan || []).map((s, idx) => {
      const tag = `${s.channel}(${s.maxAttempts})`;
      if (d.winningChannel === s.channel && d.status === 'SUCCEEDED') return `${C.brightGreen}${C.bold}✔${tag}${C.reset}`;
      if (idx === d.currentStepIndex && !['SUCCEEDED', 'FAILED', 'CANCELLED', 'SUPPRESSED'].includes(d.status)) {
        return `${C.brightYellow}${C.bold}▶${tag}${C.reset}`;
      }
      if (idx < d.currentStepIndex) return `${C.gray}✗${tag}${C.reset}`;
      return `${C.dim}${tag}${C.reset}`;
    }).join(` ${C.gray}→${C.reset} `);
    right.push(boxLine(`${C.gray}Plan:${C.reset} ${planStr}`, rightW, C.gray));

    right.push(hRule(rightW, C.gray));
    right.push(boxLine(`${C.bold}Attempts (${(d.attempts || []).length})${C.reset}`, rightW, C.gray));
    for (const a of (d.attempts || []).slice(-6)) {
      const sc = statusColor(a.status);
      const err = a.errorCode ? ` ${C.red}${a.errorCode}${C.reset}` : '';
      const msg = a.providerMessageId ? ` ${C.gray}${trunc(a.providerMessageId, 16)}${C.reset}` : '';
      right.push(boxLine(`s${a.stepIndex}a${a.attemptNumber} ${channelTag(a.channel)} ${sc}${pad(a.status, 9)}${C.reset} ${C.gray}${pad(trunc(a.destinationMasked, 14), 14)}${C.reset}${err || msg}`, rightW, C.gray));
    }

    right.push(hRule(rightW, C.gray));
    right.push(boxLine(`${C.bold}Audit Events (${(d.events || []).length})${C.reset}`, rightW, C.gray));
    const eventSlots = Math.max(2, bodyRows - right.length - 1);
    const events = (d.events || []).slice(-eventSlots);
    for (const e of events) {
      const ec = e.type.includes('SUCCEEDED') || e.type.includes('DELIVERED')
        ? C.brightGreen
        : e.type.includes('FAIL') || e.type.includes('TIMEOUT') || e.type.includes('TIMED_OUT')
        ? C.brightRed
        : e.type.includes('FALLBACK') || e.type.includes('RETRY') || e.type.includes('DEFERRED')
        ? C.brightYellow
        : C.cyan;
      const line = `${C.gray}${shortTime(e.occurredAt)}${C.reset} ${ec}${pad(trunc(e.type, 20), 20)}${C.reset} ${trunc(e.message, Math.max(8, innerR - 30))}`;
      right.push(boxLine(line, rightW, C.gray));
    }
  }
  while (right.length < bodyRows - 1) right.push(boxLine('', rightW, C.gray));
  right.push(boxBottom(rightW, C.gray));

  const maxLen = Math.max(left.length, right.length);
  for (let i = 0; i < maxLen; i++) {
    lines.push(`${left[i] || ' '.repeat(leftW)} ${right[i] || ' '.repeat(rightW)}`);
  }
  return lines;
}

function renderRecipientsTab(cols, bodyRows) {
  const lines = [];
  lines.push(boxTop(`${C.bold}Recipients (${state.recipients.length})${C.reset} ${C.gray}— press [c] upsert, [n] send${C.reset}`, cols, C.gray));
  lines.push(boxLine(`${C.gray}${pad('ID', 18)}${pad('NAME', 20)}${pad('TZ', 18)}${pad('QUIET', 13)}${pad('CH', 8)}EMAIL / PHONE / PUSH${C.reset}`, cols, C.gray));
  const maxRows = Math.max(2, bodyRows - 4);
  const start = Math.max(0, state.recipientIdx - maxRows + 1);
  const slice = state.recipients.slice(start, start + maxRows);
  for (let i = 0; i < slice.length; i++) {
    const idx = start + i;
    const r = slice[i];
    const opted = new Set(r.optedOutChannels || []);
    const dot = (ch, has, label) => {
      if (!has) return `${C.gray}·${C.reset}`;
      if (opted.has(ch)) return `${C.brightRed}✕${C.reset}`;
      return `${C.brightGreen}${label}${C.reset}`;
    };
    const flags = `${dot('PUSH', !!r.pushToken, 'P')}${dot('SMS', !!r.phone, 'S')}${dot('EMAIL', !!r.email, 'E')}`;
    const quiet = r.quietHoursStart && r.quietHoursEnd ? `${r.quietHoursStart.slice(0, 5)}-${r.quietHoursEnd.slice(0, 5)}` : '-';
    const contacts = [r.email, r.phone, r.pushToken].filter(Boolean).join(' · ') || '(none)';
    const row = `${pad(trunc(r.id, 17), 18)}${pad(trunc(r.name, 19), 20)}${pad(trunc(r.timezone, 17), 18)}${pad(quiet, 13)}${flags}     ${trunc(contacts, Math.max(10, cols - 85))}`;
    if (idx === state.recipientIdx) {
      lines.push(`${C.gray}│${C.reset}${C.bgSel} ${pad(row, cols - 4)} ${C.reset}${C.gray}│${C.reset}`);
    } else {
      lines.push(boxLine(row, cols, C.gray));
    }
  }
  while (lines.length < bodyRows - 1) lines.push(boxLine('', cols, C.gray));
  lines.push(boxBottom(cols, C.gray));
  return lines;
}

function renderCatalogTab(cols, bodyRows) {
  const lines = [];
  lines.push(boxTop(`${C.bold}Policies & Templates${C.reset}`, cols, C.gray));
  lines.push(boxLine(`${C.bold}${C.brightCyan}Fallback Policies${C.reset}`, cols, C.gray));
  for (const p of state.policies) {
    const chain = (p.steps || [])
      .map((s) => `${channelTag(s.channel)} ${C.gray}(max=${s.maxAttempts}, retry=${s.retryDelaySeconds}s×${s.backoffMultiplier}, ack=${s.confirmationTimeoutSeconds}s)${C.reset}`)
      .join(` ${C.gray}→${C.reset} `);
    lines.push(boxLine(`${C.bold}${pad(p.policyKey, 20)}${C.reset} v${p.version}  ${chain}`, cols, C.gray));
  }
  lines.push(hRule(cols, C.gray));
  lines.push(boxLine(`${C.bold}${C.brightCyan}Templates${C.reset}`, cols, C.gray));
  for (const t of state.templates) {
    const vars = Object.keys(t.variants || {}).join(', ');
    lines.push(boxLine(`${C.bold}${pad(t.templateKey, 18)}${C.reset} policy=${pad(t.defaultPolicyKey, 19)} prio=${prioTag(t.defaultPriority)}  exp=${pad(`${t.expirySeconds ?? '∞'}s`, 8)} variants=[${vars}]`, cols, C.gray));
  }
  while (lines.length < bodyRows - 1) lines.push(boxLine('', cols, C.gray));
  lines.push(boxBottom(cols, C.gray));
  return lines;
}

function renderMetricsTab(cols, bodyRows) {
  const lines = [];
  const g = parsePrometheus(state.prometheus);
  lines.push(boxTop(`${C.bold}Prometheus Metrics${C.reset} ${C.gray}(/actuator/prometheus)${C.reset}`, cols, C.gray));

  const section = (title, items, color) => {
    lines.push(boxLine(`${C.bold}${color}${title}${C.reset}`, cols, C.gray));
    if (!items.length) {
      lines.push(boxLine(`  ${C.gray}(no non-zero samples yet)${C.reset}`, cols, C.gray));
      return;
    }
    const maxVal = Math.max(...items.map((i) => i.val), 1);
    const barW = Math.min(20, Math.max(6, cols - 68));
    for (const item of items.slice(0, 6)) {
      const filled = Math.max(1, Math.round((item.val / maxVal) * barW));
      const bar = `${color}${'█'.repeat(filled)}${C.gray}${'░'.repeat(barW - filled)}${C.reset}`;
      lines.push(boxLine(`  ${pad(item.val, 6, 'right')} ${bar} ${C.gray}${trunc(item.labels || item.name, cols - barW - 16)}${C.reset}`, cols, C.gray));
    }
  };

  section('Intake', g.intake, C.brightCyan);
  section('Completed', g.completed, C.brightGreen);
  section('Attempts', g.attempts, C.brightMagenta);
  section('Retries', g.retries, C.brightYellow);
  section('Fallbacks', g.fallbacks, C.yellow);
  section('Skipped Steps', g.skipped, C.gray);
  section('Receipts', g.receipts, C.brightBlue);
  if (g.other.length) section('Lease Lost / Errors', g.other, C.brightRed);

  while (lines.length < bodyRows - 1) lines.push(boxLine('', cols, C.gray));
  lines.push(boxBottom(cols, C.gray));
  return lines;
}

function renderOverlayLines(cols) {
  if (state.modal === 'scenarios') {
    const out = [boxTop(`${C.bold}${C.brightYellow}Demo Scenarios${C.reset} ${C.gray}(press 1–8, Esc to close)${C.reset}`, cols, C.yellow)];
    for (const s of SCENARIOS) {
      out.push(boxLine(`${C.brightYellow}[${s.key}]${C.reset} ${C.bold}${pad(s.name, 34)}${C.reset} ${C.gray}${s.desc}${C.reset}`, cols, C.yellow));
    }
    out.push(boxBottom(cols, C.yellow));
    return out;
  }
  if (state.modal === 'receipt') {
    const c = findReceiptCandidate(state.selectedDetail);
    const out = [boxTop(`${C.bold}${C.brightYellow}Send Async Receipt${C.reset} ${C.gray}(Esc to close)${C.reset}`, cols, C.yellow)];
    if (!c) {
      out.push(boxLine(`${C.red}No ACCEPTED or TIMED_OUT attempt found on selected notification.${C.reset}`, cols, C.yellow));
    } else {
      out.push(boxLine(`Target: ${channelTag(c.channel)} ${c.providerMessageId} ${C.gray}(currently ${c.status})${C.reset}`, cols, C.yellow));
      out.push(boxLine(`${C.brightGreen}[D]${C.reset} Send DELIVERED receipt    ${C.brightRed}[F]${C.reset} Send FAILED receipt`, cols, C.yellow));
    }
    out.push(boxBottom(cols, C.yellow));
    return out;
  }
  if (state.showHelp) {
    return [
      boxTop(`${C.bold}Keybindings${C.reset}`, cols, C.cyan),
      boxLine(`1-4/Tab Switch tabs  ↑/↓ or j/k Navigate  f Cycle status filter  p Pause/Resume`, cols, C.cyan),
      boxLine(`d Demo scenarios     n Send notification  r Send receipt         x Cancel selected`, cols, C.cyan),
      boxLine(`c Upsert recipient   e Replay last send   R Force refresh        q Quit`, cols, C.cyan),
      boxBottom(cols, C.cyan),
    ];
  }
  return [];
}

function renderFooter(cols) {
  const keys = `${C.brightWhite}1-4${C.reset}${C.gray}:tabs${C.reset} ${C.brightWhite}↑↓${C.reset}${C.gray}:nav${C.reset} ${C.brightWhite}f${C.reset}${C.gray}:filter${C.reset} ${C.brightWhite}d${C.reset}${C.gray}:demos${C.reset} ${C.brightWhite}n${C.reset}${C.gray}:send${C.reset} ${C.brightWhite}r${C.reset}${C.gray}:receipt${C.reset} ${C.brightWhite}x${C.reset}${C.gray}:cancel${C.reset} ${C.brightWhite}c${C.reset}${C.gray}:recipient${C.reset} ${C.brightWhite}e${C.reset}${C.gray}:replay${C.reset} ${C.brightWhite}p${C.reset}${C.gray}:pause${C.reset} ${C.brightWhite}?${C.reset}${C.gray}:help${C.reset} ${C.brightWhite}q${C.reset}${C.gray}:quit${C.reset}`;
  const toastText = `${state.toast.color}▸ ${state.toast.text}${C.reset}`;
  return [trunc(toastText, cols), trunc(keys, cols)];
}

function renderFrame() {
  const cols = Math.max(80, process.stdout.columns || 120);
  const rows = Math.max(24, process.stdout.rows || 32);

  const header = renderHeader(cols);
  const overlay = renderOverlayLines(cols);
  const footer = renderFooter(cols);
  const bodyRows = Math.max(10, rows - header.length - overlay.length - footer.length);

  let body;
  if (state.tab === 1) body = renderLiveTab(cols, bodyRows);
  else if (state.tab === 2) body = renderRecipientsTab(cols, bodyRows);
  else if (state.tab === 3) body = renderCatalogTab(cols, bodyRows);
  else body = renderMetricsTab(cols, bodyRows);

  const frame = [...header, ...body, ...overlay, ...footer].slice(0, rows).join('\n');
  if (ONCE) {
    process.stdout.write(frame + '\n');
  } else {
    process.stdout.write(C.clear + frame);
  }
}

// ── Interactive line prompts (send / recipient upsert) ───────────────────────
async function promptLines(title, fields) {
  state.inputMode = true;
  process.stdin.setRawMode(false);
  process.stdout.write(C.showCursor + C.clear);
  console.log(`${C.bold}${C.brightCyan}${title}${C.reset} ${C.gray}(leave blank for default, Ctrl+C to cancel)${C.reset}\n`);

  const rl = readline.createInterface({ input: process.stdin, output: process.stdout });
  const ask = (q) => new Promise((resolve) => rl.question(q, resolve));
  const values = {};
  try {
    for (const f of fields) {
      const def = f.default !== undefined && f.default !== '' ? ` ${C.gray}[${f.default}]${C.reset}` : '';
      const ans = await ask(`  ${f.label}${def}: `);
      values[f.name] = ans.trim() || (f.default ?? '');
    }
  } finally {
    rl.close();
    state.inputMode = false;
    process.stdin.setRawMode(true);
    process.stdin.resume();
    process.stdout.write(C.hideCursor);
  }
  return values;
}

async function interactiveSend(defaultRecipient) {
  const recDefault = defaultRecipient || state.recipients[state.recipientIdx]?.id || 'demo-fallback';
  const v = await promptLines('Send Notification', [
    { name: 'recipientId', label: 'Recipient ID', default: recDefault },
    { name: 'templateKey', label: 'Template (otp-code / payment-failed / order-shipped / weekly-digest)', default: 'order-shipped' },
    { name: 'policyKey', label: 'Policy override (blank=default)', default: '' },
    { name: 'priority', label: 'Priority override (CRITICAL/HIGH/NORMAL/LOW, blank=default)', default: '' },
    { name: 'idempotencyKey', label: 'Idempotency-Key', default: `dash-${Date.now()}` },
  ]);
  const payload = {
    recipientId: v.recipientId,
    templateKey: v.templateKey,
    variables: defaultVarsFor(v.templateKey),
  };
  if (v.policyKey) payload.policyKey = v.policyKey.toUpperCase();
  if (v.priority) payload.priority = v.priority.toUpperCase();
  await sendNotification(payload, v.idempotencyKey);
  renderFrame();
}

async function interactiveRecipient() {
  const v = await promptLines('Create / Upsert Recipient', [
    { name: 'id', label: 'Recipient ID', default: 'lab-user' },
    { name: 'name', label: 'Full name', default: 'Lab User' },
    { name: 'email', label: 'Email (blank=none)', default: 'lab@example.com' },
    { name: 'phone', label: 'Phone (blank=none)', default: '+15550000001' },
    { name: 'pushToken', label: 'Push token (blank=none)', default: 'invalid-device' },
    { name: 'timezone', label: 'IANA Timezone', default: 'UTC' },
    { name: 'quiet', label: 'Quiet hours HH:mm-HH:mm (blank=none)', default: '' },
    { name: 'optOut', label: 'Opt-out channels comma-sep (PUSH,SMS,EMAIL)', default: '' },
  ]);
  const [quietHoursStart, quietHoursEnd] = v.quiet.includes('-')
    ? v.quiet.split('-').map((s) => s.trim())
    : [null, null];
  const optedOutChannels = v.optOut
    ? v.optOut.split(',').map((s) => s.trim().toUpperCase()).filter(Boolean)
    : [];
  const body = {
    name: v.name,
    email: v.email || null,
    phone: v.phone || null,
    pushToken: v.pushToken || null,
    timezone: v.timezone || 'UTC',
    quietHoursStart: quietHoursStart || null,
    quietHoursEnd: quietHoursEnd || null,
    optedOutChannels,
  };
  const res = await ensureRecipient(v.id, body);
  if (res.ok) setToast(`200 UPSERTED recipient '${res.body.id}'`, C.brightGreen);
  else setToast(problemText(res), C.brightRed);
  await fetchAll();
  renderFrame();
}

// ── Main loop ────────────────────────────────────────────────────────────────
let timer = null;
function cleanupAndExit(code = 0) {
  if (timer) clearInterval(timer);
  if (!ONCE) {
    process.stdout.write(C.showCursor + C.altOff + C.reset);
    if (process.stdin.isTTY) process.stdin.setRawMode(false);
  }
  process.exit(code);
}

async function main() {
  if (ONCE) {
    await fetchAll();
    renderFrame();
    return;
  }

  if (!process.stdin.isTTY) {
    console.error('Interactive mode requires a TTY. Use --once for non-interactive output.');
    process.exit(1);
  }

  process.stdout.write(C.altOn + C.hideCursor);
  process.stdin.setRawMode(true);
  process.stdin.resume();
  process.stdin.setEncoding('utf8');

  process.on('SIGINT', () => cleanupAndExit(0));
  process.on('SIGTERM', () => cleanupAndExit(0));
  process.stdout.on('resize', () => renderFrame());

  await fetchAll();
  renderFrame();

  timer = setInterval(async () => {
    if (state.paused || state.inputMode) return;
    await fetchAll();
    renderFrame();
  }, REFRESH_MS);

  process.stdin.on('data', async (key) => {
    if (state.inputMode) return;
    if (key === '\x03' || (key === 'q' && !state.modal)) {
      cleanupAndExit(0);
    }

    // Modal handlers
    if (state.modal === 'scenarios') {
      if (key === '\x1b' || key === 'd' || key === 'q') {
        state.modal = null;
        return renderFrame();
      }
      const sc = SCENARIOS.find((s) => s.key === key);
      if (sc) {
        state.modal = null;
        setToast(`Running: ${sc.name}…`, C.brightYellow);
        renderFrame();
        await sc.run();
        renderFrame();
      }
      return;
    }
    if (state.modal === 'receipt') {
      if (key === '\x1b' || key === 'r' || key === 'q') {
        state.modal = null;
        return renderFrame();
      }
      if (key === 'd' || key === 'D') {
        state.modal = null;
        await sendReceipt('DELIVERED');
        return renderFrame();
      }
      if (key === 'f' || key === 'F') {
        state.modal = null;
        await sendReceipt('FAILED');
        return renderFrame();
      }
      return;
    }

    // Global keys
    if (key === '\x1b') {
      state.showHelp = false;
      return renderFrame();
    }
    if (key === '?') {
      state.showHelp = !state.showHelp;
      return renderFrame();
    }
    if (key === '1' || key === '2' || key === '3' || key === '4') {
      state.tab = Number(key);
      await fetchAll();
      return renderFrame();
    }
    if (key === '\t') {
      state.tab = (state.tab % 4) + 1;
      await fetchAll();
      return renderFrame();
    }
    if (key === '\x1b[A' || key === 'k') {
      if (state.tab === 1) state.selectedIdx = Math.max(0, state.selectedIdx - 1);
      if (state.tab === 2) state.recipientIdx = Math.max(0, state.recipientIdx - 1);
      await fetchAll();
      return renderFrame();
    }
    if (key === '\x1b[B' || key === 'j') {
      if (state.tab === 1) state.selectedIdx = Math.min(Math.max(0, state.notifications.length - 1), state.selectedIdx + 1);
      if (state.tab === 2) state.recipientIdx = Math.min(Math.max(0, state.recipients.length - 1), state.recipientIdx + 1);
      await fetchAll();
      return renderFrame();
    }
    if (key === 'f') {
      state.filterIdx = (state.filterIdx + 1) % STATUS_FILTERS.length;
      state.selectedIdx = 0;
      state.scrollOffset = 0;
      await fetchAll();
      return renderFrame();
    }
    if (key === 'p') {
      state.paused = !state.paused;
      setToast(state.paused ? 'Auto-refresh paused' : 'Auto-refresh resumed', C.brightYellow);
      return renderFrame();
    }
    if (key === 'R') {
      await fetchAll();
      setToast('Refreshed', C.gray);
      return renderFrame();
    }
    if (key === 'd') {
      state.modal = 'scenarios';
      return renderFrame();
    }
    if (key === 'r') {
      state.modal = 'receipt';
      return renderFrame();
    }
    if (key === 'x') {
      await cancelSelected();
      return renderFrame();
    }
    if (key === 'n') {
      const defRec = state.tab === 2 ? state.recipients[state.recipientIdx]?.id : undefined;
      return interactiveSend(defRec);
    }
    if (key === 'c') {
      return interactiveRecipient();
    }
    if (key === 'e') {
      if (!state.lastReplayKey || !state.lastReplayPayload) {
        setToast('Send a notification first before replaying', C.yellow);
      } else {
        await sendNotification(state.lastReplayPayload, state.lastReplayKey);
      }
      return renderFrame();
    }
  });
}

main().catch((err) => {
  cleanupAndExit(1);
  console.error(err);
});
