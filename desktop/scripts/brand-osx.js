const { execFileSync } = require("child_process");
const fs = require("fs");
const path = require("path");

const APP_NAME = "Olympus IPTV";
const electronRoot = path.join(__dirname, "..", "node_modules", "electron");
const dist = path.join(electronRoot, "dist");
const sourceApp = path.join(dist, "Electron.app");
const brandedApp = path.join(dist, "Olympus IPTV.app");
const pathFile = path.join(electronRoot, "path.txt");
const brandedExecutable = "Olympus IPTV.app/Contents/MacOS/Electron";

if (process.platform !== "darwin") process.exit(0);
if (!fs.existsSync(path.join(sourceApp, "Contents", "Info.plist"))) process.exit(0);

function setPlist(plist, key, value) {
  try {
    execFileSync("/usr/libexec/PlistBuddy", ["-c", `Set :${key} ${value}`, plist]);
  } catch (_) {
    execFileSync("/usr/libexec/PlistBuddy", ["-c", `Add :${key} string ${value}`, plist]);
  }
}

function patchApp(appBundle) {
  const plist = path.join(appBundle, "Contents", "Info.plist");
  setPlist(plist, "CFBundleDisplayName", APP_NAME);
  setPlist(plist, "CFBundleName", APP_NAME);
  try {
    fs.utimesSync(appBundle, new Date(), new Date());
  } catch (_) {}
}

patchApp(sourceApp);

const sourceStamp = fs.statSync(path.join(sourceApp, "Contents", "MacOS", "Electron")).mtimeMs;
const brandedBinary = path.join(brandedApp, "Contents", "MacOS", "Electron");
const brandedStamp = fs.existsSync(brandedBinary) ? fs.statSync(brandedBinary).mtimeMs : 0;
if (!fs.existsSync(brandedApp) || brandedStamp < sourceStamp) {
  fs.rmSync(brandedApp, { recursive: true, force: true });
  execFileSync("ditto", [sourceApp, brandedApp]);
}
patchApp(brandedApp);
fs.writeFileSync(pathFile, brandedExecutable);

try {
  execFileSync("/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister", [
    "-f",
    brandedApp
  ]);
} catch (_) {}
