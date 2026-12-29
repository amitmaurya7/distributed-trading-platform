import http from 'k6/http';
import exec from 'k6/execution';
import { Counter } from 'k6/metrics';

const counts = ['ok','limited','client','server','network','timeout','invalid'].map(n => new Counter(n));
export const options = {
  scenarios: { reads: { executor: 'per-vu-iterations', vus: Number(__ENV.CLIENTS),
    iterations: Number(__ENV.ROUNDS), maxDuration: '60s', gracefulStop: '0s' } },
  maxRedirects: 0, summaryTrendStats: ['med','p(95)','p(99)','max'],
};
export default function () {
  const i = exec.vu.iterationInScenario % 4;
  const path = ['instruments','instruments?search=TCS','instruments/'+__ENV.STOCK,'market/quotes/TCS'][i];
  const r = http.get('http://127.0.0.1:8080/api/v1/'+path,{timeout:'8s'});
  let bucket = r.status === 429 ? 1 : r.status >= 500 ? 3 : r.status >= 400 ? 2 :
    !r.status ? (r.error_code === 1050 ? 5 : 4) : 6;
  if (r.status === 200) {
    try {
      const value = r.json();
      if (i < 2 ? value.content.length > 0 : value.symbol === 'TCS') bucket = 0;
    } catch (_) { /* invalid response */ }
  }
  counts[bucket].add(1);
}
export function handleSummary(data) {
  const m = data.metrics;
  const out = {ms:m.http_req_duration.values, seconds:data.state.testRunDurationMs/1000};
  for (const name of ['ok','limited','client','server','network','timeout','invalid'])
    out[name] = m[name] ? m[name].values.count : 0;
  return {stdout:JSON.stringify(out)};
}
