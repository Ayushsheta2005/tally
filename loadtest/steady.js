// Steady payments: an open model (fixed arrival rate), create+confirm in one call.
// Latency is what a client sees for a full card payment, including the processor round trip.
import { check } from 'k6';
import { merchants, pay } from './lib.js';

const RATE = parseInt(__ENV.RATE || '200');
const DURATION = __ENV.DURATION || '60s';
const MERCHANTS = parseInt(__ENV.MERCHANTS || '50');

export const options = {
  scenarios: {
    steady: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 100,
      maxVUs: 1000,
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.001'],
    'http_req_duration{op:pay}': ['p(99)<500'],
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  return { ms: merchants(MERCHANTS, __ENV.WEBHOOK_URL) };
}

export default function (data) {
  const m = data.ms[Math.floor(Math.random() * data.ms.length)];
  const r = pay(m, 500 + Math.floor(Math.random() * 50000));
  check(r, { 'payment succeeded': (x) => x.status === 200 && x.json('status') === 'succeeded' });
}
