import net from 'node:net';
import { EventEmitter } from 'node:events';
import { CONFIG } from './config.js';

const MAX_BUFFER_CHARS = 1024 * 1024; // 1 MB hard cap against malformed non-delimited streams

/**
 * Auto-reconnecting NDJSON TCP client for LuminaAgent BridgeServer.
 */
export class BridgeClient extends EventEmitter {
  constructor() {
    super();
    this.socket = null;
    this.buffer = '';
    this.authed = false;
    this.reconnectTimer = null;
    this.cmdSeq = 1;
    this.pending = new Map();
    this.lifeEpoch = 1;
    this.stateSeq = 1;
  }

  _syncEpochs(msg) {
    if (!msg || typeof msg !== 'object') return;
    if (msg.lifeEpoch != null) {
      const ep = Number(msg.lifeEpoch);
      if (Number.isFinite(ep) && ep > this.lifeEpoch) this.lifeEpoch = ep;
    }
    if (msg.stateSeq != null) {
      const seq = Number(msg.stateSeq);
      if (Number.isFinite(seq) && seq > this.stateSeq) this.stateSeq = seq;
    }
    if (msg.state) this._syncEpochs(msg.state);
  }

  start() {
    this._connect();
  }

  _connect() {
    if (this.socket) return;
    const sock = net.createConnection({ host: CONFIG.bridgeHost, port: CONFIG.bridgePort });
    this.socket = sock;
    this.authed = false;
    this.buffer = '';

    sock.on('connect', () => {
      this._rawSend({ type: 'auth', token: CONFIG.bridgeToken });
    });

    sock.on('data', chunk => {
      this.buffer += chunk.toString('utf8');
      if (this.buffer.length > MAX_BUFFER_CHARS) {
        console.error('[Bridge] Buffer overflow (>1MB without newline); resetting socket');
        this.buffer = '';
        sock.destroy();
        return;
      }
      let nl;
      while ((nl = this.buffer.indexOf('\n')) >= 0) {
        const line = this.buffer.slice(0, nl).trim();
        this.buffer = this.buffer.slice(nl + 1);
        if (!line) continue;
        try {
          const msg = JSON.parse(line);
          this._syncEpochs(msg);
          if (msg.type === 'auth_ok') {
            this.authed = true;
            if (msg.lifeEpoch != null) this.lifeEpoch = Number(msg.lifeEpoch);
            if (msg.stateSeq != null) this.stateSeq = Number(msg.stateSeq);
            console.log(`[Bridge] Connected & authenticated to LuminaAgent (bot=${msg.botName}, online=${msg.online}, lifeEpoch=${this.lifeEpoch})`);
            this.emit('ready', msg);
          } else if ((msg.type === 'cmd_result' || msg.type === 'scan_result' || msg.type === 'state')
            && msg.id != null && this.pending.has(msg.id)) {
            const p = this.pending.get(msg.id);
            this.pending.delete(msg.id);
            clearTimeout(p.timer);
            p.resolve(msg);
          } else {
            this.emit('event', msg);
          }
        } catch (e) {
          console.error('[Bridge] Invalid JSON line:', e.message);
        }
      }
    });

    sock.on('error', err => {
      if (err.code !== 'ECONNREFUSED') {
        console.error('[Bridge] Socket error:', err.message);
      }
    });

    sock.on('close', () => {
      this.socket = null;
      this.authed = false;
      for (const [, p] of this.pending) {
        clearTimeout(p.timer);
        p.resolve({ ok: false, detail: 'bridge_disconnected' });
      }
      this.pending.clear();
      this.emit('disconnected');
      if (!this.reconnectTimer) {
        this.reconnectTimer = setTimeout(() => {
          this.reconnectTimer = null;
          this._connect();
        }, 3000);
      }
    });
  }

  _rawSend(obj) {
    if (!this.socket || this.socket.destroyed) return false;
    this.socket.write(JSON.stringify(obj) + '\n', 'utf8');
    return true;
  }

  sendCommand(type, payload = {}) {
    if (!this.authed) return false;
    const id = this.cmdSeq++;
    const enriched = payload.lifeEpoch != null ? payload : { lifeEpoch: this.lifeEpoch, ...payload };
    return this._rawSend({ id, type, ...enriched });
  }

  request(type, payload = {}, timeoutMs = 2500) {
    if (!this.authed) {
      return Promise.resolve({ ok: false, detail: 'bridge_not_connected' });
    }
    const id = this.cmdSeq++;
    const enriched = payload.lifeEpoch != null ? payload : { lifeEpoch: this.lifeEpoch, ...payload };
    return new Promise(resolve => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        resolve({ ok: false, detail: 'timeout' });
      }, timeoutMs);
      this.pending.set(id, { resolve, timer });
      this._rawSend({ id, type, ...enriched });
    });
  }
}
