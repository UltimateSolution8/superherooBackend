const assert = require('node:assert/strict');
const { randomInt, randomUUID } = require('node:crypto');
const { execFileSync } = require('node:child_process');
const { once } = require('node:events');
const { io } = require('../../../../Realtime/node_modules/socket.io-client');

// Intentionally not overridable: test-only ports plus a dedicated fixture DB.
const api = 'http://127.0.0.1:18081';
const realtime = 'http://127.0.0.1:18090';
const fixture = 'superherooo-readiness';
const place = { lat: 17.4401, lng: 78.3489 };
const sockets = [];

function docker(...args) {
  return execFileSync('docker', args, { encoding: 'utf8' }).trim();
}

function db(sql) {
  return docker('exec', `${fixture}-postgres-1`, 'psql', '-X', '-U', 'readiness', '-d', 'superherooo_readiness', '-Atc', sql);
}

async function request(method, path, token, body, headers = {}) {
  const fetchRequest = () => fetch(api + path, {
    method,
    redirect: 'error',
    signal: AbortSignal.timeout(15_000),
    headers: {
      connection: 'close',
      ...(token ? { authorization: `Bearer ${token}` } : {}),
      ...(body === undefined ? {} : { 'content-type': 'application/json' }),
      ...headers,
    },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
  });
  let response;
  try {
    response = await fetchRequest();
  } catch (error) {
    // Safe reads can be retried even after an idle period or a gateway restart.
    if (method !== 'GET') throw new Error(`${method} ${path} failed: ${error.cause?.code || error.name}`);
    response = await fetchRequest().catch((retry) => { throw new Error(`GET ${path} failed: ${retry.cause?.code || retry.name}`); });
  }
  const bodyText = await response.text();
  return { status: response.status, body: bodyText && (response.headers.get('content-type') || '').includes('json') ? JSON.parse(bodyText) : bodyText };
}

async function ok(method, path, token, body, headers) {
  const result = await request(method, path, token, body, headers);
  assert.ok(result.status >= 200 && result.status < 300, `${method} ${path}: HTTP ${result.status}`);
  return result.body;
}

async function signIn(role) {
  const phone = `90${randomInt(10000000, 99999999)}`;
  const started = await ok('POST', '/api/v1/auth/otp/start', null, { phone, role });
  assert.equal(started.devOtp, undefined);
  // Read the issued code only from this isolated fixture Redis. Never echoes it.
  const otp = docker('exec', `${fixture}-redis-1`, 'redis-cli', 'GET', `him:otp:${phone}`);
  assert.match(otp, /^\d{6}$/);
  const auth = await ok('POST', '/api/v1/auth/otp/verify', null, { phone, otp, role });
  const user = await ok('GET', '/api/v1/me', auth.accessToken);
  assert.equal(user.role, role);
  return { id: user.id, token: auth.accessToken };
}

async function connect(user) {
  const socket = io(realtime, { autoConnect: false, transports: ['websocket'], reconnection: false, auth: { token: user.token } });
  sockets.push(socket);
  const ready = once(socket, 'ready', { signal: AbortSignal.timeout(7000) });
  socket.connect();
  await ready;
  return socket;
}

async function waitFor(read, label, timeoutMs = 12_000) {
  const deadline = Date.now() + timeoutMs;
  do {
    const result = await read();
    if (result) return result;
    await new Promise((resolve) => setTimeout(resolve, 250));
  } while (Date.now() < deadline);
  throw new Error(`${label} did not arrive`);
}

