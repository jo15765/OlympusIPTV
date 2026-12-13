# ClearCast Tuner (Olympus-IPTV)

A high-performance, open-source **Android TV, Android Mobile, iPhone, iPad & Apple TV IPTV Player** with an embedded **LAN Web Dashboard** and an optional **3-Tier Self-Hosted Cloud Sync Backend** (Docker Node.js API + Background Ingestion Worker + PostgreSQL).

> **Disclaimer:** ClearCast Tuner is a media player and lineup manager only. It does **not** include, host, or provide any playlists, channels, EPG data, or media streams. Users must supply their own legal IPTV / M3U / Xtream Codes sources.

---

## Architecture Overview

ClearCast Tuner works in **two modes** across **Android (TV & Mobile)** and **Apple (iPhone, iPad & Apple TV)**:
1. **Standalone Mode (Android · Zero Backend Required):** Install the Android `tv` or `mobile` app, enter your Xtream Codes or M3U playlist, and manage everything locally using the on-device SQLite cache (`CatalogDb`) and the built-in **LAN Web Dashboard** served directly by your TV/phone over home Wi-Fi.
2. **Full 3-Tier Cloud Sync Mode (Android + Apple · Optional Self-Hosted Backend):** Deploy `cloud-api/` on any VPS or home server with PostgreSQL so your catalog is ingested in the background with SHA-1 diffing, pre-filtered (90m/30m live event windows), compressed with Brotli/Gzip, cached with `ETag`/`304`, and synced across all your household Android TVs, Android phones, iPhones, iPads, and Apple TVs — with double-layer parental/adult override protection and optional in-memory stream proxy ring-buffering.

```mermaid
flowchart LR
    subgraph Android["Tier 1A · Android TV & Mobile (app/)"]
        AUI["tv & mobile Flavors\n(Kotlin + ExoPlayer 1.0s Lock-In)"]
        SQLite["Local SQLite Cache\n(CatalogDb + Indexed 24/7 + 90m/30m Events)"]
        LAN["Embedded LAN Dashboard\n(Home Wi-Fi Only · Port 8765)"]
        AUI <--> SQLite
        LAN <--> SQLite
    end

    subgraph Apple["Tier 1B · iPhone, iPad & Apple TV (apple/)"]
        IUI["Universal SwiftUI App\n(iPad Sidebar · iPhone/tvOS Tabs · AVKit Failover)"]
        ICache["O(1) LiveCatalogIndex + NSCache Logos\nDisk Snapshot + Keychain + ETag/304"]
        IUI <--> ICache
    end

    subgraph VPS["Tier 2 · Docker Backend (cloud-api/)"]
        API["olympus-cloud-api\n(Node 22 · Brotli/Gzip · ETag/304 · In-RAM LRU\nMulti-Device Clone + Parental Overrides\nOpt-In Stream Proxy: 1.5 MB Ring Buffer + 12s Linger)"]
        Worker["olympus-ingestion-worker\n(Parallel Xtream Fetch · SHA-1 Sync Diffing\nUNNEST Batch Upsert · Advisory Locks)"]
    end

    subgraph DB["Tier 3 · PostgreSQL"]
        PG["PostgreSQL 16+\n(GIN FTS Search · Partial Live Index\nAES-256-GCM Encrypted Logins · LISTEN/NOTIFY)"]
    end

    AUI -- "HTTPS /api/* (ETag, Delta Sync, Clone, Failover)" --> API
    IUI -- "HTTPS /api/* (ETag/304, Sync, Search, Clone, Failover)" --> API
    API <--> PG
    Worker -- "LISTEN olympus_sync" --> PG
    Worker -- "15-min SHA-1 diffed refresh" --> PG
    API -. "Instant cache invalidation" .- PG
```

---

## Repository Structure

```text
clearcast-tuner/
├── app/                          # Android TV & Mobile Kotlin application (tv + mobile product flavors)
│   └── src/
│       ├── main/                 # 100% shared engine, embedded LAN dashboard & resources
│       │   ├── assets/dashboard/ # Embedded LAN web dashboard (gzipped at build time into both APKs)
│       │   ├── java/com/olympus/iptv/
│       │   │   ├── data/         # NameStrip live event-window engine & models
│       │   │   ├── playlist/     # CatalogDb (SQLite), DummyEpg, TwentyFourSeven, AdultGroup, Xtream/M3U, Cloud sync
│       │   │   ├── portal/       # Embedded LAN HTTP server (DashboardHost)
│       │   │   └── ui/           # Browse guide, ExoPlayer, Search, DVR, Parental, VPN
│       │   └── res/              # Shared TV & Mobile layouts/resources
│       ├── tv/                   # Set-top box flavor (NVIDIA Shield, Fire TV, Google TV · zero foldable overhead)
│       └── mobile/               # Phone / Foldable / Tablet flavor (SM-F976U unfold watcher & touch overrides)
├── apple/                        # Universal SwiftUI app for iPhone (iOS), iPad (iPadOS) & Apple TV (tvOS)
│   ├── project.yml               # XcodeGen project spec (ClearCast-iOS & ClearCast-tvOS targets)
│   ├── Package.swift             # SwiftPM package for ClearCastCore + XCTest unit tests
│   ├── Config/                   # Info-iOS.plist & Info-tvOS.plist
│   ├── Sources/
│   │   ├── ClearCastCore/        # Shared Swift engine: CloudApiClient (ETag/304), LiveCatalogIndex (O(1) buckets), AdultGroup overrides, EventWindow, KeychainStore (disk cache)
│   │   └── ClearCastApp/         # Adaptive SwiftUI UI (iPad sidebar, iPhone/tvOS tabs, NSCache logos/posters, debounced search, AVKit failover player, Copy Config)
│   └── Tests/ClearCastCoreTests/ # XCTest suite (PIN parity, parental overrides, 90m/30m event windows, JSON sync)
├── .github/workflows/
│   └── apple-build.yml           # macOS CI workflow: swift test + xcodegen + iOS/iPadOS & tvOS .ipa artifacts
├── cloud-api/                    # Optional self-hosted Docker backend
│   ├── server.js                 # Express API (Brotli/Gzip, ETag, LRU, GIN search, SSE)
│   ├── dispatch.js               # Multi-provider failover, M3U/XMLTV export, Catch-Up, HDHR, Stream Proxy, DVR rules, Telemetry
│   ├── worker.js                 # Background Xtream + backup-source ingestion worker + advisory locks
│   ├── db.js                     # PostgreSQL pool & encrypted credential store
│   ├── security.js               # AES-256-GCM encryption, SSRF guard, Zod, Pino redaction
│   ├── eventParser.js            # Server-side live event-window parser
│   ├── schema.sql                # Full PostgreSQL schema + performance indexes
│   ├── Dockerfile                # Hardened non-root Node 22 Alpine image
│   ├── docker-compose.yml        # API + Worker (+ optional local-db Postgres & gluetun VPN profiles)
│   └── .env.example              # Safe environment variable template
├── local.properties.example      # Optional Android cloud API URL template
├── CHANGELOG.md                  # Complete version-by-version revision history (0.2.83 → latest)
└── .gitignore                    # Blocks .env, keystores, APKs, local dumps, node_modules
```

