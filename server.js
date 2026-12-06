import { WebSocketServer } from 'ws';

const wss = new WebSocketServer({ port: process.env.PORT || 8080 });
const rooms = new Map(); // roomCode -> Set<WebSocket>

wss.on('connection', (ws, req) => {
  const url = new URL(req.url, 'http://localhost');
  const room = (url.searchParams.get('room') || '').replace(/\D/g, '').slice(0, 4);
  if (room.length !== 4) {
    ws.close(1008, 'Invalid 4-digit room');
    return;
  }

  if (!rooms.has(room)) rooms.set(room, new Set());
  const peers = rooms.get(room);
  if (peers.size >= 2) {
    ws.close(1008, 'Room full (2 riders max)');
    return;
  }

  peers.add(ws);
  if (peers.size === 2) {
    const [first, second] = Array.from(peers);
    first.send(JSON.stringify({ type: 'peer_joined', initiator: true }));
    second.send(JSON.stringify({ type: 'peer_joined', initiator: false }));
  }

  ws.on('message', (data) => {
    for (const client of peers) {
      if (client !== ws && client.readyState === 1) {
        client.send(data.toString());
      }
    }
  });

  ws.on('close', () => {
    peers.delete(ws);
    if (peers.size === 0) rooms.delete(room);
  });
});