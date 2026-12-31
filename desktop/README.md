# Olympus IPTV for Windows and OSX

This folder is the computer app. It uses the same Olympus IPTV name and logo as the Android and Apple apps.

## What you need

- Node.js 22 or newer
- FFmpeg, for MKV and other non-MP4 movies
- The repo `local.properties` file with the cloud API URL and key

The end user signs in with email, playlist URL, username, password, and ZIP. The app does not ask for the API key.

## OSX

```bash
brew install node ffmpeg
cd desktop
npm install
npm start
```

The Dock and window name are **Olympus IPTV**.

Build a disk image:

```bash
npm run pack:mac
```

## Windows

```powershell
cd desktop
npm install
npm start
```

Build an installer on a Windows PC:

```powershell
npm run pack:win
```

## Using the app

1. Sign in.
2. Wait for **Standby while we grab your data** to finish.
3. Open Live TV, Movies, or Shows.
4. Click a live channel or movie to play it in the app.
5. Click a show to open its episodes, then click an episode to play it.
6. Use Play/Pause and Full screen on the player bar.

Live TV starts from the Dispatcharr proxy stream. The player starts as soon as the first picture is ready and keeps reading so the buffer stays ahead. Clicking another title stops the previous stream first.

## Cloud data

The computer asks `/api/desktop` for catalog, play, and guide data. If those routes are not on the live API yet, it falls back to `/api/mobile`. The set-top box endpoints stay unchanged.
