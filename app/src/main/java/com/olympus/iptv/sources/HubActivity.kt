package com.olympus.iptv.sources

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import coil3.load
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.olympus.iptv.OlympusIptvApp
import com.olympus.iptv.R
import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.ContentKind
import com.olympus.iptv.databinding.ActivityHubBinding
import com.olympus.iptv.databinding.ItemHubRowBinding
import com.olympus.iptv.databinding.ItemSourceTileBinding
import com.olympus.iptv.playlist.CatalogDb
import com.olympus.iptv.ui.player.PlayerActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HubActivity : AppCompatActivity() {
    private lateinit var binding: ActivityHubBinding
    private val rows = HubAdapter { open(it) }
    private val sourceTiles = SourceTileAdapter { openSourceTile(it) }
    private var sourcesPage = "home"
    private val shelves = MusicShelfAdapter { openMusicCard(it) }
    private val sportsPage = SportsPageAdapter(::openGame, ::followGame, ::seeDay)
    private var slate = emptyList<SportsGame>()
    private var sportsTool = "today"
    private var sportsLeague: String? = null
    private var seenDay: String? = null
    private var heroInjuries = ""
    private var injuryFor: String? = null
    private val dayOf = HashMap<String, String>()
    private var followedHold: Set<String>? = null
    private val eastern = java.util.TimeZone.getTimeZone("America/New_York")
    private val dayFormat = java.text.SimpleDateFormat("EEE d", java.util.Locale.US).apply {
        timeZone = eastern
    }
    private val clockFormat = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).apply {
        timeZone = eastern
    }
    private val clockTick = Runnable { paintClock() }
    private val playlistId by lazy { intent.getStringExtra(EXTRA_PLAYLIST).orEmpty() }
    private val mode by lazy { intent.getStringExtra(EXTRA_MODE) ?: MODE_SPORTS }
    private val trail = ArrayList<Step>()
    private var pinJob: Job? = null
    private var loadJob: Job? = null
    private var ytm = false
    private var musicHome = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHubBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.hubList.layoutManager = LinearLayoutManager(this)
        binding.hubList.adapter = rows
        binding.hubList.itemAnimator = null
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (mode == MODE_MUSIC && !musicHome) {
                    val home = binding.hubChipRow.getChildAt(0)
                    if (home != null) selectMusic(home)
                    showMusicHome()
                    return
                }
                if (mode == MODE_SPORTS && (seenDay != null || binding.hubList.adapter !== sportsPage)) {
                    seenDay = null
                    sportsTool = "today"
                    paintSportsTools()
                    paintSports()
                    return
                }
                if (mode == MODE_SOURCES && sourcesPage != "home") {
                    sourcesPage = "home"
                    showSources()
                    return
                }
                if (trail.size > 1 && mode != MODE_SOURCES && mode != MODE_SPORTS) {
                    trail.removeAt(trail.lastIndex)
                    showStep(trail.last())
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
        binding.hubTitle.text = titleFor(mode)
        when (mode) {
            MODE_SPORTS -> showLeagues()
            MODE_MUSIC -> openMusic()
            MODE_SOURCES -> showSources()
            MODE_REQUEST -> showRequest()
            MODE_JELLYFIN -> push("jelly-views", intent.getStringExtra(EXTRA_SERVER).orEmpty(), "")
            MODE_PLEX -> push("plex-sections", "", "")
        }
    }

    override fun onResume() {
        super.onResume()
        if (mode == MODE_SOURCES) showSources()
        if (mode == MODE_SPORTS) paintClock()
    }

    override fun onPause() {
        binding.hubClock.removeCallbacks(clockTick)
        super.onPause()
    }

    override fun onDestroy() {
        pinJob?.cancel()
        super.onDestroy()
    }

    private fun titleFor(which: String): String = when (which) {
        MODE_MUSIC -> getString(R.string.music_v)
        MODE_SOURCES -> getString(R.string.nav_sources)
        MODE_REQUEST -> getString(R.string.source_add_request)
        MODE_JELLYFIN -> "Jellyfin"
        MODE_PLEX -> "Plex"
        else -> getString(R.string.sports_trak)
    }

    private fun showLeagues() {
        binding.hubRoot.setBackgroundResource(R.drawable.bg_sports)
        binding.hubRail.visibility = View.VISIBLE
        val railWidth = (76 * resources.displayMetrics.density).toInt()
        binding.hubRail.layoutParams = binding.hubRail.layoutParams.apply { width = railWidth }
        binding.hubRailTitle.visibility = View.GONE
        binding.hubTitle.text = getString(R.string.sports_trak)
        fillLeagueRail()
        binding.hubChips.visibility = View.VISIBLE
        binding.hubClock.visibility = View.VISIBLE
        binding.hubMoods.visibility = View.GONE
        binding.hubNotice.visibility = View.GONE
        binding.hubList.adapter = sportsPage
        val row = binding.hubChipRow
        row.removeAllViews()
        row.addView(toolChip("live", getString(R.string.sports_live_now)) { sportsTool = "live"; seenDay = null; paintSports() })
        row.addView(toolChip("today", getString(R.string.sports_today)) { sportsTool = "today"; seenDay = null; paintSports() })
        row.addView(toolChip("standings", getString(R.string.sports_standings)) { showStandings() })
        row.addView(toolChip("teams", getString(R.string.sports_my_teams)) { sportsTool = "teams"; seenDay = null; paintSports() })
        row.addView(toolChip("highlights", getString(R.string.sports_highlights)) { showHighlights() })
        row.addView(toolChip("networks", getString(R.string.sports_networks)) { showNetworks() })
        paintSportsTools()
        paintClock()
        loadSports()
        row.getChildAt(1)?.requestFocus()
    }

    private fun fillLeagueRail() {
        val column = binding.hubRailColumn
        while (column.childCount > 1) column.removeViewAt(column.childCount - 1)
        column.addView(leagueButton(null))
        for (item in LEAGUES) column.addView(leagueButton(item))
        paintLeagueRail()
    }

    private fun leagueButton(item: League?): ImageView {
        val density = resources.displayMetrics.density
        val size = (44 * density).toInt()
        val gap = (8 * density).toInt()
        return ImageView(this).apply {
            tag = item?.league ?: ALL_ID
            contentDescription = item?.label ?: getString(R.string.sports_all)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, size).apply {
                bottomMargin = gap
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(gap, gap, gap, gap)
            setBackgroundResource(R.drawable.bg_hub_card)
            isFocusable = true
            isClickable = true
            if (item == null) {
                setImageResource(R.drawable.ic_nav_sports)
            } else {
                load(item.logo)
            }
            setOnClickListener {
                sportsLeague = item?.league
                seenDay = null
                sportsTool = "today"
                binding.hubTitle.text = item?.label ?: getString(R.string.sports_trak)
                paintLeagueRail()
                paintSportsTools("today")
                if (binding.hubList.adapter !== sportsPage) {
                    binding.hubList.adapter = sportsPage
                }
                paintSports()
            }
        }
    }

    private fun paintLeagueRail() {
        val selected = sportsLeague ?: ALL_ID
        val column = binding.hubRailColumn
        for (index in 1 until column.childCount) {
            column.getChildAt(index).isSelected = column.getChildAt(index).tag == selected
        }
    }

    private fun chosenLeague(): League =
        LEAGUES.firstOrNull { it.league == sportsLeague } ?: LEAGUES.first { it.league == "nfl" }

    private fun toolChip(id: String, label: String, onClick: () -> Unit): TextView {
        return chip(label) {
            paintSportsTools(id)
            onClick()
        }.apply { tag = id }
    }

    private fun paintSportsTools(selected: String = sportsTool) {
        val row = binding.hubChipRow
        for (index in 0 until row.childCount) {
            val chip = row.getChildAt(index) as TextView
            val on = chip.tag == selected
            chip.isSelected = on
            chip.setTextColor(getColor(if (on) R.color.accent else R.color.text_primary))
        }
    }

    private fun paintClock() {
        binding.hubClock.text = clockFormat.format(java.util.Date())
        binding.hubClock.removeCallbacks(clockTick)
        binding.hubClock.postDelayed(clockTick, 30_000L)
    }

    private fun loadSports() {
        binding.hubStatus.text = getString(R.string.sports_loading)
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    SportsApi.slate(LEAGUES.map { Triple(it.sport, it.league, it.short) })
                }
            }
            if (result.isFailure) {
                binding.hubStatus.text = result.exceptionOrNull()?.message ?: getString(R.string.sports_none)
                sportsPage.submit(null, "", emptyList())
                return@launch
            }
            slate = result.getOrDefault(emptyList())
            stampDays(slate)
            heroInjuries = ""
            injuryFor = null
            paintSports()
            val hero = slate.firstOrNull { it.state == "in" } ?: slate.firstOrNull { it.state == "pre" }
            if (hero != null) {
                val heroId = hero.id
                val note = runCatching { withContext(Dispatchers.IO) { SportsApi.injuries(hero) } }.getOrDefault("")
                if (note.isNotBlank() && injuryFor == null) {
                    heroInjuries = note
                    injuryFor = heroId
                    paintSports()
                }
            }
        }
    }

    private fun paintSports() {
        binding.hubList.adapter = sportsPage
        val games = filteredGames()
        if (games.isEmpty()) {
            sportsPage.submit(null, "", emptyList())
            binding.hubStatus.text = if (sportsTool == "teams") getString(R.string.sports_follow_empty) else getString(R.string.sports_none)
            return
        }
        binding.hubStatus.text = ""
        val day = seenDay
        if (day != null) {
            val picked = games.filter { dayLabel(it) == day }
            sportsPage.submit(null, "", listOf(SportsPageAdapter.Day(day, picked)))
            return
        }
        val hero = games.firstOrNull { it.state == "in" } ?: games.firstOrNull { it.state == "pre" } ?: games.first()
        val rest = games.filter { it.id != hero.id }
        val groups = LinkedHashMap<String, ArrayList<SportsGame>>()
        for (game in rest) {
            groups.getOrPut(dayLabel(game)) { ArrayList() }.add(game)
        }
        val note = if (hero.id == injuryFor) heroInjuries else ""
        sportsPage.submit(hero, note, groups.map { SportsPageAdapter.Day(it.key, it.value) })
    }

    private fun stampDays(games: List<SportsGame>) {
        dayOf.clear()
        if (games.isEmpty()) return
        val now = java.util.Calendar.getInstance(eastern)
        val tomorrow = java.util.Calendar.getInstance(eastern).apply { add(java.util.Calendar.DAY_OF_YEAR, 1) }
        val todayYear = now.get(java.util.Calendar.YEAR)
        val todayDay = now.get(java.util.Calendar.DAY_OF_YEAR)
        val tomorrowYear = tomorrow.get(java.util.Calendar.YEAR)
        val tomorrowDay = tomorrow.get(java.util.Calendar.DAY_OF_YEAR)
        val later = getString(R.string.sports_later)
        val next = getString(R.string.sports_tomorrow)
        val todayName = getString(R.string.sports_today)
        val day = java.util.Calendar.getInstance(eastern)
        for (game in games) {
            if (game.startMs <= 0L) {
                dayOf[game.id] = game.status.ifBlank { todayName }
                continue
            }
            day.timeInMillis = game.startMs
            val year = day.get(java.util.Calendar.YEAR)
            val dayOfYear = day.get(java.util.Calendar.DAY_OF_YEAR)
            dayOf[game.id] = when {
                year == todayYear && dayOfYear == todayDay -> later
                year == tomorrowYear && dayOfYear == tomorrowDay -> next
                else -> dayFormat.format(day.time)
            }
        }
    }

    private fun filteredGames(): List<SportsGame> {
        val followed = followedTeams()
        val league = sportsLeague
        return slate.filter { game ->
            if (league != null && game.league != league) return@filter false
            when (sportsTool) {
                "live" -> game.state == "in"
                "teams" -> game.away.name in followed || game.home.name in followed ||
                    game.away.short in followed || game.home.short in followed
                else -> true
            }
        }
    }

    private fun dayLabel(game: SportsGame): String = dayOf[game.id] ?: getString(R.string.sports_today)

    private fun seeDay(label: String) {
        seenDay = label
        paintSports()
    }

    private fun followGame(game: SportsGame) {
        val prefs = getSharedPreferences("sports-follow", MODE_PRIVATE)
        val names = prefs.getStringSet("teams", emptySet()).orEmpty().toMutableSet()
        val team = game.home.short
        if (team in names) names.remove(team) else names.add(team)
        prefs.edit().putStringSet("teams", names).apply()
        followedHold = names
        binding.hubStatus.text = getString(R.string.sports_follow_added, names.joinToString(", ").ifBlank { team })
    }

    private fun followedTeams(): Set<String> {
        followedHold?.let { return it }
        val names = getSharedPreferences("sports-follow", MODE_PRIVATE).getStringSet("teams", emptySet()).orEmpty()
        followedHold = names
        return names
    }

    private fun showStandings() {
        sportsTool = "standings"
        val league = chosenLeague()
        val sport = league.sport
        val code = league.league
        binding.hubList.adapter = rows
        binding.hubStatus.text = getString(R.string.sports_loading)
        load { SportsApi.standings(sport, code) }
    }

    private fun showHighlights() {
        sportsTool = "highlights"
        val league = chosenLeague()
        val sport = league.sport
        val code = league.league
        binding.hubList.adapter = rows
        binding.hubStatus.text = getString(R.string.sports_loading)
        load { SportsApi.news(sport, code) }
    }

    private fun showNetworks() {
        sportsTool = "networks"
        binding.hubList.adapter = rows
        binding.hubStatus.text = getString(R.string.sports_loading)
        load {
            if (playlistId.isBlank()) return@load emptyList()
            val db = (application as OlympusIptvApp).catalogDb
            val names = listOf("ESPN", "MSG", "TNT", "TBS", "FS1", "NBC Sports", "ABC", "CBS", "FOX", "NFL Network", "NBA TV", "NHL Network")
            val parts = names.map { name ->
                java.util.concurrent.CompletableFuture.supplyAsync {
                    runCatching { db.searchChannels(playlistId, CatalogDb.LIVE, name, 4) }.getOrDefault(emptyList())
                        .filter { it.streamUrl.isNotBlank() && it.name.contains(name, ignoreCase = true) }
                        .map { MediaRow(it.id, it.name, name, "network", it.streamUrl) }
                }
            }
            val seen = HashSet<String>()
            val rows = ArrayList<MediaRow>()
            for (part in parts) {
                for (row in part.get()) {
                    if (seen.add(row.id)) rows.add(row)
                }
            }
            rows
        }
    }

    private fun openGame(game: SportsGame) {
        if (game.state == "in") {
            openLiveGame(game)
            return
        }
        watch(MediaRow(game.id, game.away.short, game.broadcast, game.state, "${game.away.short}|${game.home.short}"))
    }

    private fun openLiveGame(game: SportsGame) {
        val networks = broadcastNetworks(game.broadcast)
        val teams = listOf(game.away.short, game.home.short, game.away.name, game.home.name)
            .map { it.trim() }
            .filter { it.length >= 3 }
            .distinct()
        if (playlistId.isBlank() || (networks.isEmpty() && teams.isEmpty())) {
            binding.hubStatus.text = getString(R.string.sports_no_channel)
            return
        }
        binding.hubStatus.text = getString(R.string.sports_loading)
        lifecycleScope.launch {
            val match = withContext(Dispatchers.IO) {
                val db = (application as OlympusIptvApp).catalogDb
                var best: Channel? = null
                var bestScore = 0
                for (network in networks) {
                    val hits = runCatching {
                        db.searchChannels(playlistId, CatalogDb.LIVE, network, 48)
                    }.getOrDefault(emptyList())
                    for (hit in hits) {
                        if (hit.streamUrl.isBlank()) continue
                        var score = networkScore(hit.name, network)
                        if (score < 0) continue
                        if (namesGame(hit.name, game)) score += 250
                        if (placeholderChannel(hit.name)) score -= 60
                        if (score > bestScore) {
                            best = hit
                            bestScore = score
                        }
                    }
                }
                val picked = best ?: teams.flatMap { name ->
                    runCatching { db.searchChannels(playlistId, CatalogDb.LIVE, name, 8) }.getOrDefault(emptyList())
                }.firstOrNull { channel ->
                    channel.streamUrl.isNotBlank() && teams.all { channel.name.contains(it, ignoreCase = true) }
                } ?: teams.flatMap { name ->
                    runCatching { db.searchChannels(playlistId, CatalogDb.LIVE, name, 8) }.getOrDefault(emptyList())
                }.firstOrNull { it.streamUrl.isNotBlank() }
                picked?.let { db.readChannel(playlistId, CatalogDb.LIVE, it.id) } ?: picked
            }
            if (match == null || match.streamUrl.isBlank()) {
                binding.hubStatus.text = getString(R.string.sports_no_channel)
            } else {
                binding.hubStatus.text = getString(R.string.sports_airing_on, match.name)
                startActivity(PlayerActivity.intent(this@HubActivity, match, game.broadcast, game.status, 0, playlistId))
            }
        }
    }

    private fun broadcastNetworks(broadcast: String): List<String> {
        val body = broadcast.substringAfter(':', broadcast).trim()
        if (body.isBlank()) return emptyList()
        return body.split(Regex("\\s*/\\s*|\\s*,\\s*|\\s+&\\s+|\\s+and\\s+", RegexOption.IGNORE_CASE))
            .map { it.trim() }
            .filter { it.length >= 2 }
            .distinct()
    }

    private fun namesGame(name: String, game: SportsGame): Boolean {
        val pairs = listOf(
            game.away.short to game.home.short,
            game.away.name to game.home.name
        )
        return pairs.any { (away, home) ->
            away.length >= 3 && home.length >= 3 &&
                name.contains(away, ignoreCase = true) &&
                name.contains(home, ignoreCase = true)
        }
    }

    private fun placeholderChannel(name: String): Boolean {
        val tail = name.substringAfterLast(':').substringAfterLast('|').trim()
        return com.olympus.iptv.data.NameStrip.isPlaceholderEvent(tail) ||
            com.olympus.iptv.data.NameStrip.isPlaceholderEvent(name)
    }

    private fun networkScore(name: String, network: String): Int {
        val clean = name.lowercase().replace(Regex("\\b(fhd|uhd|hd|sd|4k)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val needle = network.lowercase().trim()
        if (needle.isEmpty() || !clean.contains(needle)) return -1
        var score = when {
            clean == needle -> 100
            clean.startsWith("$needle ") || clean.startsWith("$needle|") -> 80
            else -> 40
        }
        for (extra in listOf("news", "deportes", "plus", "+", " goal")) {
            if (extra in clean && extra !in needle) score -= 30
        }
        return score
    }

    private fun openMusic() {
        ytm = true
        binding.hubRoot.setBackgroundColor(getColor(R.color.black))
        binding.hubRail.visibility = View.GONE
        binding.hubTitle.text = getString(R.string.music_v)
        binding.hubTitle.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_nav_music, 0, 0, 0)
        binding.hubChips.visibility = View.VISIBLE
        binding.hubClock.visibility = View.GONE
        binding.hubList.adapter = shelves
        val row = binding.hubChipRow
        row.removeAllViews()
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        row.addView(musicChip(getString(R.string.music_home)) { showMusicHome() })
        row.addView(musicChip(getString(R.string.music_new)) { showMusicFace { YtmApi.newFace() } })
        row.addView(musicChip(getString(R.string.search)) { showMusicSearch() })
        selectMusic(row.getChildAt(0))
        showMusicHome()
    }

    private fun musicChip(label: String, onClick: () -> Unit): TextView {
        lateinit var view: TextView
        view = chip(label) {
            selectMusic(view)
            onClick()
        }
        return view
    }

    private fun selectMusic(picked: View) {
        val row = binding.hubChipRow
        for (index in 0 until row.childCount) {
            val chip = row.getChildAt(index) as TextView
            val on = chip === picked
            chip.isSelected = on
            chip.setTextColor(getColor(if (on) R.color.accent else R.color.text_primary))
        }
    }

    private fun showMusicHome() {
        ytm = true
        musicHome = true
        binding.hubActions.removeAllViews()
        binding.hubNotice.visibility = View.VISIBLE
        binding.hubNotice.text = getString(R.string.music_picks_note)
        showMusicFace(showMoods = true) { YtmApi.homeFace() }
    }

    private fun showMusicFace(showMoods: Boolean = false, block: () -> MusicFace) {
        ytm = true
        binding.hubList.adapter = shelves
        if (!showMoods) {
            binding.hubMoods.visibility = View.GONE
            binding.hubNotice.visibility = View.GONE
        }
        binding.hubStatus.text = getString(R.string.music_youtube)
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { block() } }
            if (result.isFailure) {
                binding.hubStatus.text = result.exceptionOrNull()?.message ?: getString(R.string.music_none)
                shelves.submit(emptyList())
                return@launch
            }
            val face = result.getOrDefault(MusicFace())
            if (showMoods) showMoods(face.moods)
            if (face.shelves.isEmpty()) {
                binding.hubStatus.text = getString(
                    if (musicHome) R.string.music_none else R.string.music_album_empty
                )
                if (musicHome) shelves.submit(emptyList())
                return@launch
            }
            shelves.submit(face.shelves)
            binding.hubStatus.text = ""
        }
    }

    private fun showMoods(moods: List<MusicCard>) {
        val board = binding.hubMoodRow
        board.removeAllViews()
        binding.hubMoods.visibility = if (moods.isEmpty()) View.GONE else View.VISIBLE
        if (moods.isEmpty()) return
        binding.hubMoods.scrollTo(0, 0)
        for (mood in moods) {
            board.addView(moodChip(mood.title) {
                musicHome = false
                binding.hubNotice.visibility = View.GONE
                binding.hubMoods.visibility = View.GONE
                showMusicFace { YtmApi.openFace(mood.browseId, mood.params) }
            })
        }
    }

    private fun moodChip(label: String, onClick: () -> Unit): TextView {
        val density = resources.displayMetrics.density
        return TextView(this).apply {
            text = label
            textSize = 16f
            isFocusable = true
            isClickable = true
            setPadding((18 * density).toInt(), (9 * density).toInt(), (18 * density).toInt(), (9 * density).toInt())
            setBackgroundResource(R.drawable.bg_mood_chip)
            setTextColor(getColorStateList(R.color.mood_chip_text))
            setOnClickListener { onClick() }
            setOnFocusChangeListener { view, focused ->
                if (!focused) return@setOnFocusChangeListener
                val extra = (24 * density).toInt()
                val shown = android.graphics.Rect(view.left - extra, view.top, view.right + extra, view.bottom)
                binding.hubMoods.requestChildRectangleOnScreen(binding.hubMoodRow, shown, true)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (8 * density).toInt() }
        }
    }

    private fun openMusicCard(card: MusicCard) {
        if (card.browseId.isNotBlank()) {
            musicHome = false
            binding.hubNotice.visibility = View.GONE
            binding.hubMoods.visibility = View.GONE
            showMusicFace { YtmApi.openFace(card.browseId, card.params) }
            return
        }
        if (card.videoId.length == 11) {
            playYtm(MediaRow(card.videoId, card.title, card.subtitle, "ytm"))
        }
    }

    private fun showMusicSearch() {
        ytm = true
        if (binding.hubActions.childCount == 0) {
            val field = android.widget.EditText(this).apply {
                hint = getString(R.string.search)
                setSingleLine(true)
                setTextColor(getColor(R.color.text_primary))
                setHintTextColor(getColor(R.color.text_secondary))
                minWidth = (360 * resources.displayMetrics.density).toInt()
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
                setOnEditorActionListener { _, _, _ ->
                    val query = text?.toString().orEmpty()
                    if (query.isNotBlank()) showMusicFace { YtmApi.searchFace(query) }
                    true
                }
            }
            binding.hubActions.addView(field)
            field.requestFocus()
        }
        binding.hubMoods.visibility = View.GONE
        binding.hubNotice.visibility = View.GONE
        binding.hubList.adapter = shelves
        shelves.submit(emptyList())
        binding.hubStatus.text = ""
    }

    private fun loadYtm(block: () -> List<MediaRow>) {
        binding.hubStatus.text = getString(R.string.music_youtube)
        load(block)
    }

    private fun playYtm(row: MediaRow) {
        binding.hubStatus.text = getString(R.string.source_checking)
        lifecycleScope.launch {
            val url = runCatching { withContext(Dispatchers.IO) { YtmApi.audio(row.id) } }.getOrElse {
                binding.hubStatus.text = it.message
                return@launch
            }
            binding.hubStatus.text = ""
            play(row.title, url, false, music = true, art = YtmApi.playbackArt(), caption = row.detail)
        }
    }

    private fun showSources() {
        binding.hubChips.visibility = View.GONE
        val widthDp = resources.configuration.screenWidthDp
        val span = if (widthDp >= 900) 4 else if (widthDp >= 600) 3 else 2
        val grid = binding.hubList.layoutManager as? androidx.recyclerview.widget.GridLayoutManager
        if (grid == null || grid.spanCount != span) {
            binding.hubList.layoutManager = androidx.recyclerview.widget.GridLayoutManager(this, span)
        }
        binding.hubList.adapter = sourceTiles
        binding.hubTitle.text = when (sourcesPage) {
            "emby" -> getString(R.string.source_emby)
            "jellyfin" -> getString(R.string.source_jellyfin)
            else -> getString(R.string.nav_sources)
        }
        val book = SourcesStore.read(this)
        val tiles = ArrayList<SourceTile>()
        when (sourcesPage) {
            "emby" -> {
                tiles.add(SourceTile("emby-server", getString(R.string.source_emby_password), getString(R.string.source_emby_server), "emby-server"))
                tiles.add(SourceTile("emby-connect", getString(R.string.source_emby_connect), getString(R.string.source_email), "emby-connect"))
                for (server in book.serversFor("emby")) {
                    tiles.add(SourceTile(server.userId, server.name.ifBlank { getString(R.string.source_emby) }, server.url, "open-server"))
                }
            }
            "jellyfin" -> {
                tiles.add(SourceTile("add-jellyfin", getString(R.string.source_add_jellyfin), getString(R.string.source_address), "add-jellyfin"))
                for (server in book.serversFor("jellyfin")) {
                    tiles.add(SourceTile(server.userId, server.name.ifBlank { getString(R.string.source_jellyfin) }, server.url, "open-server"))
                }
            }
            else -> {
                val plex = book.plex
                val request = book.jellyseerr
                val music = book.music
                tiles.add(SourceTile("emby", getString(R.string.source_emby), linkedLabel(book.serversFor("emby")), "emby"))
                tiles.add(SourceTile("jellyfin", getString(R.string.source_jellyfin), linkedLabel(book.serversFor("jellyfin")), "jellyfin"))
                tiles.add(SourceTile(
                    "request",
                    "Jellyseerr",
                    if (request == null || request.apiKey.isBlank()) getString(R.string.source_not_linked) else request.url,
                    "request"
                ))
                tiles.add(SourceTile(
                    "music",
                    getString(R.string.source_music_server),
                    if (music == null || music.url.isBlank()) getString(R.string.source_not_linked) else music.url,
                    "music"
                ))
                tiles.add(SourceTile(
                    "plex",
                    "Plex",
                    if (plex == null || plex.token.isBlank()) getString(R.string.source_not_linked) else plex.serverName.ifBlank { plex.serverUrl },
                    "plex"
                ))
            }
        }
        sourceTiles.submit(tiles)
        binding.hubStatus.text = ""
        focusSourceTile()
    }

    private fun linkedLabel(servers: List<JellyfinLink>): String {
        if (servers.isEmpty()) return getString(R.string.source_not_linked)
        return servers.joinToString { it.name.ifBlank { it.url } }
    }

    private fun openSourceTile(tile: SourceTile) {
        when (tile.action) {
            "emby" -> {
                sourcesPage = "emby"
                showSources()
            }
            "jellyfin" -> {
                sourcesPage = "jellyfin"
                showSources()
            }
            "emby-server" -> startActivity(SourceFormActivity.intent(this, SourceFormActivity.KIND_EMBY))
            "emby-connect" -> startActivity(SourceFormActivity.intent(this, SourceFormActivity.KIND_EMBY_CONNECT))
            "add-jellyfin" -> startActivity(SourceFormActivity.intent(this, SourceFormActivity.KIND_JELLYFIN))
            "open-server" -> startActivity(intent(this, MODE_JELLYFIN, playlistId, tile.id))
            "plex" -> {
                val plex = SourcesStore.read(this).plex
                if (plex == null || plex.token.isBlank()) linkPlex() else startActivity(intent(this, MODE_PLEX, playlistId))
            }
            "request" -> {
                val link = SourcesStore.read(this).jellyseerr
                if (link == null || link.apiKey.isBlank()) {
                    startActivity(SourceFormActivity.intent(this, SourceFormActivity.KIND_REQUEST))
                } else {
                    startActivity(intent(this, MODE_REQUEST, playlistId))
                }
            }
            "music" -> startActivity(SourceFormActivity.intent(this, SourceFormActivity.KIND_MUSIC))
        }
    }

    private fun focusSourceTile() {
        binding.hubList.post {
            binding.hubList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
        }
    }

    private fun showRequest() {
        val link = SourcesStore.read(this).jellyseerr
        if (link == null || link.apiKey.isBlank()) {
            startActivity(SourceFormActivity.intent(this, SourceFormActivity.KIND_REQUEST))
            finish()
            return
        }
        val field = android.widget.EditText(this).apply {
            hint = getString(R.string.search)
            setSingleLine(true)
            setTextColor(getColor(R.color.text_primary))
            setHintTextColor(getColor(R.color.text_secondary))
            minWidth = (360 * resources.displayMetrics.density).toInt()
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, _, _ ->
                searchRequest(link, text?.toString().orEmpty())
                true
            }
        }
        binding.hubActions.addView(field)
        field.requestFocus()
    }

    private fun searchRequest(link: JellyseerrLink, query: String) {
        if (query.isBlank()) return
        binding.hubStatus.text = getString(R.string.source_checking)
        load { JellyseerrApi.search(link, query) }
    }

    private fun linkPlex() {
        pinJob?.cancel()
        pinJob = lifecycleScope.launch {
            val clientId = SourcesStore.read(this@HubActivity).plex?.clientId?.takeIf { it.isNotBlank() }
                ?: PlexApi.newClientId()
            val pin = runCatching { withContext(Dispatchers.IO) { PlexApi.createPin(clientId) } }.getOrElse {
                binding.hubStatus.text = it.message
                return@launch
            }
            binding.hubStatus.text = getString(R.string.source_plex_code, pin.second)
            repeat(40) {
                delay(3_000)
                val token = withContext(Dispatchers.IO) {
                    runCatching { PlexApi.poll(clientId, pin.first) }.getOrNull()
                }
                if (!token.isNullOrBlank()) {
                    val link = runCatching { withContext(Dispatchers.IO) { PlexApi.linkServer(clientId, token) } }
                        .getOrElse {
                            binding.hubStatus.text = it.message
                            return@launch
                        }
                    val book = SourcesStore.read(this@HubActivity)
                    SourcesStore.write(this@HubActivity, book.copy(plex = link))
                    binding.hubStatus.text = link.serverName
                    showSources()
                    return@launch
                }
            }
        }
    }

    private fun push(kind: String, server: String, parent: String) {
        val step = Step(kind, server, parent)
        trail.add(step)
        showStep(step)
    }

    private fun showStep(step: Step) {
        binding.hubStatus.text = getString(R.string.source_checking)
        load { fetch(step) }
    }

    private fun fetch(step: Step): List<MediaRow> {
        val book = SourcesStore.read(this)
        return when (step.kind) {
            "jelly-views" -> {
                val link = book.servers().firstOrNull { it.userId == step.server } ?: return emptyList()
                JellyfinApi.views(link)
            }
            "jelly-items" -> {
                val link = book.servers().firstOrNull { it.userId == step.server } ?: return emptyList()
                JellyfinApi.children(link, step.parent)
            }
            "jelly-episodes" -> {
                val link = book.servers().firstOrNull { it.userId == step.server } ?: return emptyList()
                JellyfinApi.episodes(link, step.parent)
            }
            "plex-sections" -> book.plex?.let { PlexApi.sections(it) }.orEmpty()
            "plex-items" -> book.plex?.let { PlexApi.sectionItems(it, step.parent) }.orEmpty()
            "plex-children" -> book.plex?.let { PlexApi.children(it, step.parent) }.orEmpty()
            "albums" -> book.music?.let { MusicApi.albums(it) }.orEmpty()
            "tracks" -> book.music?.let { MusicApi.tracks(it, step.parent) }.orEmpty()
            else -> emptyList()
        }
    }

    private fun load(block: () -> List<MediaRow>) {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { block() } }
            if (result.isFailure) {
                binding.hubStatus.text = result.exceptionOrNull()?.message ?: getString(R.string.hub_empty)
                rows.submit(emptyList())
                return@launch
            }
            val list = result.getOrDefault(emptyList())
            val shown = list.filter { it.kind != "section" }
            rows.submit(list)
            binding.hubStatus.text = if (shown.isEmpty()) emptyMessage() else ""
            if (mode != MODE_SPORTS) focusFirst()
        }
    }

    private fun emptyMessage(): String = when (mode) {
        MODE_SPORTS -> getString(R.string.sports_none)
        MODE_MUSIC -> getString(R.string.music_none)
        else -> getString(R.string.hub_empty)
    }

    private fun open(row: MediaRow) {
        if (row.kind == "section") return
        when (mode) {
            MODE_SPORTS -> when (row.kind) {
                "news" -> binding.hubStatus.text = row.detail
                "section", "standing" -> Unit
                "network" -> play(row.title, row.playUrl, false)
                else -> watch(row)
            }
            MODE_SOURCES -> openSource(row)
            MODE_REQUEST -> request(row)
            MODE_MUSIC -> if (ytm && row.kind == "ytm") playYtm(row) else openLibrary(row, "")
            MODE_JELLYFIN -> openLibrary(row, intent.getStringExtra(EXTRA_SERVER).orEmpty())
            MODE_PLEX -> openLibrary(row, "")
        }
    }

    private fun openSource(row: MediaRow) {
        when (row.kind) {
            "jellyfin" -> startActivity(intent(this, MODE_JELLYFIN, playlistId, row.id))
            "plex" -> {
                val plex = SourcesStore.read(this).plex
                if (plex == null || plex.token.isBlank()) linkPlex() else startActivity(intent(this, MODE_PLEX, playlistId))
            }
            "request" -> {
                val link = SourcesStore.read(this).jellyseerr
                if (link == null || link.apiKey.isBlank()) {
                    startActivity(SourceFormActivity.intent(this, SourceFormActivity.KIND_REQUEST))
                } else {
                    startActivity(intent(this, MODE_REQUEST, playlistId))
                }
            }
            "music" -> startActivity(intent(this, MODE_MUSIC, playlistId))
        }
    }

    private fun openLibrary(row: MediaRow, server: String) {
        val step = trail.lastOrNull()
        when {
            row.playUrl.startsWith("http") -> play(row.title, row.playUrl, row.kind != "track", music = row.kind == "track")
            row.kind == "video" || row.kind == "movie" -> playLibrary(row, server)
            row.kind == "series" && mode == MODE_JELLYFIN -> push("jelly-episodes", server, row.id)
            row.kind == "music" && mode == MODE_JELLYFIN -> playLibrary(row, server)
            row.kind == "album" || (mode == MODE_MUSIC && step?.kind == "albums") -> push("tracks", "", row.id)
            mode == MODE_PLEX && step?.kind == "plex-sections" -> push("plex-items", "", row.id)
            mode == MODE_PLEX && row.kind == "folder" -> push("plex-children", "", row.id)
            mode == MODE_JELLYFIN && step?.kind == "jelly-views" -> push("jelly-items", server, row.id)
            mode == MODE_JELLYFIN -> push("jelly-items", server, row.id)
            else -> binding.hubStatus.text = getString(R.string.hub_empty)
        }
    }

    private fun playLibrary(row: MediaRow, server: String) {
        lifecycleScope.launch {
            val url = runCatching {
                withContext(Dispatchers.IO) {
                    val book = SourcesStore.read(this@HubActivity)
                    when (mode) {
                        MODE_JELLYFIN -> {
                            val link = book.servers().firstOrNull { it.userId == server }
                                ?: throw SourceException(getString(R.string.source_not_linked))
                            JellyfinApi.playUrl(link, row.id, row.kind == "music")
                        }
                        MODE_PLEX -> {
                            val link = book.plex ?: throw SourceException(getString(R.string.source_not_linked))
                            PlexApi.playUrl(link, row.id)
                        }
                        else -> ""
                    }
                }
            }.getOrElse {
                binding.hubStatus.text = it.message
                return@launch
            }
            if (url.isBlank()) return@launch
            play(row.title, url, row.kind != "music" && row.kind != "track", music = row.kind == "music" || row.kind == "track")
        }
    }

    private fun request(row: MediaRow) {
        val link = SourcesStore.read(this).jellyseerr ?: return
        lifecycleScope.launch {
            val error = runCatching { withContext(Dispatchers.IO) { JellyseerrApi.request(link, row) } }.exceptionOrNull()
            binding.hubStatus.text = error?.message ?: getString(R.string.hub_requested)
        }
    }

    private fun watch(row: MediaRow) {
        val names = row.playUrl.split('|').map { it.trim() }.filter { it.length >= 3 }
        if (playlistId.isBlank() || names.isEmpty()) {
            binding.hubStatus.text = getString(R.string.sports_no_channel)
            return
        }
        lifecycleScope.launch {
            val match = withContext(Dispatchers.IO) {
                val db = (application as OlympusIptvApp).catalogDb
                val hits = names.flatMap { name ->
                    runCatching { db.searchChannels(playlistId, CatalogDb.LIVE, name, 8) }.getOrDefault(emptyList())
                }
                val picked = hits.firstOrNull { channel ->
                    names.all { channel.name.contains(it, ignoreCase = true) }
                } ?: hits.firstOrNull()
                picked?.let { db.readChannel(playlistId, CatalogDb.LIVE, it.id) } ?: picked
            }
            if (match == null || match.streamUrl.isBlank()) {
                binding.hubStatus.text = getString(R.string.sports_no_channel)
            } else {
                startActivity(PlayerActivity.intent(this@HubActivity, match, row.detail, "", 0, playlistId))
            }
        }
    }

    private fun play(
        title: String,
        url: String,
        vod: Boolean,
        music: Boolean = false,
        art: String? = null,
        caption: String = ""
    ) {
        val channel = Channel(
            id = "source",
            name = title,
            streamUrl = url,
            logoUrl = art,
            kind = if (vod || music) ContentKind.VOD else ContentKind.LIVE,
            userAgent = if (music) YtmApi.playbackAgent() else null,
            httpReferer = if (music) "https://www.youtube.com/" else null
        )
        if (music) (application as OlympusIptvApp).playbackQueue = listOf(channel)
        startActivity(PlayerActivity.intent(this, channel, caption, "", 0, playlistId.ifBlank { null }, music = music))
    }

    private fun focusFirst() {
        val index = rows.focusIndex()
        binding.hubList.post {
            binding.hubList.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus()
        }
    }

    private fun chip(label: String, onClick: () -> Unit): TextView {
        val density = resources.displayMetrics.density
        return TextView(this).apply {
            text = label
            textSize = 14f
            isFocusable = true
            isClickable = true
            setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
            setBackgroundResource(R.drawable.bg_chip)
            setTextColor(getColor(R.color.text_primary))
            setOnClickListener { onClick() }
            layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (8 * density).toInt() }
        }
    }

    private data class Step(val kind: String, val server: String, val parent: String)

    private data class SourceTile(val id: String, val title: String, val detail: String, val action: String)

    private class SourceTileAdapter(private val onClick: (SourceTile) -> Unit) : RecyclerView.Adapter<SourceTileAdapter.Holder>() {
        private val items = ArrayList<SourceTile>()

        fun submit(next: List<SourceTile>) {
            items.clear()
            items.addAll(next)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val binding = ItemSourceTileBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(binding)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val tile = items[position]
            holder.binding.sourceTileTitle.text = tile.title
            holder.binding.sourceTileDetail.text = tile.detail
            holder.binding.sourceTile.setOnClickListener { onClick(tile) }
        }

        override fun getItemCount(): Int = items.size

        class Holder(val binding: ItemSourceTileBinding) : RecyclerView.ViewHolder(binding.root)
    }

    private class HubAdapter(private val onClick: (MediaRow) -> Unit) : RecyclerView.Adapter<HubAdapter.Holder>() {
        private val items = ArrayList<MediaRow>()

        fun submit(next: List<MediaRow>) {
            items.clear()
            items.addAll(next)
            notifyDataSetChanged()
        }

        fun focusIndex(): Int = items.indexOfFirst { it.kind != "section" }.coerceAtLeast(0)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val binding = ItemHubRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(binding)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = items[position]
            val section = row.kind == "section"
            holder.binding.hubRowTitle.text = row.title
            holder.binding.hubRowTitle.textSize = if (section) 15f else 18f
            holder.binding.hubRowDetail.visibility = if (section || row.detail.isBlank()) View.GONE else View.VISIBLE
            if (!section) holder.binding.hubRowDetail.text = row.detail
            holder.binding.hubRow.isFocusable = !section
            holder.binding.hubRow.isClickable = !section
            holder.binding.hubRow.setBackgroundResource(if (section) 0 else R.drawable.bg_focusable)
            holder.binding.hubRow.setOnClickListener(if (section) null else View.OnClickListener { onClick(row) })
        }

        override fun getItemCount(): Int = items.size

        class Holder(val binding: ItemHubRowBinding) : RecyclerView.ViewHolder(binding.root)
    }

    companion object {
        const val MODE_SPORTS = "sports"
        const val MODE_MUSIC = "music"
        const val MODE_SOURCES = "sources"
        const val MODE_JELLYFIN = "jellyfin"
        const val MODE_PLEX = "plex"
        const val MODE_REQUEST = "request"
        private const val EXTRA_MODE = "mode"
        private const val EXTRA_PLAYLIST = "playlist"
        private const val EXTRA_SERVER = "server"
        private const val ALL_ID = "all"

        private val LEAGUES = listOf(
            League("nhl", "NHL", "NHL", "hockey", "nhl", "https://a.espncdn.com/i/teamlogos/leagues/500/nhl.png"),
            League("nfl", "NFL", "NFL", "football", "nfl", "https://a.espncdn.com/i/teamlogos/leagues/500/nfl.png"),
            League("cfl", "CFL", "CFL", "football", "cfl", "https://cflscoreboard.cfl.ca/favicon.png"),
            League("nba", "NBA", "NBA", "basketball", "nba", "https://a.espncdn.com/i/teamlogos/leagues/500/nba.png"),
            League("mlb", "MLB", "MLB", "baseball", "mlb", "https://a.espncdn.com/i/teamlogos/leagues/500/mlb.png"),
            League("ncaaf", "NCAAF", "College Football", "football", "college-football", "https://a.espncdn.com/redesign/assets/img/icons/ESPN-icon-football-college.png"),
            League("wnba", "WNBA", "WNBA", "basketball", "wnba", "https://a.espncdn.com/i/teamlogos/leagues/500/wnba.png"),
            League("mls", "MLS", "MLS", "soccer", "usa.1", "https://a.espncdn.com/i/leaguelogos/soccer/500/19.png"),
            League("eng.1", "EPL", "Premier League", "soccer", "eng.1", "https://a.espncdn.com/i/leaguelogos/soccer/500/23.png"),
            League("uefa.champions", "UCL", "Champions League", "soccer", "uefa.champions", "https://a.espncdn.com/i/leaguelogos/soccer/500/2.png"),
            League("esp.1", "LaLiga", "LaLiga", "soccer", "esp.1", "https://a.espncdn.com/i/leaguelogos/soccer/500/15.png"),
            League("ger.1", "BUN", "Bundesliga", "soccer", "ger.1", "https://a.espncdn.com/i/leaguelogos/soccer/500/10.png"),
            League("ita.1", "SA", "Serie A", "soccer", "ita.1", "https://a.espncdn.com/i/leaguelogos/soccer/500/12.png"),
            League("fra.1", "L1", "Ligue 1", "soccer", "fra.1", "https://a.espncdn.com/i/leaguelogos/soccer/500/9.png")
        )

        fun intent(context: Context, mode: String, playlistId: String?, serverId: String? = null): Intent =
            Intent(context, HubActivity::class.java)
                .putExtra(EXTRA_MODE, mode)
                .putExtra(EXTRA_PLAYLIST, playlistId)
                .putExtra(EXTRA_SERVER, serverId)

        private data class League(val id: String, val short: String, val label: String, val sport: String, val league: String, val logo: String)
    }
}
