const loginEl = document.getElementById("login");
const shellEl = document.getElementById("shell");
const loginForm = document.getElementById("loginForm");
const loginError = document.getElementById("loginError");
const groupList = document.getElementById("groupList");
const channelList = document.getElementById("channelList");
const groupFilter = document.getElementById("groupFilter");
const searchBox = document.getElementById("searchBox");
const sectionTitle = document.getElementById("sectionTitle");
const sectionMeta = document.getElementById("sectionMeta");
const video = document.getElementById("video");
const bufferBadge = document.getElementById("bufferBadge");
const playerPane = document.getElementById("playerPane");
const nowChannel = document.getElementById("nowChannel");
const nowProgram = document.getElementById("nowProgram");
const nowTimes = document.getElementById("nowTimes");
const playPauseBtn = document.getElementById("playPauseBtn");
const fullscreenBtn = document.getElementById("fullscreenBtn");
const standbyEl = document.getElementById("standby");
const loginButton = document.getElementById("loginButton");

const state = {
  section: "live",
  catalog: null,
  group: "",
  player: null,
  guide: {},
  channels: [],
  playing: null,
  playSerial: 0,
  readyTimer: 0,
  seriesParent: null,
  remuxRetry: false
};

function showLogin() {
  loginEl.classList.remove("hidden");
  shellEl.classList.add("hidden");
}

function showShell() {
  loginEl.classList.add("hidden");
  shellEl.classList.remove("hidden");
}

function groupsFor(catalog) {
  const channels = (catalog && catalog.channels) || [];
  const counts = new Map();
  for (const channel of channels) {
    const name = channel.groupTitle || "Other";
    counts.set(name, (counts.get(name) || 0) + 1);
  }
  return [...counts.entries()].map(([name, count]) => ({ name, count }));
}

function toMs(value) {
  if (value == null || value === "") return 0;
  const numeric = Number(value);
  if (Number.isFinite(numeric) && numeric > 10000000000) return numeric;
  const parsed = Date.parse(value);
  return Number.isFinite(parsed) ? parsed : 0;
}

function formatClock(ms) {
  if (!ms) return "";
  return new Date(ms).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
}

function currentProgram(channel) {
  if (!channel) return null;
  const rows = state.guide[channel.id] || state.guide[channel.epgChannelId] || [];
  const now = Date.now();
  return rows.find((row) => {
    const start = toMs(row.start || row.startTime);
    const end = toMs(row.end || row.stop || row.endTime);
    return start <= now && now < end;
  }) || rows[0] || null;
}

function updatePlayerChrome(channel, status) {
  if (!channel) {
    nowChannel.textContent = "Pick a channel";
    nowProgram.textContent = "Choose a live channel to start watching.";
    nowTimes.textContent = "";
    playPauseBtn.disabled = true;
    playPauseBtn.textContent = "Play";
    return;
  }
  const program = currentProgram(channel);
  const start = program ? toMs(program.start || program.startTime) : 0;
  const stop = program ? toMs(program.end || program.stop || program.endTime) : 0;
  nowChannel.textContent = channel.name || "Live channel";
  nowProgram.textContent = status || (program && (program.title || program.name)) || channel.groupTitle || (channel.kind === "live" ? "Live" : "Playing");
  nowTimes.textContent = start && stop ? `${formatClock(start)} – ${formatClock(stop)}` : "";
  playPauseBtn.disabled = false;
  playPauseBtn.textContent = video.paused ? "Play" : "Pause";
}

function playerIsFullscreen() {
  return document.fullscreenElement === playerPane || playerPane.classList.contains("expanded");
}

function syncFullscreenButton() {
  fullscreenBtn.textContent = playerIsFullscreen() ? "Exit full screen" : "Full screen";
}

async function setPlayerFullscreen(on) {
  if (on) {
    try {
      if (playerPane.requestFullscreen) await playerPane.requestFullscreen();
      else playerPane.classList.add("expanded");
    } catch (_) {
      playerPane.classList.add("expanded");
    }
  } else {
    playerPane.classList.remove("expanded");
    if (document.fullscreenElement && document.exitFullscreen) {
      await document.exitFullscreen().catch(() => {});
    }
  }
  syncFullscreenButton();
}