---

## Key Features & How Everything Works

### 1. Smart Live Event-Window & Dummy EPG Engine
Sports and PPV IPTV providers often list hundreds of channels like `ESPN+ 16: NO EVENT` or games from yesterday/tomorrow. ClearCast Tuner automatically cleans this up:
- **Inline Date/Time Parsing (`NameStrip.kt` & `DummyEpg.kt`):** Parses ISO dates (`2026-11-25 18:30:00`), ordinal dates (`25th NOV 5PM CET`), `@ Nov 25 7:00PM ET`, international city timezones (`London`, `Paris`, `Berlin`, `Madrid`, `Rome`, `Toronto`, `Sydney`, etc.), and strips region prefixes (`USA |`, `UK :`).
- **Sport-Specific Durations:** Automatically assigns realistic windows (90m press/weigh-ins, 2h high school/NFHS, 2h10m soccer/DAZN/Fanatiz, 2h15m basketball/ESPN+/Disney+, 2h45m default).
- **Names Follow the Source (`BrowseVodCoordinator.refreshPlaylist`):** The event is read from the channel name, so the stored name has to be current. Every playlist refresh (hourly by default, the Refresh now card, or pull-to-refresh on a phone) compares each live channel's stored name with the source. A changed name is saved, its event time is recalculated, its stored guide is dropped, and the open group is redrawn in place. Name prefix and suffix rules are applied before the comparison, and a name that differs only by an emoji is left alone. Channels in a `Teams` group keep their stored name. When International is on, the refresh covers those groups too. Sync on the Home screen also saves changed names.
- **Dispatcharr and Other Middle Servers:** The app shows what its source says. If the source does not rename its channels when the provider renames its event slots, the app shows the old event or `NO EVENT`, and no app setting changes that. In Dispatcharr, the M3U account needs a refresh interval and the event groups need Auto Channel Sync (menu names can differ by version), so the channels follow the provider's names instead of being copied once.
- **Visibility Rule:**
  - **Placeholder slots** (`NO EVENT`, `Off Air`, `No Broadcasting`, `Sendepause`, `Signing Off`, etc.) **stay in their group** in the Android app, listed under what is left of the name (for example `21` for `NHL 21: NO EVENT`), so a group is not emptied when every slot is idle.
  - **Upcoming events** appear **90 minutes before kickoff** (`PRE_EVENT_WINDOW_MS`) to absorb 1-hour provider timezone offsets (e.g., NFHS/regional feeds) without missing early tip-offs.
  - **Completed events** remain visible for at most **30 minutes after scheduled end** (`POST_EVENT_GRACE_MS`) for overtime/wrap-up, and are **hard-hidden at exactly 30 minutes** across the guide, Dummy EPG, search, and cloud API.

### 2. Instant Indexed `24/7 Channels`, Unified `Nutflix` Card & Clean Program Guide
- **`24/7 Channels`:** `CatalogDb` indexes `24/7` channels (`idx_channels_247`) with keyset pagination so opening `24/7 Channels` across 200k+ streams is instant without UI freezes, and exempts untagged 24/7 channels from `"__other__"` country hiding while still filtering out foreign-prefixed 24/7 groups when international is off.
- **Unified `Nutflix` (18+) Card:** All 18+/adult live groups automatically merge into a single **`Nutflix`** card (`AdultGroup.kt`, safely excluding `Adult Swim`) that is always pinned as the **last card** in Live TV.
- **Program Guide:** On Android TV the live guide is a side-by-side row of channel number, logo, and name next to the EPG timeline. Program cells show the show that is airing. A saved listing that is only the channel name is ignored so the full and short guide can load. If there is still no real listing, the cell says **No EPG data** instead of repeating the channel name. Event groups still show the event parsed from the channel name. The date and time stay in the guide header. `"Ending in ..."` and `"Up Next"` are not prefixed onto titles.
- **Search (`SearchActivity.kt`):** Searches Live TV (with the same visibility rule as the guide), Movies, and TV Shows simultaneously with per-section counts and full TV/Mobile soft-keyboard support.

