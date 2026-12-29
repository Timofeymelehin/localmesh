'use strict';

const assert = require('assert');
const http = require('http');
const { WebSocket } = require('ws');
const { createRelayServer } = require('./server');

function connectClient(url) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url);
    const queue = [];
    const waiters = [];

    ws.on('message', (data) => {
      const parsed = JSON.parse(data.toString('utf8'));
      const idx = waiters.findIndex((w) => w.predicate(parsed));
      if (idx !== -1) {
        const [waiter] = waiters.splice(idx, 1);
        clearTimeout(waiter.timer);
        waiter.resolve(parsed);
      } else {
        queue.push(parsed);
      }
    });

    const client = {
      ws,
      send(obj) {
        ws.send(JSON.stringify(obj));
      },
      waitFor(predicate, timeoutMs = 3000) {
        const existingIdx = queue.findIndex(predicate);
        if (existingIdx !== -1) {
          return Promise.resolve(queue.splice(existingIdx, 1)[0]);
        }
        return new Promise((res, rej) => {
          const timer = setTimeout(() => {
            const wIdx = waiters.indexOf(waiter);
            if (wIdx !== -1) waiters.splice(wIdx, 1);
            rej(new Error(`Timeout waiting for message after ${timeoutMs}ms`));
          }, timeoutMs);
          const waiter = { predicate, resolve: res, timer };
          waiters.push(waiter);
        });
      },
      close() {
        return new Promise((res) => {
          if (ws.readyState === WebSocket.CLOSED) return res();
          ws.once('close', () => res());
          ws.close();
        });
      },
    };

    ws.once('open', () => resolve(client));
    ws.once('error', reject);
  });
}

function httpGetJson(url) {
  return new Promise((resolve, reject) => {
    http.get(url, (res) => {
      let body = '';
      res.on('data', (chunk) => (body += chunk));
      res.on('end', () => resolve(JSON.parse(body)));
    }).on('error', reject);
  });
}

async function run() {
  const relay = createRelayServer({ port: 0, host: '127.0.0.1' });
  const addr = await relay.listen();
  const wsUrl = `ws://127.0.0.1:${addr.port}`;
  const healthUrl = `http://127.0.0.1:${addr.port}/health`;

  let alice;
  let bob;
  try {
    alice = await connectClient(wsUrl);
    bob = await connectClient(wsUrl);

    // 1. Register Alice
    alice.send({ type: 'register', peerId: 'ALICE-1', displayName: 'Alice', publicKey: 'pk-alice' });
    const aliceReg = await alice.waitFor((m) => m.type === 'registered');
    assert.strictEqual(aliceReg.peerId, 'ALICE-1');
    assert.deepStrictEqual(aliceReg.onlinePeers, []);

    // 2. Register Bob -> Alice receives presence(online: true)
    bob.send({ type: 'register', peerId: 'BOB-2', displayName: 'Bob', publicKey: 'pk-bob' });
    const bobReg = await bob.waitFor((m) => m.type === 'registered');
    assert.strictEqual(bobReg.peerId, 'BOB-2');
    assert.deepStrictEqual(bobReg.onlinePeers, ['ALICE-1']);

    const bobOnline = await alice.waitFor((m) => m.type === 'presence' && m.peerId === 'BOB-2');
    assert.strictEqual(bobOnline.online, true);

    // 3. Health endpoint reports zero-storage and 2 online peers
    const health = await httpGetJson(healthUrl);
    assert.strictEqual(health.status, 'ok');
    assert.strictEqual(health.onlinePeers, 2);
    assert.strictEqual(health.storage, 'none');

    // 4. Query online peers
    alice.send({ type: 'query_online', peerIds: ['BOB-2', 'OFFLINE-9'] });
    const onlineList = await alice.waitFor((m) => m.type === 'online_list');
    assert.deepStrictEqual(onlineList.peerIds, ['BOB-2']);

    // 5. Alice sends opaque E2EE envelope to Bob -> delivered + ack(delivered: true)
    const sampleEnvelope = { ciphertextBase64: 'c2VjcmV0', ivBase64: 'aXY=', signatureBase64: 'c2ln' };
    alice.send({
      type: 'send',
      toPeerId: 'BOB-2',
      messageId: 'msg-1',
      envelope: sampleEnvelope,
    });
    const delivered = await bob.waitFor((m) => m.type === 'deliver' && m.messageId === 'msg-1');
    assert.strictEqual(delivered.fromPeerId, 'ALICE-1');
    assert.deepStrictEqual(delivered.envelope, sampleEnvelope);

    const ackOk = await alice.waitFor((m) => m.type === 'ack' && m.messageId === 'msg-1');
    assert.strictEqual(ackOk.delivered, true);

    // 6. Send to offline peer -> ack(delivered: false) with zero server storage
    alice.send({
      type: 'send',
      toPeerId: 'OFFLINE-9',
      messageId: 'msg-offline',
      envelope: sampleEnvelope,
    });
    const ackFail = await alice.waitFor((m) => m.type === 'ack' && m.messageId === 'msg-offline');
    assert.strictEqual(ackFail.delivered, false);

    // 7. Ping / Pong
    alice.send({ type: 'ping' });
    const pong = await alice.waitFor((m) => m.type === 'pong');
    assert.ok(typeof pong.ts === 'number');

    // 8. Bob disconnects -> Alice receives presence(online: false)
    await bob.close();
    const bobOffline = await alice.waitFor((m) => m.type === 'presence' && m.peerId === 'BOB-2' && m.online === false);
    assert.strictEqual(bobOffline.online, false);

    console.log('ALL RELAY SERVER TESTS PASSED');
  } finally {
    if (alice) await alice.close();
    if (bob) await bob.close();
    await relay.close();
  }
}

run().catch((err) => {
  console.error('RELAY TEST FAILED:', err);
  process.exit(1);
});