function renderGroups() {
  const filter = groupFilter.value.trim().toLowerCase();
  const groups = groupsFor(state.catalog).filter((group) => group.name.toLowerCase().includes(filter));
  groupList.innerHTML = groups
    .map(
      (group) =>
        `<button class="group-item ${group.name === state.group ? "active" : ""}" data-group="${escapeHtml(group.name)}">${escapeHtml(group.name)}<small>${group.count} channels</small></button>`
    )
    .join("");
}

function renderChannels(channels) {
  state.channels = channels;
  channelList.innerHTML = channels
    .slice(0, 400)
    .map((channel) => {
      const program = currentProgram(channel);
      const line = program ? program.title || program.name || "" : channel.groupTitle || "";
      return `<button class="channel-item" data-id="${escapeHtml(channel.id)}">${escapeHtml(channel.name)}<small>${escapeHtml(line)}</small></button>`;
    })
    .join("");
}

function channelsInGroup() {
  const channels = (state.catalog && state.catalog.channels) || [];
  if (!state.group) return channels.slice(0, 400);
  return channels.filter((channel) => (channel.groupTitle || "Other") === state.group);
}

async function fillGuide(channels) {
  const ids = [];
  for (const channel of channels.slice(0, 80)) {
    if (channel && channel.id) ids.push(channel.id);
    if (channel && channel.epgChannelId) ids.push(channel.epgChannelId);
  }
  const rows = await window.olympus.loadGuide([...new Set(ids)].slice(0, 80));
  for (const row of rows) state.guide[row.id] = row.programmes || [];
  renderChannels(state.channels.length ? state.channels : channelsInGroup());
  if (state.playing) updatePlayerChrome(state.playing);
}

function showStandby(on) {
  standbyEl.classList.toggle("hidden", !on);
}

function paintCatalog(catalog) {
  state.catalog = catalog;
  const groups = groupsFor(state.catalog);
  if (!state.group || !groups.some((group) => group.name === state.group)) {
    state.group = groups[0] ? groups[0].name : "";
  }
  sectionMeta.textContent = `${(state.catalog.channels || []).length} titles`;
  renderGroups();
  const channels = channelsInGroup();
  renderChannels(channels);
  showStandby(state.section === "live" && channels.length === 0);
  if (state.section === "live" && channels.length) fillGuide(channels).catch(() => {});
}

async function openSection(section) {
  state.section = section;
  document.querySelectorAll(".rail-btn").forEach((btn) => btn.classList.toggle("active", btn.dataset.section === section));
  if (section === "search") {
    sectionTitle.textContent = "Search";
    sectionMeta.textContent = "Type to find live channels, movies, and shows.";
    showStandby(false);
    closeSeriesQuiet();
    return;
  }
  closeSeriesQuiet();
  sectionTitle.textContent = section === "live" ? "Live TV" : section === "vod" ? "Movies" : "Shows";
  sectionMeta.textContent = "Standby while we grab your data";
  showStandby(true);
  state.catalog = await window.olympus.loadCatalog(section);
  paintCatalog(state.catalog);
}

function destroyPlayer() {
  if (state.readyTimer) {
    clearInterval(state.readyTimer);
    state.readyTimer = 0;
  }
  if (state.player) {
    state.player.destroy();
    state.player = null;
  }
  video.pause();
  video.removeAttribute("src");
  video.load();
}

function bindPlayerEvents() {
  video.addEventListener("waiting", () => {
    if (!state.playing) return;
    bufferBadge.classList.remove("hidden");
    updatePlayerChrome(state.playing, "Buffering video will start shortly");
  });
  video.addEventListener("playing", () => {
    if (state.playing && video.videoWidth > 0) bufferBadge.classList.add("hidden");
    if (state.playing) updatePlayerChrome(state.playing);
  });
  video.addEventListener("pause", () => {
    if (state.playing) updatePlayerChrome(state.playing);
  });
}