async function main() {
  assert.ok(process.env.READINESS_ADMIN_PASSWORD, 'Set the local test admin password before running');
  for (const service of ['postgres', 'redis', 'rabbitmq']) {
    assert.equal(docker('inspect', '--format', '{{ index .Config.Labels "com.docker.compose.project" }}', `${fixture}-${service}-1`), fixture);
  }
  assert.equal(db('SELECT current_database()'), 'superherooo_readiness');
  assert.equal(db("SELECT count(*) FROM flyway_schema_history WHERE version = '70' AND success"), '1');
  await ok('GET', '/api/v1/health');

  const admin = (await ok('POST', '/api/v1/auth/password/login', null, {
    email: 'readiness-admin@example.test', password: process.env.READINESS_ADMIN_PASSWORD,
  })).accessToken;
  const [buyer, a, b] = await Promise.all([signIn('BUYER'), signIn('HELPER'), signIn('HELPER')]);
  for (const helper of [a, b]) {
    await ok('POST', `/api/v1/admin/helpers/${helper.id}/verify-kyc`, admin);
    await ok('PUT', '/api/v1/helper/online', helper.token, { online: true, ...place });
  }
  const buyerSocket = await connect(buyer);
  const helperSockets = await Promise.all([connect(a), connect(b)]);
  const offered = [];
  helperSockets.forEach((socket) => socket.on('task.offered', (event) => offered.push(event)));
  const assignments = [];
  buyerSocket.on('task_assigned', (event) => assignments.push(event));

  const booking = {
    title: 'Grocery pickup', description: 'Pick up a sealed grocery bag and deliver it to the lobby.',
    urgency: 'NORMAL', timeMinutes: 30, budgetPaise: 24995,
    ...place, addressText: 'Synthetic test address in Madhapur', paymentCollectionMode: 'PAY_AFTER_SERVICE',
    verificationMode: 'OTP_ONLY',
  };
  const key = randomUUID();
  const header = { 'Idempotency-Key': key };
  const [created, retry] = await Promise.all([0, 1].map(() => ok('POST', '/api/v1/tasks', buyer.token, booking, header)));
  assert.equal(created.taskId, retry.taskId);
  const task = created.taskId;
  assert.match(task, /^[\da-f-]{36}$/i);
  assert.equal(db(`SELECT count(*) FROM booking_requests WHERE task_id = '${task}'`), '1');
  assert.equal((await request('POST', '/api/v1/tasks', buyer.token, { ...booking, budgetPaise: 24996 }, header)).status, 409);
  assert.equal((await request('POST', '/api/v1/tasks', buyer.token, { ...booking, budgetPaise: 24995.5 })).status, 400);
  console.log('PASS concurrent booking retry; exact price; conflicting retry; fractional paise rejected');

  const detail = `/api/v1/tasks/${task}`;
  const state = await ok('GET', detail, buyer.token);
  if (state.status === 'ADMIN_REVIEW') {
    const feedBeforeApproval = await ok('GET', '/api/v1/tasks/available', a.token);
    assert.ok(!JSON.stringify(feedBeforeApproval).includes(task));
    await ok('POST', `/api/v1/admin/moderation/tasks/${task}/approve`, admin, { remarks: 'Synthetic fixture verified' });
  }
  const offer = await waitFor(() => offered.find((event) => event.taskId === task), 'worker socket offer');
  assert.equal(offer.budgetPaise, 24995);
  const feed = await ok('GET', '/api/v1/tasks/available', a.token);
  assert.ok(JSON.stringify(feed).includes(task));
  assert.equal((await request('POST', `${detail}/status`, a.token, { status: 'ARRIVED' })).status, 403);

  await ok('PUT', '/api/v1/helper/online', a.token, { online: false, ...place });
  assert.equal((await request('POST', `${detail}/accept`, a.token)).status, 403);
  await ok('PUT', '/api/v1/helper/online', a.token, { online: true, ...place });
  const races = await Promise.all([a, b].map((helper) => request('POST', `${detail}/accept`, helper.token)));
  const winners = races.map((result, i) => result.status === 200 ? i : -1).filter((i) => i >= 0);
  assert.equal(winners.length, 1, `expected one winner, got ${races.map((result) => result.status)}`);
  const winner = [a, b][winners[0]];
  const loser = [a, b][1 - winners[0]];
  const assigned = await waitFor(() => assignments.find((event) => event.taskId === task), 'buyer socket assignment');
  assert.equal(assigned.helperId, winner.id);
  const agreed = await ok('GET', detail, buyer.token);
  assert.equal(agreed.assignedHelperId, winner.id);
  assert.equal(agreed.budgetPaise, 24995);
  console.log('PASS authenticated worker feed and socket offer; offline rejection; one acceptance winner and buyer socket update');

  for (const [status, otp] of [['ARRIVED'], ['STARTED', agreed.arrivalOtp], ['COMPLETED', agreed.completionOtp]]) {
    const progress = await ok('POST', `${detail}/status`, winner.token, { status, ...(otp ? { otp } : {}) });
    assert.equal(progress.status, status);
  }
  const payment = `/api/v1/payments/tasks/${task}`;
  assert.equal(db(`SELECT count(*) FROM ledger_entries WHERE task_id = '${task}'`), '0');
  assert.equal((await request('POST', `${payment}/direct-payment`, loser.token, { method: 'CASH' })).status, 403);
  const receipts = await Promise.all([0, 1].map(() => ok('POST', `${payment}/direct-payment`, winner.token, { method: 'CASH' })));
  for (const receipt of receipts) {
    assert.equal(receipt.provider, 'DIRECT');
    assert.equal(receipt.amountPaise, 24995);
    assert.equal(receipt.paid, true);
  }
  assert.equal(db(`SELECT count(*) FROM payments WHERE task_id = '${task}'`), '1');
  assert.equal(db(`SELECT status || ':' || budget_paise FROM tasks WHERE id = '${task}'`), 'COMPLETED:24995');
  assert.equal(db(`SELECT amount_paise FROM ledger_entries WHERE task_id = '${task}' AND entry_type = 'EARNING'`), '24995');
  assert.equal(db(`SELECT amount_paise FROM ledger_entries WHERE task_id = '${task}' AND entry_type = 'DIRECT_COLLECTION'`), '-24995');
  assert.equal(db(`SELECT count(*) FROM ledger_entries WHERE task_id = '${task}' AND entry_type = 'COMMISSION'`), '1');
  assert.equal((await ok('GET', payment, buyer.token)).amountPaise, 24995);
  assert.equal((await ok('GET', payment, winner.token)).amountPaise, 24995);
  console.log('PASS arrival, start and completion; assigned-worker-only cash receipt; exactly one payment row');

  const postAdditional = async () => {
    const { taskId } = await ok('POST', '/api/v1/tasks', buyer.token, booking, { 'Idempotency-Key': randomUUID() });
    const details = await ok('GET', `/api/v1/tasks/${taskId}`, buyer.token);
    if (details.status === 'ADMIN_REVIEW') {
      await ok('POST', `/api/v1/admin/moderation/tasks/${taskId}/approve`, admin, { remarks: 'Synthetic fixture verified' });
    }
    return taskId;
  };
  const secondPair = await Promise.all([postAdditional(), postAdditional()]);
  const attempts = await Promise.all(secondPair.map((id) => request('POST', `/api/v1/tasks/${id}/accept`, winner.token)));
  assert.equal(attempts.filter((attempt) => attempt.status === 200).length, 1,
    `expected a worker to win only one of two tasks, got ${attempts.map((attempt) => attempt.status)}`);
  for (const id of secondPair) {
    const cancelled = await ok('POST', `/api/v1/tasks/${id}/cancel`, buyer.token, { reason: 'Synthetic fixture cleanup' });
    assert.equal(cancelled.status, 'CANCELLED');
    assert.equal(cancelled.cancelledByRole, 'BUYER');
  }
  console.log('PASS same worker cannot accept two concurrent bookings; both cancellations persisted');

  const declined = await postAdditional();
  await waitFor(() => offered.find((event) => event.taskId === declined && event.helperId === a.id), 'offer to decline');
  await ok('POST', `/api/v1/tasks/${declined}/decline`, a.token);
  assert.ok(!JSON.stringify(await ok('GET', '/api/v1/tasks/available', a.token)).includes(declined));
  assert.equal((await ok('POST', `/api/v1/tasks/${declined}/accept`, b.token)).assignedHelperId, b.id);
  await ok('POST', `/api/v1/tasks/${declined}/cancel`, buyer.token, { reason: 'Synthetic fixture cleanup' });
  console.log('PASS decline removes the booking from that worker’s feed; a second worker can accept');

  const deletion = '/api/v1/support/account-deletion';
  assert.ok([401, 403].includes((await request('POST', deletion)).status));
  const [firstRequest, secondRequest] = await Promise.all([0, 1].map(() => ok('POST', deletion, buyer.token)));
  assert.equal(firstRequest.id, secondRequest.id);
  assert.equal((await ok('GET', deletion, buyer.token)).id, firstRequest.id);
  assert.equal((await request('GET', deletion, winner.token)).status, 404);
  console.log('PASS in-app deletion request is authenticated, idempotent and private (not fulfillment)');

  if (process.env.READINESS_RAZORPAY_TEST === '1') {
    const { taskId } = await ok('POST', '/api/v1/tasks', buyer.token, { ...booking, paymentCollectionMode: 'ONLINE_PREPAID' });
    const taskPath = `/api/v1/tasks/${taskId}`;
    const orderPath = `/api/v1/payments/tasks/${taskId}/orders`;
    const orderKey = { 'Idempotency-Key': randomUUID() };
    const order = await ok('POST', orderPath, buyer.token, undefined, orderKey);
    assert.equal(order.amount, 24995);
    assert.equal(order.currency, 'INR');
    assert.match(order.keyId, /^rzp_test_/);
    assert.match(order.orderId, /^order_/);
    assert.equal(order.alreadyPaid, false);
    const retried = await ok('POST', orderPath, buyer.token, undefined, orderKey);
    assert.equal(retried.orderId, order.orderId);
    assert.equal((await ok('GET', taskPath, buyer.token)).status, 'PAYMENT_PENDING');
    assert.ok(!JSON.stringify(await ok('GET', '/api/v1/tasks/available', a.token)).includes(taskId));
    await ok('POST', `${taskPath}/cancel`, buyer.token, { reason: 'Cancel unpaid sandbox booking' });
    console.log('PASS real Razorpay sandbox order via local API, exact amount, idempotent retry and no dispatch before verified payment');
  }

  let noMatch;
  let loadError;
  if (process.env.READINESS_NO_MATCH === '1') {
    const { taskId } = await ok('POST', '/api/v1/tasks', buyer.token, {
      ...booking, lat: 12.9716, lng: 77.5946, addressText: 'Synthetic test address in Bengaluru',
    });
    noMatch = taskId;
    const noMatchDetails = await ok('GET', `/api/v1/tasks/${taskId}`, buyer.token);
    if (noMatchDetails.status === 'ADMIN_REVIEW') {
      await ok('POST', `/api/v1/admin/moderation/tasks/${taskId}/approve`, admin, { remarks: 'Synthetic fixture verified' });
    }
  }
  if (process.env.READINESS_LOAD === '1') {
    try {
      execFileSync('k6', ['run', '--quiet', '--summary-trend-stats', 'avg,p(95),p(99),max', 'docs/testing/e2e/k6_launch_load.js'], {
        stdio: 'inherit',
        env: { ...process.env, BASE_URL: api, READINESS_BUYER_TOKEN: buyer.token, READINESS_HELPER_TOKEN: winner.token },
      });
    } catch (error) {
      loadError = error;
    }
  }
  if (noMatch) {
    const finished = await waitFor(async () => {
      const current = await ok('GET', `/api/v1/tasks/${noMatch}`, buyer.token);
      return current.status === 'CANCELLED' ? current : null;
    }, 'server no-match outcome', 100_000);
    assert.equal(finished.cancelledByRole, 'SYSTEM');
    assert.equal(finished.assignedHelperId, null);
    console.log('PASS no eligible worker: the server closes matching without an assignment');
  }
  await Promise.all([a, b].map((helper) => ok('PUT', '/api/v1/helper/online', helper.token, { online: false, ...place })));
  if (loadError) throw loadError;
}

main().catch((error) => { console.error(error.message); process.exitCode = 1; })
  .finally(() => sockets.forEach((socket) => socket.close()));
