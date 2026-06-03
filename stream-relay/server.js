const express = require('express');
const http = require('http');
const WebSocket = require('ws');
const path = require('path');

const PORT = process.env.PORT || 3000;
const MAX_FRAMES_PER_SESSION = 10000;

const app = express();
const server = http.createServer(app);
const wss = new WebSocket.Server({ server });

// Session storage: { sessionId: { latestFrame: Buffer, frameCount: number, clients: Set<ws>, streamWs: ws|null } }
const sessions = new Map();

app.use(express.static(path.join(__dirname, 'public')));

// Viewer landing
app.get('/', (req, res) => {
    res.sendFile(path.join(__dirname, 'public', 'index.html'));
});

// MJPEG stream for legacy compatibility
app.get('/mjpeg/:sessionId', (req, res) => {
    const session = sessions.get(req.params.sessionId);
    if (!session || !session.streamWs) {
        return res.status(404).send('Session not found');
    }

    res.writeHead(200, {
        'Content-Type': 'multipart/x-mixed-replace; boundary=frame',
        'Cache-Control': 'no-cache, no-store, must-revalidate',
        'Pragma': 'no-cache',
        'Expires': '0',
        'Access-Control-Allow-Origin': '*'
    });

    const frameHandler = (frame) => {
        try {
            res.write(`--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.length}\r\n\r\n`);
            res.write(frame);
            res.write('\r\n');
        } catch (e) {
            session.clients?.delete(frameHandler);
            cleanupSession(req.params.sessionId, frameHandler);
        }
    };

    session.clients = session.clients || new Set();
    session.clients.add(frameHandler);

    req.on('close', () => {
        session.clients?.delete(frameHandler);
        cleanupSession(req.params.sessionId, frameHandler);
    });
});

// Latest frame API endpoint
app.get('/frame/:sessionId', (req, res) => {
    const session = sessions.get(req.params.sessionId);
    if (!session || !session.latestFrame) {
        return res.status(404).send('No frame available');
    }
    res.writeHead(200, {
        'Content-Type': 'image/jpeg',
        'Content-Length': session.latestFrame.length,
        'Cache-Control': 'no-cache, no-store, must-revalidate',
        'Access-Control-Allow-Origin': '*'
    });
    res.end(session.latestFrame);
});

// WebSocket for device streaming
wss.on('connection', (ws, req) => {
    const url = new URL(req.url, `http://${req.headers.host}`);
    const pathParts = url.pathname.split('/').filter(Boolean);

    if (pathParts[0] === 'stream' && pathParts[1]) {
        // Device stream connection
        const sessionId = pathParts[1];
        console.log(`[STREAM] Device connected: ${sessionId} from ${req.socket.remoteAddress}`);

        let session = sessions.get(sessionId);
        if (!session) {
            session = { latestFrame: null, frameCount: 0, clients: new Set(), streamWs: null };
            sessions.set(sessionId, session);
        }
        session.streamWs = ws;

        ws.on('message', (data) => {
            try {
                const msg = data.toString();
                if (msg === 'ping') {
                    ws.send('pong');
                    return;
                }

                // Format: FRAME:<size>:<base64>
                if (msg.startsWith('FRAME:')) {
                    const parts = msg.split(':');
                    if (parts.length >= 3) {
                        const size = parseInt(parts[1]);
                        const b64 = parts.slice(2).join(':');
                        const frame = Buffer.from(b64, 'base64');

                        if (frame.length === size) {
                            session.frameCount = (session.frameCount || 0) + 1;
                            session.latestFrame = frame;

                            // Broadcast to viewer WebSockets
                            if (session.clients) {
                                for (const client of session.clients) {
                                    try {
                                        if (client.readyState === WebSocket.OPEN) {
                                            client.send(frame);
                                        }
                                    } catch (e) { /* ignore dead clients */ }
                                }
                            }

                            // Cleanup if too many frames
                            if (session.frameCount > MAX_FRAMES_PER_SESSION) {
                                console.log(`[STREAM] Session ${sessionId} reached max frames, cleaning`);
                                cleanupSession(sessionId);
                            }
                        }
                    }
                }
            } catch (e) {
                console.error(`[STREAM] Message error: ${e.message}`);
            }
        });

        ws.on('close', () => {
            console.log(`[STREAM] Device disconnected: ${sessionId}`);
            cleanupSession(sessionId);
        });

        ws.on('error', (err) => {
            console.error(`[STREAM] Error: ${err.message}`);
            cleanupSession(sessionId);
        });

    } else if (pathParts[0] === 'watch' && pathParts[1]) {
        // Viewer WebSocket connection
        const sessionId = pathParts[1];
        console.log(`[VIEW] Viewer connected: ${sessionId}`);

        const session = sessions.get(sessionId);
        if (!session || !session.streamWs) {
            ws.send(JSON.stringify({ type: 'error', message: 'Session not found or device not connected' }));
            ws.close();
            return;
        }

        session.clients = session.clients || new Set();
        session.clients.add(ws);

        // Send latest frame immediately
        if (session.latestFrame) {
            ws.send(session.latestFrame);
        }

        ws.on('close', () => {
            console.log(`[VIEW] Viewer disconnected: ${sessionId}`);
            session.clients?.delete(ws);
        });

        ws.on('error', (err) => {
            console.error(`[VIEW] Error: ${err.message}`);
            session.clients?.delete(ws);
        });
    } else {
        ws.close(1000, 'Invalid path');
    }
});

function cleanupSession(sessionId, specificClient = null) {
    const session = sessions.get(sessionId);
    if (!session) return;

    if (specificClient) {
        session.clients?.delete(specificClient);
        return;
    }

    // Full cleanup - device disconnected or max frames reached
    try {
        if (session.streamWs && session.streamWs.readyState === WebSocket.OPEN) {
            session.streamWs.close(1000, 'Server cleanup');
        }
    } catch (e) { /* ignore */ }

    if (session.clients) {
        for (const client of session.clients) {
            try {
                if (client.readyState === WebSocket.OPEN) {
                    client.close(1000, 'Session ended');
                }
            } catch (e) { /* ignore */ }
        }
    }

    sessions.delete(sessionId);
    console.log(`[CLEANUP] Session ${sessionId} cleaned (${sessions.size} active sessions)`);
}

// Periodic cleanup of stale sessions
setInterval(() => {
    const now = Date.now();
    for (const [id, session] of sessions) {
        if (session.streamWs && session.streamWs.readyState !== WebSocket.OPEN) {
            if (!session.lastFrameTime || now - session.lastFrameTime > 60000) {
                console.log(`[CLEANUP] Stale session: ${id}`);
                cleanupSession(id);
            }
        }
    }
}, 30000);

server.listen(PORT, '0.0.0.0', () => {
    console.log(`Phantom Stream Relay running on port ${PORT}`);
});
