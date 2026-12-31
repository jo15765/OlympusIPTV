const { app, BrowserWindow, ipcMain, protocol, net } = require("electron");
const { spawn } = require("child_process");
const fs = require("fs");
const path = require("path");
const { Readable } = require("stream");
const { createStore } = require("./src/store");
const cloud = require("./src/cloud");

protocol.registerSchemesAsPrivileged([
  {
    scheme: "olympus-stream",
    privileges: { standard: true, secure: true, supportFetchAPI: true, stream: true, corsEnabled: true }
  }
]);

let mainWindow = null;
let store = null;
let config = null;
let session = null;
let catalog = { live: null, vod: null, series: null, guide: {} };
let playbackHold = false;
let liveUrl = "";
let liveFetch = null;
let liveAbort = null;
let livePlayId = 0;
let liveMode = "mpegts";
let liveProcess = null;
let episodeCatalog = {};
let playRequestId = 0;

function send(channel, payload) {
  if (mainWindow && !mainWindow.isDestroyed()) mainWindow.webContents.send(channel, payload);
}

function createWindow() {
  mainWindow = new BrowserWindow({
    width: 1440,
    height: 900,
    minWidth: 1100,
    minHeight: 720,
    fullscreenable: true,
    backgroundColor: "#0b0b0d",
    title: "Olympus IPTV",
    icon: path.join(__dirname, "assets", "olympus_logo.png"),
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: false
    }
  });
  mainWindow.loadFile(path.join(__dirname, "renderer", "index.html"));
}

async function ensureSessionToken() {
  if (!session) throw new Error("Sign in first");
  if (session.token) return session;
  session.token = await cloud.register(config, session.email, session.deviceId);
  store.saveSession(session);
  return session;
}

function channelCount(bucket) {
  return bucket && Array.isArray(bucket.channels) ? bucket.channels.length : 0;
}

function abortLiveStream() {
  if (liveAbort) {
    try {
      liveAbort.abort();
    } catch (_) {}
  }
  if (liveProcess) {
    try {
      liveProcess.kill("SIGKILL");
    } catch (_) {}
  }
  liveAbort = null;
  liveFetch = null;
  liveProcess = null;
}

function containerOf(channel) {
  if (channel && channel.container) return String(channel.container).toLowerCase();
  const raw = String((channel && channel.streamUrl) || "");
  try {
    const base = new URL(raw).pathname.split("/").pop() || "";
    const dot = base.lastIndexOf(".");
    return dot >= 0 ? base.slice(dot + 1).toLowerCase() : "";
  } catch (_) {
    return "";
  }
}

function findFfmpeg() {
  const candidates = process.platform === "win32"
    ? ["ffmpeg.exe", "C:\\ffmpeg\\bin\\ffmpeg.exe", "C:\\Program Files\\ffmpeg\\bin\\ffmpeg.exe"]
    : ["/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg", "/usr/bin/ffmpeg", "ffmpeg"];
  return candidates.find((file) => file === "ffmpeg" || file === "ffmpeg.exe" || fs.existsSync(file)) || "";
}

function startLiveFetch() {
  abortLiveStream();
  liveAbort = new AbortController();
  liveMode = "mpegts";
  liveFetch = net.fetch(liveUrl, {
    bypassCustomProtocolHandlers: true,
    signal: liveAbort.signal
  });
}

function startNativeFetch() {
  abortLiveStream();
  liveAbort = new AbortController();
  liveMode = "native";
  liveFetch = net.fetch(liveUrl, {
    bypassCustomProtocolHandlers: true,
    signal: liveAbort.signal
  });
}

function startRemux(transcodeVideo) {
  abortLiveStream();
  const ffmpeg = findFfmpeg();
  if (!ffmpeg) throw new Error("This movie needs FFmpeg to play in the app.");
  liveAbort = new AbortController();
  liveMode = "mpegts";
  const args = ["-hide_banner", "-loglevel", "error", "-i", liveUrl];
  if (transcodeVideo) {
    args.push("-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-pix_fmt", "yuv420p");
  } else {
    args.push("-c:v", "copy");
  }
  args.push("-c:a", "aac", "-ac", "2", "-b:a", "160k", "-f", "mpegts", "pipe:1");
  liveProcess = spawn(ffmpeg, args, { stdio: ["ignore", "pipe", "pipe"] });
  liveAbort.signal.addEventListener("abort", () => {
    if (liveProcess) {
      try {
        liveProcess.kill("SIGKILL");
      } catch (_) {}
    }
  }, { once: true });
}

