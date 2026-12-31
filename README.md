# ClearCast Tuner (Olympus-IPTV)

Olympus IPTV is a player for the devices below. Catalog and guide data come from a **separate cloud API**. That API is not in this repository.

> **Disclaimer:** This app is a media player and lineup manager only. It does **not** include, host, or provide playlists, channels, EPG data, or media streams. You supply your own legal IPTV / M3U / Xtream Codes source.

## Start here

1. Clone the repo.
2. Pick the app for the device you want to use.
3. Follow that app’s setup steps.
4. Sign in with your playlist login.

```bash
git clone https://github.com/jo15765/OlympusIPTV.git
cd OlympusIPTV
```

| Device | App folder | What to install | Status |
| --- | --- | --- | --- |
| NVIDIA Shield, Onn, Fire TV, Google TV Streamer | `app/` `tv` APK | Android set-top box app | Ready |
| Android TV / Google TV television | `app/` `tv` APK | Same TV app, remote layout | Ready |
| Android phone | `app/` `mobile` APK | Android phone app | Ready |
| Android tablet | `app/` `mobile` APK | Tablet layout | TO DO |
| iPhone / iPad | `apple/` | Apple mobile app, built on OSX | Ready to build |
| Apple TV | `apple/` | Apple TV app, built on OSX | Ready to build |
| OSX computer | `desktop/` | Olympus IPTV computer app | Ready |
| Windows computer | `desktop/` | Olympus IPTV computer app | Ready to build |

Every app is named **Olympus IPTV** and uses the same Olympus logo.

## Setup by device

### OSX computer

Needs Node.js 22 or newer. FFmpeg is needed for MKV movies.

```bash
brew install node ffmpeg
cd desktop
npm install
npm start
```

The OSX window and Dock name are **Olympus IPTV**. Sign in with email, playlist URL, username, password, and ZIP. Live TV, movies, and show episodes play in the app.

To build an OSX disk image:

```bash
cd desktop
npm run pack:mac
```

### Windows computer

Needs Node.js 22 or newer. FFmpeg on the PATH is needed for MKV movies.

```powershell
cd desktop
npm install
npm start
```

Sign in with email, playlist URL, username, password, and ZIP. Live TV, movies, and show episodes play in the app.

To build a Windows installer on a Windows PC:

```powershell
cd desktop
npm run pack:win
```

The unpacked Windows build from this repo is `desktop/dist/win-unpacked/Olympus IPTV.exe`. A full installer should be built on Windows.

### Android set-top box, Android TV, or phone

Open the repo in Android Studio with JDK 17. Use `tvRelease` for a set-top box or Android TV, and `mobileRelease` for a phone.

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :app:packageTvRelease
.\gradlew.bat :app:assembleMobileRelease
```

On OSX or Linux, use `./gradlew` instead of `.\gradlew.bat`.

### iPhone, iPad, and Apple TV

These Apple apps are built on OSX with Xcode. See [Apple setup](#apple-setup-iphone-ipad-and-apple-tv) below.

### Cloud API key

The computer and phone apps read catalog data from the separate cloud API. Copy `local.properties.example` to `local.properties` and set:

```properties
portal.cloudUrl=https://stream-me-service-api.getjohnathan.com
portal.apiKey=YOUR_API_SECRET_KEY
```

Do not commit `local.properties`. The end user is not asked for this key.

## Device status

- **Ready:** Android set-top boxes, Android TV, Android phones, and the OSX computer app.
- **Ready to build:** Windows computer app, iPhone, iPad, and Apple TV.
- **TO DO:** Android tablets

---

## Architecture Overview

ClearCast Tuner works across **Android**, **Apple (iPhone, iPad & Apple TV)**, and **Windows / OSX computers**.

Android has three separate flows:
- **Set-top box:** the `tv` APK on a box or stick, such as NVIDIA Shield, Onn, Fire TV, or Google TV Streamer. This flow is operational and ready to use.
- **Android TV:** the same `tv` APK on a television. This flow is operational and ready to use, and it uses the television remote layout.
- **Android mobile:** the `mobile` APK on a phone. This flow is operational and ready to use. Android tablets remain on the TO DO list.
- **Computers:** the `desktop` app on Windows and OSX. Login uses email, playlist URL, username, password, and ZIP. Live TV, movies, and show episodes play in the app, with full screen, play/pause, and the current program name and times.

1. **Standalone Mode (Android · Zero Backend Required):** Install the Android `tv` app for a set-top box or Android TV, or the `mobile` app for a phone, enter your Xtream Codes or M3U playlist, and manage everything locally using the on-device SQLite cache (`CatalogDb`) and the built-in **LAN Web Dashboard** served directly by the device over home Wi-Fi.
2. **Cloud sync (Android + Apple):** The app asks the separate cloud API for the channel list and the guide. The API’s worker is the only piece that reads the provider. Playback still opens the stream address the API stored. An unchanged catalog or guide is a short stamp check (`ETag` / `304`) instead of a full download.

```mermaid
flowchart LR
    subgraph Android["Tier 1A · Android devices (app/)"]
        STB["Set-top box\ntv APK\nShield · Onn · Fire TV · Streamer\nRemote · two-rail guide"]
        ATV["Android TV\ntv APK\nTelevision panel\nRemote · two-rail guide"]
        MOB["Android mobile\nmobile APK\nPhone\nTouch · Menu · now and next"]
        SQLite["Local SQLite Cache\n(CatalogDb + Indexed 24/7 + 90m/30m Events)"]
        LAN["Embedded LAN Dashboard\n(Home Wi-Fi Only · Port 8765)"]
        STB <--> SQLite
        ATV <--> SQLite
        MOB <--> SQLite
        LAN <--> SQLite
    end

    subgraph Apple["Tier 1B · iPhone, iPad & Apple TV (apple/)"]
        IUI["Universal SwiftUI App\n(iPad Sidebar · iPhone/tvOS Tabs · AVKit Failover)"]
        ICache["O(1) LiveCatalogIndex + NSCache Logos\nDisk Snapshot + Keychain + ETag/304"]
        IUI <--> ICache
    end

    subgraph Computers["Tier 1C · Windows and OSX computers (desktop/)"]
        OSX["OSX computer\nOlympus IPTV\nLive TV · movies · shows"]
        WIN["Windows computer\nOlympus IPTV\nLive TV · movies · shows"]
    end

    subgraph VPS["Tier 2 · Separate cloud API (not in this repo)"]
        API["Cloud API\n(Catalog + guide · ETag/304\nThe only reader of the provider catalog)"]
        Worker["Ingestion worker\n(Provider refresh · guide ingest\nWrites PostgreSQL)"]
    end

    subgraph DB["Tier 3 · PostgreSQL"]
        PG["PostgreSQL 16+\n(GIN FTS Search · Partial Live Index\nAES-256-GCM Encrypted Logins · LISTEN/NOTIFY)"]
    end

    STB -- "HTTPS /api/*" --> API
    ATV -- "HTTPS /api/*" --> API
    MOB -- "HTTPS /api/*" --> API
    IUI -- "HTTPS /api/* (ETag/304, Sync, Search, Clone, Failover)" --> API
    OSX -- "HTTPS /api/desktop or /api/mobile" --> API
    WIN -- "HTTPS /api/desktop or /api/mobile" --> API
    API <--> PG
    Worker -- "LISTEN olympus_sync" --> PG
    Worker -- "15-min SHA-1 diffed refresh" --> PG
    API -. "Instant cache invalidation" .- PG
