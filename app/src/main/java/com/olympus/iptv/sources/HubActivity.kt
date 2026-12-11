package com.olympus.iptv.sources

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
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
    private val playlistId by lazy { intent.getStringExtra(EXTRA_PLAYLIST).orEmpty() }
    private val mode by lazy { intent.getStringExtra(EXTRA_MODE) ?: MODE_SPORTS }
    private val trail = ArrayList<Step>()
    private var pinJob: Job? = null
    private var loadJob: Job? = null
    private var ytm = false
    private var league: League? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHubBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.hubList.layoutManager = LinearLayoutManager(this)
        binding.hubList.adapter = rows
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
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
        if (mode == MODE_SOURCES) reload()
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
        binding.hubRail.visibility = View.GONE
        binding.hubTitle.visibility = View.VISIBLE
        binding.hubTitle.text = getString(R.string.sports_trak)
        binding.hubChips.visibility = View.VISIBLE
        val row = binding.hubChipRow
        row.removeAllViews()
        row.addView(leagueChip(null))
        for (item in LEAGUES) row.addView(leagueChip(item))
        paintLeagueChips()
        loadSports()
        row.getChildAt(0)?.requestFocus()
    }

    private fun leagueChip(item: League?): TextView {
        val label = item?.short ?: getString(R.string.sports_all)
        return chip(label) {
            league = item
            paintLeagueChips()
            loadSports()
        }.apply { tag = item?.id ?: ALL_ID }
    }

    private fun paintLeagueChips() {
        val row = binding.hubChipRow
        val selected = league?.id ?: ALL_ID
        for (index in 0 until row.childCount) {
            val chip = row.getChildAt(index) as TextView
            val on = chip.tag == selected
            chip.isSelected = on
            chip.setTextColor(getColor(if (on) R.color.accent else R.color.text_primary))
        }
    }

    private fun loadSports() {
        binding.hubStatus.text = getString(R.string.sports_loading)
        val picked = league
        load {
            val raw = if (picked == null) {
                SportsApi.boards(LEAGUES.map { Triple(it.sport, it.league, it.short) })
            } else {
                SportsApi.scoreboard(picked.sport, picked.league)
            }
            sportsBoard(raw)
        }
    }

    private fun sportsBoard(rows: List<MediaRow>): List<MediaRow> {
        val live = ArrayList<MediaRow>()
        val upcoming = ArrayList<MediaRow>()
        val done = ArrayList<MediaRow>()
        for (row in rows) {
            when (row.kind) {
                "in" -> live.add(row)
                "pre" -> upcoming.add(row)
                else -> done.add(row)
            }
        }
        val out = ArrayList<MediaRow>(rows.size + 3)
        fun add(id: String, label: String, items: List<MediaRow>) {
            if (items.isEmpty()) return
            out.add(MediaRow(id, "$label  ${items.size}", "", "section"))
            out.addAll(items)
        }
        add("live", "Live", live)
        add("upcoming", "Upcoming", upcoming)
        add("final", "Final", done)
        return out
    }

    private fun openMusic() {
        ytm = true
        binding.hubRail.visibility = View.GONE
        binding.hubTitle.visibility = View.VISIBLE
        binding.hubTitle.text = getString(R.string.music_v)
        binding.hubChips.visibility = View.VISIBLE
        val row = binding.hubChipRow
        row.removeAllViews()
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        row.addView(musicChip(getString(R.string.music_home)) { showMusicHome() })
        row.addView(musicChip(getString(R.string.music_new)) { loadYtm { YtmApi.newer() } })
        row.addView(musicChip(getString(R.string.music_radio)) { loadYtm { YtmApi.radio() } })
        row.addView(musicChip(getString(R.string.music_library)) { showMusicLibrary() })
        row.addView(musicChip(getString(R.string.search)) { showMusicSearch() })
        row.addView(chip(getString(R.string.nav_settings)) {
            startActivity(SourceFormActivity.intent(this, SourceFormActivity.KIND_MUSIC))
        })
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
        binding.hubActions.removeAllViews()
        loadYtm { YtmApi.home() }
    }

    private fun showMusicLibrary() {
        val link = SourcesStore.read(this).music
        binding.hubActions.removeAllViews()
        if (link == null || link.url.isBlank()) {
            ytm = true
            rows.submit(emptyList())
            binding.hubStatus.text = getString(R.string.music_library_sign_in)
            return
        }
        ytm = false
        trail.clear()
        push("albums", "", "")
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
                    if (query.isNotBlank()) loadYtm { YtmApi.search(query) }
                    true
                }
            }
            binding.hubActions.addView(field)
            field.requestFocus()
        }
        rows.submit(emptyList())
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
            play(row.title, url, false, music = true)
        }
    }

    private fun showSources() {
        binding.hubChips.visibility = View.VISIBLE
        val row = binding.hubChipRow
        row.removeAllViews()
        row.addView(chip(getString(R.string.source_add_jellyfin)) {
            startActivity(SourceFormActivity.intent(this, SourceFormActivity.KIND_JELLYFIN))
        })
        row.addView(chip(getString(R.string.source_emby_connect)) {
            startActivity(SourceFormActivity.intent(this, SourceFormActivity.KIND_EMBY_CONNECT))
        })
        row.addView(chip(getString(R.string.source_emby_server)) {
            startActivity(SourceFormActivity.intent(this, SourceFormActivity.KIND_EMBY))
        })
        row.addView(chip(getString(R.string.source_link_plex)) { linkPlex() })
        row.addView(chip(getString(R.string.source_add_request)) {
            startActivity(SourceFormActivity.intent(this, SourceFormActivity.KIND_REQUEST))
        })
        row.addView(chip(getString(R.string.source_music_server)) {
            startActivity(SourceFormActivity.intent(this, SourceFormActivity.KIND_MUSIC))
        })
        reload()
    }

    private fun reload() {
        if (mode != MODE_SOURCES) return
        val book = SourcesStore.read(this)
        val list = ArrayList<MediaRow>()
        for (server in book.servers()) {
            list.add(MediaRow(server.userId, server.name.ifBlank { "Jellyfin" }, server.url, "jellyfin"))
        }
        val plex = book.plex
        list.add(MediaRow(
            "plex",
            plex?.serverName?.ifBlank { null } ?: "Plex",
            if (plex == null || plex.token.isBlank()) getString(R.string.source_not_linked) else plex.serverUrl,
            "plex"
        ))
        val request = book.jellyseerr
        list.add(MediaRow(
            "request",
            "Jellyseerr",
            if (request == null || request.apiKey.isBlank()) getString(R.string.source_not_linked) else request.url,
            "request"
        ))
        val music = book.music
        list.add(MediaRow(
            "music",
            getString(R.string.nav_music),
            if (music == null || music.url.isBlank()) getString(R.string.source_not_linked) else music.url,
            "music"
        ))
        rows.submit(list)
        binding.hubStatus.text = if (book.servers().isEmpty() && plex == null && request == null && music == null) {
            getString(R.string.source_none)
        } else {
            ""
        }
        focusFirst()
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
                    reload()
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
            MODE_SPORTS -> watch(row)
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

    private fun play(title: String, url: String, vod: Boolean, music: Boolean = false) {
        val channel = Channel(
            id = "source",
            name = title,
            streamUrl = url,
            kind = if (vod) ContentKind.VOD else ContentKind.LIVE
        )
        startActivity(PlayerActivity.intent(this, channel, "", "", 0, playlistId.ifBlank { null }, music = music))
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
            League("nhl", "NHL", "NHL", "hockey", "nhl"),
            League("nfl", "NFL", "NFL", "football", "nfl"),
            League("cfl", "CFL", "CFL", "football", "cfl"),
            League("nba", "NBA", "NBA", "basketball", "nba"),
            League("mlb", "MLB", "MLB", "baseball", "mlb"),
            League("ncaaf", "NCAAF", "College Football", "football", "college-football"),
            League("wnba", "WNBA", "WNBA", "basketball", "wnba"),
            League("mls", "MLS", "MLS", "soccer", "usa.1"),
            League("eng.1", "EPL", "Premier League", "soccer", "eng.1"),
            League("uefa.champions", "UCL", "Champions League", "soccer", "uefa.champions"),
            League("esp.1", "LaLiga", "LaLiga", "soccer", "esp.1"),
            League("ger.1", "BUN", "Bundesliga", "soccer", "ger.1"),
            League("ita.1", "SA", "Serie A", "soccer", "ita.1"),
            League("fra.1", "L1", "Ligue 1", "soccer", "fra.1")
        )

        fun intent(context: Context, mode: String, playlistId: String?, serverId: String? = null): Intent =
            Intent(context, HubActivity::class.java)
                .putExtra(EXTRA_MODE, mode)
                .putExtra(EXTRA_PLAYLIST, playlistId)
                .putExtra(EXTRA_SERVER, serverId)

        private data class League(val id: String, val short: String, val label: String, val sport: String, val league: String)
    }
}