function startWhenReady(channel, serial) {
  const tick = () => {
    if (serial !== state.playSerial) return;
    if (video.readyState >= 2 || (video.buffered.length && video.buffered.end(0) > 0)) {
      video.play().catch(() => {});
    }
    if (!video.paused && video.currentTime > 0.15 && video.videoWidth > 0) {
      bufferBadge.classList.add("hidden");
      updatePlayerChrome(channel);
      video.removeEventListener("progress", tick);
      video.removeEventListener("loadeddata", tick);
      video.removeEventListener("canplay", tick);
      if (state.readyTimer) {
        clearInterval(state.readyTimer);
        state.readyTimer = 0;
      }
    }
  };
  state.readyTimer = setInterval(tick, 100);
  video.addEventListener("progress", tick);
  video.addEventListener("loadeddata", tick);
  video.addEventListener("canplay", tick);
}

function startNativePlayer(channel, serial, url) {
  video.src = url;
  video.play().catch(() => {});
  startWhenReady(channel, serial);
}

function startMpegtsPlayer(channel, serial, url) {
  if (!window.mpegts || !mpegts.getFeatureList().mseLivePlayback) {
    updatePlayerChrome(channel, "This computer cannot start the built-in live player.");
    return;
  }
  const player = mpegts.createPlayer(
    { type: "mpegts", isLive: channel.kind === "live", url },
    {
      enableWorker: false,
      enableStashBuffer: true,
      stashInitialSize: 64 * 1024,
      liveBufferLatencyChasing: false,
      autoCleanupSourceBuffer: true,
      lazyLoad: false,
      deferLoadAfterSourceOpen: false
    }
  );
  state.player = player;
  player.attachMediaElement(video);
  player.load();
  startWhenReady(channel, serial);
  player.on(mpegts.Events.ERROR, () => {
    if (serial !== state.playSerial) return;
    if (channel.kind !== "live" && !state.remuxRetry) {
      state.remuxRetry = true;
      playChannel(Object.assign({}, channel, { transcode: true })).catch(() => {});
      return;
    }
    updatePlayerChrome(channel, "The stream stalled. Pick the title again.");
    bufferBadge.classList.remove("hidden");
  });
}

async function playChannel(channel) {
  const serial = ++state.playSerial;
  destroyPlayer();
  state.playing = channel;
  bufferBadge.classList.remove("hidden");
  updatePlayerChrome(channel, "Buffering video will start shortly");
  window.olympus.setPlaybackHold(true).catch(() => {});
  if (channel.kind === "live" && !state.guide[channel.id]) {
    fillGuide([channel]).catch(() => {});
  }
  const native = channel.kind !== "live" && (channel.container === "mp4" || channel.container === "webm");
  try {
    const prepared = await window.olympus.preparePlay();
    if (serial !== state.playSerial) return;
    const url = "olympus-stream://live/current." + (native ? (channel.container || "mp4") : "ts") + "?play=" + prepared.playId;
    if (native) startNativePlayer(channel, serial, url);
    else startMpegtsPlayer(channel, serial, url);
    await window.olympus.playChannel(channel);
  } catch (err) {
    if (serial !== state.playSerial) return;
    destroyPlayer();
    updatePlayerChrome(channel, err.message || "Could not start this title");
  }
}

async function openSeries(channel) {
  state.seriesParent = channel;
  sectionTitle.textContent = channel.name || "Show";
  sectionMeta.textContent = "Standby while we grab your data";
  showStandby(true);
  const episodes = await window.olympus.loadSeries(channel.seriesId || channel.id);
  state.channels = episodes;
  renderChannels(episodes);
  showStandby(false);
  sectionMeta.textContent = episodes.length ? `${episodes.length} episodes` : "No episodes found";
  const back = document.getElementById("episodeBack");
  if (back) back.classList.remove("hidden");
}

function closeSeriesQuiet() {
  const back = document.getElementById("episodeBack");
  if (back) back.classList.add("hidden");
  state.seriesParent = null;
}

function closeSeries() {
  closeSeriesQuiet();
  sectionTitle.textContent = "Shows";
  paintCatalog(state.catalog);
}

