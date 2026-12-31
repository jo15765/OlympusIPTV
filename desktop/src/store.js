const fs = require("fs");
const path = require("path");

function readJson(file, fallback) {
  try {
    return JSON.parse(fs.readFileSync(file, "utf8"));
  } catch (_) {
    return fallback;
  }
}

function writeJson(file, value) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, JSON.stringify(value));
}

function createStore(root) {
  const sessionFile = path.join(root, "session.json");
  const catalogFile = path.join(root, "catalog.json");
  return {
    loadSession: () => readJson(sessionFile, null),
    saveSession: (session) => writeJson(sessionFile, session),
    loadCatalog: () => readJson(catalogFile, { live: null, vod: null, series: null, guide: {} }),
    saveCatalog: (catalog) => writeJson(catalogFile, catalog)
  };
}

module.exports = { createStore };
