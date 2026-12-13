// Shared helpers for the k6 scenarios.
import http from 'k6/http';
import { check } from 'k6';

export const BASE = __ENV.TALLY_URL || 'http://127.0.0.1:8080';
export const ADMIN = __ENV.TALLY_ADMIN_KEY || 'tk_admin_dev_only_change_me';

export function uuid() {
  // RFC 4122 v4-ish; k6 has no crypto.randomUUID
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    return (c === 'x' ? r : (r & 0x3) | 0x8).toString(16);
  });
}

export function post(path, apiKey, body, idemKey, tags) {
  const headers = { 'Content-Type': 'application/json', Authorization: `Bearer ${apiKey}` };
  if (idemKey) headers['Idempotency-Key'] = idemKey;
  return http.post(`${BASE}${path}`, JSON.stringify(body || {}), { headers, tags: tags || {} });
}

export function get(path, apiKey, tags) {
  return http.get(`${BASE}${path}`, { headers: { Authorization: `Bearer ${apiKey}` }, tags: tags || {} });
}

export function merchants(n, webhookUrl) {
  const out = [];
  for (let i = 0; i < n; i++) {
    const r = post('/v1/merchants', ADMIN, { name: `load-${i}` }, uuid());
    check(r, { 'merchant created': (x) => x.status === 200 });
    const m = r.json();
    if (webhookUrl) {
      post('/v1/webhook_endpoints', m.api_key, { url: webhookUrl }, uuid());
    }
    out.push({ id: m.id, key: m.api_key });
  }
  return out;
}

export function pay(m, amount, opts) {
  const body = Object.assign({ amount, currency: 'usd', payment_method: 'pm_card_ok', confirm: true }, opts || {});
  return post('/v1/payment_intents', m.key, body, uuid(), { op: 'pay' });
}
