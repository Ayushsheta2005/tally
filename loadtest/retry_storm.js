// Retry storm: the processor drops replies and fails, and every client retries the same
// request (same Idempotency-Key) with jittered backoff until it gets a final answer. Several
// copies of each request are also fired at once. Afterwards run.sh checks that the number of
// payment intents equals the number of distinct keys and that the processor's totals match.
import { check, sleep } from 'k6';
import http from 'k6/http';
import { Counter } from 'k6/metrics';
import { BASE, merchants, post, uuid } from './lib.js';

const finalOk = new Counter('final_succeeded');
const gaveUp = new Counter('gave_up');
const attempts = new Counter('attempts');

export const options = {
  scenarios: {
    storm: {
      executor: 'constant-arrival-rate',
      rate: parseInt(__ENV.RATE || '100'),
      timeUnit: '1s',
      duration: __ENV.DURATION || '45s',
      preAllocatedVUs: 200,
      maxVUs: 2000,
    },
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  http.post(`${__ENV.SIM_URL || 'http://127.0.0.1:4242'}/admin/faults`,
    JSON.stringify({ lost_reply_rate: 0.15, error_500_rate: 0.05, timeout_rate: 0.02, timeout_ms: 2500 }),
    { headers: { 'Content-Type': 'application/json' } });
  return { ms: merchants(20) };
}

export function teardown() {
  http.post(`${__ENV.SIM_URL || 'http://127.0.0.1:4242'}/admin/faults`,
    JSON.stringify({ lost_reply_rate: 0, error_500_rate: 0, timeout_rate: 0 }),
    { headers: { 'Content-Type': 'application/json' } });
}

export default function (data) {
  const m = data.ms[Math.floor(Math.random() * data.ms.length)];
  const key = uuid();
  const body = { amount: 1000 + Math.floor(Math.random() * 9000), currency: 'usd', payment_method: 'pm_card_ok', confirm: true };

  // Fire three identical requests at once (a double-clicking client, a proxy retry...).
  const headers = { 'Content-Type': 'application/json', Authorization: `Bearer ${m.key}`, 'Idempotency-Key': key };
  const req = ['POST', `${BASE}/v1/payment_intents`, JSON.stringify(body), { headers, tags: { op: 'storm' } }];
  const burst = http.batch([req, req, req]);
  attempts.add(3);
  let done = burst.find((r) => r.status === 200 || r.status === 402);

  // Then retry with exponential backoff and jitter until a final answer.
  for (let i = 0; !done && i < 8; i++) {
    sleep((Math.random() * 0.2) * Math.pow(2, i));
    const r = post('/v1/payment_intents', m.key, body, key, { op: 'storm' });
    attempts.add(1);
    if (r.status === 200 || r.status === 402) done = r;
  }
  if (done) {
    finalOk.add(1);
    check(done, { 'final answer is success': (r) => r.status === 200 && r.json('status') === 'succeeded' });
  } else {
    gaveUp.add(1); // run.sh still reconciles these: the key may have charged
  }
}
