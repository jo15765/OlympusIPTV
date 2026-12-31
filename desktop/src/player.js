const { spawn } = require("child_process");
const fs = require("fs");

function findNativePlayer() {
  const candidates = [];
  if (process.platform === "darwin") {
    candidates.push("/opt/homebrew/bin/mpv", "/usr/local/bin/mpv", "/Applications/VLC.app/Contents/MacOS/VLC");
  } else if (process.platform === "win32") {
    candidates.push(
      "C:\\\\Program Files\\\\mpv\\\\mpv.exe",
      "C:\\\\Program Files\\\\VideoLAN\\\\VLC\\\\vlc.exe",
      "C:\\\\Program Files (x86)\\\\VideoLAN\\\\VLC\\\\vlc.exe"
    );
  } else {
    candidates.push("/usr/bin/mpv", "/usr/bin/vlc");
  }
  return candidates.find((file) => fs.existsSync(file)) || null;
}

function startNativePlayer(url) {
  const player = findNativePlayer();
  if (!player) return null;
  const isMpv = player.toLowerCase().includes("mpv");
  const args = isMpv
    ? [
        "--force-window=yes",
        "--keep-open=yes",
        "--cache=yes",
        "--cache-secs=20",
        "--demuxer-max-bytes=128MiB",
        "--demuxer-readahead-secs=20",
        "--cache-pause=yes",
        "--cache-pause-initial=yes",
        "--cache-pause-wait=8",
        "--hwdec=auto-safe",
        "--really-quiet",
        url
      ]
    : ["--network-caching=8000", "--live-caching=8000", "--file-caching=8000", url];
  const child = spawn(player, args, { stdio: "ignore" });
  return child;
}

module.exports = { findNativePlayer, startNativePlayer };
