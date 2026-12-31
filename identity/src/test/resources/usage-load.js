// Invoked by UsageLoadTest only. No user-supplied URL and no production credentials.
import http from 'k6/http';
import { check } from 'k6';

function bounded(name, max) {
  const n = Number(__ENV[name]);
  if (!Number.isInteger(n) || n < 1 || n > max) throw new Error('Invalid ' + name);
  return n;
}

const port = bounded('FIXTURE_PORT', 65535);
const tokens = (__ENV.FIXTURE_ACCESS || '').split(',');
const perDay = bounded('FIXTURE_PER_DAY', 1000);
const days = bounded('FIXTURE_DAYS', 90);
const today = __ENV.FIXTURE_TODAY;
if (!tokens[0] || !today) throw new Error('Run through UsageLoadTest');

export const options = {
  scenarios: {
    usage: {
      executor: 'constant-vus',
      vus: bounded('FIXTURE_VUS', 32),
      duration: bounded('FIXTURE_SECONDS', 120) + 's',
      gracefulStop: '8s',
    },
  },
  maxRedirects: 0,
  thresholds: { checks: ['rate==1'], http_req_failed: ['rate==0'] },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  systemTags: ['status', 'method', 'name', 'scenario'],
};

const endpoint = 'http://127.0.0.1:' + port + '/v1/me/usage?days=' + days;
export default function () {
  const index = (__VU - 1) % tokens.length;
  const token = tokens[index];
  const r = http.get(endpoint, {
    headers: { Authorization: 'Bearer ' + token },
    tags: { name: 'personal-usage' },
    timeout: '6s',
    redirects: 0,
  });
  check(r, {
    'valid owner totals and date': (response) => {
      if (response.status !== 200) return false;
      const json = response.json();
      return json.enabled === false && json.days.length === days &&
        json.days[0].date === today && json.days.every(
          d => d.completed === (perDay / 10) * (8 - index) &&
            d.failed === (perDay / 10) * (index + 1) && d.cancelled === perDay / 10
        );
    },
  });
}

export function handleSummary(data) {
  const m = data.metrics;
  const duration = m.http_req_duration.values;
  const stats = {
    requests: m.http_reqs.values.count,
    qps: m.http_reqs.values.rate,
    failed_rate: m.http_req_failed.values.rate,
    valid_rate: m.checks.values.rate,
    p50_ms: duration.med,
    p95_ms: duration['p(95)'],
    p99_ms: duration['p(99)'],
    max_ms: duration.max,
  };
  return { stdout: 'USAGE_K6 ' + JSON.stringify(stats) + '\n' };
}