async function waitForStream(timeoutMs) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (liveFetch || liveProcess) return true;
    await new Promise((resolve) => setTimeout(resolve, 10));
  }
  return Boolean(liveFetch || liveProcess);
}

function publicChannel(channel) {
  if (!channel) return null;
  return {
    id: channel.id,
    name: channel.name,
    groupTitle: channel.groupTitle || "",
    logoUrl: channel.logoUrl || "",
    kind: channel.kind || "",
    uuid: channel.uuid || "",
    epgChannelId: channel.epgChannelId || "",
    seriesId: channel.seriesId || "",
    container: containerOf(channel)
  };
}

function publicCatalog(bucket) {
  const channels = ((bucket && bucket.channels) || []).map(publicChannel);
  return {
    categories: (bucket && bucket.categories) || [],
    channels,
    stamp: (bucket && bucket.stamp) || 0,
    uuidCount: (bucket && bucket.uuidCount) || 0
  };
}

function findChannel(channelId) {
  const id = String(channelId || "");
  if (episodeCatalog[id]) return episodeCatalog[id];
  for (const kind of ["live", "vod", "series"]) {
    const hit = ((catalog[kind] && catalog[kind].channels) || []).find((row) => String(row.id) === id);
    if (hit) return hit;
  }
  return null;
}

function episodeRows(payload, seriesId) {
  const episodes = [];
  const groups = payload && payload.episodes;
  const pushEpisode = (row, season) => {
    if (!row || row.id == null) return;
    const ext = String(row.container_extension || "mp4").replace(/^\./, "") || "mp4";
    const number = row.episode_num || row.num || "";
    const episode = {
      id: "ep-" + String(row.id),
      name: row.title || ("Episode " + (number || row.id)),
      groupTitle: "Season " + season + (number ? " · Episode " + number : ""),
      logoUrl: "",
      kind: "vod",
      seriesId: String(seriesId || ""),
      container: ext,
      streamUrl: session.host + "/series/" + encodeURIComponent(session.username) + "/" + encodeURIComponent(session.password) + "/" + encodeURIComponent(String(row.id)) + "." + ext
    };
    episodeCatalog[episode.id] = episode;
    episodes.push(publicChannel(episode));
  };
  if (Array.isArray(groups)) {
    groups.forEach((row) => pushEpisode(row, row.season || 1));
  } else if (groups && typeof groups === "object") {
    Object.keys(groups).sort((a, b) => Number(a) - Number(b)).forEach((season) => {
      const rows = Array.isArray(groups[season]) ? groups[season] : [];
      rows.forEach((row) => pushEpisode(row, season));
    });
  }
  return episodes;
}

async function refreshCatalog(kind) {
  await ensureSessionToken();
  const query = `?email=${encodeURIComponent(session.email)}&deviceId=${encodeURIComponent(session.deviceId)}&kind=${encodeURIComponent(kind)}`;
  const result = await cloud.desktopGet(config, session, "/catalog" + query);
  if (result.notModified) return catalog[kind];
  const next = result.json && Array.isArray(result.json.channels) ? result.json : { categories: [], channels: [], stamp: Date.now(), uuidCount: 0 };
  if (kind === "live" && channelCount(next) === 0 && channelCount(catalog.live) > 0) {
    return catalog.live;
  }
  catalog[kind] = next;
  store.saveCatalog(catalog);
  send("catalog-updated", { kind, catalog: publicCatalog(next) });
  return catalog[kind];
}

async function waitForLiveCatalog() {
  const deadline = Date.now() + 90000;
  let last = catalog.live;
  while (Date.now() < deadline) {
    last = await refreshCatalog("live");
    if (channelCount(last) > 0) return last;
    await new Promise((resolve) => setTimeout(resolve, 1500));
  }
  return last || { categories: [], channels: [], stamp: Date.now(), uuidCount: 0 };
}

app.setName("Olympus IPTV");