```

---

## Repository Structure

```text
OlympusIPTV/
├── app/                          # Android Kotlin application. The tv and mobile flavors are both active.
│   └── src/
│       ├── main/                 # Shared engine, embedded LAN dashboard & resources
│       │   ├── assets/dashboard/ # Embedded LAN web dashboard (gzipped at build time into both APKs)
│       │   ├── java/com/olympus/iptv/
│       │   │   ├── data/         # NameStrip live event-window engine, PlayerEngine, PlaybackProfile, PhoneProfile
│       │   │   ├── playlist/     # CatalogDb (SQLite), DummyEpg, TwentyFourSeven, LiveHop, DispatcharrLive, AdultGroup, Xtream/M3U, Cloud sync
│       │   │   ├── portal/       # Embedded LAN HTTP server (DashboardHost)
│       │   │   └── ui/           # Browse guide, VLC, Built-in, Streamlink, FFmpeg, Search, DVR, Parental, VPN. DeviceForm.androidPath names the flow.
│       │   └── python/           # stream_bridge.py. Streamlink restreams the live channel on the device.
│       │   └── res/              # Shared layouts. Set-top and Android TV use the remote layout. Mobile uses the touch layout.
│       ├── tv/                   # Active tv flavor for set-top boxes and Android TV
│       └── mobile/               # Mobile flavor for phones. Operational and ready to use.
├── desktop/                      # Windows and OSX computer app. Login, groups, channels, live player, movies, and shows.
│   ├── README.md                 # OSX and Windows setup
│   ├── main.js                   # Electron main process
│   ├── renderer/                 # In-app player and catalog UI
│   └── package.json              # npm start, pack:mac, pack:win
├── apple/                        # Universal SwiftUI app for iPhone (iOS), iPad (iPadOS) & Apple TV (tvOS)
│   ├── project.yml               # XcodeGen project spec (ClearCast-iOS & ClearCast-tvOS targets)
│   ├── Package.swift             # SwiftPM package for ClearCastCore + XCTest unit tests
│   ├── Config/                   # Info-iOS.plist & Info-tvOS.plist
│   ├── Sources/
│   │   ├── ClearCastCore/        # Shared Swift engine: CloudApiClient (ETag/304), LiveCatalogIndex (O(1) buckets), AdultGroup overrides, EventWindow, KeychainStore (disk cache)
│   │   └── ClearCastApp/         # Adaptive SwiftUI UI (iPad sidebar, iPhone/tvOS tabs, NSCache logos/posters, debounced search, AVKit failover player, Copy Config)
│   └── Tests/ClearCastCoreTests/ # XCTest suite (PIN parity, parental overrides, 90m/30m event windows, JSON sync)
├── .github/workflows/
│   ├── apple-build.yml           # OSX CI workflow: swift test + xcodegen + iOS/iPadOS & tvOS .ipa artifacts
│   └── desktop-build.yml         # Windows and OSX CI check for the computer app
├── local.properties.example      # Optional Android cloud API URL template
├── CHANGELOG.md                  # Complete version-by-version revision history (0.2.83 → latest)
└── .gitignore                    # Blocks .env, keystores, APKs, local dumps, node_modules, and local diagnostic .py scripts. stream_bridge.py stays tracked.
```

---

## Key Features & How Everything Works

### 1. Smart Live Event-Window & Dummy EPG Engine
Sports and PPV IPTV providers often list hundreds of channels like `ESPN+ 16: NO EVENT` or games from yesterday/tomorrow. ClearCast Tuner automatically cleans this up:
- **Inline Date/Time Parsing (`NameStrip.kt` & `DummyEpg.kt`):** Parses ISO dates (`2026-11-25 18:30:00`), ordinal dates (`25th NOV 5PM CET`), `@ Nov 25 7:00PM ET`, international city timezones (`London`, `Paris`, `Berlin`, `Madrid`, `Rome`, `Toronto`, `Sydney`, etc.), and strips region prefixes (`USA |`, `UK :`).
- **Sport-Specific Durations:** Automatically assigns realistic windows (90m press/weigh-ins, 2h high school/NFHS, 2h10m soccer/DAZN/Fanatiz, 2h15m basketball/ESPN+/Disney+, 2h45m default).
- **Names Follow the Source (`BrowseVodCoordinator.refreshPlaylist`):** The event is read from the channel name, so the stored name has to be current. Every playlist refresh (every 15 minutes when no interval has been saved, the Refresh now card, or pull-to-refresh on a phone) compares each live channel's stored name with the source. A changed name is saved, its event time is recalculated, its stored guide is dropped, and the open group is redrawn in place. Name prefix and suffix rules are applied before the comparison, and a name that differs only by an emoji is left alone. Channels in a `Teams` group keep their stored name. When International is on, the refresh covers those groups too. Sync on the Home screen also saves changed names.
- **Dispatcharr and Other Middle Servers:** Playback and the guide id still come from the provider stream. A successful cloud catalog pull writes every channel when the device has no saved catalog hashes, so an existing row picks up the cloud name and stream address, including a Dispatcharr rename such as `Food Network East` to `Food Network`. A catalog the cloud rejects leaves the saved names in place. The catalog request skips the HTTP cache. If the cloud rejects the saved device credential, the app asks once for a replacement and keeps the saved credential when the server does not issue a new one. On startup the app writes the current provider password into the saved account and the stored stream addresses, then sends that login to the cloud. The password is not written to the log. The worker can take the display name and the group label from Dispatcharr instead, when `DISPATCHARR_URL` and `DISPATCHARR_API_KEY` are set. Both the API container and the worker container receive those two settings. The live catalog prefers the Xtream `effective_name` when the provider sends one. The Dispatcharr overlay then prefers `effective_name`, and the group prefers `effective_group_name`. It matches the Dispatcharr stream URL to the provider stream id, and it also stores each Dispatcharr channel under that channel's own id, because the Xtream stream id from Dispatcharr is the channel id. It does not match by name, and it does not change the guide id. A sports slot keeps the provider name, because the kickoff time is read from that name. A group label changes only when every matched channel in that provider folder agrees on one Dispatcharr group. If either setting is missing, or Dispatcharr does not answer, the provider names stay. The worker also drops a leading `USA |` from a group name when it saves the catalog. A group that is only `USA |` is left as it is. Channel titles are still cleaned on screen. Those worker changes apply after `worker.js`, `dispatcharrNames.js`, and `docker-compose.yml` are copied, the two Dispatcharr settings are present, and the containers are restarted.
- **Visibility Rule:**
  - **Placeholder slots** (`NO EVENT`, `Off Air`, `No Broadcasting`, `Sendepause`, `Signing Off`, etc.) **stay in their group** in the Android app, listed under what is left of the name (for example `21` for `NHL 21: NO EVENT`), so a group is not emptied when every slot is idle.
  - **Empty live groups** are left off the list. A group is hidden only when its visible count is known and zero, which is what happens when every channel is an event slot outside the 90-minute / 30-minute window. Opening that group no longer says **No channels in this category.** Favorites, New / Just Added, Continue, For You, Live Events, Top Watched, and All stay. A group whose count has not been loaded yet stays visible.
  - **Upcoming events** appear **90 minutes before kickoff** (`PRE_EVENT_WINDOW_MS`) to absorb 1-hour provider timezone offsets (e.g., NFHS/regional feeds) without missing early tip-offs.
  - **Completed events** remain visible for at most **30 minutes after scheduled end** (`POST_EVENT_GRACE_MS`) for overtime/wrap-up, and are **hard-hidden at exactly 30 minutes** across the guide, Dummy EPG, search, and cloud API.

### 2. Instant Indexed `24/7 Channels`, Unified `Nutflix` Card & Clean Program Guide
- **`24/7 Channels`:** `CatalogDb` indexes `24/7` channels (`idx_channels_247`) with keyset pagination so opening `24/7 Channels` across 200k+ streams is instant without UI freezes, and exempts untagged 24/7 channels from `"__other__"` country hiding while still filtering out foreign-prefixed 24/7 groups when international is off. When a 24/7 channel has no real listing, the guide, the phone row, the preview, and the player use the channel name with the `24/7` token removed. `Fite TV 24/7 HD` becomes `Fite TV HD`, and `EN 24/7: 'Allo 'Allo!` becomes `EN: 'Allo 'Allo!`. A real listing such as `Face the Nation` stays. A normal channel with no listing still shows **No EPG data**. Dummy listings that only repeat the 24/7 channel name are rewritten the same way.
- **Unified `Nutflix` (18+) Card:** All 18+/adult live groups automatically merge into a single **`Nutflix`** card (`AdultGroup.kt`, safely excluding `Adult Swim`) that is always pinned as the **last card** in Live TV.
- **Program Guide:** On Android TV the live guide is a side-by-side row of channel number, logo, and name next to the EPG timeline. The app asks the cloud API for listings (`GET /api/catalog/epg`) for the channels on screen and matches them on the stored guide id (`epg_channel_id`). The request names those channel ids, up to 40. If the API still returns the whole guide, that download is kept for 3 minutes and the next request is answered from it, keeping only the ids that were asked for. A channel the guide does not answer is remembered for 30 minutes, including after a restart, and the next lookup skips it. A listing that comes back clears that skip. That id map is refreshed when the catalog updates, and a channel that is still missing an id is looked up again. A favorite whose own listing is empty can borrow the matching `USA |` channel listing. The full provider guide download waits until playback is idle. The guide is not marked saved until the device finishes writing it. An unchanged guide is a short stamp check. The app asks again every 30 minutes. The on-screen guide cache keeps the newest channels and drops the oldest ones. A listing already saved on the device is shown as soon as you land on the channel, including a title that is only the channel name when that is what was saved. A row that already has a listing is not asked again. Moving the highlight does not cancel a listing that is already on the way. The first pass reads the rows on screen and a short stretch ahead: 24 channels on a TV, 32 on a phone. A background pass then fills further down, 80 channels on a TV and 64 on a phone, so a later scroll already has listings. That background fill waits while the guide preview or full-screen playback owns the device. A channel with nothing saved asks the provider for that one listing, with a short wait, instead of downloading the whole guide. Channels the provider does not answer are the only ones sent to the cloud guide, and a cloud reply keeps programmes for the channels that were asked for. The guide redraws only the row that changed. A favorite with no listing of its own uses the listing from the one other live channel whose name matches after a leading `USA |` prefix is ignored. A name that matches more than one guide id is left alone. An empty lookup is not saved as **No EPG data**, so the row can fill in when the listing arrives. The worker writes the guide title as the show name, then a season and episode code, then the episode name, when the XMLTV programme has them. The code comes from an on-screen `S02E69`, then from an `xmltv_ns` value, which is zero-based, then from a bare `E69`. The episode name comes from the subtitle, or from the first line of the description when that line is the episode name. A saved title that is only the show name is shown with that first description line when the app draws the guide, the now-and-next line, and the player line. A title that already contains a season and episode, or the ` · ` separator, is left intact and is not shortened at a colon. A listing that just arrived is drawn once. It is not read back from disk and drawn again. Opening a group cleans channel names off the main thread. While the program guide is on screen, that open does not also run the disk pass, the prefetch, and the delayed now-and-next lookup for the same channels. Loading the next page of a group does not read the channels already on screen again. The live preview starts when you press OK on a program, and the next press on that same program opens it full screen. It does not start while the list is still moving, and it does not start from moving the highlight. Switching between the channel list and the poster grid puts back the channels that were already on screen. While a channel is playing, the on-device database keeps a smaller cache, and idle catalog workers exit after they have been quiet. If the API has no listings yet, the saved guide stays on screen. A 24/7 channel keeps that listing, because the show name is the channel name, and the current program shows an episode code from the channel name or the XMLTV subtitle. The guide paints that season and episode, or an episode already held in memory, before it searches the catalog for the episode name. A normal channel with no listing says **No EPG data**. A 24/7 channel with no listing uses the channel name with `24/7` removed. A past program plays the live channel. The guide does not offer catch-up, and it does not say catch-up is unavailable. Event groups still show the event parsed from the channel name. The date and time stay in the guide header. `"Ending in ..."` and `"Up Next"` are not prefixed onto titles. Catalog sync returns `epgChannelId`. The worker reads `epg_channel_id`, then `epg_id`, then `tvg_id`, and it keeps a stored guide id when a later sync leaves that field blank. The catalog cache stays in the API process. Redis is not used.
- **Search (`SearchActivity.kt`):** Searches Live TV, Movies, and TV Shows at the same time. Results are stacked as horizontal rows: Live TV, then Movies, then TV Shows. A section with no matches is left off. Each row scrolls sideways. Live TV still uses the same visibility rule as the guide. Search reads the on-device library, including renamed channel titles. Tapping the favorite star updates that result row.
- **Login, catalog, and playback priority:** The saved Xtream or M3U login stays on the device. Saving the same host and username keeps the same playlist id, so the catalog and guide stay attached to that account. A cloud login that matches the saved account is left alone. Opening the guide asks the provider whether that login is still valid. A rejected login hides the groups, the channels, and the guide, and the screen says **The provider rejected this login. Update the URL, username, and password on the dashboard.** The saved guide is not painted for that rejected account. Saving a login on the dashboard resets that check and starts the catalog pull. Catalog refresh runs at the saved interval, and a second pull waits if one is already running. A dashboard sync also waits while live playback is using the device. While the guide preview or a full-screen channel is playing, guide lookahead, group-count refresh, and other background guide work wait so the picture stays first. Removing the playlist clears the local library and returns to login immediately. Cloud cleanup and VPN or recording shutdown finish after that.

### 3. Embedded LAN Web Dashboard (No WAN Exposure)
- Runs directly on your TV/Android device over your local Wi-Fi (`DashboardHost.kt`), serving the gzipped **Cinema Obsidian & Molten Gold** web UI (`app/src/main/assets/dashboard/index.html`) for managing countries, groups, channel order, favorites, DVR recordings, reminders, TV remote control, and Sources from any phone or laptop on the same network.
- **Sources:** Emby, Jellyfin, Jellyseerr, Music, and Plex are buttons. A button opens a form. Save checks the connection first. A failed check shows the reason in red above Save, and Cancel appears. A saved service returns to the Sources page and shows the connection count, such as **1 Connection**, with Edit. Edit shows the saved name and address and can delete that connection. Emby’s form offers a server username and password or Emby Connect. Plex’s Save shows a code for plex.tv/link and closes after the server accepts it.
- **Multi-Device Management & Config Copy:** View and switch between both your active local TV and offline cloud-synced devices under the same email, edit offline device lineups/favorites directly from the LAN dashboard, remove stale devices (`POST /api/devices/delete`), or **Copy Config to Selected Devices** (`POST /api/devices/clone`) from either the Web Dashboard or the Android app's **Admin Setup Tools**.
- **Double-Layer Adult & Parental Override Protection:** Both the cloud API (`db.js`) and Android client (`AdultGroup.preserveLocalParentalOverrides`) enforce per-device parental overrides — pushing a lineup from an adult-enabled master device can **never** un-hide adult/18+ groups (`__adult__` / `Nutflix`) or clear existing `groupPins` on a restricted target device.
- **Streamlined Layout:** Zero-scroll 4-column Favorites Auto Build, **Live-TV-only** Groups (2-column compact grid with `All Live`, `Sports`, `24/7`, `18+` chips) and Channels (single-line rows with an A–Z Quick Jump strip), and a compact Settings hub that fits cleanly without cutting off bottom cards.
- On the separate cloud API, static WAN dashboard hosting is **disabled by default** (`ENABLE_WEB_DASHBOARD=false`) so the server only exposes `/api/*` endpoints.

### 4. Android code flows

`DeviceForm.androidPath` names the flow. The catalog, guide, and player engine stay shared. The screen flow does not.

#### Set-top box (`tv` APK, active)
- Boxes and sticks: NVIDIA Shield, Onn, Fire TV, and Google TV Streamer. `DeviceForm.isSetTopBox` recognizes those devices.
- The remote layout is the two-rail browse screen. There is no fold watcher.
- A heap of 448 MB or more keeps the full playback and guide path. The Shield heap is 512 MB.
- A heap under 448 MB takes the lighter path: a shorter raw-stream start, the smaller live buffer, the channel still in the guide, and a 20-second group-count cache. The Onn heap is 384 MB.
- An Onn 4K Pro (`SNA` / `jarvis`) uses the Streamlink playback profile. The Shield keeps the player already saved on that box.
- Free memory is not the switch.

#### Android TV (`tv` APK, active)
- A television running Android TV or Google TV uses the same `tv` APK and the same remote layout.
- It is not treated as a set-top box. A Sony or other television panel stays on the Android TV path.
- Playback still follows the heap: 448 MB or more keeps the full path, and a smaller heap takes the lighter path.

#### Android mobile (`mobile` APK, operational and ready to use)
- Phones use the `mobile` APK, the touch layout, and the top Menu button.
- A compact screen is a window narrower than 900 dp. A Note-class phone in portrait or landscape stays on that compact touch layout.
- A phone profile is chosen from RAM and the smallest screen width. A Note-class phone with 6 GB or more of RAM and a smallest width of 400 dp or more is `phone-flagship` and keeps the full playback path. A phone with 3.5 GB of RAM or less, or a low-RAM phone, is `phone-budget` and takes the lighter playback path. Other phones are `phone-mid` and keep the full path.
- Android tablets remain on the TO DO list.
- Live TV on a phone starts on the built-in player. That player opened faster and held a steadier frame pace than VLC on the Note-class and budget phone scans. A later Player card change is kept.
- A budget phone takes the lighter path even when `largeHeap` reports a heap of 448 MB or more. The lighter path is the shorter raw-stream start, the smaller live buffer, and the 20-second group-count cache.
- The phone list shows the channel, what is on now, how far through that program is, and what is next. The shortcut row and the genre row scroll sideways. On a narrow phone the shortcut labels are Setup and Just Added, and Cast leaves the top bar while Back is showing so the group title stays readable.
- Playback opens in landscape unless the phone orientation is locked. Back leaves the player and returns to the list. Swipe-home can still enter picture-in-picture when that setting is on.
- Catch-up stays hidden on the phone list and in the player.

- **Debug beside release:** A debug build installs as Olympus Debug. Its package id ends in `.debug`, so it can sit beside the release app and keeps its own library.
- **Shared engine, separate APKs:** Gradle `formFactor` product flavors (`tv` and `mobile`) share `src/main/` (engine, SQLite, cloud sync, LAN dashboard) while isolating `src/tv/` and `src/mobile/` manifests and `FormFactorBehavior`. `DeviceForm.isTelevision()` / `isTouchPrimary()` resolve at compile time via `BuildConfig.IS_TV_BUILD` / `IS_MOBILE_BUILD`.
- **Set-top and Android TV support (`tv` flavor):** `minSdk = 24`, `armeabi-v7a` + `arm64-v8a` + `x86_64`, GMS-free Cast fallback, and no foldable display listener. The Onn 4K Pro runs the 32-bit `armeabi-v7a` build. Streamlink is packaged with Chaquopy and Python 3.11 so that 32-bit box can install the same APK as the Shield.
- **Mobile layout (`mobile` flavor):** Live `currentWindowMetrics` width checks plus a persistent `OnLayoutChangeListener` on `guideShell` re-span the grids after hinge unfold/fold, rotation, split-screen, or DeX transitions. The mobile APK includes `arm64-v8a`.
- **Zero-Churn Hot Paths & Faster Live Lock-In:** Cached `NameStrip.statusCache` inspections, deduplicated SQLite live-window & EPG helpers (`CatalogDb`), pre-compiled regex constants across `ChannelFailover`, `BrowseVodFilter`, `SearchTileAdapter`, and `FreshFragment`/`FreshActivity`, and Live TV startup that locks in after about `400 ms` (`PlayerBuffers`). After that first second the player stays about **1 second** behind the live edge so the next chunk is already in hand, and can speed up slightly if it falls behind, so the picture does not freeze once the opening burst is gone. Live video uses its own HTTP/1.1 stream client, not the app's HTTP/2 API pool. That stream client asks for a 1 MB receive buffer and turns on TCP no-delay. The guide listings load before that preview stream starts, so the EPG and the video do not fight over the same provider connection. Rebuffer is `2,000 ms`. A large M3U is read one line at a time, and each `#EXTINF` attribute is scanned in that line. Quiet hours are loaded when the app starts, so a later notification does not wait on settings. Catalog and browse batches wait for the writer. Channel-name cleanup keeps the newest names and drops the oldest. A small heap keeps fewer of them. Hiding the app keeps half of the logo cache and clears it only when memory is critical. Info logs are written on a background thread. Error logs are written immediately. Group listings for the channels on screen are one database read. A channel page uses the category index and the group index separately. Event times update by channel id and by guide id, and that guide id is indexed. Group counts are kept until the library changes, and the open group is allowed to paint first. The release build keeps readable names and still runs R8 optimization. The guide, channel list, catalog, and player classes are in the install profile. The on-device dashboard uses a small pool that can go idle, and it looks up the public address when that page asks for it. While the live cloud connection is up, the backup check waits a minute. Poster glow is skipped on a low-memory box.

### 5. Cloud sync (separate API, not in this repo)
- **Fast Ingestion & Smart Sync Diffing (`worker.js`):** Fetches all 6 Xtream endpoints in parallel with native Node 22 `fetch` + timeouts/retries, hashes provider payloads with **SHA-1 sync digests** to skip redundant PostgreSQL writes and cache invalidations when a 15-minute refresh is unchanged, performs **2,500-row** PostgreSQL `UNNEST` bulk upserts across 3 staged commits over persistent TCP keep-alive pools, prunes stale VOD/Series/Categories, and uses **PostgreSQL session advisory locks** (`pg_try_advisory_lock`) so duplicate worker containers never collide.
- **Fast Delivery (`server.js` & `db.js`):**
  - **Zero-DB-RTT Auth Caching:** Caches `ensureAccount` (`accountCache`) and device token hashes (`tokenHashCache`, auto-invalidated on rotation or device deletion) in RAM via `LRUCache`, cutting per-request auth overhead from 2 PostgreSQL round-trips to `< 0.1 ms`.
  - **Low-Memory Non-Blocking Parallel Compression:** Pre-compresses cached catalog snapshots asynchronously in parallel (`Promise.all([gzipAsync, brotliAsync])` on libuv's threadpool) and retains only compressed `br`/`gzip` buffers in RAM (~75% lower cache footprint), skips double-compression on pre-compressed and streaming routes, disables global weak ETag overhead, caches M3U/XMLTV exports for 60s, and serves `ETag` / `304 Not Modified`, `?since=<epochMs>` delta sync, real-time `LISTEN olympus_sync` cache invalidation, and sub-millisecond full-text search via the PostgreSQL GIN index (`idx_cloud_channels_name_fts`).
  - **Proxy-Tuned Keep-Alive & Pool Control:** `httpServer.keepAliveTimeout = 65s` / `headersTimeout = 66s`, configurable `PG_POOL_MAX`, and PostgreSQL TCP keep-alive keep upstream connections warm behind Caddy, Nginx, or Cloudflare.
- **Security by Default:**
  - **AES-256-GCM** encryption at rest for provider passwords & M3U URLs (`CREDENTIALS_KEY`), with automatic startup migration of legacy plaintext rows.
  - **SSRF protection** (`assertSafeProviderUrl`) blocking private/link-local/metadata IPs, plus stream proxy concurrency caps (`MAX_PROXY_RELAYS`, `MAX_CLIENTS_PER_RELAY`).
  - **Zod** request validation, **Pino** structured logging with expanded secret/token redaction, `Cache-Control: no-store` on credential routes, rate limiting, `idle_in_transaction_session_timeout=30000`, non-root Docker user (`USER node`), `cap_drop: [ALL]`, `no-new-privileges:true`, and localhost-only port binding (`127.0.0.1:8443:3000`).

### 6. Tuner, failover, and export (separate API + Android)
- **Multi-Provider Consolidation & Cross-Provider Failover:** Register backup Xtream providers in priority order (`GET/POST /api/providers`, `DELETE /api/providers/:id`). The background worker ingests backup feeds without cluttering the primary guide; if a live channel fails in `PlayerActivity` and no local sibling exists, ClearCast queries `GET /api/channels/:id/alternates` and fails over seamlessly to the matching channel on your backup provider.
- **Filtered M3U & XMLTV Export:** Export your cleaned, lineup-filtered live catalog (respecting hidden groups/channels, custom renames, catch-up tags, and the strict live event window) to any external player via `GET /api/export/playlist.m3u` and `GET /api/export/epg.xml`.
- **Xtream Catch-Up / Archive:** The worker still stores `tv_archive` and `tv_archive_duration` from the provider. When every live stream is `tv_archive` 0, the app does not show catch-up. A past program plays the live channel.
- **HDHomeRun Virtual Tuner Emulation (Opt-In):** Enable `ENABLE_HDHR=true` to expose `/discover.json`, `/lineup_status.json`, and `/lineup.json` so **Plex**, **Jellyfin**, and **Emby** can tune your filtered ClearCast lineup as a virtual HDHomeRun tuner.
- **Shared Stream Proxy with Instant Ring-Buffer Burst & Linger (Opt-In):** Enable `ENABLE_STREAM_PROXY=true` to fan out a single upstream provider connection across multiple household TVs via `GET /api/proxy/stream/:channelId` (SSRF-guarded and backpressure-safe). Each active relay maintains a bounded **1.5 MB MPEG-TS packet-aligned ring buffer** (`PROXY_RING_BUFFER_BYTES`) and a **12-second warm linger** (`PROXY_LINGER_MS`) after the last viewer disconnects — so a second TV joining the same channel or a quick channel flip-back gets an instant burst (~150–300 ms lock-in) using **zero extra provider connections** and **no Redis required** (inspect active/lingering relays at `GET /api/proxy/sessions`).
- **Gluetun VPN Sidecar (Opt-In):** Run `docker compose --profile vpn up -d` to launch the optional `qmcgaw/gluetun` WireGuard/VPN sidecar container configured via `.env`.
- **Recurring DVR Series Rules & In-Progress Playback:** Sync rule-based DVR series schedules (`GET/POST/DELETE /api/dvr/rules`, `LineupClient.DvrSeriesRule`) and play in-progress (`RECORDING`) DVR files directly in `PlayerActivity`.
- **Real-Time Stream Health & Telemetry:** `PlayerActivity` reports throttled fire-and-forget playback lock-in, bitrate, and failover failures to `POST /api/telemetry/heartbeat`; query live household sessions and flaky/dead channels at `GET /api/telemetry/summary` (auto-pruned after 7 days).

### 7. Set-top box and Android TV guide, preview, and New This Week (`app/`)

This section is the active `tv` flow for set-top boxes and Android TV. Both use the two-rail browse screen and the remote. The mobile flow uses a top Menu button and shows the current program and the next one on each live channel.

- **Left rail:** Search, Sports, Live TV, Movies, Shows, Music, Sources, Recordings, Queue, Reminders, Settings, in that order. Up and Down visit every visible item. Moving the highlight does not open the second rail. Right, OK, or a click opens Live TV, Movies, or Shows. Sports, Music, and Sources open their own screens. Queue and Reminders open as their own lists. My Library is not on the rail.
- **Sports:** Sports uses the VesperTV scoreboard. The title is Sports, on a black field with a red glow. A narrow left rail shows All and the league logos (NHL, NFL, CFL, NBA, MLB, NCAAF, WNBA, MLS, EPL, UCL, LaLiga, BUN, SA, and L1). CFL, college football, and the soccer leagues use the logo files that actually exist. Choosing a logo filters the board to that league. The tools are Live now, Today, Standings, My Teams, Highlights, and Networks. Kickoff times and day rows use Eastern time. The page has a hero matchup and day rows. A live game is clickable. Selecting it matches the broadcast network to a live channel, prefers the one whose name includes both teams, shows Airing on that channel, and opens it. If the lineup has no match, the page says no live channel matched the game. Holding a game follows that team. The full board stays in memory for 45 seconds, the leagues download at the same time, and day labels are built once. Game cards update only the rows that changed.
- **Music:** Music follows the VesperTV music screen and does not ask for a login. The title is Music, and the pills are Home, New, and Search. There is no Settings pill and no Navidrome or Subsonic sign-in on this screen. Home and New are YouTube Music cover shelves. On Home, the genres are one sideways row above the shelves. Left and right move through that row, and the focused genre scrolls into view. The row is the full set, from Chill, Christmas, and Commute through Soundtracks and musicals, including when YouTube’s page does not parse. Opening a genre hides the row and shows that genre’s shelves. Each card keeps its artwork: the cover address is read from the card, enlarged, and a song with no address uses the YouTube still. OK on an album opens that album. The album page reads playlist shelves and the song id stored on each row, so a song that is not a watch link still plays. An album that returns no songs stays on the shelves you were looking at and says that album did not return any songs. Playing a song uses that one song. It does not reuse the live TV lineup, and a failure does not send you home as if a live channel died. The player asks YouTube for the VisionOS master playlist, so picture and sound can play together, and shows the cover art until a video track is selected. The referrer is `https://www.youtube.com/`. If the song still does not start, the message says so and says music does not use the TV account. It does not say the provider rejected the stream or that the subscription expired. Those pages stay in memory for 90 seconds. Shelf parsing skips tracking data around the cards. New starts the explore and charts requests together. On a set-top box, the screensaver stays off while a song is playing, and the Home button stops the song. Shelves and song cards update only the rows that changed.
- **Sources:** The screen is a grid of Settings-style tiles: Emby, Jellyfin, Jellyseerr, Music server, and Plex. Each tile shows whether that source is linked. Emby opens two choices, Username and password or Emby Connect. Username and password asks for the server address, username, and password. Emby Connect asks for the account email and password and signs in every server on that account. Jellyfin opens Add Jellyfin plus any Jellyfin servers already saved, and selecting a saved server opens its library. A linked Jellyseerr tile opens search, where a movie request sends that movie and a TV request sends every season. A linked Plex tile opens the library, and an unlinked tile starts the plex.tv/link code. The music tile opens the Navidrome or Subsonic form. A newly saved server is marked Emby or Jellyfin. A server saved before that mark still opens from both tiles until it is signed in again. The LAN dashboard Sources page uses the same sign-ins: each service is a button, Save validates the connection, and a saved service shows its connection count with Edit.
- **Welcome home:** When no section is open, the home clock shows hours, minutes, and seconds and updates every second.
- **Category rail:** Compact text rows. The first category lines up with Search. The selected category name is not repeated above the channel list. Live TV starts with Favorites, then **New / Just Added**. All Channels is not listed. With no saved group order, the rest is A–Z, Catch-up is followed by the local and sports groups (Local ABC through Disney+ Events, then NFL groups), and groups whose name starts with `18+` are last. A group named `_Favorites` (or Favorites / Favourites, with one leading underscore) is not shown on its own. Its channels load in Favorites. Two groups with the same name are shown once, and opening that group includes the channels from both. A Favorites copy with no guide id uses the listing saved for the same stream id. When exactly one other live channel has the same name and a guide id, that listing is used. The guide still does not match by a partial name. Opening Favorites waits until the saved list has been read. Down moves through those channels and does not clear the list. `US Favorites` stays a normal group. A provider group whose name is Catch-up still appears in that A–Z order. Selecting a programme that has already ended plays the live channel. Catch-up playback is not offered. For You, Live Games Now, Recently Watched, and Top 10 are not inserted.
- **Movies and Shows:** The same browse screen as Live TV, with a portrait poster grid instead of the program guide. On a TV the row is five posters across. The title under each poster is three lines, so the name can be read. Phones still choose the column count from the screen width. A category whose name is only a number, such as `58` through `62`, is hidden. Those are provider category ids with a blank name. Live TV groups are not hidden that way. Right from Movies or Shows on the left rail opens that section on its group list. OK or Right on a group leaves that list and focuses the first title in the group. Right at the end of a poster row does not open Jump to. The letter jump is only for Live TV. That key does not open the live program guide. Live TV still uses OK or Right on a group to focus the program that is on now. Selecting a movie or a show opens its page instead of starting playback immediately. The page shows the synopsis as soon as the provider returns it, then replaces that text when TMDB or Watchmode has a fuller one. The score line shows Rotten Tomatoes, Metacritic, IMDb, and TMDB, and leaves out any score that did not come back. Trailer plays inside the app. Back returns to the title page. A title with no YouTube trailer says so. A show lists episodes with a description when the provider or TMDB has one, and the episode list has a fixed height so opening it does not close the app. The episode list is shown as soon as the provider returns it. The synopsis and the TMDB episode names fill in after that. One series request supplies both the plot and the episode list, and a non-empty reply is kept for 30 minutes. While a movie or show library has no saved titles, the group list stays on screen and the title pane says **Loading**. The app then reads movies or series from the Xtream provider, saves them, and fills the groups. Groups are not hidden just because the last count map still belongs to Live TV or only says the whole library is empty. A group with titles stays listed. Opening the app starts that fill after the live refresh check, and opening Movies or Shows starts it again if that bucket is still empty. Every launch opens on Live TV. The last section is not restored. The first time Movies or Shows is opened, Favorites and New / Just Added stay on screen while the saved groups are read. The title pane says **Loading saved movies…** until the rest of the groups arrive. A wait of a second or more is written to the device log, with the movie and show read times and the group counts. A category count or a movie or show download that takes a second or more is written there too.
- **24/7 episode titles:** A 24/7 or CM channel shows `S#E#` and the episode name on the program that is on now. The marker can sit anywhere in the name, including `US | 24/7 | Show | S03E12 | Title`, and the code is still read after the name is cleaned. It comes from `S01E02`, `1x02`, or `Season 1 Episode 2` in that channel’s own name. The guide does not copy another channel’s schedule onto a 24/7 feed. When the name already has an episode, that episode is what the guide shows now, even if a stored listing names a different one. When the name has no episode, the guide shows the show name instead of **No EPG data**. If the provider returns no listing at all, that stand-in title is the channel name with `24/7` removed. `24/7` in the name is not treated as a start time, so opening the group does not stall. Provider groups whose names are 24/7 are not listed on their own, because those channels are already inside **24/7 Channels**. A 24/7 group whose name contains VOD, including `24/7 | Ultimate VOD`, stays its own group.
- **Opening Live TV:** On launch the app checks the saved provider login, then shows **Standby while we grab your data** until the live groups are ready. If the device has no saved library, the catalog pull starts as soon as the process opens, before the guide finishes drawing. Saved groups paint as soon as they are on disk. The spinner stays up while that first pull is still filling an empty library. The group list is built while the welcome clock is on screen, so selecting Live TV does not wait on a database read. Live TV opens with the vertical group list in the saved order beside the channels. The program guide hides that list. A failed category read keeps the last saved group list. A live group is removed only when its visible count is known and zero. Favorites and the other built-in rows stay. The channel table is read once when the group names are built. The open animation is skipped. Groups draw first. The channel list and the program guide start on the next frame. Moving onto a group starts that group’s channels on the next frame. Text rows update in one pass. Live TV, Movies, and Shows keep their category lists in memory until the lineup changes, and a missing group is filled from the category and group indexes. Group counts come from the channel table and do not read the saved guide, so the open group can paint first. Program colors are resolved once. A title is measured once for its width and reused while you scroll. Moving focus repaints that row. Programme cells are built off the main thread before the open group redraws. Channel and programme row ids are a fixed table. Click, hold, and focus listeners are attached once per channel row, and those rows skip the extra baseline measure. While you hold Up or Down and the row heights match, the channel list and the programme list move by the same amount in that frame. On a low-memory box, focus does not scale or raise a shadow, column changes do not animate, and the playing bars do not run a looping animation. Channel, group, fresh, search, sports, music, and episode rows update only the rows that changed. An episode list that keeps the same shows rebinds those rows so the watched marks and the selected season stay current. Down at the end of a loaded page loads the next channels and continues. Up on the first channel stays there. Large groups load 80 channels at a time. A group that lists the same channel more than once still opens, and a guide listing that cannot be read is skipped. Opening a group, including Favorites, scrolls the channel names and the program guide together. The startup tip about holding OK is not shown.
- **New / Just Added:** Opens inside the section you came from. Saved cards are shown as soon as the category opens. The weekly list is movies and series (Watchmode, Sunday through Saturday), matched to the local library. If that weekly match is empty, or Watchmode cannot be read, the category falls back to recent titles already in the local library so Movies and Shows still have cards. A series is listed when the show is in the library. It does not download every episode list before the cards appear. Movies keeps movies. Shows keeps series. Live TV has no weekly live premieres, so that category shows **Nothing new releasing this week**. Movies or Shows show that same message only when that section has no weekly match and no fallback library titles. A premiere title that matched nothing, and a movie or show id that is not playable in the library, are remembered for 20 hours so the next open does not look them up again. A new library stamp clears that memory. The library title and the Queue / New / Reminders pills stay hidden on this path. Back returns to the guide. Opening Movies or Shows starts that weekly lookup in the background.
- **Posters:** Movie and show groups are five across on a TV, with a three-line title under a 2:3 poster. New this week uses the same poster shape, with the title and premiere line underneath, a focus ring, and a small episode-count badge when the source includes one. The green TV badge is not shown. A rating badge is a real rating. Select opens the title page.
- **Series episodes:** A widescreen still with the runtime on the image, the episode name as the title, one line such as `S6:E1 · 51 min · Dec 8, 2026`, then the synopsis. Select the row to play. Season chips run left to right from Season 1 to the latest. Left moves earlier, Right moves later, and the selected chip scrolls fully on screen. Down enters that season’s episodes. Up from the first episode returns to the selected season. The show page uses this same episode name, metadata line, and fully visible season chip on the phone and on the set-top box. Season chips and episode rows update the rows that changed.
- **Phone navigation:** Phones have no bottom bar. Menu in the top bar opens Search, Sports, Live TV, Movies, Shows, Music, Sources, Recordings, Queue, Reminders, Settings, and About. Each live channel row shows what is on now, how far through it is, and what is next. The shortcut chips and the genre chips scroll sideways, and the last channel stays above the gesture bar. The 220dp set-top rail is not shown on a phone.
- **Live programs:** From a Live TV category, Right or OK focuses the program airing now on the first listed channel. Up stays on the first channel. Down continues through every channel in the group, loading the next page at the end. Left stays in the guide once you are on the current half-hour. Right walks the schedule. The guide window is six hours, about two hours fit on screen, and Right continues through the schedule up to 12 hours ahead. OK on a program starts the preview, and the next OK on that same program opens it full screen. The preview does not start while a list is moving. When the next channel already has a stream address, playback starts before the guide, Watch Next, and scrobble work. Stream headers are read once and reused. Neighbor channels warm DNS for the stream host and do not open those live streams. The login screen still asks for the Xtream URL, username, and password. After that login succeeds, the cloud catalog carries each Dispatcharr channel UUID. Live playback then uses `/proxy/ts/stream/<uuid>` on that host, and a silent or failed start asks the cloud to walk to the next upstream. The device does not log into the Dispatcharr admin API, and the end user is not asked for an API key. In both Dispatcharr cases the player stays on that host and does not hop off to the provider. When some other host answers a live open with a redirect to the provider, `LiveHop` follows that hop before playback starts, waits up to 220 ms for the result, keeps the provider address for 25 seconds, and warms DNS for the provider host. The player then opens the provider address directly. Neighbor host warming waits until the first frame and does not open those streams. Hop logs keep the host and a redacted path, and they do not write the username or password. Full-screen live playback uses the in-app VLC player by default (libVLC 3.7.8). Hardware video decode stays on and direct rendering stays off, so VLC presents each frame on its own clock. Dolby audio stays on VLC's audio output instead of the hardware audio decoder. The built-in player is detached while VLC is on screen, so it cannot start a second picture or a second soundtrack. Settings, on the Playback Engine tab, has a Player card. It opens on VLC, except an Onn 4K Pro opens on Streamlink. The other choices are Built-in, Streamlink, and FFmpeg. Built-in is the existing Media3 hardware decoder. Streamlink opens the channel in the on-device Streamlink bridge and plays the local restream. FFmpeg decodes the picture in software through NextLib. Leave the channel and open it again after changing that card. The guide preview stays on the built-in player. VLC no longer drops or skips late frames. It draws through `VLCVideoLayout`, requests audio focus, plays on Android AudioTrack, and selects an audio track when none is selected. While VLC is on screen, the built-in player is released and the second pane stays off. A raw `.ts` file plays at normal speed. The built-in player holds 1,200 ms of that file before the clock starts, and 1,500 ms after a stall, so the first late packet does not freeze the picture. A box whose app heap is under 448 MB holds 800 ms before the start and 900 ms after a stall. VLC keeps 2,500 ms of live cache. The transport-stream reader uses one program map and searches four times the usual timestamp window. A frame is kept unless it is more than 80 ms late. The decoder is not told to drop a late input frame. When Auto frame rate is on, Built-in, Streamlink, and FFmpeg ask the display for the matching refresh rate, including 59.94 Hz, for live and on-demand playback. VLC does not make that display switch. The switch is used only when it can happen without a visible jump, and it is cleared when the player closes. While full-screen playback is open, the guide preview and search preview stay off so a second decoder does not start. An Xtream or Dispatcharr live address that ends in `.m3u8` under `/live/` is started as the matching `.ts` file, because that address is not a playlist. A real `.m3u8` playlist is left alone. It starts in about a second and stays about 1 second behind the live edge so the next chunk is already in hand and the picture does not freeze after the first few seconds. A `.ts` address does not use that live offset, and it does not change speed to catch the live edge. On a low-memory box, and on a box whose app heap is under 448 MB, the live buffer starts sooner and stays smaller. A heap of 448 MB or more, including the Shield at 512 MB, keeps the full playback path. Free memory is not the switch, because two boxes can have nearly the same free memory and different heaps. The program listings load before the preview stream starts, so the EPG and the video do not share the same provider connection. A failed first XMLTV pull is retried, and an empty playlist reload does not wipe a guide that already loaded. The vertical group list stays beside the channels and is hidden in the program guide. Each drawn row is kept for that minute and that guide window, so scrolling does not rebuild titles or repaint the other rows. The channel names on the left and the programs on the right stay on the same row in every live group, including Favorites. They stay locked after watching a channel, after Settings, and when the preview spacer or row height changes. If layout is still settling, the lock is tried again until the first visible name and the first visible program are the same channel. The left channel list stays below the preview after Settings and after watching a channel; the spacer is measured from the preview and guide header, not from a zero height leftover from Settings. Opening a channel does not show a remote-control tip. Every live group, including NHL and ESPN+, keeps its channels when the name or the guide says no event, including names cleaned up in Dispatcharr. A channel is hidden only when its name gives a real start time and that event has ended or is not due yet. The guide never removes rows after they are drawn. When a refresh finds that a channel was renamed at the source, that row and its guide cell change to the new event without leaving the group. The program comes from the saved guide by `epg_channel_id`, then the short guide, then a timed event in the channel name. A past program plays live, with no catch-up prompt. Live video and the guide download stay on their own HTTP/1.1 clients. The cloud API client uses HTTP/2. A placeholder is not kept. A listing that is only the channel name is skipped on a normal channel and kept on a 24/7 channel. A Dispatcharr **No Event** block does not cover a real programme. A normal channel with no listing stays in the list and shows **No EPG data**. A 24/7 channel with no listing shows the channel name without `24/7`. The startup remote-control tip is not shown.
- **Preview:** In the live guide the preview sits above the program grid. The video is on the left and a shorter channel-and-title card is on the right. It plays with sound, using the same stream headers, HTTP/1.1 client, and live offset as full-screen playback. A raw `.ts` preview plays at normal speed. The preview uses the same playable address, so an Xtream live `.m3u8` starts as `.ts`. On a low-memory box, and on a box whose app heap is under 448 MB, the preview is the channel still, so browsing does not open a second video decoder. A heap of 448 MB or more still starts the live preview. The video is a normal view, and the surface is detached when you change channel, hide the preview, or leave the screen, so the previous frame does not stay in the top-left corner. A spacer above the channel list is measured from the preview height plus the guide header, so the first channel lines up with the first guide row. After Settings hides the preview, coming back to Live TV shows it again and retries that spacer until the preview has a real height, so the names do not jump to the top of the screen. Scrolling to the last channel and back up keeps each channel on the same row as its guide. If one list reaches the end first, the other is pulled to that row. Returning from full screen, opening a group again, or coming back from Settings scrolls both lists to the same channel. Phones do not show this strip. Back from a live full-screen program on the set-top box keeps that program playing in the preview. After five seconds with no key press it returns to full screen. A key press restarts the wait, and moving through the guide does not swap the preview while that hold is on. Phones do not do this.
- **App stack:** AGP 9.6.0-rc01, Kotlin 2.5.0, Gradle 9.9.4, Media3 1.11.2, libVLC 3.7.8, Chaquopy 17.2.0 with Python 3.11, Streamlink 8.7.0, NextLib Media3 FFmpeg, Coil 3.7.0, OkHttp 5.5.1, ConstraintLayout 2.2.2, SwipeRefreshLayout 1.2.0, MediaRouter 1.9.1, Cast framework 23.0.0, SMBJ 0.15.0. `compileSdk` 37.2, `targetSdk` 35, `minSdk` 24. App version 0.3.77. The TV release APK is signed with v1, v2, and v3 so a Shield or Fire TV installer accepts it.

### 7a. Android mobile devices (`mobile` APK)

This is the operational phone flow, and it is ready to use. It uses the same catalog, guide, and player engines as the television APK. The screen is built for touch. Android tablets remain on the TO DO list.

- **Devices:** A phone installs the `mobile` APK. A window narrower than 900 dp uses the compact touch layout. That includes a Note-class phone in portrait and in landscape.
- **Top bar:** Menu, the section or group title, Search, and Cast. Opening a group adds Back. On a window narrower than 400 dp, Cast steps aside while Back is showing so a title such as Favorites stays readable. Settings and About stay in the Menu list on a compact phone.
- **Groups:** Live TV opens on the group cards. Favorites, 24/7 Channels, and Nutflix stay on that list. The shortcut chips are Setup, Queue, Just Added, Reminders, and Parental. The genre chips are All, Sports, News, Locals, Entertainment, and the rest of that row. Both rows scroll sideways when a chip sits past the edge. The group cards paint the name and count first. Channel logos and the Now line load after that first paint.
- **Live rows:** Each channel shows the logo, the name, the program on now, a progress bar, and the next program. The listing is read from the saved guide by the channel id and the guide id. A saved listing paints immediately. A row that already has a listing is not fetched again. The phone list asks for 80 channels at a time and keeps filling 80 rows past the last visible channel. A live group page is 200 channels. A 24/7 row with no listing shows the channel name without `24/7`. A normal row with no listing stays in the list.
- **Insets:** The top bar clears the status bar. The last channel and the last group card stay above the gesture bar.
- **Playback:** Live TV and movies open in landscape unless the phone orientation is locked. The overlay shows the channel, the current program, and the next program. Back returns to the list. Swipe-home picture-in-picture stays off until that setting is turned on. Catch-up is not offered.
- **Back:** Back from a channel list returns to Groups. Back from Groups leaves the app. Episodes has a Back button. A pull-to-refresh spinner stops if another catalog pull is already running.
- **WireGuard streams:** After login, the phone enrolls with the cloud API and sends stream hosts through a WireGuard VpnService tunnel. Catalog, guide, and the cloud API stay on the normal connection. Android asks once to allow that VPN. Other apps stay on the normal network. Playback uses the phone kernel TCP stack and the ordinary HTTP client. Live playback stays on MPEG-TS, including a Dispatcharr `/proxy/ts/stream/` address. The phone asks Dispatcharr to start that stream 12 seconds behind live. It holds 8 seconds before start, then keeps filling to 20 seconds and keeps reading for the whole watch so the server buffer does not expire. After a stall it waits until 10 seconds are back. Catalog, UUID, and playlist refresh wait until fullscreen playback ends. While the first picture is waiting, the player shows a spinner and “Buffering video will start shortly”. The phone reads catalog, UUID, play, and guide data from `/api/mobile`. The television APK does not use this path.
- **Profiles:** `PhoneProfile` reads RAM and the smallest screen width. `phone-flagship` is 6 GB or more of RAM and a smallest width of 400 dp or more. `phone-budget` is a low-RAM phone, or 3.5 GB of RAM or less. Every other phone is `phone-mid`. Phones start live TV on Built-in. The budget profile takes the lighter playback path. The Player card can still change the engine, and that choice is kept. After two failed recoveries the phone recreates the hardware player, then uses software decode only if that retry still fails.
- **Images:** A phone that is not low-RAM keeps a 48 MB logo and poster disk cache.
- **Build:** `:app:assembleMobileRelease` builds the phone APK. `:app:assembleMobileDebug` builds Olympus Debug, which installs beside the release app. The mobile APK includes `arm64-v8a` and the phone runtime packages: Media3, Cast, Coil, VLC, NextLib FFmpeg, Chaquopy Streamlink, SMBJ, and BouncyCastle. Streamlink stays in the APK as an optional Player card choice.

### 7b. Windows and OSX computers (`desktop/`)

This is the computer app. It is named Olympus IPTV and uses the same Olympus logo as the Android and Apple apps. The window has a login card, a left rail, a group list, a channel list, and an in-app player. Setup steps are in [Start here](#start-here) and in [`desktop/README.md`](./desktop/README.md).

- **Login:** Email, playlist URL, username, password, and ZIP. The end user is not asked for an API key. The computer registers with the cloud API, saves the provider login, and then reads catalog, play, and guide data from `/api/desktop`. If those desktop routes are not on the live API yet, the app falls back to `/api/mobile`. The set-top box endpoints stay unchanged.
- **Speed:** The saved catalog paints from disk first. Search runs against that in-memory catalog. Catalog refresh waits while a title is playing. Clicking a title stops the previous stream, starts the new stream, and opens the player without waiting for extra channel warming.
- **Live TV:** Live channels open the Dispatcharr `/proxy/ts/stream/<uuid>?behind_seconds=12` address. The catalog already carries the channel UUID, so playback starts without a second lookup. The player begins as soon as the first picture is ready and keeps reading so the buffer can stay ahead of playback.
- **Movies:** A movie click starts that movie in the same player. MP4 movies use the computer video player. MKV and other movie files are remuxed with FFmpeg.
- **Shows:** A show click opens the episode list. An episode click starts that episode. **Back to shows** returns to the show list.
- **Player bar:** While the first picture is loading it shows **Buffering video will start shortly**. The bar shows the channel or title, the current program, and that program's start and stop time, plus Play/Pause and Full screen.
- **Start on OSX:** `cd desktop && npm install && npm start`.
- **Start on Windows:** `cd desktop && npm install && npm start`. Build a Windows installer on Windows with `npm run pack:win`.

### 8. Universal Apple App — iPhone, iPad & Apple TV (`apple/`)
- **Single Shared SwiftUI Codebase:** `apple/` builds both **`ClearCast-iOS`** (universal iPhone + iPad with adaptive `NavigationSplitView` sidebar on iPad and tab bar on iPhone) and **`ClearCast-tvOS`** (Apple TV with Siri Remote focus navigation).
- **Full Cloud Sync & Feature Parity:** Connects to the separate cloud API for Live TV (with `24/7 Channels`, unified `Nutflix` 18+ card pinned last, and 90m/30m event windows), Movies, TV Shows, server-side GIN search, AirPlay + automatic cross-provider failover (`/api/channels/:id/alternates`), telemetry heartbeats, **Copy Config to Other Devices**, and **double-layer local Adult/PIN parental override protection** (matching Android's `GroupLock` FNV-1a PIN hash). Opening the app starts that sync even when live channels are already on screen. The standby screen says **Standby while we grab your data**. Sync waits while a channel is playing.
- **Apple Performance & Reliability Optimizations:**
  - **O(1) Pre-Indexed Channel Buckets (`CatalogIndex.swift`):** Pre-builds `LiveCatalogIndex` (applying `groupOrder`, `hiddenGroups`, `groupNames`, `channelNames`, `channelOrder`, `24/7 Channels`, and `Nutflix` pinned last) plus `moviesByCategoryId` / `seriesByCategoryId` maps only when data changes, eliminating linear scans across 10k–50k+ streams during SwiftUI redraws.
  - **HTTP `ETag` / `304 Not Modified` + Instant Disk Cache (`CloudApiClient.swift`, `KeychainStore.swift`):** Persists catalog snapshots in `Library/Caches/ClearCast/` so cold launches render Live TV, Movies, and TV Shows immediately while sending `If-None-Match` headers to skip redundant downloads and JSON decoding whenever the cloud catalog hasn't changed.
  - **Memory-Bounded Image Cache (`ImageCache.swift`):** Replaces uncached SwiftUI `AsyncImage` with an `NSCache` (180 items / 32 MB RAM cap) + 50 MB disk `URLCache` (`CachedMediaImage`) for flicker-free 60/120fps scrolling of channel logos and movie posters on iPhone, iPad, and Apple TV.
  - **Debounced Cancellable Search (`SearchView.swift`):** Debounces live typing by 300 ms and cancels stale in-flight requests automatically.
  - **Hardware Mute Bypass & Instant Dead-Stream Failover (`PlayerView.swift`):** Configures `AVAudioSession` (`.playback` / `.moviePlayback`) so audio plays even when the iPhone silent switch is on, tightens `preferredForwardBufferDuration` to `1.2 s` for faster Live TV lock-in, and observes both `AVPlayerItem.status == .failed` (immediate dead-link failover) and `AVPlayerItemFailedToPlayToEndTime` (mid-stream drop failover).
- **Zero Impact on Android Studio:** Gradle completely ignores `apple/`, so Android `tv` and `mobile` flavors remain untouched.

---

## Android setup details

The short Android steps are in [Start here](#start-here). Use this section when you are building from Android Studio.

1. Open the cloned repo in Android Studio (JDK 17 / Android Studio JBR). Pick `tvRelease` for a set-top box or Android TV, or `mobileRelease` for a phone. Streamlink is built with Chaquopy and Python 3.11, which is what lets the same TV APK install on the 32-bit Onn.
   ```powershell
   # Windows PowerShell. Check the tv flavor and the mobile flavor.
   $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
   .\gradlew.bat :app:gzipDashboardHtml :app:testTvDebugUnitTest :app:testMobileDebugUnitTest :app:compileTvReleaseKotlin :app:compileMobileDebugKotlin
   ```
2. Build the set-top box and Android TV APK (auto-copied to `Downloads` as `olympus-iptv-tv-<ver>.apk`):
   ```powershell
   .\gradlew.bat :app:packageTvRelease
   ```
   The phone APK is `:app:assembleMobileRelease`. A debug phone build installs beside release as Olympus Debug.
3. Add your playlist on the set-top box, Android TV, or phone, or open the **LAN Dashboard URL** shown on screen from any browser on your home Wi-Fi.

The Android `tv` app can also run without the cloud API. In that standalone mode it reads the Xtream or M3U playlist on the device and serves the LAN dashboard on home Wi-Fi.

---

## Cloud API connection

The cloud API is a separate project. It is not in this repository. The apps only talk to it.

1. Copy `local.properties.example` into your local gitignored `OlympusIPTV/local.properties`.
2. Set `portal.cloudUrl` and `portal.apiKey`.
3. Rebuild or restart the app you are using. Catalog and guide calls send that key as `X-Olympus-Api-Key`.

When you log in on a TV, phone, or computer, the app registers the playlist with the cloud API and then reads the catalog and guide from that API.

---

## Apple setup: iPhone, iPad, and Apple TV

Apple binaries (`.ipa`) must be compiled with **Xcode on OSX**. Android Studio cannot compile Swift/Apple targets. You have two paths:

### Path 1 — Automatic Build via GitHub Actions (No Mac Needed)
1. Push your repo to GitHub. The workflow in `.github/workflows/apple-build.yml` automatically runs on `macos-latest` whenever `apple/**` changes (or via **Actions → Run workflow**).
2. It runs `swift test` on `ClearCastCoreTests`, generates `ClearCastTuner.xcodeproj` via **XcodeGen**, and uploads unsigned `.ipa` artifacts (`ClearCastTuner-iOS-iPadOS-unsigned.ipa` and `ClearCastTuner-tvOS-unsigned.ipa`).
3. Download the `.ipa` artifact on Windows and sign/install it onto your iPhone, iPad, or Apple TV using **Sideloadly** or **AltStore** (or sign/upload to **TestFlight** with an Apple Developer account).

### Path 2 — Local Build & Sign on a Mac with Xcode
```bash
cd OlympusIPTV/apple
swift test                    # Run ClearCastCore unit tests
brew install xcodegen         # One-time install
xcodegen generate             # Generates ClearCastTuner.xcodeproj
open ClearCastTuner.xcodeproj # Select your Signing Team, pick ClearCast-iOS or ClearCast-tvOS, and Run / Archive
```

---

## Keeping Your Fork & Secrets Safe

- **Never commit** `.env`, `local.properties`, `*.jks`, `*.keystore`, `*.pem`, or `*.key`.
- Rotate `CREDENTIALS_KEY` and `PGPASSWORD` before exposing any server to the internet.
- Keep `BIND_HOST=127.0.0.1` and `ENABLE_WEB_DASHBOARD=false` unless you intentionally configure TLS + authentication in front of your server.
- Enable **GitHub Secret Scanning & Push Protection** in your repository settings before pushing.

---

## Revision History & Changelog

For the complete version-by-version release notes (**0.2.83 through latest**), see [**`CHANGELOG.md`**](./CHANGELOG.md).

### 0.3.77

- Phone live playback keeps reading the stream for the whole watch, so the download does not pause after the reserve is full.
- Windows and OSX computers get a desktop app with playlist login, groups, channels, live playback, movies, and show episodes.

### 0.3.76

- Phone catalog refresh waits until fullscreen playback ends. Live playback starts 12 seconds behind the Dispatcharr live edge and keeps a 20 second reserve.

### 0.3.75

- Phone live playback treats a Dispatcharr proxy stream as raw MPEG-TS, holds 8 seconds before the first picture, and keeps guide work paused until the 10 second reserve is full. The player shows a buffering spinner until the video starts.

### 0.3.74

- The phone uses new mobile cloud endpoints for catalog, Dispatcharr UUIDs, play addresses, guide rows, and next-stream. The set-top box endpoints stay the same. Until those mobile routes are on the live API, the phone falls back to the existing catalog and guide routes. Phone live playback holds 8 seconds before the first picture.

### 0.3.73

- Phone live playback starts after 3.5 seconds and then keeps a 10 second reserve. After a stall it waits 5.5 seconds. The tunnel stays up while a channel is playing, and opening a channel warms that stream host first. If the saved Dispatcharr UUID map is empty, the phone pulls the live cloud catalog again.

### 0.3.72

- Live playback uses the Dispatcharr UUID from the cloud catalog. The device does not ask for a Dispatcharr API key.

### 0.3.71

- Phone WireGuard carries only stream hosts. Catalog, guide, and the cloud API stay on the normal connection.
- Phone live playback holds 3.5 seconds before start and 3 seconds after a stall. The tunnel MTU is 1420.
- Dispatcharr login is retried so live playback can stay on the proxy URL. Guide work pauses when a channel is tapped.

### 0.3.70

- Phone streams run through Android VpnService WireGuard, so playback uses kernel TCP and the ordinary HTTP client.
- Android asks once to allow this app VPN. Other apps stay on the normal network.
- Phone live playback stays on MPEG-TS after an HLS playlist started and then rebuffered.

### 0.3.69

- Phone live playback pauses guide pages and shelf fetches until the picture is up, and skips neighbor stream warming on the tunnel.
- Tunnel TCP tracks the send window and retransmits lost segments. Built-in HTTP live opens the tunnel directly.

### 0.3.68

- The phone stream tunnel keeps a byte ring, holds out-of-order packets, caches DNS, and keeps the handshake warm.
- Phone playback starts the tunnel and Dispatcharr check together, and a ready tunnel uses the shorter live start hold.
- Guide refresh asks for the saved live channel IDs and does not fall back to a full guide pull when those IDs return empty.
- The cloud API pages large VOD and series reads, stores compressed catalog snapshots, and compresses catalog delta replies.

### 0.3.67

- After login, the phone enrolls a WireGuard peer with the cloud API and sends streams through the in-app tunnel. The device VPN stays off.
- Phone live playback stays on the Dispatcharr proxy address. Auto frame rate can match the TextureView player. A 502, 503, or 504 retries quickly.
- Back from live TV keeps the player running and shows a now-playing bar. Opening that bar resumes the same player.
- Guide writes skip an unchanged listing. A row that already covers now and the next 30 minutes is not fetched again.
- On Wi-Fi, a reachable private host is used when the playlist also has a public host.

### 0.3.66

- The mobile flavor keeps the phone runtime packages, including Media3, Cast, VLC, Streamlink, and FFmpeg.
- Phone Back from Groups leaves the app. Pull-to-refresh no longer sticks, and Episodes has a Back button.
- Large phone groups paint names first, then logos and listings. Search opens from the saved playlist and updates only changed rows.
- Live playback starts on the cached hop. Phone swipe-home picture-in-picture stays off until it is turned on.
- A saved WireGuard profile sends phone streams through an in-app tunnel. The device VPN stays off.

### 0.3.65

- The phone live list fills EPG 80 channels at a time and keeps reading 80 rows past the screen.
- Phone live groups page 200 channels at a time, including large groups.
- Phone group cards paint the name first, then logos and the Now line.
- A 4-core phone with about 4 GB of RAM keeps the full playback path.
- Phone logo and poster disk cache is 48 MB.
- Login shows Standby while we grab your data, then opens the saved session.
- After two failed recoveries the phone retries the hardware player before software decode.
- The mobile APK ships `arm64-v8a`. Streamlink stays available as an optional engine.

### 0.3.64

- Neighbor channel warming no longer opens the next or previous live stream. Only the channel on screen uses a stream.
- The player wait badge says Requesting stream, Pulling stream, or Filling buffer instead of Connecting.

### 0.3.63

- Live TV no longer shows the last played channel card.
- The first live open reloads a rejected stream with a fresh address.

### 0.3.62

- A targeted cloud guide ask that returns no listings pulls the full guide once and serves the visible rows from that cache.
- A rejected device token is replaced and retried. If the replacement is refused, cloud guide asks pause for 30 seconds instead of retrying in a storm.
- The 80-id cloud lookup uses the same stream and guide keys as the full guide, including lowercase ids.
- Movies and Shows group counts are cached for the current library stamp, and overlapping counts share one query.

### 0.3.61

- Guide lookahead, paged cloud guide fetches, favorite prefetch, and guide-id lookups ask for 80 channels at a time.
- A cloud miss asks the provider for at most 12 short listings, and those requests still share the existing four-at-a-time gate.
- Saved guide reads use a small pool of database connections, so a channel page does not wait on one guide thread.
- Opening a live group reads the category id and the group name in one page query.
- Live group counts wait until the open channel page finishes, so the first rows paint first.
- Search skips the slow contains scan when the full-text index already found matches.
- Channel zap looks up a missing stream address in one catalog read.

### 0.3.60

- Opening the app starts the catalog pull immediately when the device has no saved library, and the screen says **Standby while we grab your data** until the live groups are ready.
- The live guide paints the rows on screen first, then fills further down on a background thread: 24 channels ahead on a TV, 32 on a phone, then 80 or 64 more in the background.
- A saved listing paints as soon as the row is on screen. A channel that already has a listing is not asked again.
- Live preview and full-screen playback hold the device. Guide lookahead, group counts, dashboard sync, and other background guide work wait until that playback ends.
- Search shows horizontal Live TV, Movies, and TV Shows rows. A section with no matches is left off.
- A 24/7 channel with no real listing uses the channel name with `24/7` removed. A real 24/7 listing stays. A normal channel with no listing still shows **No EPG data**.
- Xtream login stays on screen. The cloud catalog carries each Dispatcharr channel UUID, so live playback uses the Dispatcharr proxy address and a silent start asks the cloud to walk the next upstream. Dispatcharr live opens stay on that host. Other hosts still resolve a provider redirect before playback starts, cache that hop for 25 seconds, and log the hop without the username or password.
- The saved provider login is kept when the same host and username are saved again. A rejected login hides the guide and the listings instead of showing another account’s data.
- Catalog refresh does not start a second pull while one is already running. Removing the playlist returns to login immediately.
- Movie and show groups whose names are only numbers stay hidden. New / Just Added falls back to recent local library titles when the weekly match is empty or Watchmode cannot be read.
- The built-in player holds 1,200 ms of a raw live file before it starts, and 800 ms on a heap under 448 MB. VLC keeps 2,500 ms of live cache.
- The TV release APK keeps v1 signing so Shield and Fire TV installers accept it.
- On Apple, launch syncs even when live channels are already cached, shows the same standby screen, and waits to sync while a channel is playing.

### 0.3.59

- Android mobile is an active flow again. The `mobile` APK runs on a phone, tablet, or foldable. The architecture diagram shows that device path beside the set-top box and Android TV paths.
- A phone picks `phone-flagship`, `phone-mid`, or `phone-budget` from RAM and the smallest screen width. Live TV starts on the built-in player. A budget phone takes the lighter playback path. A later Player card change is kept.
- A tablet picks `tablet-flagship`, `tablet-mid`, or `tablet-budget` the same way. Landscape keeps the rail and the group list. Portrait uses the compact touch layout. A budget tablet takes the lighter playback path.
- A compact phone keeps the touch layout in portrait and in landscape. Each live row shows the current program, the progress through that program, and the next program. The shortcut row and the genre row scroll sideways. Back from playback returns to the list.
- Local diagnostic `.py` scripts stay out of the repository. The only tracked Python file is `app/src/main/python/stream_bridge.py`.
- The catalog refresh default is 15 minutes when no interval has been saved. The choices start at 15 minutes, then 30, 60, 120, 360, 720, and 1440. A box that already saved another interval, including 60 minutes, keeps that saved value until OK on the Refresh interval cycles it to 15 minutes. Opening the app uses the saved catalog when the interval is not due. A metered network still skips the pull. The shorter default is so a sports group can be pulled while a game is inside the 90-minute window before kickoff. The group itself still appears only after a pull that includes a channel inside that window. A channel that stays `NO EVENT` until the provider renames it still waits for that rename.
- Movies and Shows load even when the cloud catalog saved the category names and no titles. If the saved movie bucket or the saved series bucket has zero titles, the app shows **Loading** in the title pane and reads that library from the Xtream provider, then saves it on the device. The spinner is the existing library status on the title pane. Groups stay visible while that load is running. They also stay visible when the count map has no movie or show category ids in it, which is what happened when a live-only count was still in memory. A later count still hides a group that truly has zero titles.
- OK and Right on a movie or show group move into that group's titles. They no longer clear focus and fall back to the left rail. The live-guide open path is only for Live TV. If the titles are still loading, focus stays on the group and moves to the first title when the page arrives. If the wait ends with nothing to show, focus is released so the remote can move again. Giving up on a focus retry also releases that hold, so a failed open cannot trap the remote on the left rail.
- Music does not ask for a username, a password, or a Navidrome or Subsonic address. The Music screen is YouTube Music, the same way VesperTV plays music, and the Settings pill that opened the music-server form is gone. A Navidrome or Subsonic server can still be added from Sources. It is not required to browse or play Music.
- OK on an album opens the album instead of playing the cover. Album pages read `musicPlaylistShelfRenderer` shelves and the song id on `playlistItemData`, so a row that has no watch link still has a song. An album with no songs keeps the shelves already on screen and says that album did not return any songs. It does not wipe the library and say no albums came back.
- Playing a song queues that one song as video on demand. It does not keep playing the live lineup. A player error on music shows that the song did not start and that music does not use the TV account. It does not run the live reconnect path, and it does not say the provider rejected the stream or that another device is using the account or the subscription expired. Playback sends the user-agent of the YouTube client that returned the audio and uses `https://music.youtube.com/` as the referrer, so a YouTube address is not fetched with the IPTV user-agent.
- A saved listing shows as soon as you land on the channel. A title that is only the channel name still shows when that is what was saved.
- Moving the highlight does not cancel a listing that is already on the way.
- A channel with nothing saved asks the provider for that one listing, with a short wait. The whole guide is not downloaded for that row.
- Only the channels the provider does not answer are sent to the cloud guide. A cloud reply keeps programmes for the channels that were asked for.
- A listing that just arrived is drawn once. It is not read back from disk and drawn again.
- The guide redraws only the row that changed.
- Opening a group cleans channel names off the main thread. The same cleanup on the half-minute clock also runs off the main thread.
- While the program guide is on screen, opening a group does not also run the disk pass, the prefetch, and the delayed now-and-next lookup for those same channels. A channel that already has a listing is not asked again.
- The next page of a group uses its own place in the list and skips channels already on screen.
- Switching between the channel list and the poster grid puts back the channels already on screen. It does not reload the group or jump to the top.
- OK on a program starts the preview. The next OK on that same program opens it full screen. The preview does not start while a list is moving, and it does not start from moving the highlight.
- A 24/7 channel shows the episode from its own name and does not borrow another channel’s schedule.
- Groups with the same name are listed once, and opening that group includes the channels from both.
- A Favorites copy uses the guide from the same stream id. When exactly one other live channel has the same full name and a guide id, that listing is used. The guide still does not match a partial name.
- Guide colors, titles, and row ids are prepared ahead of the draw. Channel, group, programme, fresh, search, sports, music, and episode rows update only the rows that changed.
- A raw live file stays at normal speed. An Xtream live address that looks like a playlist is started as the `.ts` file. A real playlist stays one second behind the live edge on its own HTTP/1.1 client.
- Opening Movies or Shows reads the saved groups, and a wait of a second or more is written to the device log.
- While a channel is playing, the on-device database keeps a smaller cache. Idle catalog workers exit after they have been quiet. Coming back to the guide restores the larger cache.
- Login, logs, playlist parsing, quiet hours, and expired guide rows stay off the main thread.
- The guide request names the channel ids on screen, up to 40. A full guide reply is kept for 3 minutes and reused for the next request. A channel the guide does not answer is skipped for 30 minutes, including after a restart.
- The guide paints a season and episode from the channel name, or from a listing already in memory, before it searches the catalog for the episode name.
- New / Just Added shows the saved cards first. A premiere title or library id that matched nothing is remembered for 20 hours.
- A show page lists the episodes as soon as the provider returns them. The synopsis fills in after that.
- A debug build installs beside the release app as Olympus Debug.
- A raw live file waits for 1,200 ms of media before it starts, and for 1,500 ms after a stall. A box with an app heap under 448 MB waits 700 ms and 900 ms. The Shield heap is 512 MB, so it stays on the 1,200 ms path. The raw file stays at speed 1.0. The stream socket uses a 1 MB receive buffer. A video frame is dropped only when it is more than 80 ms late.
- A heap under 448 MB uses the smaller live buffer, shows the channel still in the guide, and keeps the live group counts for 20 seconds. The first guide shelf pass on that box clears the remembered empty lookups and asks again. A later pass remembers a channel the guide does not answer.
- At the start of a shelf pass the app clears the remembered empty guide lookups once. A guide download that fails, including a rejected credential, is not saved as an empty lookup. The failure is written to the device log. A guide request that gets HTTP 401 asks once for a replacement device credential and retries when a different credential is issued. If the cloud rejects the saved credential, the app asks once for a replacement and keeps the saved credential when the server does not issue a new one. A register failure is written to the device log.
- The worker writes a guide title such as `Diners, Drive-Ins and Dives · S56E06 Triple D Nation: A World of Flavortown` when the XMLTV programme has the season, the episode, and the episode name. The app shows that title on the guide, the now-and-next line, and the player line. If the saved title is only the show name, the first line of the description is added when that line is the episode name.
- Dispatcharr names use `effective_name` and are matched by the provider stream id and by the Dispatcharr channel id. The containers receive `DISPATCHARR_URL` and `DISPATCHARR_API_KEY`. Without those settings the catalog keeps the provider names. A rejected device credential leaves the names already saved on that TV until a replacement credential is issued and the catalog is pulled again.
- Live channels sort by the Dispatcharr channel number, lowest first. The number is stored separately from the name and the guide id, so changing it leaves the name and the guide listing on that same channel. Two channels can share a number. Favorites stay attached to the channel id. Typing that number on the remote opens the first channel in the current list with that number. The number printed on a guide row is the row’s place in the list you are viewing.
- Sources on the TV is a grid of Settings-style tiles for Emby, Jellyfin, Jellyseerr, the music server, and Plex. Emby asks for a server username and password or for Emby Connect. The LAN dashboard has the same Sources page, on `GET /api/sources` and `POST /api/sources`, and it saves to the same file the TV reads.
- Full-screen live playback defaults to the built-in player. Built-in keeps the Media3 hardware decoder. VLC stays available on the Player card. Hardware video decode stays on, direct rendering stays off, and Dolby audio stays on VLC's audio output when VLC is selected. VLC draws through `VLCVideoLayout`, requests audio focus, plays on Android AudioTrack, and selects an audio track when none is selected. Late frames are no longer dropped or skipped. The built-in player is released while VLC plays, and the second pane stays off, so VLC does not add a second soundtrack. Settings, Playback Engine, Player switches among VLC, Built-in, Streamlink, and FFmpeg. Streamlink opens the channel in `stream_bridge.py` and the built-in player reads the local restream. FFmpeg uses NextLib and prefers the software decoder. Leave the channel and open it again after the switch. A debug build can override the player with `debug.olympus.engine`. After the first picture, the next and previous live channels warm a muted spare built-in player.
- An Onn 4K Pro uses the Streamlink profile for full-screen live playback. The match is an Onn box whose device is `SNA`, whose product is `jarvis`, or whose model contains `4K Pro`. The first open writes Streamlink even if VLC was saved before. A later Player change on the Onn is kept. The Shield is recognized as its own profile and starts on Built-in unless the Player card is changed. The Shield full playback path stays in place. Any other box starts on Built-in until the Player card is changed.
- On the Onn emulator, ESPN ran for 300 seconds on each player. Streamlink held a steady 16.67 ms frame cadence with no stall. VLC and FFmpeg kept the picture moving, with a few longer frame gaps. Built-in had one 2.8 second rebuffer and then continued. After the Streamlink profile was installed on the Onn 4K Pro, the log showed `Playback profile onn` and `Live player Streamlink`, and the picture moved.
- Auto frame rate is on by default. On Built-in, Streamlink, and FFmpeg it asks the display to match the live or on-demand frame rate, including 59.94 Hz. The default VLC player does not make that display switch. The display rate is cleared when the player closes. The Video decoder card defaults to Hardware.
- While any full-screen player is open, the guide preview and the search preview stay off, so a second decoder does not start.
- ExoPlayer tunneling stays off. It can be turned on for a measurement with `debug.olympus.tunnel=1`, and it is not a saved setting.
- On the Shield, ESPN ran for 300 seconds on Built-in with Auto frame rate off, with Auto frame rate on, and with tunneling on. Each watch kept the NVIDIA hardware decoder and a steady 16.68 ms present cadence, and the picture kept moving. The Shield display was already 1080p at 59.94 Hz, which matched that ESPN feed. The raw-live cushion stayed at 1,200 ms before start and 1,500 ms after a stall, because those watches showed no late-packet stall.
- The TV APK includes `armeabi-v7a`, `arm64-v8a`, and `x86_64`. Streamlink is packaged with Chaquopy 17.2.0, Python 3.11, and Streamlink 8.7.0. FFmpeg comes from NextLib Media3 `1.11.1-0.19.0`. The release build keeps the Chaquopy and NextLib classes. Local measurement scripts are ignored by git. The app bridge `app/src/main/python/stream_bridge.py` stays in the repository.

| Version | Highlights |
| --- | --- |
| **0.3.77 (Latest)** | Phone live playback keeps reading the stream for the whole watch. Windows and OSX computers get a desktop player for live TV, movies, and shows. |
| **0.3.76** | Phone live playback starts behind the Dispatcharr live edge, keeps a 20 second reserve, and catalog refresh waits until playback ends. |
| **0.3.75** | Phone live playback holds a real reserve on the Dispatcharr proxy stream, and the player shows a buffering spinner until the video starts. |
| **0.3.74** | The phone uses new mobile cloud endpoints, and live playback holds 8 seconds before the first picture. |
| **0.3.73** | Phone live playback keeps a 10 second reserve, waits 5.5 seconds after a stall, and leaves the tunnel up during playback. |
| **0.3.72** | Live playback uses the Dispatcharr UUID from the cloud catalog. The device does not log into the Dispatcharr admin API. |
| **0.3.71** | Phone WireGuard carries only stream hosts, live playback holds a deeper buffer, and guide work pauses on tap. |
| **0.3.70** | Phone streams use VpnService WireGuard and kernel TCP. Live playback stays on MPEG-TS. |
| **0.3.69** | Phone playback pauses guide work, skips tunnel neighbor warming, retransmits tunnel TCP, and opens HTTP live streams on the tunnel directly. |
| **0.3.68** | Phone tunnel TCP is faster, playback start overlaps the tunnel wait, guide refresh stays on asked channel IDs, and the API pages and snapshots large catalogs. |
| **0.3.67** | After login the phone encrypts streams through an in-app WireGuard tunnel, keeps live playback on the Dispatcharr proxy, and holds the player while browsing. |
| **0.3.66** | Phone Back leaves Groups, large groups paint names first, Search opens from the saved playlist, and phone streams can use an in-app WireGuard tunnel. |
| **0.3.65** | Phone EPG fills 80 at a time, live groups page 200 rows, group cards paint first, capable phones keep the full playback path, and the mobile APK is arm64. |
| **0.3.64** | Neighbor warming no longer opens extra live streams. The player wait badge says Requesting stream, Pulling stream, or Filling buffer. |
| **0.3.63** | Live TV no longer shows the last played channel. The first live open retries a rejected stream with a fresh address. |
| **0.3.62** | An empty cloud guide ask falls back to the full guide. A rejected device token is replaced once, then cloud asks pause instead of retrying. The 80-id lookup uses the same keys as the full guide. Movies and Shows counts are cached. |
| **0.3.61** | Guide asks use 80 ids. A cloud miss asks the provider for 12 listings. Guide reads no longer wait on one database thread. Live groups page by id and name together. Group counts wait for the open channel page. Search skips the contains scan after a full-text hit. Media3 1.11.2, libVLC 3.7.8, MediaRouter 1.9.1, Core 1.20.0, and Streamlink 8.7.0. |
| **0.3.60** | Opening the app starts the catalog pull and shows Standby while we grab your data. The guide fills further ahead in the background, and a saved listing paints immediately. Live preview and full-screen playback hold background guide and catalog work. Search shows horizontal Live TV, Movies, and TV Shows rows. A 24/7 channel with no listing uses the channel name without 24/7. Dispatcharr live opens resolve the provider hop before playback. A rejected login hides the guide. Catalog refresh does not overlap, and removing the playlist returns to login immediately. |
| **0.3.59** | Android mobile is active again for phones, tablets, and foldables. A phone or tablet profile picks the built-in player and, on a budget device, the lighter playback path. Live rows show now, progress, and next. Catalog refresh defaults to 15 minutes when nothing is saved. A catalog pull with no saved hashes updates existing channel names and addresses, and a rejected device credential keeps the saved catalog until a replacement is issued. A raw live file waits 1,200 ms before it starts, and a heap under 448 MB waits 700 ms and shows the channel still. The guide title includes the season, episode, and episode name when the guide has them. A failed guide download is not remembered as an empty lookup. An Xtream live `.m3u8` starts as `.ts`. Movies and Shows show Loading and fill from the provider when the saved library is empty, and OK or Right on a group opens that group's titles instead of trapping the remote on the left rail. The first open of Movies reads the saved groups, and a wait of a second or more is written to the device log. Music is YouTube Music with no sign-in. An album opens, a song plays on its own, and a failure does not blame the TV subscription. Saved listings show immediately. A missing listing is loaded for that channel only and drawn once. The guide asks for the channels on screen, remembers a channel with no listing for 30 minutes, and paints a season and episode before the catalog search. New / Just Added shows the saved cards first. A show page lists episodes before the synopsis finishes. OK starts the preview, and the next OK opens full screen. A real playlist stays one second behind the live edge. Live channels sort by the Dispatcharr channel number. Sources is a tile grid, Emby offers a server login or Emby Connect, and the LAN dashboard uses a button and a checked Save form for each source. Full-screen live playback defaults to in-app VLC, and Settings can switch that to Built-in, Streamlink, or FFmpeg. An Onn 4K Pro uses Streamlink for live playback, and the Shield keeps the player already saved on that box. VLC keeps late frames and plays one audio track. Auto frame rate is on by default and matches live channels on Built-in, Streamlink, and FFmpeg. Full-screen playback keeps the guide preview and the search preview off. Tunneling stays off unless a measurement turns it on. The TV APK includes the 32-bit Onn build, Streamlink, and FFmpeg. |
| **0.3.58** | Channel guide ids refresh when the catalog updates, and a channel that is still missing its id is looked up again. The guide cache drops the oldest entries and keeps the channels on screen. |
| **0.3.57** | Groups and the open channel list come from the channel database. Counting groups no longer reads the saved guide, so the list can paint before listings do. |
| **0.3.56** | The guide is not treated as saved until the device finishes writing it. The channels on screen load first, and only those listings are requested. |
| **0.3.55** | Guide listings are read from the catalog guide the server already stores, joined on the channel id. |
| **0.3.54** | Guide listings join on the channel id. A guide time sent as text is read as a time, so the listing is kept and stored under that same id. |
| **0.3.53** | An unchanged guide is checked before the channel list is read. A 2 GB box refreshes live, shows, and movies one at a time. A full local update removes channels the cloud no longer lists. |
| **0.3.52** | The box asks the cloud API for the catalog and the guide. It no longer downloads those lists from Dispatcharr. The API source is no longer in this repository. |
| **0.3.51** | An unchanged catalog is a short stamp check instead of a full download. Guide rows update their programme cells without rebuilding the row. |
| **0.3.50** | Live TV, movies, and shows each pull on their own workers. Live keeps the larger share and the higher priority, and the UI thread stays ahead of all three. |
| **0.3.49** | An unchanged guide file is skipped instead of downloaded again. Programme updates redraw the open group in one pass. A second catalog pull waits until the one already running finishes. |
| **0.3.41** | Settings is a two-column card page. The guide refreshes every 30 minutes, and the background catalog push runs every 60 minutes. Update local database stays on that screen until it finishes or you cancel, then tells you when you can leave. |
| **0.3.40** | A raw live file was being sped up and slowed down to sit one second from the live edge, which made Food Network feel late. This build plays that file at normal speed. Guide listings keep a season and episode number, such as S12E04, next to the episode name when the guide has one. |
| **0.3.39** | Live channels opened a playlist address that Dispatcharr answers with the raw video file. The player rejected that file. This build plays it as video. |
| **0.3.38** | Adding the playlist again showed raw `LIVE \|` groups that Dispatcharr hides, and the saved group order no longer matched. This build hides those folders and puts the usual group order back when the saved order does not fit this playlist. |
| **0.3.37** | Opening the app sat on the welcome clock and Back could not leave it. This build opens Live TV, and Back from that clock closes the app. |
| **0.3.36** | The welcome clock was on screen, but the remote had nothing focused, so the left menu never moved. This build keeps placing focus on that menu until an item has it. |
| **0.3.35** | The welcome clock was on screen, but the remote had nothing focused, so the left menu never moved. This build puts focus on that menu. |
| **0.3.34** | Favorites such as ESPN and ABC still pointed at removed ids when the current row used a region prefix. This build copies the newest matching address locally, still without a catalog download. |
| **0.3.33** | Opening the TV home screen never started the local channel repair, so the old addresses stayed in place. This build repairs them as soon as the app opens, without downloading the catalog again. |
| **0.3.32** | The local channel repair crashed while reading the catalog in one piece. This build reads it in small pages and still does not re-download every channel. |
| **0.3.31** | The channel repair was waiting behind another catalog download. This build fixes the saved addresses first, before any download. |
| **0.3.30** | Reloading every channel pegged the Onn overnight and still left favorites on dead ids. This build copies the working address onto those rows locally and does not download the catalog again. |
| **0.3.29** | Replaced channel ids were still in the guide, so favorites tuned a dead stream and had no listing. This build keeps the current id for each name and points favorites at it. |
| **0.3.28** | The box was still playing channel ids the provider had replaced, so every tune returned 404 and favorites had no guide id. This build reloads the live catalog, drops those ids, and points favorites at the current channels. |
| **0.3.27** | A missing transport stream was retried as a lost live segment. This build asks for the playlist once before that retry. |
| **0.3.26** | 0.3.25 filled the Onn memory while building a name index, so the guide never finished and playback stalled. This build saves by guide id and exact channel name without that index. |
| **0.3.25** | The Onn was still showing the 9:38 guide save, which skipped every channel with no guide id. This build downloads the guide again and saves those rows by name. |
| **0.3.24** | A channel with no guide id still gets the listing saved under its name, which is what fills Favorites on the emulator. Settings is a single list with the running build at the top. |
| **0.3.23** | Settings is a single list: the running build, then one row per action. The guide still matches a channel by its stream id. |
| **0.3.22** | Channels with no separate guide id use the stream id, which is how the guide file names those channels. Settings shows the running build, and account tools are split into their own rows. |
| **0.3.21** | A channel named for one series, such as Little House on the Prairie, shows that series in the guide. A network name such as Golf Channel stays blank when the provider sent no programme. |
| **0.3.20** | A renamed channel uses the stream id in its play URL to find the stored guide id. Event groups such as NHL show the game from the channel name when the provider sent no guide id. |
| **0.3.19** | Opening the app scans every live channel, logs each one with no listing, and shows a notice when the log is ready. |
| **0.3.18** | Every channel with no listing is logged, including Favorites, ESPN+, and NHL. The line names the group and why that row was empty. |
| **0.3.17** | A favorite with no listing logs why: no guide id, the id is not in the guide file, nothing was saved, or the saved title was hidden. |
| **0.3.16** | The guide matches the stored guide id only. A renamed channel keeps the listing for that id, and a name is not used to pick a different channel. |
| **0.3.15** | Saved guide listings show on the channels on screen. A channel is linked by its provider stream id, and when that id differs, by its unique name, then matched 1:1 to the guide. |
| **0.3.14** | Catch-up is not offered. A past program plays the live channel, and the guide does not say catch-up is unavailable. |
| **0.3.13** | Favorites no longer waits on a full XMLTV index. Visible channels ask the short guide immediately, and the XMLTV download keeps only channels that have a guide id, so scrolling the list does not run the box out of memory. |
| **0.3.12** | One XMLTV download is matched to every live channel, 1:1 on `epg_channel_id` and then by name, and saved on the device for 36 hours. Live TV fills the visible rows from memory as soon as that download is indexed, and the next open reads disk. XMLTV repeats at most every 6 hours. A provider that does not answer is retried from 30 seconds up to 5 minutes, and the saved guide stays up. A 24/7 listing whose show name is the channel name stays on the row, and the XMLTV subtitle is kept. The cloud catalog sync sends `epg_channel_id`. Live TV still starts in about a second on its own HTTP/1.1 stream and stays about 1 second behind the live edge. |
| **0.3.30** | The Onn log showed XMLTV loading 12,227 channels while the guide still had 0 listings: stream IDs were not joined to XMLTV channel ids. The guide now matches XMLTV by `epg_channel_id`, stream id, and display name. |
| **0.3.29** | Guide listings use HTTP/1.1 and load the short EPG for visible channels first, then XMLTV in the background. That matches the live-stream HTTP/1.1 path that stopped the Onn freeze, so the set-top box is not stuck waiting on a large HTTP/2 XMLTV download. |
| **0.3.28** | The live preview waits until the program guide has listings, so the Onn does not steal the provider connection before XMLTV loads. Empty hours say **No EPG data** instead of the channel name. Fullscreen live still starts in about a second and stays about 1 second behind the live edge. |
| **0.3.27** | Guide cells show the airing event instead of the channel name. Cached listings that are only the channel name are ignored, XMLTV is retried, and a cell with no real listing says **No EPG data**. Live TV still starts in about a second and stays about 1 second behind the live edge. |
| **0.3.26** | Live TV still starts in about a second and stays about 1 second behind the live edge without freezing after the first burst. The program guide loads before the preview stream starts. |
| **0.3.25** | Live TV still starts in about a second, then stays about 3.5 seconds behind the live edge on its own HTTP/1.1 stream so it does not freeze after the first few seconds. After Settings, the left channel list stays below the preview and on the same row as the program guide. Opening a channel does not show a remote-control tip. |
| **0.3.24** | After watching a channel and after Settings, the left channel list stays below the live preview instead of jumping to the top of the screen. Channel names stay on the same row as the program guide in every live group, including Favorites. |
| **0.3.23** | Channel names stay on the same row as the program guide in every live group, including Favorites, after watching a channel and after Settings. Opening a channel does not show a remote-control tip. |
| **0.3.22** | A playlist refresh now renames live channels whose name changed at the source, so ESPN+, NHL, Pay-Per-View, and the other event groups show the provider's current events instead of an old game or `NO EVENT`. The event time is recalculated, the old guide entry is dropped, and the open group updates in place. The app still shows only what its source says: a Dispatcharr server whose channel names are not following the provider has to be fixed there. |
| **0.3.21** | ESPN+, NHL, and every other live group keep their channels when the name or the guide says no event, including names cleaned up in Dispatcharr. Only an event whose name gives a real start time that is over or not due yet is hidden. The guide no longer removes rows after they are drawn. Search uses the same rule. |
| **0.3.20** | A Dispatcharr **No Event** block no longer covers a real programme, including when several groups share one dummy guide. Empty rows are removed in one update, so staying on ESPN+ or NHL does not close the app. |
| **0.3.19** | Every live group, including NHL and ESPN+, shows the real program when the full guide, the short guide, or the channel name has one. A name that says no event does not drop the channel first, and a placeholder listing does not block a later source. The startup remote-control tip is not shown. |
| **0.3.18** | All Channels is not in the Live TV group list. A live sports game shows Airing on its channel and opens that channel. A group that repeats a channel still opens, a guide listing that cannot be read is skipped, and the startup hold-OK tip is not shown. Back from live full screen keeps that program in the preview and returns to full screen after five idle seconds. |
| **0.3.17** | Music Home is a sideways genre row above the shelves, from Chill through Soundtracks. Each channel stays on its guide row at the end of the list and on the way back up. |
| **0.3.16** | Music shows the full mood set five across, including Chill, Christmas, Commute, and the rest through Soundtracks. Down in Favorites stays on the saved channels instead of clearing the list. |
| **0.3.15** | Music mood categories wrap onto extra rows, so Chill, Christmas, Commute, and the rest of the YouTube Music moods are on screen. Favorites waits until the saved list is read, and an empty first pass is not kept. |
| **0.3.14** | Sports clocks use Eastern time, and the NFL RedZone chip is gone. Favorites fills in on the first open. Music keeps Home, New, Search, and Settings, drops Radio and Library, and loads the mood row. 24/7 episode codes are read from anywhere in the channel name, including after the name is cleaned. |
| **0.3.13** | Sports league logos load for CFL, college football, and the soccer leagues. The channel list stays lined up with the guide when the preview is showing. The guide shows about two hours on screen and six hours in the window. 24/7 names show `S#E#` and the episode title, and those channels no longer stall the guide. `_Favorites` stays hidden inside Favorites. Catch-up keeps channels the provider marked for archive. |
| **0.3.1** | Dedicated `tv` & `mobile` Gradle product flavors, Galaxy Z Fold unfold layout fix, **Multi-Device Copy Config** (Android Settings + Web Dashboard + `POST /api/devices/clone`) with **double-layer adult/PIN override protection**, **SHA-1 Smart Cloud Sync Diffing** (`worker.js`), widened **90m pre-event / 30m post-event** live sports window (handles 1-hour provider timezone offsets), faster Live TV ExoPlayer startup lock-in (`PlayerBuffers`), plus the monorepo Docker `cloud-api/` backend (low-memory Brotli/Gzip, GIN FTS, 60s export cache, proxy relay caps, instant token revocation, advisory locks, AES-256-GCM, optional `local-db` Postgres & `gluetun` VPN profiles), multi-provider failover, M3U/XMLTV export, Xtream catch-up parity, opt-in HDHomeRun tuner & shared stream proxy, DVR series rules, stream health telemetry, cleaner TV guide cells, `24/7 Channels` country-filter fix, unified `Nutflix` (18+) last card, multi-device offline editing & deletion, Live-only Groups/Channels & compact Settings LAN UI, D-Pad focus fixes, and Fire TV hot-path optimizations |
| **[0.2.142](./CHANGELOG.md#whats-in-02142)** | Unified `24/7 Channels` group, live event & guide sync (`ESPN+` / `Disney+` / PPV), split channel/group sanitization, TV EPG Edits & Web-UI Access layout polish |
| **[0.2.137](./CHANGELOG.md#whats-in-02137)** | Local major networks (`FOX`/`ABC`/`CBS`/`NBC`/`PBS`) with offline ZIP fallback, self-healing group names, revamped Web-UI Settings & EPG tools, API key auth |
| **[0.2.132](./CHANGELOG.md#whats-in-02132)** | Mobile Live TV guide row alignment & scroll lock, pinch-to-zoom & 2× long-press gestures, Google Drive & OneDrive DVR cloud upload |
| **[0.2.127 – 0.2.83](./CHANGELOG.md#whats-in-02127)** | Pro Features & Household Profiles, universal Android 7–16 / Fire OS / Google TV Streamer (4K) support, cloud sync, title pages, and DVR/Reminders foundation |

---

## License

Open-source for personal and educational use. Feel free to fork, customize, and self-host your own instance.