### 3. Embedded LAN Web Dashboard (No WAN Exposure)
- Runs directly on your TV/Android device over your local Wi-Fi (`DashboardHost.kt`), serving the gzipped **Cinema Obsidian & Molten Gold** web UI (`app/src/main/assets/dashboard/index.html`) for managing countries, groups, channel order, favorites, DVR recordings, reminders, and TV remote control from any phone or laptop on the same network.
- **Multi-Device Management & Config Copy:** View and switch between both your active local TV and offline cloud-synced devices under the same email, edit offline device lineups/favorites directly from the LAN dashboard, remove stale devices (`POST /api/devices/delete`), or **Copy Config to Selected Devices** (`POST /api/devices/clone`) from either the Web Dashboard or the Android app's **Admin Setup Tools**.
- **Double-Layer Adult & Parental Override Protection:** Both the cloud API (`db.js`) and Android client (`AdultGroup.preserveLocalParentalOverrides`) enforce per-device parental overrides — pushing a lineup from an adult-enabled master device can **never** un-hide adult/18+ groups (`__adult__` / `Nutflix`) or clear existing `groupPins` on a restricted target device.
- **Streamlined Layout:** Zero-scroll 4-column Favorites Auto Build, **Live-TV-only** Groups (2-column compact grid with `All Live`, `Sports`, `24/7`, `18+` chips) and Channels (single-line rows with an A–Z Quick Jump strip), and a compact Settings hub that fits cleanly without cutting off bottom cards.
- On the cloud backend (`cloud-api/server.js`), static WAN dashboard hosting is **disabled by default** (`ENABLE_WEB_DASHBOARD=false`) so your VPS only exposes `/api/*` endpoints.

### 4. Dedicated `tv` & `mobile` Flavors, Fire TV & Foldable Performance
- **Separate TV & Mobile APKs, Zero Code Duplication:** Gradle `formFactor` product flavors (`tv` and `mobile`) share 100% of `src/main/` (engine, SQLite, cloud sync, LAN dashboard) while isolating `src/tv/` and `src/mobile/` manifests and `FormFactorBehavior`. `DeviceForm.isTelevision()` / `isTouchPrimary()` resolve at compile time via `BuildConfig.IS_TV_BUILD` / `IS_MOBILE_BUILD`, letting R8 dead-code-strip unused form-factor paths and eliminating startup `PackageManager` IPC calls.
- **Multi-Generation Fire TV Stick & Set-Top Box Support (`tv` flavor):** Supports **NVIDIA Shield**, **Fire OS 6/7/8**, Android TV, and Google TV Streamer (4K) (`minSdk = 24`, `armeabi-v7a` + `arm64-v8a`, GMS-free Cast fallback, zero foldable display-listener overhead, and automatic low-RAM scaling).
- **Foldable & Large-Screen Resilience (`mobile` flavor):** Live `currentWindowMetrics` width checks (no stale 500ms cache) plus a persistent `OnLayoutChangeListener` on `guideShell` automatically re-span and re-bind group/folder grids after hinge unfold/fold, rotation, split-screen, or DeX transitions (e.g., Galaxy Z Fold `SM-F976U`).
- **Zero-Churn Hot Paths & Faster Live Lock-In:** Cached `NameStrip.statusCache` inspections, deduplicated SQLite live-window & EPG helpers (`CatalogDb`), pre-compiled regex constants across `ChannelFailover`, `BrowseVodFilter`, `SearchTileAdapter`, and `FreshFragment`/`FreshActivity`, and Live TV startup that still locks in after about `1,000 ms` (`PlayerBuffers`). After that first second the player stays about **1 second** behind the live edge so the next chunk is already in hand, and can speed up slightly if it falls behind, so the picture does not freeze once the opening burst is gone. Live video uses its own HTTP/1.1 stream client, not the app's HTTP/2 API pool. The guide listings load before that preview stream starts, so the EPG and the video do not fight over the same provider connection. Rebuffer is `2,000 ms`.

