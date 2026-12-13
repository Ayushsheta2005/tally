// A realistic mix: payments, partial refunds, transfers, payouts, reads and list calls.
import { check } from 'k6';
import { get, merchants, pay, post, uuid } from './lib.js';

export const options = {
  scenarios: {
    mixed: {
      executor: 'constant-arrival-rate',
      rate: parseInt(__ENV.RATE || '250'),
      timeUnit: '1s',
      duration: __ENV.DURATION || '60s',
      preAllocatedVUs: 100,
      maxVUs: 1000,
    },
  },
  thresholds: { http_req_failed: ['rate<0.001'] },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const ms = merchants(parseInt(__ENV.MERCHANTS || '30'), __ENV.WEBHOOK_URL);
  // Give every merchant an available balance to refund, transfer and pay out from.
  for (const m of ms) for (let i = 0; i < 20; i++) pay(m, 50000);
  return { ms };
}

// 402s from business rules (balance_insufficient etc.) are expected outcomes, not failures.
const ok = (r) => r.status === 200 || r.status === 400;

export default function (data) {
  const ms = data.ms;
  const m = ms[Math.floor(Math.random() * ms.length)];
  const x = Math.random();
  if (x < 0.40) {
    const r = pay(m, 500 + Math.floor(Math.random() * 20000));
    check(r, { pay: (r) => r.status === 200 });
  } else if (x < 0.55) {
    const list = get('/v1/payment_intents?limit=5&status=succeeded', m.key, { op: 'list' });
    const d = list.json('data');
    if (d && d.length) {
      const pi = d[Math.floor(Math.random() * d.length)];
      const r = post('/v1/refunds', m.key, { payment_intent: pi.id, amount: 100 }, uuid(), { op: 'refund' });
      check(r, { refund: ok });
    }
  } else if (x < 0.65) {
    const to = ms[Math.floor(Math.random() * ms.length)];
    if (to.id !== m.id) {
      const r = post('/v1/transfers', m.key, { amount: 200, currency: 'usd', destination: to.id }, uuid(), { op: 'transfer' });
      check(r, { transfer: ok });
    }
  } else if (x < 0.72) {
    const r = post('/v1/payouts', m.key, { amount: 300, currency: 'usd' }, uuid(), { op: 'payout' });
    check(r, { payout: ok });
  } else if (x < 0.90) {
    check(get('/v1/balance', m.key, { op: 'balance' }), { balance: (r) => r.status === 200 });
  } else {
    check(get('/v1/events?limit=10', m.key, { op: 'events' }), { events: (r) => r.status === 200 });
  }
}