function escapeHtml(value) {
  return String(value || "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

loginForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  loginError.textContent = "";
  loginButton.disabled = true;
  loginButton.textContent = "Standby while we grab your data";
  try {
    const result = await window.olympus.login({
      email: document.getElementById("email").value,
      url: document.getElementById("url").value,
      username: document.getElementById("username").value,
      password: document.getElementById("password").value,
      zip: document.getElementById("zip").value
    });
    state.catalog = result.catalog;
    showShell();
    await openSection("live");
  } catch (err) {
    loginError.textContent = err.message || "Could not sign in";
  } finally {
    loginButton.disabled = false;
    loginButton.textContent = "Start watching";
  }
});

document.querySelector(".rail").addEventListener("click", (event) => {
  const btn = event.target.closest("[data-section]");
  if (btn) openSection(btn.dataset.section);
});

groupList.addEventListener("click", (event) => {
  const btn = event.target.closest("[data-group]");
  if (!btn) return;
  state.group = btn.dataset.group;
  renderGroups();
  const channels = channelsInGroup();
  renderChannels(channels);
  if (state.section === "live") fillGuide(channels).catch(() => {});
});

channelList.addEventListener("click", (event) => {
  const btn = event.target.closest("[data-id]");
  if (!btn) return;
  const channel = state.channels.find((row) => String(row.id) === btn.dataset.id);
  document.querySelectorAll(".channel-item").forEach((item) => item.classList.toggle("active", item === btn));
  if (!channel) return;
  if (channel.kind === "series") {
    openSeries(channel).catch((err) => {
      showStandby(false);
      updatePlayerChrome(channel, err.message || "Could not load this show");
    });
    return;
  }
  state.remuxRetry = false;
  playChannel(channel).catch((err) => {
    updatePlayerChrome(channel, err.message || "Could not start this title");
  });
});

const episodeBack = document.getElementById("episodeBack");
if (episodeBack) {
  episodeBack.addEventListener("click", () => closeSeries());
}

playPauseBtn.addEventListener("click", () => {
  if (!state.playing) return;
  if (video.paused) video.play().catch(() => {});
  else video.pause();
  updatePlayerChrome(state.playing);
});

fullscreenBtn.addEventListener("click", () => {
  setPlayerFullscreen(!playerIsFullscreen()).catch(() => {});
});

document.addEventListener("fullscreenchange", syncFullscreenButton);
document.addEventListener("keydown", (event) => {
  if (event.key === "Escape" && playerIsFullscreen()) {
    setPlayerFullscreen(false).catch(() => {});
  }
});

setInterval(() => {
  if (state.playing) updatePlayerChrome(state.playing);
}, 30000);

groupFilter.addEventListener("input", renderGroups);

let searchTimer = 0;
searchBox.addEventListener("input", () => {
  clearTimeout(searchTimer);
  searchTimer = setTimeout(async () => {
    const query = searchBox.value.trim();
    if (!query) {
      openSection(state.section === "search" ? "live" : state.section);
      return;
    }
    state.section = "search";
    document.querySelectorAll(".rail-btn").forEach((btn) => btn.classList.toggle("active", btn.dataset.section === "search"));
    const result = await window.olympus.search(query);
    sectionTitle.textContent = "Search";
    sectionMeta.textContent = `${result.live.length} live, ${result.vod.length} movies, ${result.series.length} shows`;
    renderChannels([...result.live, ...result.vod, ...result.series]);
  }, 80);
});

window.olympus.onCatalogUpdated((payload) => {
  if (!payload || payload.kind !== state.section || state.section === "search") return;
  if (!payload.catalog || !Array.isArray(payload.catalog.channels) || payload.catalog.channels.length === 0) return;
  paintCatalog(payload.catalog);
});

bindPlayerEvents();
showShell();
showStandby(true);
sectionMeta.textContent = "Standby while we grab your data";

window.olympus.boot().then(async (boot) => {
  if (boot.session) {
    showShell();
    showStandby(true);
    sectionMeta.textContent = "Standby while we grab your data";
    if (boot.catalog && (boot.catalog.channels || []).length) {
      paintCatalog(boot.catalog);
    }
    await openSection("live");
  } else {
    showLogin();
  }
}).catch((err) => {
  showLogin();
  loginError.textContent = err.message || "Could not load Olympus IPTV";
});
