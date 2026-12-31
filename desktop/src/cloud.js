const crypto = require("crypto");
const fs = require("fs");
const path = require("path");

function readLocalProperties(file) {
  const out = {};
  if (!fs.existsSync(file)) return out;
  for (const line of fs.readFileSync(file, "utf8").split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#") || !trimmed.includes("=")) continue;
    const idx = trimmed.indexOf("=");
    out[trimmed.slice(0, idx).trim()] = trimmed.slice(idx + 1).trim();
  }
  return out;
}

function loadCloudConfig(appRoot) {
  const local = readLocalProperties(path.join(appRoot, "..", "local.properties"));
  const extra = readLocalProperties(path.join(appRoot, "config.local.properties"));
  return {
    cloudUrl: String(
      process.env.OLYMPUS_CLOUD_URL ||
        extra["portal.cloudUrl"] ||
        local["portal.cloudUrl"] ||
        "https://stream-me-service-api.getjohnathan.com"
    ).replace(/\/$/, ""),
    apiKey: String(process.env.OLYMPUS_API_KEY || extra["portal.apiKey"] || local["portal.apiKey"] || "").trim()
  };
}

function deviceIdFor(email) {
  return "desktop-" + crypto.createHash("sha1").update(String(email).toLowerCase()).digest("hex").slice(0, 16);
}

function normalizeHost(raw) {
  let host = String(raw || "").trim();
  if (!host) return "";
  if (!/^https?:\/\//i.test(host)) host = "http://" + host;
  return host.replace(/\/$/, "");
}

async function request(config, pathname, { method = "GET", token, deviceId, body, etag } = {}) {
  const headers = {
    Accept: "application/json",
    "Accept-Encoding": "identity",
    "X-Olympus-Api-Key": config.apiKey
  };
  if (token) headers["X-Device-Token"] = token;
  if (deviceId) headers["X-Device-Id"] = deviceId;
  if (etag) headers["If-None-Match"] = etag;
  if (body) headers["Content-Type"] = "application/json";
  const response = await fetch(config.cloudUrl + pathname, {
    method,
    headers,
    body: body ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(45000)
  });
  if (response.status === 304) return { notModified: true, etag: response.headers.get("etag") };
  const text = await response.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch (_) {
    json = { error: text.slice(0, 180) };
  }
  if (!response.ok) {
    const error = new Error((json && json.error) || "Cloud request failed");
    error.status = response.status;
    throw error;
  }
  return { json, etag: response.headers.get("etag") };
}

async function register(config, email, deviceId) {
  const result = await request(config, "/api/register", {
    method: "POST",
    deviceId,
    body: { email, deviceId, platform: process.platform === "darwin" ? "macos" : "windows", deviceName: "Computer" }
  });
  return result.json.deviceToken;
}

async function setup(config, session) {
  await request(config, "/api/setup", {
    method: "POST",
    token: session.token,
    deviceId: session.deviceId,
    body: {
      email: session.email,
      deviceId: session.deviceId,
      zip: session.zip,
      mode: "xtream",
      host: session.host,
      username: session.username,
      password: session.password,
      includeVod: true,
      includeInternational: false
    }
  });
}

let desktopRoutesMissing = false;

async function desktopGet(config, session, route) {
  if (!desktopRoutesMissing) {
    try {
      return await request(config, "/api/desktop" + route, {
        token: session.token,
        deviceId: session.deviceId
      });
    } catch (err) {
      if (err.status !== 404) throw err;
      desktopRoutesMissing = true;
    }
  }
  return request(config, "/api/mobile" + route, {
    token: session.token,
    deviceId: session.deviceId
  });
}

function playUrl(session, channel, playPath) {
  if (playPath) return session.host + playPath;
  if (channel && channel.uuid) {
    return session.host + "/proxy/ts/stream/" + channel.uuid + "?behind_seconds=12";
  }
  return channel && channel.streamUrl ? channel.streamUrl : "";
}

module.exports = {
  loadCloudConfig,
  deviceIdFor,
  normalizeHost,
  register,
  setup,
  desktopGet,
  playUrl
};
