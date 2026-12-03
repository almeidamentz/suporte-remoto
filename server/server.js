// Suporte Remoto - servidor
// Liga o celular do colaborador (que envia a tela) ao painel do técnico (que assiste).
// Tudo passa pelo servidor, então funciona em qualquer rede (4G, Wi-Fi, firewall).

const http = require("http");
const fs = require("fs");
const path = require("path");
const crypto = require("crypto");
const os = require("os");
const { WebSocketServer } = require("ws");

// ---------- Configuração (variáveis de ambiente) ----------
const PORT = parseInt(process.env.PORT || "3000", 10);
const ADMIN_PASSWORD = process.env.ADMIN_PASSWORD || "";
const SECRET = process.env.SESSION_SECRET || crypto.randomBytes(32).toString("hex");
const COMPANY_NAME = process.env.COMPANY_NAME || "Suporte Remoto";
const APP_PACKAGE = process.env.APP_PACKAGE || "com.suporte.remoto";
const APP_SCHEME = process.env.APP_SCHEME || "suporteremoto";
const APK_URL = process.env.APK_URL || ""; // ex.: https://github.com/usuario/repo/releases/latest/download/suporte-remoto.apk
const SESSION_IDLE_MIN = parseInt(process.env.SESSION_IDLE_MIN || "30", 10);
const TOKEN_HOURS = 12;
// Tamanho máximo de cada arquivo (MB). Ajuste no Render > Environment > MAX_FILE_MB
const MAX_FILE_MB = parseInt(process.env.MAX_FILE_MB || "200", 10);
const MAX_FILE_BYTES = MAX_FILE_MB * 1024 * 1024;
// Espaço total em disco para arquivos em trânsito (MB)
const MAX_TOTAL_FILE_BYTES = parseInt(process.env.MAX_TOTAL_FILE_MB || "1500", 10) * 1024 * 1024;
const FILES_DIR = path.join(os.tmpdir(), "suporte-arquivos");
fs.rmSync(FILES_DIR, { recursive: true, force: true });
fs.mkdirSync(FILES_DIR, { recursive: true });
const FILE_TTL_MIN = 30;

if (!ADMIN_PASSWORD) {
  console.warn("ATENÇÃO: defina a variável ADMIN_PASSWORD. Sem ela ninguém consegue entrar no painel.");
}

const PUBLIC_DIR = path.join(__dirname, "public");

// ---------- Utilidades ----------
function safeEqual(a, b) {
  const ba = Buffer.from(String(a));
  const bb = Buffer.from(String(b));
  if (ba.length !== bb.length) return false;
  return crypto.timingSafeEqual(ba, bb);
}

function makeToken() {
  const issued = Date.now().toString();
  const sig = crypto.createHmac("sha256", SECRET).update("admin:" + issued).digest("hex");
  return issued + "." + sig;
}

function checkToken(token) {
  if (!token || typeof token !== "string") return false;
  const [issued, sig] = token.split(".");
  if (!issued || !sig) return false;
  const expected = crypto.createHmac("sha256", SECRET).update("admin:" + issued).digest("hex");
  if (!safeEqual(sig, expected)) return false;
  return Date.now() - parseInt(issued, 10) < TOKEN_HOURS * 3600 * 1000;
}

function bearer(req) {
  const h = req.headers["authorization"] || "";
  return h.startsWith("Bearer ") ? h.slice(7) : "";
}

function baseUrl(req) {
  const proto = (req.headers["x-forwarded-proto"] || "").split(",")[0].trim() ||
    (req.socket.encrypted ? "https" : "http");
  const host = req.headers["x-forwarded-host"] || req.headers.host;
  return proto + "://" + host;
}

function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
}

