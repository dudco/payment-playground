import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';
import { Counter, Gauge, Trend } from 'k6/metrics';

const target = new Gauge('purchase_target');
const starts = new Counter('purchase_started');
const orders = new Counter('orders_created');
const completed = new Counter('purchase_completed');
const timeouts = new Counter('request_timeouts');
const duration = new Trend('purchase_duration', true);
const rate = Number(__ENV.RATE);
const vus = Number(__ENV.FIXED_VUS);
const cart = JSON.stringify({ lines: [
  { productId: 'americano', quantity: 2 },
  { productId: 'cake', quantity: 1 },
] });

export const options = {
  scenarios: {
    purchase: {
      executor: 'constant-arrival-rate', rate, timeUnit: '1s',
      duration: __ENV.DURATION, preAllocatedVUs: vus || 10, maxVUs: vus || 50,
    },
  },
  // 실제 URL과 오류 원문에는 매번 다른 ID가 포함될 수 있다.
  systemTags: ['name', 'method', 'status', 'error_code'],
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    checks: ['rate==1'], http_req_failed: ['rate==0'],
    dropped_iterations: ['count==0'], purchase_completed: ['count>0'],
  },
};

export default function () {
  const customer = `${__ENV.RUN_ID}-${exec.scenario.iterationInTest}`;
  const headers = { 'X-Customer-ID': customer, 'Content-Type': 'application/json' };
  const start = Date.now();
  target.add(rate);
  starts.add(1);

  function request(method, path, name, body, status, valid) {
    const response = http.request(method, 'http://app:8080' + path, body, {
      headers, timeout: '5s', tags: { name },
    });
    timeouts.add(response.error_code === 1050 ? 1 : 0);
    let data;
    if (response.status === status) {
      try { data = response.json(); } catch (_) { /* 본문 파싱 실패도 구매 실패다. */ }
    }
    if (!check(data, { [name]: value => !!value && valid(value) })) return null;
    return data;
  }

  if (!request('GET', '/products', 'products', null, 200, p => p.length > 0)) return;
  const saved = request('POST', '/cart', 'save_cart', cart, 200,
    c => c.customerId === customer && c.totalAmount === 15000 && !!c.idempotencyKey);
  if (!saved) return;
  headers['Idempotency-Key'] = saved.idempotencyKey;
  const order = request('POST', '/orders', 'order', null, 201,
    o => o.customerId === customer && o.idempotencyKey === saved.idempotencyKey &&
      !!o.orderId && o.status === 'CREATED' && o.totalAmount === saved.totalAmount);
  if (!order) return;
  orders.add(1);

  const approved = p => p.orderId === order.orderId && p.status === 'APPROVED' &&
    p.amount === order.totalAmount && !!p.paymentId && !!p.providerTransactionId;
  const payment = request('POST', '/payments', 'approve', JSON.stringify({
    orderId: order.orderId, amount: order.totalAmount, method: 'ONLINE_CARD', paymentToken: 'fake_approve',
  }), 201, approved);
  if (!payment) return;
  delete headers['Idempotency-Key'];
  if (!request('GET', '/payments/' + payment.paymentId, 'confirm', null, 200,
    p => approved(p) && p.paymentId === payment.paymentId &&
      p.providerTransactionId === payment.providerTransactionId)) return;
  duration.add(Date.now() - start);
  completed.add(1);
}