app.whenReady().then(() => {
  if (process.platform === "darwin" && app.dock) {
    app.dock.setIcon(path.join(__dirname, "assets", "olympus_logo.png"));
  }
  store = createStore(app.getPath("userData"));
  config = cloud.loadCloudConfig(__dirname);
  session = store.loadSession();
  catalog = store.loadCatalog();

  protocol.handle("olympus-stream", async (request) => {
    const playId = Number(new URL(request.url).searchParams.get("play") || "0");
    const ready = await waitForStream(15000);
    if (!ready || !liveUrl || (playId && playId !== livePlayId)) {
      return new Response("Stale stream", { status: 409 });
    }
    const pending = liveFetch;
    const processOut = liveProcess;
    const abort = liveAbort;
    const mode = liveMode;
    liveFetch = null;
    const stopUpstream = () => {
      if (abort) {
        try {
          abort.abort();
        } catch (_) {}
      }
    };
    if (request.signal) {
      if (request.signal.aborted) stopUpstream();
      else request.signal.addEventListener("abort", stopUpstream, { once: true });
    }
    try {
      if (processOut && processOut.stdout) {
        return new Response(Readable.toWeb(processOut.stdout), {
          status: 200,
          headers: {
            "Content-Type": "video/mp2t",
            "Cache-Control": "no-store"
          }
        });
      }
      const upstream = pending
        ? await pending
        : await net.fetch(liveUrl, {
            bypassCustomProtocolHandlers: true,
            signal: abort ? abort.signal : request.signal
          });
      return new Response(upstream.body, {
        status: upstream.status,
        headers: {
          "Content-Type": mode === "native" ? (upstream.headers.get("content-type") || "video/mp4") : "video/mp2t",
          "Cache-Control": "no-store"
        }
      });
    } catch (_) {
      return new Response("Stream stopped", { status: 499 });
    }
  });

  ipcMain.handle("boot", async () => {
    if (session && session.email && session.host) {
      if (!playbackHold) {
        waitForLiveCatalog()
          .then(() => {
            refreshCatalog("vod").catch(() => {});
            refreshCatalog("series").catch(() => {});
          })
          .catch(() => {});
      }
      return {
        session: publicSession(session),
        catalog: publicCatalog(catalog.live),
        ready: channelCount(catalog.live) > 0
      };
    }
    return { session: null, catalog: publicCatalog(catalog.live), ready: false };
  });

  ipcMain.handle("login", async (_event, payload) => {
    const email = String(payload.email || "").trim().toLowerCase();
    const host = cloud.normalizeHost(payload.url);
    const username = String(payload.username || "").trim();
    const password = String(payload.password || "");
    const zip = String(payload.zip || "").replace(/\D/g, "").slice(0, 5);
    if (!email.includes("@") || !host.startsWith("http") || !username || !password || zip.length !== 5) {
      throw new Error("Enter email, URL, username, password, and a 5-digit ZIP.");
    }
    session = {
      email,
      host,
      username,
      password,
      zip,
      deviceId: cloud.deviceIdFor(email),
      token: ""
    };
    session.token = await cloud.register(config, email, session.deviceId);
    await cloud.setup(config, session);
    store.saveSession(session);
    const live = await waitForLiveCatalog();
    refreshCatalog("vod").catch(() => {});
    refreshCatalog("series").catch(() => {});
    return { session: publicSession(session), catalog: publicCatalog(live) };
  });

  ipcMain.handle("load-catalog", async (_event, kind) => {
    const safeKind = ["live", "vod", "series"].includes(kind) ? kind : "live";
    if (playbackHold && catalog[safeKind]) return publicCatalog(catalog[safeKind]);
    if (safeKind === "live" && channelCount(catalog.live) === 0) {
      return publicCatalog(await waitForLiveCatalog());
    }
    if (catalog[safeKind] && channelCount(catalog[safeKind]) > 0) {
      refreshCatalog(safeKind).catch(() => {});
      return publicCatalog(catalog[safeKind]);
    }
    return publicCatalog(await refreshCatalog(safeKind));
  });

  ipcMain.handle("load-guide", async (_event, ids) => {
    await ensureSessionToken();
    const wanted = (ids || []).map(String).filter(Boolean).slice(0, 80);
    if (wanted.length === 0) return [];
    const missing = wanted.filter((id) => !catalog.guide[id]);
    if (missing.length) {
      const query = `?email=${encodeURIComponent(session.email)}&deviceId=${encodeURIComponent(session.deviceId)}&ids=${encodeURIComponent(missing.join(","))}`;
      const result = await cloud.desktopGet(config, session, "/epg" + query);
      for (const row of result.json.programmes || []) {
        const id = String(row.channelId || row.channel_id || row.id || "");
        if (!id) continue;
        if (!catalog.guide[id]) catalog.guide[id] = [];
        catalog.guide[id].push(row);
      }
      store.saveCatalog(catalog);
    }
    return wanted.map((id) => ({ id, programmes: catalog.guide[id] || [] }));
  });

  ipcMain.handle("load-series", async (_event, seriesId) => {
    await ensureSessionToken();
    const id = String(seriesId || "").trim();
    if (!id) return [];
    const url = session.host + "/player_api.php?username=" + encodeURIComponent(session.username) +
      "&password=" + encodeURIComponent(session.password) +
      "&action=get_series_info&series_id=" + encodeURIComponent(id);
    const response = await net.fetch(url, { bypassCustomProtocolHandlers: true });
    if (!response.ok) throw new Error("Could not load episodes for this show");
    const payload = await response.json();
    return episodeRows(payload, id);
  });

  ipcMain.handle("prepare-play", async () => {
    playRequestId += 1;
    abortLiveStream();
    liveUrl = "";
    livePlayId += 1;
    playbackHold = true;
    return { playId: livePlayId };
  });

  ipcMain.handle("play-channel", async (_event, channel) => {
    const requestId = ++playRequestId;
    await ensureSessionToken();
    if (requestId !== playRequestId) return { stale: true };
    playbackHold = true;
    const saved = findChannel(channel && channel.id) || channel || {};
    if ((saved.kind || channel.kind) === "series") {
      throw new Error("Pick an episode to start this show");
    }
    const live = (saved.kind || channel.kind || "live") === "live" || Boolean(saved.uuid);
    let playPath = null;
    if (live && saved && saved.id && !saved.uuid) {
      try {
        const query = `?email=${encodeURIComponent(session.email)}&deviceId=${encodeURIComponent(session.deviceId)}&channelId=${encodeURIComponent(saved.id)}`;
        const result = await cloud.desktopGet(config, session, "/play" + query);
        playPath = result.json && result.json.playPath;
        if (result.json && result.json.uuid) saved.uuid = result.json.uuid;
      } catch (_) {}
    }
    liveUrl = live ? cloud.playUrl(session, saved, playPath) : String(saved.streamUrl || "");
    if (requestId !== playRequestId) return { stale: true };
    if (!liveUrl) throw new Error("This title has no stream address");
    const container = containerOf(saved);
    const native = !live && (container === "mp4" || container === "webm");
    const transcode = Boolean(channel && channel.transcode) || container === "avi";
    if (live) startLiveFetch();
    else if (native) startNativeFetch();
    else startRemux(transcode);
    return {
      url: "olympus-stream://live/current." + (native ? (container || "mp4") : "ts") + "?play=" + livePlayId,
      native,
      mode: native ? "native" : "mpegts"
    };
  });

  ipcMain.handle("stop-playback", async () => {
    abortLiveStream();
    liveUrl = "";
    livePlayId += 1;
    playbackHold = false;
    return true;
  });

  ipcMain.handle("playback-hold", async (_event, held) => {
    playbackHold = Boolean(held);
    return playbackHold;
  });

  ipcMain.handle("search", async (_event, query) => {
    const needle = String(query || "").trim().toLowerCase();
    if (!needle) return { live: [], vod: [], series: [] };
    const pick = (bucket) =>
      ((catalog[bucket] && catalog[bucket].channels) || [])
        .filter((row) => String(row.name || "").toLowerCase().includes(needle))
        .slice(0, 40)
        .map(publicChannel);
    return { live: pick("live"), vod: pick("vod"), series: pick("series") };
  });

  createWindow();
});

app.on("window-all-closed", () => {
  if (process.platform !== "darwin") app.quit();
});

function publicSession(value) {
  return {
    email: value.email,
    host: value.host,
    username: value.username
  };
}
