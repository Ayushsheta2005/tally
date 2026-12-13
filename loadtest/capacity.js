// Closed model: a fixed number of clients sending payments back to back, to find the
// maximum throughput. Used for the hot-account comparison (run.sh runs it twice, with and
// without locking the shared platform accounts).
import { check } from 'k6';
import { merchants, pay } from './lib.js';

export const options = {
  scenarios: {
    capacity: { executor: 'constant-vus', vus: parseInt(__ENV.VUS || '64'), duration: __ENV.DURATION || '30s' },
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  return { ms: merchants(parseInt(__ENV.MERCHANTS || '200')) };
}

export default function (data) {
  const m = data.ms[Math.floor(Math.random() * data.ms.length)];
  const r = pay(m, 1000 + Math.floor(Math.random() * 10000));
  check(r, { 'payment succeeded': (x) => x.status === 200 });
}