### 5. Hardened 3-Tier Cloud Sync (`cloud-api/`)
- **Fast Ingestion & Smart Sync Diffing (`worker.js`):** Fetches all 6 Xtream endpoints in parallel with native Node 22 `fetch` + timeouts/retries, hashes provider payloads with **SHA-1 sync digests** to skip redundant PostgreSQL writes and cache invalidations when a 15-minute refresh is unchanged, performs **2,500-row** PostgreSQL `UNNEST` bulk upserts across 3 staged commits over persistent TCP keep-alive pools, prunes stale VOD/Series/Categories, and uses **PostgreSQL session advisory locks** (`pg_try_advisory_lock`) so duplicate worker containers never collide.
- **Fast Delivery (`server.js` & `db.js`):**
  - **Zero-DB-RTT Auth Caching:** Caches `ensureAccount` (`accountCache`) and device token hashes (`tokenHashCache`, auto-invalidated on rotation or device deletion) in RAM via `LRUCache`, cutting per-request auth overhead from 2 PostgreSQL round-trips to `< 0.1 ms`.
  - **Low-Memory Non-Blocking Parallel Compression:** Pre-compresses cached catalog snapshots asynchronously in parallel (`Promise.all([gzipAsync, brotliAsync])` on libuv's threadpool) and retains only compressed `br`/`gzip` buffers in RAM (~75% lower cache footprint), skips double-compression on pre-compressed and streaming routes, disables global weak ETag overhead, caches M3U/XMLTV exports for 60s, and serves `ETag` / `304 Not Modified`, `?since=<epochMs>` delta sync, real-time `LISTEN olympus_sync` cache invalidation, and sub-millisecond full-text search via the PostgreSQL GIN index (`idx_cloud_channels_name_fts`).
  - **Proxy-Tuned Keep-Alive & Pool Control:** `httpServer.keepAliveTimeout = 65s` / `headersTimeout = 66s`, configurable `PG_POOL_MAX`, and PostgreSQL TCP keep-alive keep upstream connections warm behind Caddy, Nginx, or Cloudflare.
- **Security by Default:**
  - **AES-256-GCM** encryption at rest for provider passwords & M3U URLs (`CREDENTIALS_KEY`), with automatic startup migration of legacy plaintext rows.
  - **SSRF protection** (`assertSafeProviderUrl`) blocking private/link-local/metadata IPs, plus stream proxy concurrency caps (`MAX_PROXY_RELAYS`, `MAX_CLIENTS_PER_RELAY`).
  - **Zod** request validation, **Pino** structured logging with expanded secret/token redaction, `Cache-Control: no-store` on credential routes, rate limiting, `idle_in_transaction_session_timeout=30000`, non-root Docker user (`USER node`), `cap_drop: [ALL]`, `no-new-privileges:true`, and localhost-only port binding (`127.0.0.1:8443:3000`).

### 6. Advanced Tuner, Failover & Export Features (`cloud-api/dispatch.js` + Android)
- **Multi-Provider Consolidation & Cross-Provider Failover:** Register backup Xtream providers in priority order (`GET/POST /api/providers`, `DELETE /api/providers/:id`). The background worker ingests backup feeds without cluttering the primary guide; if a live channel fails in `PlayerActivity` and no local sibling exists, ClearCast queries `GET /api/channels/:id/alternates` and fails over seamlessly to the matching channel on your backup provider.
- **Filtered M3U & XMLTV Export:** Export your cleaned, lineup-filtered live catalog (respecting hidden groups/channels, custom renames, catch-up tags, and the strict live event window) to any external player via `GET /api/export/playlist.m3u` and `GET /api/export/epg.xml`.
- **Xtream Catch-Up / Archive Parity:** `tv_archive` and `tv_archive_duration` are ingested by the worker, synced through `/api/catalog/sync`, parsed by `LineupClient`, and exposed server-side via `GET /api/catchup/url` alongside direct on-device `CatchupUrls` playback.
- **HDHomeRun Virtual Tuner Emulation (Opt-In):** Enable `ENABLE_HDHR=true` to expose `/discover.json`, `/lineup_status.json`, and `/lineup.json` so **Plex**, **Jellyfin**, and **Emby** can tune your filtered ClearCast lineup as a virtual HDHomeRun tuner.
- **Shared Stream Proxy with Instant Ring-Buffer Burst & Linger (Opt-In):** Enable `ENABLE_STREAM_PROXY=true` to fan out a single upstream provider connection across multiple household TVs via `GET /api/proxy/stream/:channelId` (SSRF-guarded and backpressure-safe). Each active relay maintains a bounded **1.5 MB MPEG-TS packet-aligned ring buffer** (`PROXY_RING_BUFFER_BYTES`) and a **12-second warm linger** (`PROXY_LINGER_MS`) after the last viewer disconnects — so a second TV joining the same channel or a quick channel flip-back gets an instant burst (~150–300 ms lock-in) using **zero extra provider connections** and **no Redis required** (inspect active/lingering relays at `GET /api/proxy/sessions`).
- **Gluetun VPN Sidecar (Opt-In):** Run `docker compose --profile vpn up -d` to launch the optional `qmcgaw/gluetun` WireGuard/VPN sidecar container configured via `.env`.
- **Recurring DVR Series Rules & In-Progress Playback:** Sync rule-based DVR series schedules (`GET/POST/DELETE /api/dvr/rules`, `LineupClient.DvrSeriesRule`) and play in-progress (`RECORDING`) DVR files directly in `PlayerActivity`.
- **Real-Time Stream Health & Telemetry:** `PlayerActivity` reports throttled fire-and-forget playback lock-in, bitrate, and failover failures to `POST /api/telemetry/heartbeat`; query live household sessions and flaky/dead channels at `GET /api/telemetry/summary` (auto-pruned after 7 days).

### 7. Android TV Guide, Preview & New This Week (`app/`)

The `tv` flavor uses a two-rail browse screen. Phones (`mobile`, touch and compact) use a top Menu button and show the current program and the next one on each live channel.

- **Left rail:** Search, Sports, Live TV, Movies, Shows, Music, Sources, Recordings, Queue, Reminders, Settings, in that order. Up and Down visit every visible item. Moving the highlight does not open the second rail. Right, OK, or a click opens Live TV, Movies, or Shows. Sports, Music, and Sources open their own screens. Queue and Reminders open as their own lists. My Library is not on the rail.
- **Sports:** Sports uses the VesperTV scoreboard. The title is Sports, on a black field with a red glow. A narrow left rail shows All and the league logos (NHL, NFL, CFL, NBA, MLB, NCAAF, WNBA, MLS, EPL, UCL, LaLiga, BUN, SA, and L1). CFL, college football, and the soccer leagues use the logo files that actually exist. Choosing a logo filters the board to that league. The tools are Live now, Today, Standings, My Teams, Highlights, and Networks. Kickoff times and day rows use Eastern time. The page has a hero matchup and day rows. A live game is clickable. Selecting it matches the broadcast network to a live channel, prefers the one whose name includes both teams, shows Airing on that channel, and opens it. If the lineup has no match, the page says no live channel matched the game. Holding a game follows that team. The full board stays in memory for 45 seconds, the leagues download at the same time, and day labels are built once.
- **Music:** Music follows the VesperTV music screen. The title is Music, and the pills are Home, New, Search, and Settings. Home and New are YouTube Music cover shelves. On Home, the genres are one sideways row above the shelves. Left and right move through that row, and the focused genre scrolls into view. The row is the full set, from Chill, Christmas, and Commute through Soundtracks and musicals, including when YouTube’s page does not parse. Opening a genre hides the row and shows that genre’s shelves. Each card keeps its artwork: the cover address is read from the card, enlarged, and a song with no address uses the YouTube still. Settings opens the music-server sign-in. Those pages stay in memory for 90 seconds. Shelf parsing skips tracking data around the cards. New starts the explore and charts requests together. On a set-top box, the screensaver stays off while a song is playing, and the Home button stops the song.
- **Sources:** Jellyfin, Emby Connect, an Emby server address with a username and password, Plex, Jellyseerr, and a music server. Emby Connect signs every server on the account in at the same time.
- **Welcome home:** When no section is open, the home clock shows hours, minutes, and seconds and updates every second.
- **Category rail:** Compact text rows. The first category lines up with Search. The selected category name is not repeated above the channel list. Live TV starts with Favorites, then **New / Just Added**. All Channels is not listed. With no saved group order, the rest is A–Z, Catch-up is followed by the local and sports groups (Local ABC through Disney+ Events, then NFL groups), and groups whose name starts with `18+` are last. A group named `_Favorites` (or Favorites / Favourites, with one leading underscore) is not shown on its own. Its channels load in Favorites. Opening Favorites waits until the saved list has been read. Down moves through those channels and does not clear the list. `US Favorites` stays a normal group. Catch-up lists the provider’s Catch-up group. A channel stays in that group when the provider marks it for archive (`tv_archive` with a duration, or an M3U `catchup` tag), including after the event start time has passed. For You, Live Games Now, Recently Watched, and Top 10 are not inserted.
- **Movies and Shows:** The same browse screen as Live TV, with a portrait poster grid instead of the program guide. Cards use Afterglow’s poster shape, 84×120, packed across the TV width, with the title under the poster.
- **24/7 episode titles:** A 24/7 or CM channel shows `S#E#` and the episode name on the program that is on now. The marker can sit anywhere in the name, including `US | 24/7 | Show | S03E12 | Title`, and the code is still read after the name is cleaned. It comes from `S01E02`, `1x02`, or `Season 1 Episode 2` in the channel name, and from another live channel carrying the same show when that channel’s own listing is only the show name or an hourly block. A guide title that already names a different episode is left as it is. `24/7` in the name is not treated as a start time, so opening the group does not stall. Provider groups whose names are 24/7 are not listed on their own, because those channels are already inside **24/7 Channels**. A 24/7 group whose name contains VOD, including `24/7 | Ultimate VOD`, stays its own group.
- **Opening Live TV:** The group list is built while the welcome clock is on screen, so selecting Live TV does not wait on a database read. Live TV opens with the vertical group list in the saved order beside the channels. The program guide hides that list. A failed category read keeps the last saved group list. Live TV groups are not removed because a count comes back empty. The open animation is skipped. Groups draw first. The channel list and the program guide start on the next frame. Moving onto a group starts that group’s channels on the next frame. Text rows update in one pass. Live TV, Movies, and Shows keep their category lists in memory until the lineup changes, and a missing group is filled from the category and group indexes. Group counts read each cached listing only until the program that is on now, and that result is reused for 20 seconds. Down at the end of a loaded page loads the next channels and continues. Up on the first channel stays there. Large groups load 80 channels at a time. A group that lists the same channel more than once still opens, and a guide listing that cannot be read is skipped. Opening a group, including Favorites, scrolls the channel names and the program guide together. The startup tip about holding OK is not shown.
- **New / Just Added:** Opens inside the section you came from. The weekly list is movies and series (Watchmode, Sunday through Saturday). Movies keeps movies. Shows keeps series. Live TV has no weekly live premieres, so that category shows **Nothing new releasing this week**. The same message is shown when a movie or series week has no match. The library title and the Queue / New / Reminders pills stay hidden on this path. Back returns to the guide.
- **Posters:** New this week is a portrait poster grid, about six across on a TV-width screen. Each card is a 2:3 poster with the title and premiere line underneath, a focus ring, and a small episode-count badge when the source includes one. Select opens the title.
- **Series episodes:** A widescreen still with the runtime on the image, the episode name as the title, one line such as `S6:E1 · 51 min · Dec 8, 2026`, then the synopsis. Select the row to play. Season chips run left to right from Season 1 to the latest. Left moves earlier, Right moves later, and the selected chip scrolls fully on screen. Down enters that season’s episodes. Up from the first episode returns to the selected season. The show page uses this same episode name, metadata line, and fully visible season chip on the phone and on the set-top box.
- **Phone navigation:** Phones have no bottom bar. Menu in the top bar opens Search, Sports, Live TV, Movies, Shows, Music, Sources, Recordings, Queue, Reminders, Settings, and About. Each live channel row shows what is on now, how far through it is, and what is next. The 220dp set-top rail is not shown on a phone. Tablets use that rail because the screen is wide enough.
- **Live programs:** From a Live TV category, Right or OK focuses the program airing now on the first listed channel. Up stays on the first channel. Down continues through every channel in the group, loading the next page at the end. Left stays in the guide once you are on the current half-hour. Right walks the schedule. The guide window is six hours, about two hours fit on screen, and Right continues through the schedule up to 12 hours ahead. Center plays that program full screen. Live playback starts in about a second, uses a dedicated HTTP/1.1 stream connection, and stays about 1 second behind the live edge so the next chunk is already in hand and the picture does not freeze after the first few seconds. The program listings load before the preview stream starts, so the EPG and the video do not share the same provider connection. A failed first XMLTV pull is retried, and an empty playlist reload does not wipe a guide that already loaded. The vertical group list stays beside the channels and is hidden in the program guide. Each drawn row is kept for that minute and that guide window, so scrolling does not rebuild titles or repaint the other rows. The channel names on the left and the programs on the right stay on the same row in every live group, including Favorites. They stay locked after watching a channel, after Settings, and when the preview spacer or row height changes. If layout is still settling, the lock is tried again until the first visible name and the first visible program are the same channel. The left channel list stays below the preview after Settings and after watching a channel; the spacer is measured from the preview and guide header, not from a zero height leftover from Settings. Opening a channel does not show a remote-control tip. Every live group, including NHL and ESPN+, keeps its channels when the name or the guide says no event, including names cleaned up in Dispatcharr. A channel is hidden only when its name gives a real start time and that event has ended or is not due yet. The guide never removes rows after they are drawn. When a refresh finds that a channel was renamed at the source, that row and its guide cell change to the new event without leaving the group. The program comes from the full guide, then the short guide, then a timed event in the channel name, and the first source with a real program is shown. A placeholder listing or a listing that is only the channel name does not block a later source and is not kept as the guide. A Dispatcharr **No Event** block does not cover a real programme. A channel with no real listing stays in the list and shows **No EPG data**. The startup remote-control tip is not shown.
- **Preview:** In the live guide the preview sits above the program grid. The video is on the left and a shorter channel-and-title card is on the right. It plays with sound, using the same stream headers, HTTP/1.1 client, and live offset as full-screen playback. The video is a normal view, and the surface is detached when you change channel, hide the preview, or leave the screen, so the previous frame does not stay in the top-left corner. A spacer above the channel list is measured from the preview height plus the guide header, so the first channel lines up with the first guide row. After Settings hides the preview, coming back to Live TV shows it again and retries that spacer until the preview has a real height, so the names do not jump to the top of the screen. Scrolling to the last channel and back up keeps each channel on the same row as its guide. If one list reaches the end first, the other is pulled to that row. Returning from full screen, opening a group again, or coming back from Settings scrolls both lists to the same channel. Phones do not show this strip. Back from a live full-screen program on the set-top box keeps that program playing in the preview. After five seconds with no key press it returns to full screen. A key press restarts the wait, and moving through the guide does not swap the preview while that hold is on. Phones do not do this.
- **App stack:** AGP 9.5.3, Kotlin 2.5.0, Gradle 9.9.4, Media3 1.11.1, Coil 3.7.0, OkHttp 5.5.1, ConstraintLayout 2.2.2, SwipeRefreshLayout 1.2.0, MediaRouter 1.9.0, Cast framework 23.0.0, SMBJ 0.15.0. `compileSdk` 37.2, `targetSdk` 35, `minSdk` 24. App version 0.3.26.

### 8. Universal Apple App — iPhone, iPad & Apple TV (`apple/`)
- **Single Shared SwiftUI Codebase:** `apple/` builds both **`ClearCast-iOS`** (universal iPhone + iPad with adaptive `NavigationSplitView` sidebar on iPad and tab bar on iPhone) and **`ClearCast-tvOS`** (Apple TV with Siri Remote focus navigation).
- **Full Cloud Sync & Feature Parity:** Connects directly to your `cloud-api/` backend for Live TV (with `24/7 Channels`, unified `Nutflix` 18+ card pinned last, and 90m/30m event windows), Movies, TV Shows, server-side GIN search, AirPlay + automatic cross-provider failover (`/api/channels/:id/alternates`), telemetry heartbeats, **Copy Config to Other Devices**, and **double-layer local Adult/PIN parental override protection** (matching Android's `GroupLock` FNV-1a PIN hash).
- **Apple Performance & Reliability Optimizations:**
  - **O(1) Pre-Indexed Channel Buckets (`CatalogIndex.swift`):** Pre-builds `LiveCatalogIndex` (applying `groupOrder`, `hiddenGroups`, `groupNames`, `channelNames`, `channelOrder`, `24/7 Channels`, and `Nutflix` pinned last) plus `moviesByCategoryId` / `seriesByCategoryId` maps only when data changes, eliminating linear scans across 10k–50k+ streams during SwiftUI redraws.
  - **HTTP `ETag` / `304 Not Modified` + Instant Disk Cache (`CloudApiClient.swift`, `KeychainStore.swift`):** Persists catalog snapshots in `Library/Caches/ClearCast/` so cold launches render Live TV, Movies, and TV Shows immediately while sending `If-None-Match` headers to skip redundant downloads and JSON decoding whenever the cloud catalog hasn't changed.
  - **Memory-Bounded Image Cache (`ImageCache.swift`):** Replaces uncached SwiftUI `AsyncImage` with an `NSCache` (180 items / 32 MB RAM cap) + 50 MB disk `URLCache` (`CachedMediaImage`) for flicker-free 60/120fps scrolling of channel logos and movie posters on iPhone, iPad, and Apple TV.
  - **Debounced Cancellable Search (`SearchView.swift`):** Debounces live typing by 300 ms and cancels stale in-flight requests automatically.
  - **Hardware Mute Bypass & Instant Dead-Stream Failover (`PlayerView.swift`):** Configures `AVAudioSession` (`.playback` / `.moviePlayback`) so audio plays even when the iPhone silent switch is on, tightens `preferredForwardBufferDuration` to `1.2 s` for faster Live TV lock-in, and observes both `AVPlayerItem.status == .failed` (immediate dead-link failover) and `AVPlayerItemFailedToPlayToEndTime` (mid-stream drop failover).
- **Zero Impact on Android Studio:** Gradle completely ignores `apple/`, so Android `tv` and `mobile` flavors remain untouched.

---

## Option A: Standalone Android App Quickstart (No Server Needed)

1. **Clone the repository:**
   ```bash
   git clone https://github.com/<your-username>/ClearCast-Tuner.git
   cd ClearCast-Tuner/clearcast-tuner
   ```
2. **Open in Android Studio** (JDK 17 / Android Studio JBR, pick `tvRelease` or `mobileRelease` in **Build Variants**) or build from the command line:
   ```powershell
   # Windows PowerShell (verify both flavors: unit tests + release Kotlin compile)
   $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
   .\gradlew.bat :app:gzipDashboardHtml :app:testTvDebugUnitTest :app:testMobileDebugUnitTest :app:compileTvReleaseKotlin :app:compileMobileReleaseKotlin
   ```
3. **Build Release APKs** (auto-copied to `Downloads` as `olympus-iptv-tv-<ver>.apk` and `olympus-iptv-mobile-<ver>.apk`):
   ```powershell
   # Build both TV and Mobile APKs
   .\gradlew.bat :app:assembleRelease
   # Or build just one flavor:
   .\gradlew.bat :app:assembleTvRelease
   .\gradlew.bat :app:assembleMobileRelease
   ```
4. **Add your playlist** directly on the TV/phone, or open the **LAN Dashboard URL** shown on screen from any browser on your home Wi-Fi.

---

## Option B: Self-Hosting the Full 3-Tier Cloud Stack (`cloud-api/`)

### Step 1 — Configure Environment Variables
```bash
cd clearcast-tuner/cloud-api
cp .env.example .env
```
Generate strong secrets and put them in `.env` (**never commit `.env`**):
```bash
# 32-byte AES-256-GCM encryption key for provider credentials at rest
openssl rand -hex 32   # -> paste into CREDENTIALS_KEY

# Optional shared API key for X-Olympus-Api-Key header
openssl rand -hex 32   # -> paste into API_SECRET_KEY
```

### Step 2 — Choose Your PostgreSQL Setup

#### Path 2A: External Managed PostgreSQL (CloudClusters, Neon, Supabase, RDS, etc.)
1. Set `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER`, `PGPASSWORD`, and `PGSSLMODE=require` (or `DATABASE_URL`) in `cloud-api/.env`.
2. Initialize the database schema once:
   ```bash
   psql "$DATABASE_URL" -f schema.sql
   ```
3. Start the API + Ingestion Worker containers:
   ```bash
   docker compose up -d --build
   ```

#### Path 2B: All-in-One Local Docker PostgreSQL (Single Command)
1. In `cloud-api/.env`, set:
   ```env
   PGHOST=postgres
   PGPORT=5432
   PGDATABASE=clearcast_iptv
   PGUSER=postgres
   PGPASSWORD=choose_a_strong_password
   PGSSLMODE=disable
   ```
2. Start PostgreSQL (auto-loads `schema.sql`), the API, and the Worker together:
   ```bash
   docker compose --profile local-db up -d --build
   ```

### Step 3 — Verify Health & Put Behind HTTPS (Reverse Proxy)
The API binds to `127.0.0.1:8443` by default so it is never exposed raw without TLS:
```bash
curl http://127.0.0.1:8443/api/health
```
Point **Caddy**, **Nginx**, or **Cloudflare Tunnel** at `http://127.0.0.1:8443` for automatic HTTPS. Example Caddyfile:
```caddyfile
api.yourdomain.com {
    reverse_proxy 127.0.0.1:8443
}
```

### Step 4 — Connect the Android App to Your Cloud API
1. Copy `local.properties.example` settings into your local (gitignored) `clearcast-tuner/local.properties`:
   ```properties
   portal.cloudUrl=https://api.yourdomain.com
   ```
2. Rebuild the app. When you log in on any TV or phone, it automatically registers the playlist in PostgreSQL (`POST /api/setup`), triggers immediate ingestion via `NOTIFY olympus_sync`, and syncs lineups, favorites, and filtered live catalogs across all your devices.

---

## Option C: Building & Signing for iPhone, iPad & Apple TV (`apple/`)

Apple binaries (`.ipa`) must be compiled with **Xcode on macOS** (Android Studio cannot compile Swift/Apple targets). You have two paths:

### Path 1 — Automatic Build via GitHub Actions (No Mac Needed)
1. Push your repo to GitHub. The workflow in `.github/workflows/apple-build.yml` automatically runs on `macos-latest` whenever `apple/**` changes (or via **Actions → Run workflow**).
2. It runs `swift test` on `ClearCastCoreTests`, generates `ClearCastTuner.xcodeproj` via **XcodeGen**, and uploads unsigned `.ipa` artifacts (`ClearCastTuner-iOS-iPadOS-unsigned.ipa` and `ClearCastTuner-tvOS-unsigned.ipa`).
3. Download the `.ipa` artifact on Windows and sign/install it onto your iPhone, iPad, or Apple TV using **Sideloadly** or **AltStore** (or sign/upload to **TestFlight** with an Apple Developer account).

### Path 2 — Local Build & Sign on a Mac with Xcode
```bash
cd clearcast-tuner/apple
swift test                    # Run ClearCastCore unit tests
brew install xcodegen         # One-time install
xcodegen generate             # Generates ClearCastTuner.xcodeproj
open ClearCastTuner.xcodeproj # Select your Signing Team, pick ClearCast-iOS or ClearCast-tvOS, and Run / Archive
```

---

## Keeping Your Fork & Secrets Safe

- **Never commit** `.env`, `local.properties`, `*.jks`, `*.keystore`, `*.pem`, `*.key`, `cloud-api/data/`, or `cloud-api/certs/` — all of these are blocked by `.gitignore`.
- Rotate `CREDENTIALS_KEY` and `PGPASSWORD` before exposing any server to the internet.
- Keep `BIND_HOST=127.0.0.1` and `ENABLE_WEB_DASHBOARD=false` unless you intentionally configure TLS + authentication in front of your server.
- Enable **GitHub Secret Scanning & Push Protection** in your repository settings before pushing.

---

## Revision History & Changelog

For the complete version-by-version release notes (**0.2.83 through latest**), see [**`CHANGELOG.md`**](./CHANGELOG.md).

| Version | Highlights |
| --- | --- |
| **0.3.26 (Latest)** | Live TV still starts in about a second and stays about 1 second behind the live edge without freezing after the first burst. Listings load before the preview stream. Cached channel-name fillers are ignored, XMLTV is retried, and guide cells show the airing event or **No EPG data**, not the channel name. |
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
| **0.3.12** | Live TV opens with the vertical group list in the saved order beside the channels. The program guide hides that list. Sports is the red scoreboard, titled Sports, with a left rail of league logos, a hero matchup, day rows, Live now, Today, Standings, My Teams, Highlights, Networks, and NFL RedZone. Music is titled Music: cover art on the shelves, mood chips, and Home, New, Radio, Library, Search, and Settings. Sports boards and music pages stay cached, and a cover that is already on screen is not downloaded again. |
| **0.3.11** | Live TV opens with the vertical group list in the saved order beside the channels. The program guide hides that list. Sports is the red scoreboard: hero matchup, day rows, Live now, Today, Standings, My Teams, Highlights, Networks, and NFL RedZone. Music is cover shelves with mood chips, Home, New, Radio, Library, Search, and Settings. |
| **0.3.10** | Set-top Live TV, Movies, and Shows follow the Afterglow layout: A–Z groups, Catch-up then local and sports groups, NFL groups, and `18+` last. The group picker is a wide grid. Opening a group hides that grid and shows the channels and the guide. Provider 24/7 groups are hidden because those channels live in 24/7 Channels; a 24/7 group whose name contains VOD stays separate. `_Favorites` loads inside Favorites. 24/7 channels show `S#E#` and the episode name on the current program. Up and Down walk every channel in the group. The preview sits above the guide, with the channel and title to its right. Posters are 84×120. Sports sits under Search as Sports Trak: red field, horizontal league bar (All through L1), and Live, Upcoming, and Final. Music is V-Musik, with Home, New, Radio, Library, Search, and Settings, and Home, New, and Radio are titled shelves. Sources adds Emby Connect and an Emby server sign-in. Queue and Reminders open on their own, and My Library is off the rail. Sports boards, music pages, and Emby servers load in parallel and stay cached. On a set-top box the screensaver stays off while music plays, and Home stops it. Phones use the top Menu and have no bottom bar. Opening Live TV and scrolling the guide reuse cached categories, current programs, and drawn rows. Stable libraries moved to Gradle 9.9.4, ConstraintLayout 2.2.2, SwipeRefreshLayout 1.2.0, MediaRouter 1.9.0, Cast framework 23.0.0, and SMBJ 0.15.0. |
| **0.3.9** | Sports Trak left rail, V-Musik tabs, preview above the guide, Live TV groups kept on screen, and `S#E#` on the current 24/7 program. |
| **0.3.8** | Afterglow group order, `_Favorites` inside Favorites, 84×120 posters, Sports, Music, and Sources on the rail, phone Menu with no bottom bar, and cached guide rows. |
| **0.3.7** | Phones keep the bottom bar. The show page matches the set-top season list: episode name, `S6:E1 · runtime · date`, synopsis, and a season chip that scrolls fully into view. |
| **0.3.6** | Android TV two-rail guide (left nav does not auto-open categories; Right or OK does), live welcome clock with seconds, no bottom bar on TV, compact category rows, Favorites then New / Just Added, Live TV groups prebuilt on the welcome screen and drawn before the channel list and EPG, side-by-side channel number/logo/name and EPG, immersive program pane, audible far-right preview that clears its surface on screen changes, Jellyfin-style weekly poster grid, episode rows with season chips, and “Nothing new releasing this week” when a category has no match. Toolchain: AGP 9.5.3, Kotlin 2.5.0, Gradle 9.9.3, Media3 1.11.1, Coil 3.7.0, OkHttp 5.5.1, compileSdk 37.2 |
| **0.3.1** | Dedicated `tv` & `mobile` Gradle product flavors, Galaxy Z Fold unfold layout fix, **Multi-Device Copy Config** (Android Settings + Web Dashboard + `POST /api/devices/clone`) with **double-layer adult/PIN override protection**, **SHA-1 Smart Cloud Sync Diffing** (`worker.js`), widened **90m pre-event / 30m post-event** live sports window (handles 1-hour provider timezone offsets), faster Live TV ExoPlayer startup lock-in (`PlayerBuffers`), plus the monorepo Docker `cloud-api/` backend (low-memory Brotli/Gzip, GIN FTS, 60s export cache, proxy relay caps, instant token revocation, advisory locks, AES-256-GCM, optional `local-db` Postgres & `gluetun` VPN profiles), multi-provider failover, M3U/XMLTV export, Xtream catch-up parity, opt-in HDHomeRun tuner & shared stream proxy, DVR series rules, stream health telemetry, cleaner TV guide cells, `24/7 Channels` country-filter fix, unified `Nutflix` (18+) last card, multi-device offline editing & deletion, Live-only Groups/Channels & compact Settings LAN UI, D-Pad focus fixes, and Fire TV hot-path optimizations |
| **[0.2.142](./CHANGELOG.md#whats-in-02142)** | Unified `24/7 Channels` group, live event & guide sync (`ESPN+` / `Disney+` / PPV), split channel/group sanitization, TV EPG Edits & Web-UI Access layout polish |
| **[0.2.137](./CHANGELOG.md#whats-in-02137)** | Local major networks (`FOX`/`ABC`/`CBS`/`NBC`/`PBS`) with offline ZIP fallback, self-healing group names, revamped Web-UI Settings & EPG tools, API key auth |
| **[0.2.132](./CHANGELOG.md#whats-in-02132)** | Mobile Live TV guide row alignment & scroll lock, pinch-to-zoom & 2× long-press gestures, Google Drive & OneDrive DVR cloud upload |
| **[0.2.127 – 0.2.83](./CHANGELOG.md#whats-in-02127)** | Pro Features & Household Profiles, universal Android 7–16 / Fire OS / Google TV Streamer (4K) support, cloud sync, title pages, and DVR/Reminders foundation |

---

## License

Open-source for personal and educational use. Feel free to fork, customize, and self-host your own instance.