function sendJson(res, status, obj) {
  res.writeHead(status, { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store" });
  res.end(JSON.stringify(obj));
}

function readBody(req, limit = 10_000) {
  return new Promise((resolve, reject) => {
    let data = "";
    req.on("data", (chunk) => {
      data += chunk;
      if (data.length > limit) { reject(new Error("too large")); req.destroy(); }
    });
    req.on("end", () => resolve(data));
    req.on("error", reject);
  });
}

// Tentativas de login: bloqueio simples por IP contra força bruta
const loginAttempts = new Map(); // ip -> {count, until}
function loginBlocked(ip) {
  const a = loginAttempts.get(ip);
  return a && a.until > Date.now();
}
function loginFailed(ip) {
  const a = loginAttempts.get(ip) || { count: 0, until: 0 };
  a.count++;
  if (a.count >= 5) { a.until = Date.now() + 5 * 60 * 1000; a.count = 0; }
  loginAttempts.set(ip, a);
}

// ---------- Sessões ----------
// code -> { code, label, createdAt, lastActivity, device: ws|null, viewers: Set<ws>, info: {} }
const sessions = new Map();

function newCode() {
  let code;
  do { code = String(crypto.randomInt(0, 1_000_000)).padStart(6, "0"); } while (sessions.has(code));
  return code;
}

function sessionSummary(s) {
  return {
    code: s.code,
    label: s.label,
    createdAt: s.createdAt,
    deviceConnected: !!s.device,
    info: s.info || null,
  };
}

function broadcastViewers(s, obj) {
  const msg = JSON.stringify(obj);
  for (const v of s.viewers) if (v.readyState === 1) v.send(msg);
}

// ---------- Arquivos (gravados em disco temporário, por 30 minutos) ----------
// id -> { id, code, name, mime, size, file, token, from: "tecnico"|"celular", expires }
const files = new Map();
let reservedBytes = 0; // uploads em andamento

function filesTotal() {
  let t = reservedBytes;
  for (const f of files.values()) t += f.size;
  return t;
}

function cleanFileName(name) {
  let n = String(name || "arquivo").replace(/[\\/:*?"<>|\x00-\x1f]/g, "_").trim();
  if (!n || n === "." || n === "..") n = "arquivo";
  return n.slice(0, 120);
}

function decodeHeaderName(v) {
  try { return decodeURIComponent(v || ""); } catch { return v || ""; }
}

/** Grava o corpo da requisição em disco, sem carregar tudo na memória. */
function saveUpload(req, limit) {
  return new Promise((resolve, reject) => {
    const declared = parseInt(req.headers["content-length"] || "0", 10);
    if (declared > limit) { const e = new Error("too large"); e.status = 413; return reject(e); }
    if (filesTotal() + Math.max(declared, 0) > MAX_TOTAL_FILE_BYTES) {
      const e = new Error("full"); e.status = 507; return reject(e);
    }
    const id = crypto.randomBytes(8).toString("hex");
    const file = path.join(FILES_DIR, id);
    const out = fs.createWriteStream(file);
    const reserve = Math.max(declared, 0);
    reservedBytes += reserve;
    let size = 0;
    let failed = false;
    const fail = (e) => {
      if (failed) return;
      failed = true;
      reservedBytes -= reserve;
      out.destroy();
      fs.rm(file, { force: true }, () => {});
      reject(e);
    };
    req.on("data", (c) => {
      size += c.length;
      if (size > limit) {
        const e = new Error("too large"); e.status = 413;
        req.unpipe(out);
        fail(e);
        req.resume();
      }
    });
    req.on("aborted", () => fail(new Error("aborted")));
    req.on("error", fail);
    out.on("error", fail);
    out.on("finish", () => {
      if (failed) return;
      reservedBytes -= reserve;
      resolve({ id, file, size });
    });
    req.pipe(out);
  });
}

function storeFile(code, name, mime, up, from) {
  mime = String(mime || "").split(";")[0].trim().toLowerCase();
  const f = {
    id: up.id, code, from,
    token: crypto.randomBytes(18).toString("hex"),
    name: cleanFileName(name),
    mime: (mime && /^[\w.+-]+\/[\w.+-]+$/.test(mime)) ? mime : "application/octet-stream",
    size: up.size, file: up.file,
    expires: Date.now() + FILE_TTL_MIN * 60 * 1000,
  };
  files.set(f.id, f);
  return f;
}

function removeFile(f) {
  files.delete(f.id);
  fs.rm(f.file, { force: true }, () => {});
}

function fileInfo(f, base) {
  return { id: f.id, name: f.name, size: f.size, mime: f.mime, url: (base || "") + "/f/" + f.id + "/" + f.token };
}

function deleteSessionFiles(code) {
  for (const f of [...files.values()]) if (f.code === code) removeFile(f);
}

setInterval(() => {
  const now = Date.now();
  for (const f of [...files.values()]) if (f.expires < now) removeFile(f);
}, 60 * 1000);

function endSession(s, reason) {
  broadcastViewers(s, { type: "ended", reason });
  if (s.device && s.device.readyState === 1) {
    s.device.send(JSON.stringify({ type: "stop", reason }));
    s.device.close(1000, "ended");
  }
  for (const v of s.viewers) v.close(1000, "ended");
  sessions.delete(s.code);
  deleteSessionFiles(s.code);
}

setInterval(() => {
  const now = Date.now();
  for (const s of sessions.values()) {
    const busy = s.device || s.viewers.size > 0;
    if (!busy && now - s.lastActivity > SESSION_IDLE_MIN * 60 * 1000) endSession(s, "expirada");
  }
}, 60 * 1000);

// ---------- Páginas ----------
function renderTemplate(file, vars) {
  let html = fs.readFileSync(path.join(PUBLIC_DIR, file), "utf8");
  for (const [k, v] of Object.entries(vars)) html = html.split("{{" + k + "}}").join(v);
  return html;
}

function sendHtml(res, html, status = 200) {
  res.writeHead(status, {
    "Content-Type": "text/html; charset=utf-8",
    "Cache-Control": "no-store",
    "X-Frame-Options": "DENY",
    "Referrer-Policy": "no-referrer",
  });
  res.end(html);
}

// ---------- HTTP ----------
const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, "http://localhost");
  const p = url.pathname;
  const ip = (req.headers["x-forwarded-for"] || req.socket.remoteAddress || "").split(",")[0].trim();

  try {
    if (p === "/health") return sendJson(res, 200, { ok: true });

    // Painel do técnico
    if (p === "/" && req.method === "GET") {
      return sendHtml(res, renderTemplate("painel.html", { COMPANY_NAME: escapeHtml(COMPANY_NAME), MAX_FILE_MB: String(MAX_FILE_MB) }));
    }

    // Link que o colaborador recebe
    const joinMatch = p.match(/^\/j\/(\d{6})$/);
    if (joinMatch && req.method === "GET") {
      const code = joinMatch[1];
      const s = sessions.get(code);
      const base = baseUrl(req);
      const wsUrl = base.replace(/^http/, "ws") + "/ws";
      const fallback = base + "/j/" + code + "?semapp=1";
      const intentUrl =
        "intent://join?server=" + encodeURIComponent(wsUrl) + "&code=" + code +
        "#Intent;scheme=" + APP_SCHEME + ";package=" + APP_PACKAGE +
        ";S.browser_fallback_url=" + encodeURIComponent(fallback) + ";end";
      return sendHtml(res, renderTemplate("entrar.html", {
        COMPANY_NAME: escapeHtml(COMPANY_NAME),
        CODE: code,
        VALID: s ? "1" : "0",
        INTENT_URL: escapeHtml(intentUrl),
        APK_LINK: "/app.apk",
      }));
    }

    // Download do aplicativo
    if (p === "/app.apk") {
      if (APK_URL) { res.writeHead(302, { Location: APK_URL }); return res.end(); }
      const apk = path.join(PUBLIC_DIR, "app.apk");
      if (fs.existsSync(apk)) {
        res.writeHead(200, {
          "Content-Type": "application/vnd.android.package-archive",
          "Content-Disposition": 'attachment; filename="suporte-remoto.apk"',
        });
        return fs.createReadStream(apk).pipe(res);
      }
      return sendHtml(res, "<h2>O aplicativo ainda não foi publicado. Avise o suporte.</h2>", 404);
    }

    // Download de arquivo (link com token secreto)
    const fMatch = p.match(/^\/f\/([0-9a-f]{16})\/([0-9a-f]{36})$/);
    if (fMatch && req.method === "GET") {
      const f = files.get(fMatch[1]);
      if (!f || !safeEqual(f.token, fMatch[2]) || f.expires < Date.now()) {
        return sendHtml(res, "<h2>Arquivo expirado ou inexistente.</h2>", 404);
      }
      const ascii = f.name.replace(/[^\x20-\x7e]/g, "_").replace(/"/g, "'");
      res.writeHead(200, {
        "Content-Type": f.mime,
        "Content-Length": f.size,
        "Content-Disposition": `attachment; filename="${ascii}"; filename*=UTF-8''${encodeURIComponent(f.name)}`,
        "Cache-Control": "no-store",
        "X-Content-Type-Options": "nosniff",
      });
      return fs.createReadStream(f.file).on("error", () => res.destroy()).pipe(res);
    }

    // Celular envia arquivo ao suporte: POST /api/device/upload/123456
    const devUp = p.match(/^\/api\/device\/upload\/(\d{6})$/);
    if (devUp && req.method === "POST") {
      const s = sessions.get(devUp[1]);
      if (!s || !s.device) return sendJson(res, 403, { error: "Atendimento não está ativo." });
      const up = await saveUpload(req, MAX_FILE_BYTES);
      if (!up.size) { fs.rm(up.file, { force: true }, () => {}); return sendJson(res, 400, { error: "Arquivo vazio." }); }
      if (!sessions.has(s.code)) { fs.rm(up.file, { force: true }, () => {}); return sendJson(res, 410, { error: "Atendimento encerrado." }); }
      const f = storeFile(s.code, decodeHeaderName(req.headers["x-file-name"]), req.headers["content-type"], up, "celular");
      s.lastActivity = Date.now();
      broadcastViewers(s, { type: "file_from_device", file: fileInfo(f) });
      return sendJson(res, 200, { ok: true });
    }

    // ----- API -----
    if (p === "/api/login" && req.method === "POST") {
      if (loginBlocked(ip)) return sendJson(res, 429, { error: "Muitas tentativas. Aguarde 5 minutos." });
      const body = JSON.parse((await readBody(req)) || "{}");
      if (ADMIN_PASSWORD && safeEqual(body.password || "", ADMIN_PASSWORD)) {
        loginAttempts.delete(ip);
        return sendJson(res, 200, { token: makeToken() });
      }
      loginFailed(ip);
      return sendJson(res, 401, { error: "Senha incorreta." });
    }

    if (p.startsWith("/api/")) {
      if (!checkToken(bearer(req))) return sendJson(res, 401, { error: "Não autorizado." });

      if (p === "/api/sessions" && req.method === "GET") {
        return sendJson(res, 200, { sessions: [...sessions.values()].map(sessionSummary) });
      }
      if (p === "/api/sessions" && req.method === "POST") {
        const body = JSON.parse((await readBody(req)) || "{}");
        const label = String(body.label || "").slice(0, 60);
        const code = newCode();
        const s = { code, label, createdAt: Date.now(), lastActivity: Date.now(), device: null, viewers: new Set(), info: null };
        sessions.set(code, s);
        return sendJson(res, 200, { ...sessionSummary(s), link: baseUrl(req) + "/j/" + code });
      }
      // Técnico envia arquivo ao celular: POST /api/sessions/123456/files
      const upMatch = p.match(/^\/api\/sessions\/(\d{6})\/files$/);
      if (upMatch && req.method === "POST") {
        const s = sessions.get(upMatch[1]);
        if (!s) return sendJson(res, 404, { error: "Atendimento não encontrado." });
        if (!s.device || s.device.readyState !== 1) return sendJson(res, 409, { error: "O celular não está conectado." });
        const up = await saveUpload(req, MAX_FILE_BYTES);
        if (!up.size) { fs.rm(up.file, { force: true }, () => {}); return sendJson(res, 400, { error: "Arquivo vazio." }); }
        if (!sessions.has(s.code) || !s.device || s.device.readyState !== 1) {
          fs.rm(up.file, { force: true }, () => {});
          return sendJson(res, 409, { error: "O celular desconectou durante o envio." });
        }
        const f = storeFile(s.code, decodeHeaderName(req.headers["x-file-name"]), req.headers["content-type"], up, "tecnico");
        s.lastActivity = Date.now();
        s.device.send(JSON.stringify({ type: "file", file: fileInfo(f, baseUrl(req)) }));
        return sendJson(res, 200, { ok: true, file: fileInfo(f) });
      }

      const del = p.match(/^\/api\/sessions\/(\d{6})$/);
      if (del && req.method === "DELETE") {
        const s = sessions.get(del[1]);
        if (s) endSession(s, "encerrada pelo técnico");
        return sendJson(res, 200, { ok: true });
      }
      return sendJson(res, 404, { error: "Não encontrado." });
    }

    res.writeHead(404, { "Content-Type": "text/plain; charset=utf-8" });
    res.end("Não encontrado");
  } catch (err) {
    if (err && err.status === 413) return sendJson(res, 413, { error: `Arquivo maior que ${MAX_FILE_MB} MB.` });
    if (err && err.status === 507) return sendJson(res, 507, { error: "Servidor sem espaço no momento. Tente em alguns minutos." });
    if (err && err.message === "aborted") return;
    console.error(err);
    if (!res.headersSent) sendJson(res, 400, { error: "Requisição inválida." });
  }
});

// ---------- WebSocket ----------
// Celular:  /ws?role=device&code=123456
// Técnico:  /ws?role=viewer&code=123456&token=...
const wss = new WebSocketServer({ server, path: "/ws", maxPayload: 4 * 1024 * 1024 });
const MAX_VIEWER_BUFFER = 1.5 * 1024 * 1024; // se o técnico estiver lento, descarta quadros

wss.on("connection", (ws, req) => {
  const url = new URL(req.url, "http://localhost");
  const role = url.searchParams.get("role");
  const code = url.searchParams.get("code") || "";
  const s = sessions.get(code);

  ws.isAlive = true;
  ws.on("pong", () => { ws.isAlive = true; });

  if (!s) {
    ws.send(JSON.stringify({ type: "error", message: "Código inválido ou expirado. Peça um novo link ao suporte." }));
    return ws.close(4004, "invalid code");
  }

  if (role === "viewer") {
    if (!checkToken(url.searchParams.get("token"))) return ws.close(4001, "unauthorized");
    s.viewers.add(ws);
    s.lastActivity = Date.now();
    ws.send(JSON.stringify({ type: "status", deviceConnected: !!s.device, info: s.info }));
    if (s.device && s.device.readyState === 1) s.device.send(JSON.stringify({ type: "viewer", connected: true }));

    ws.on("message", (data, isBinary) => {
      if (isBinary) return;
      let msg; try { msg = JSON.parse(data.toString()); } catch { return; }
      s.lastActivity = Date.now();
      // Mensagens do técnico para o celular
      if (msg.type === "stop") return endSession(s, "encerrada pelo técnico");
      if (msg.type === "request_file" && s.device && s.device.readyState === 1) {
        s.device.send(JSON.stringify({ type: "request_file" }));
      }
      if (msg.type === "message" && s.device && s.device.readyState === 1) {
        s.device.send(JSON.stringify({ type: "message", text: String(msg.text || "").slice(0, 300) }));
      }
    });
    ws.on("close", () => {
      s.viewers.delete(ws);
      s.lastActivity = Date.now();
      if (s.viewers.size === 0 && s.device && s.device.readyState === 1) {
        s.device.send(JSON.stringify({ type: "viewer", connected: false }));
      }
    });
    return;
  }

  if (role === "device") {
    if (s.device && s.device.readyState === 1) s.device.close(4009, "replaced");
    s.device = ws;
    s.lastActivity = Date.now();
    ws.send(JSON.stringify({ type: "welcome", company: COMPANY_NAME, viewerConnected: s.viewers.size > 0 }));
    broadcastViewers(s, { type: "status", deviceConnected: true, info: s.info });

    ws.on("message", (data, isBinary) => {
      s.lastActivity = Date.now();
      if (isBinary) {
        // Quadro da tela (JPEG): repassa para quem estiver assistindo
        for (const v of s.viewers) {
          if (v.readyState === 1 && v.bufferedAmount < MAX_VIEWER_BUFFER) v.send(data, { binary: true });
        }
        return;
      }
      let msg; try { msg = JSON.parse(data.toString()); } catch { return; }
      if (msg.type === "info") {
        s.info = {
          model: String(msg.model || "").slice(0, 80),
          android: String(msg.android || "").slice(0, 20),
          battery: Number.isFinite(msg.battery) ? msg.battery : null,
          width: msg.width | 0,
          height: msg.height | 0,
        };
        broadcastViewers(s, { type: "info", info: s.info });
      } else if (msg.type === "file_saved") {
        const name = String(msg.name || "").slice(0, 120);
        // Celular já baixou: apaga o arquivo do servidor na hora
        if (msg.ok) {
          const f = [...files.values()].reverse().find((x) => x.code === s.code && x.from === "tecnico" && x.name === cleanFileName(name));
          if (f) removeFile(f);
        }
        broadcastViewers(s, { type: "file_saved", name, ok: !!msg.ok });
      } else if (msg.type === "bye") {
        broadcastViewers(s, { type: "status", deviceConnected: false, info: s.info, reason: "O colaborador parou o compartilhamento." });
      }
    });
    ws.on("close", () => {
      if (s.device === ws) {
        s.device = null;
        s.lastActivity = Date.now();
        broadcastViewers(s, { type: "status", deviceConnected: false, info: s.info });
      }
    });
    return;
  }

  ws.close(4000, "invalid role");
});

// Mantém conexões vivas e derruba as que caíram
setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) { ws.terminate(); continue; }
    ws.isAlive = false;
    try { ws.ping(); } catch {}
  }
}, 25 * 1000);

// Uploads grandes em conexões lentas: não derrubar após 5 minutos
server.requestTimeout = 0;
server.headersTimeout = 60 * 1000;

server.listen(PORT, () => console.log(`Suporte Remoto rodando na porta ${PORT}`));
