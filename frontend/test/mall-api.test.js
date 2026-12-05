import assert from 'node:assert/strict';
import { once } from 'node:events';
import { createServer } from 'node:http';
import test from 'node:test';
import { createMallApi } from '../src/mall-api.js';

const itemId = '970000000000000001';
const path = '01939f70-b131-4e4c-9c52-22bc66e2355f';

async function serve(t, respond) {
  const server = createServer((request, response) => {
    respond(request, response);
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(() => new Promise((resolve) => server.close(resolve)));
  return createMallApi(`http://127.0.0.1:${server.address().port}`);
}

function send(response, data) {
  response.setHeader('Content-Type', 'application/json');
  response.end(JSON.stringify({ code: 0, message: 'success', data }));
}

test('submits once with the dynamic path and unmodified item ID', async (t) => {
  const calls = [];
  const api = await serve(t, (request, response) => {
    calls.push([request.method, request.url, request.headers.authorization]);
    send(response, request.url.endsWith('/path') ? path : { status: 'WAITING' });
  });

  assert.deepEqual(await api.purchase(itemId, 'token'), { status: 'WAITING' });
  assert.deepEqual(calls, [
    ['POST', `/api/seckill/${itemId}/path`, 'Bearer token'],
    ['POST', `/api/seckill/${itemId}/${path}`, 'Bearer token'],
  ]);
});

test('reads Retry-After from a gateway rejection with an HTML body', async (t) => {
  const api = await serve(t, (request, response) => {
    if (request.url.endsWith('/path')) return send(response, path);
    response.writeHead(429, { 'Content-Type': 'text/html', 'Retry-After': '3' });
    response.end('<h1>Too Many Requests</h1>');
  });

  await assert.rejects(api.purchase(itemId, 'token'), { status: 429, retryAfter: 3_000 });
});

test('preserves all digits of an order number from the Java API', async (t) => {
  const api = await serve(t, (_, response) => {
    response.setHeader('Content-Type', 'application/json');
    response.end('{"code":0,"data":{"status":"SUCCESS","orderId":961502812345678901}}');
  });

  assert.deepEqual(await api.result(itemId, 'token'), {
    status: 'SUCCESS', orderId: '961502812345678901',
  });
});

test('marks a lost submit response for result lookup without replaying the POST', async (t) => {
  let submits = 0;
  const api = await serve(t, (request, response) => {
    if (request.url.endsWith('/path')) return send(response, path);
    submits += 1;
    response.destroy();
  });

  assert.deepEqual(await api.purchase(itemId, 'token'), { status: 'UNCONFIRMED' });
  assert.equal(submits, 1);
});
