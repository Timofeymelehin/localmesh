'use strict';

const http = require('http');
const { WebSocketServer, WebSocket } = require('ws');

const DEFAULT_PORT = Number(process.env.PORT || 8080);
const DEFAULT_HOST = process.env.HOST || '0.0.0.0';
const MAX_PAYLOAD_BYTES = 8 * 1024 * 1024; // 8 MB (supports encrypted attachments up to 5 MB)

/**
 * Strictly in-memory registry of currently connected peers.
 * NO messages, NO history, NO keys, and NO user data are ever persisted to disk.
 * Map<peerId, { ws: WebSocket, displayName: string, publicKey: string }>
 */
function createRelayServer({ port = DEFAULT_PORT, host = DEFAULT_HOST } = {}) {
  const peers = new Map();

  const server = http.createServer((req, res) => {
    if (req.url === '/health') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ status: 'ok', onlinePeers: peers.size, storage: 'none' }));
      return;
    }
    res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('LocalMesh Relay Server (stateless, zero-storage E2EE routing)\n');
  });

  const wss = new WebSocketServer({ server, maxPayload: MAX_PAYLOAD_BYTES });

  function safeSend(ws, obj) {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(obj));
      return true;
    }
    return false;
  }

  function broadcastPresence(peerId, online) {
    const payload = JSON.stringify({ type: 'presence', peerId, online });
    for (const [id, entry] of peers.entries()) {
      if (id !== peerId && entry.ws.readyState === WebSocket.OPEN) {
        entry.ws.send(payload);
      }
    }
  }

  wss.on('connection', (ws) => {
    let currentPeerId = null;

    ws.isAlive = true;
    ws.on('pong', () => {
      ws.isAlive = true;
    });

    ws.on('message', (raw) => {
      let msg;
      try {
        msg = JSON.parse(raw.toString('utf8'));
      } catch {
        safeSend(ws, { type: 'error', error: 'invalid_json' });
        return;
      }

      if (!msg || typeof msg.type !== 'string') {
        safeSend(ws, { type: 'error', error: 'missing_type' });
        return;
      }

      switch (msg.type) {
        case 'register': {
          const peerId = typeof msg.peerId === 'string' ? msg.peerId.trim() : '';
          if (!peerId) {
            safeSend(ws, { type: 'error', error: 'missing_peer_id' });
            return;
          }

          // Replace previous socket for the same peerId cleanly
          const existing = peers.get(peerId);
          if (existing && existing.ws !== ws && existing.ws.readyState === WebSocket.OPEN) {
            existing.ws.close(4000, 'replaced_by_new_connection');
          }

          currentPeerId = peerId;
          peers.set(peerId, {
            ws,
            displayName: typeof msg.displayName === 'string' ? msg.displayName : '',
            publicKey: typeof msg.publicKey === 'string' ? msg.publicKey : '',
          });

          const otherOnline = [];
          for (const id of peers.keys()) {
            if (id !== peerId) otherOnline.push(id);
          }

          safeSend(ws, {
            type: 'registered',
            peerId,
            onlinePeers: otherOnline,
          });
          broadcastPresence(peerId, true);
          break;
        }

        case 'send': {
          if (!currentPeerId) {
            safeSend(ws, { type: 'error', error: 'not_registered' });
            return;
          }

          const toPeerId = typeof msg.toPeerId === 'string' ? msg.toPeerId.trim() : '';
          const messageId = typeof msg.messageId === 'string' ? msg.messageId : '';
          const envelope = msg.envelope;

          if (!toPeerId || !messageId || !envelope) {
            safeSend(ws, { type: 'error', error: 'invalid_send_payload' });
            return;
          }

          const target = peers.get(toPeerId);
          if (!target || target.ws.readyState !== WebSocket.OPEN) {
            // Zero-storage: drop immediately and report undelivered so sender keeps it in local outbox
            safeSend(ws, { type: 'ack', messageId, delivered: false });
            return;
          }

          const sent = safeSend(target.ws, {
            type: 'deliver',
            fromPeerId: currentPeerId,
            messageId,
            envelope,
          });

          safeSend(ws, { type: 'ack', messageId, delivered: sent });
          break;
        }

        case 'query_online': {
          const requested = Array.isArray(msg.peerIds) ? msg.peerIds : null;
          let onlineIds;
          if (requested) {
            onlineIds = requested.filter((id) => typeof id === 'string' && peers.has(id));
          } else {
            onlineIds = Array.from(peers.keys()).filter((id) => id !== currentPeerId);
          }
          safeSend(ws, { type: 'online_list', peerIds: onlineIds });
          break;
        }

        case 'ping': {
          safeSend(ws, { type: 'pong', ts: Date.now() });
          break;
        }

        default: {
          safeSend(ws, { type: 'error', error: 'unknown_type' });
        }
      }
    });

    ws.on('close', () => {
      if (currentPeerId) {
        const entry = peers.get(currentPeerId);
        // Only remove if this socket is still the registered one
        if (entry && entry.ws === ws) {
          peers.delete(currentPeerId);
          broadcastPresence(currentPeerId, false);
        }
      }
    });

    ws.on('error', () => {
      // Handled by close event
    });
  });

  const heartbeat = setInterval(() => {
    for (const entry of peers.values()) {
      if (entry.ws.isAlive === false) {
        entry.ws.terminate();
        continue;
      }
      entry.ws.isAlive = false;
      entry.ws.ping();
    }
  }, 30000);
  heartbeat.unref();

  return {
    server,
    wss,
    peers,
    listen() {
      return new Promise((resolve) => {
        server.listen(port, host, () => {
          resolve(server.address());
        });
      });
    },
    close() {
      clearInterval(heartbeat);
      return new Promise((resolve) => {
        for (const entry of peers.values()) {
          entry.ws.close(1001, 'server_shutdown');
        }
        peers.clear();
        wss.close(() => {
          server.close(() => resolve());
        });
      });
    },
  };
}

if (require.main === module) {
  const relay = createRelayServer();
  relay.listen().then((addr) => {
    console.log(`LocalMesh relay server listening on ws://${addr.address}:${addr.port}`);
    console.log('Zero-storage mode: messages are never saved on the server.');
  });
}

module.exports = { createRelayServer };
