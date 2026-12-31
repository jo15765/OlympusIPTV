const { contextBridge, ipcRenderer } = require("electron");

contextBridge.exposeInMainWorld("olympus", {
  boot: () => ipcRenderer.invoke("boot"),
  login: (payload) => ipcRenderer.invoke("login", payload),
  loadCatalog: (kind) => ipcRenderer.invoke("load-catalog", kind),
  loadGuide: (ids) => ipcRenderer.invoke("load-guide", ids),
  preparePlay: () => ipcRenderer.invoke("prepare-play"),
  playChannel: (channel) => ipcRenderer.invoke("play-channel", channel),
  loadSeries: (seriesId) => ipcRenderer.invoke("load-series", seriesId),
  stopPlayback: () => ipcRenderer.invoke("stop-playback"),
  search: (query) => ipcRenderer.invoke("search", query),
  setPlaybackHold: (held) => ipcRenderer.invoke("playback-hold", held),
  onCatalogUpdated: (handler) => {
    ipcRenderer.on("catalog-updated", (_event, payload) => handler(payload));
  }
});
