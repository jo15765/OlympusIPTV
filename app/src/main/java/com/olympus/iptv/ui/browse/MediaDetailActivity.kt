package com.olympus.iptv.ui.browse

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil3.load
import coil3.request.error
import coil3.request.placeholder
import com.olympus.iptv.OlympusIptvApp
import com.olympus.iptv.R
import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.ContentKind
import com.olympus.iptv.data.Favorites
import com.olympus.iptv.data.Titles
import com.olympus.iptv.databinding.ActivityMediaDetailBinding
import com.olympus.iptv.playlist.CatalogDb
import com.olympus.iptv.playlist.EpisodeCache
import com.olympus.iptv.playlist.EpisodeSequence
import com.olympus.iptv.playlist.MediaDetailMetadata
import com.olympus.iptv.playlist.XtreamClient
import com.olympus.iptv.ui.cast.CastBridge
import com.olympus.iptv.sources.YtmApi
import com.olympus.iptv.ui.player.PlayerActivity
import com.olympus.iptv.ui.player.SeriesPlay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MediaDetailActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMediaDetailBinding
    private var playlistId: String = ""
    private var itemId: String = ""
    private var bucket: String = CatalogDb.SERIES
    private var rawName: String = ""
    private var posterUrl: String? = null
    private var serviceHint: String = ""
    private var preferredSeason: Int = 1

    private var channel: Channel? = null
    private var allEpisodes: List<Channel> = emptyList()
    private var seasons: List<Int> = emptyList()
    private var selectedSeason: Int = 1
    private var detail: MediaDetailMetadata.MediaDetail? = null
    private var episodeMeta: Map<Int, MediaDetailMetadata.EpisodeInfo> = emptyMap()
    private var isFavorite = false
    private var isWatched = false
    private var playReadyAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMediaDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        playlistId = intent.getStringExtra(EXTRA_PLAYLIST_ID).orEmpty()
        itemId = intent.getStringExtra(EXTRA_ITEM_ID).orEmpty()
        bucket = intent.getStringExtra(EXTRA_BUCKET) ?: CatalogDb.SERIES
        rawName = intent.getStringExtra(EXTRA_NAME).orEmpty()
        posterUrl = intent.getStringExtra(EXTRA_LOGO)
        serviceHint = intent.getStringExtra(EXTRA_SERVICE).orEmpty()
        preferredSeason = intent.getIntExtra(EXTRA_SEASON, -1)
        selectedSeason = preferredSeason

        if (playlistId.isBlank() || itemId.isBlank()) {
            finish()
            return
        }

        val isSeries = bucket == CatalogDb.SERIES
        binding.heroBannerTag.text = if (isSeries) "TV Series" else "Movie"
        binding.heroBannerTag.visibility = View.VISIBLE

        val cleanTitle = Titles.clean(rawName).ifBlank { rawName }
        binding.heroTitleText.text = cleanTitle
        binding.metaLine.text = serviceHint
        binding.heroPoster.load(posterUrl) {
            placeholder(R.drawable.ic_channel_placeholder)
            error(R.drawable.ic_channel_placeholder)
        }
        binding.heroBackdrop.load(posterUrl)

        binding.episodeCarousel.layoutManager = LinearLayoutManager(this)
        binding.episodeCarousel.isNestedScrollingEnabled = true
        binding.episodeCarousel.setHasFixedSize(true)
        binding.episodeCarousel.itemAnimator = null
        binding.episodeCarousel.setItemViewCacheSize(8)
        binding.episodeCarousel.post { sizeEpisodeList() }
        binding.castCarousel.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false).apply {
            initialPrefetchItemCount = 6
        }
        binding.castCarousel.setHasFixedSize(true)
        binding.castCarousel.itemAnimator = null
        binding.castCarousel.setItemViewCacheSize(6)

        if (com.olympus.iptv.ui.DeviceForm.isTouchPrimary(this) &&
            com.olympus.iptv.ui.DeviceForm.isCompact(this)
        ) {
            (binding.btnHeroPlay.parent as? LinearLayout)?.let { actions ->
                actions.orientation = LinearLayout.VERTICAL
                actions.gravity = Gravity.START
                val gap = (10 * resources.displayMetrics.density).toInt()
                for (index in 1 until actions.childCount) {
                    val child = actions.getChildAt(index)
                    val params = child.layoutParams as LinearLayout.LayoutParams
                    params.marginStart = 0
                    params.topMargin = gap
                    child.layoutParams = params
                }
            }
        }
        binding.btnDetailBack.setOnClickListener { finish() }
        binding.btnDetailCast.setOnClickListener { CastBridge.showChooser(this, channel) }
        binding.btnDetailUser.setOnClickListener {
            startActivity(Intent(this, com.olympus.iptv.ui.home.HomeActivity::class.java))
        }
        binding.btnDetailSettings.setOnClickListener { finish() }
        binding.posterCard.setOnClickListener { playPrimary() }
        binding.btnHeroPlay.setOnClickListener { playPrimary() }
        binding.btnHeroTrailer.setOnClickListener { openTrailer() }
        binding.btnHeroFavorite.setOnClickListener { toggleFavorite() }
        binding.btnHeroWatched.setOnClickListener { toggleWatched() }
        binding.btnHeroMore.setOnClickListener { showMoreMenu() }
        binding.seasonDropdownBtn.setOnClickListener { pickSeason() }

        playReadyAt = SystemClock.elapsedRealtime() + 700L
        binding.btnHeroPlay.requestFocus()
        loadAll()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && episodeFocusMove(event.keyCode)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun episodeFocusMove(keyCode: Int): Boolean {
        val focused = currentFocus ?: return false
        val holder = binding.episodeCarousel.findContainingViewHolder(focused)
        val onSeason = focused.parent === binding.seasonRow
        val count = binding.episodeCarousel.adapter?.itemCount ?: 0
        if (holder != null) {
            val pos = holder.bindingAdapterPosition
            if (pos < 0) return false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (pos < count - 1) focusEpisode(pos + 1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (pos > 0) focusEpisode(pos - 1)
                    else binding.seasonRow.getChildAt(0)?.requestFocus()
                    return true
                }
            }
        }
        if (onSeason && keyCode == KeyEvent.KEYCODE_DPAD_DOWN && count > 0) {
            focusEpisode(0)
            return true
        }
        return false
    }

    private fun focusEpisode(index: Int) {
        binding.episodeCarousel.scrollToPosition(index)
        binding.episodeCarousel.post {
            binding.episodeCarousel.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus()
        }
    }

    private fun loadAll() {
        val app = application as OlympusIptvApp
        val isSeries = bucket == CatalogDb.SERIES
        lifecycleScope.launch {
            val loadedChannel = withContext(Dispatchers.IO) {
                app.catalogDb.readChannel(playlistId, bucket, itemId)
                    ?: app.catalogDb.readChannel(playlistId, CatalogDb.VOD, itemId)
                    ?: app.catalogDb.readChannel(playlistId, CatalogDb.SERIES, itemId)
            } ?: Channel(
                id = itemId,
                name = rawName,
                streamUrl = "",
                logoUrl = posterUrl,
                kind = ContentKind.VOD,
                seriesId = if (isSeries) itemId else null
            )
            if (isDestroyed) return@launch
            channel = loadedChannel
            if (!loadedChannel.logoUrl.isNullOrBlank() && loadedChannel.logoUrl != posterUrl) {
                binding.heroPoster.load(loadedChannel.logoUrl) {
                    placeholder(R.drawable.ic_channel_placeholder)
                    error(R.drawable.ic_channel_placeholder)
                }
                binding.heroBackdrop.load(loadedChannel.logoUrl)
            }
            val favKey = Favorites.keyFor(loadedChannel, if (isSeries) Favorites.SERIES else Favorites.VOD)
            val savedPlaylist = withContext(Dispatchers.IO) {
                app.playlistStore.session.first()?.takeIf { it.id == playlistId }
                    ?: app.playlistStore.playlists.first().firstOrNull { it.id == playlistId }
            }
            val lookupName = rawName.ifBlank { loadedChannel.name }
            val plotDeferred = async(Dispatchers.IO) {
                if (savedPlaylist == null) "" else XtreamClient().synopsis(savedPlaylist, isSeries, itemId)
            }
            val episodesDeferred: kotlinx.coroutines.Deferred<List<Channel>>? = if (isSeries && savedPlaylist != null) {
                async(Dispatchers.IO) {
                    var eps = EpisodeSequence.load(filesDir, savedPlaylist, itemId, app.appScope)
                    if (eps.isNotEmpty() && eps.none { !it.blurb.isNullOrBlank() }) {
                        val fresh = EpisodeSequence.fetch(savedPlaylist, itemId)
                        if (fresh.any { !it.blurb.isNullOrBlank() }) {
                            EpisodeCache.store(filesDir, savedPlaylist.id, itemId, fresh)
                            eps = fresh
                        }
                    }
                    EpisodeSequence.ordered(eps)
                }
            } else {
                null
            }
            val metaDeferred = async(Dispatchers.IO) {
                runCatching { MediaDetailMetadata.loadDetail(lookupName, isSeries) }.getOrNull()
            }
            isFavorite = withContext(Dispatchers.IO) {
                favKey in app.playlistStore.favoriteIds(playlistId)
            }
            if (isDestroyed) return@launch
            paintFavoriteIcon()
            if (episodesDeferred != null) {
                val eps = episodesDeferred.await()
                if (isDestroyed) return@launch
                allEpisodes = eps
                seasons = eps.map { it.season ?: 1 }.distinct().sorted()
                if (seasons.isNotEmpty()) {
                    selectedSeason = when {
                        preferredSeason >= 0 && preferredSeason in seasons -> preferredSeason
                        0 in seasons -> 0
                        else -> seasons.first()
                    }
                    bindSeason(selectedSeason, remote = false)
                }
            }
            val providerPlot = plotDeferred.await()
            if (!isDestroyed && providerPlot.isNotBlank()) {
                binding.heroOverview.text = providerPlot
            }
            val meta = metaDeferred.await()
            if (isDestroyed) return@launch
            detail = meta
            if (meta != null) paintHeroMeta(meta, providerPlot)
            else if (providerPlot.isBlank() && binding.heroOverview.text.isNullOrBlank()) {
                binding.heroOverview.text = "No synopsis came back for this title."
            }
            if (episodesDeferred != null && seasons.isNotEmpty() && (meta?.tmdbId ?: 0) > 0) {
                bindSeason(selectedSeason, remote = true)
            }
        }
    }

    private fun paintHeroMeta(meta: MediaDetailMetadata.MediaDetail, providerPlot: String) {
        if (!meta.backdropUrl.isNullOrBlank()) {
            binding.heroBackdrop.load(meta.backdropUrl)
        }
        if (!meta.posterUrl.isNullOrBlank()) {
            binding.heroPoster.load(meta.posterUrl) {
                placeholder(R.drawable.ic_channel_placeholder)
                error(R.drawable.ic_channel_placeholder)
            }
        }
        if (!meta.logoUrl.isNullOrBlank()) {
            binding.heroClearLogo.visibility = View.VISIBLE
            binding.heroTitleText.visibility = View.GONE
            binding.heroClearLogo.load(meta.logoUrl)
        } else {
            binding.heroClearLogo.visibility = View.GONE
            binding.heroTitleText.visibility = View.VISIBLE
            binding.heroTitleText.text = meta.title
        }

        if (meta.scores.isNotEmpty()) {
            binding.scoreLine.visibility = View.VISIBLE
            binding.scoreLine.text = meta.scores.joinToString("   ·   ") { "${it.source} ${it.value}" }
            binding.metaRating.visibility = View.GONE
        } else if (!meta.rating.isNullOrBlank()) {
            binding.scoreLine.visibility = View.GONE
            binding.metaRating.visibility = View.VISIBLE
            binding.metaRating.text = "TMDB ${meta.rating}/10"
        }
        val parts = ArrayList<String>()
        meta.years?.let { parts.add(it) }
        (meta.network ?: serviceHint.takeIf { it.isNotBlank() })?.let { parts.add(it) }
        meta.seasonCount?.let { parts.add(if (it == 1) "1 Season" else "$it Seasons") }
        binding.metaLine.text = parts.joinToString("   ")

        if (!meta.contentRating.isNullOrBlank()) {
            binding.metaContentRating.visibility = View.VISIBLE
            binding.metaContentRating.text = meta.contentRating
        }
        if (meta.genres.isNotEmpty()) {
            binding.metaGenres.text = meta.genres.take(3).joinToString(", ")
        }
        binding.heroOverview.text = meta.overview.ifBlank {
            providerPlot.ifBlank { "No synopsis came back for this title." }
        }

        if (meta.cast.isNotEmpty()) {
            binding.castSection.visibility = View.VISIBLE
            binding.castCarousel.adapter = CastAdapter(meta.cast)
        }
    }

    private var episodeListHeight = 0

    private fun sizeEpisodeList() {
        val anchor = if (binding.episodeSynopsis.visibility == View.VISIBLE) {
            binding.episodeSynopsis
        } else {
            binding.episodeCarousel
        }
        if (!anchor.isShown) {
            if (binding.episodesSection.visibility == View.VISIBLE) anchor.post { sizeEpisodeList() }
            return
        }
        val loc = IntArray(2)
        anchor.getLocationInWindow(loc)
        val pad = (24 * resources.displayMetrics.density).toInt()
        val available = (resources.displayMetrics.heightPixels - loc[1] - anchor.height - pad)
            .coerceAtLeast((280 * resources.displayMetrics.density).toInt())
        if (episodeListHeight == available) return
        episodeListHeight = available
        val params = binding.episodeCarousel.layoutParams
        params.height = available
        binding.episodeCarousel.layoutParams = params
    }

    private suspend fun bindSeason(season: Int, remote: Boolean = true) {
        selectedSeason = season
        val carouselParams = binding.episodeCarousel.layoutParams
        if (carouselParams.height <= 0) {
            carouselParams.height = (420 * resources.displayMetrics.density).toInt()
            binding.episodeCarousel.layoutParams = carouselParams
        }
        binding.episodesSection.visibility = View.VISIBLE
        val seasonEps = allEpisodes.filter { (it.season ?: 1) == season }
        val countLabel = if (seasonEps.size == 1) "1 episode" else "${seasonEps.size} episodes"
        val seasonLabel = if (season == 0) "Season 0" else "Season $season"
        binding.seasonDropdownBtn.text = if (seasons.size > 1) {
            "$seasonLabel  ·  $countLabel  ⌄"
        } else {
            "$seasonLabel  ·  $countLabel"
        }
        val app = application as OlympusIptvApp
        val watchedIds = withContext(Dispatchers.IO) {
            app.catalogDb.watchedEpisodes(playlistId, itemId)
        }
        val tmdbId = detail?.tmdbId ?: 0
        episodeMeta = if (remote && tmdbId > 0) {
            withContext(Dispatchers.IO) { MediaDetailMetadata.loadSeasonEpisodes(tmdbId, season) }
        } else {
            emptyMap()
        }
        if (isDestroyed) return
        paintSeasonChips()
        val first = seasonEps.firstOrNull()
        showEpisodeSynopsis(first, first?.let { episodeMeta[it.number ?: 1] })
        sizeEpisodeList()
        binding.episodeCarousel.adapter = EpisodeCarouselAdapter(
            episodes = seasonEps,
            metaByNumber = episodeMeta,
            watchedIds = watchedIds,
            fallbackBackdrop = detail?.backdropUrl ?: posterUrl,
            onPlayEpisode = { ep ->
                SeriesPlay.open(this, playlistId, allEpisodes, ep)
            },
            onFocusEpisode = { ep, info -> showEpisodeSynopsis(ep, info) }
        )
    }

    private fun showEpisodeSynopsis(episode: Channel?, info: MediaDetailMetadata.EpisodeInfo?) {
        if (episode == null) {
            binding.episodeSynopsis.visibility = View.GONE
            return
        }
        val text = info?.overview?.takeIf { it.isNotBlank() } ?: episode.blurb.orEmpty()
        binding.episodeSynopsis.visibility = View.VISIBLE
        val code = "S${(episode.season ?: 1).toString().padStart(2, '0')}E${(episode.number ?: 1).toString().padStart(2, '0')}"
        binding.episodeSynopsis.text = if (text.isBlank()) {
            "$code  ·  No description for this episode."
        } else {
            "$code  ·  $text"
        }
    }

    private fun paintSeasonChips() {
        val row = binding.seasonRow
        row.removeAllViews()
        if (seasons.size <= 1) {
            binding.seasonRowScroll.visibility = View.GONE
            binding.seasonDropdownBtn.visibility = View.GONE
            return
        }
        binding.seasonDropdownBtn.visibility = View.GONE
        binding.seasonRowScroll.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        seasons.forEachIndexed { index, number ->
            val chip = android.widget.TextView(this)
            chip.text = if (number == 0) "Specials" else "Season $number"
            chip.textSize = 14f
            chip.setTextColor(getColor(R.color.text_primary))
            chip.setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
            chip.isFocusable = true
            chip.isClickable = true
            chip.isSelected = number == selectedSeason
            chip.setBackgroundResource(R.drawable.bg_emby_pill)
            chip.setOnClickListener { lifecycleScope.launch { bindSeason(number) } }
            val params = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
            if (index > 0) params.marginStart = (8 * density).toInt()
            chip.layoutParams = params
            row.addView(chip)
        }
    }

    private fun pickSeason() {
        if (seasons.size <= 1) return
        val labels = seasons.map { number ->
            val count = allEpisodes.count { (it.season ?: 1) == number }
            val name = if (number == 0) "Season 0" else "Season $number"
            val countLabel = if (count == 1) "1 episode" else "$count episodes"
            "$name  ·  $countLabel"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Select Season")
            .setItems(labels) { _, which ->
                val chosen = seasons.getOrNull(which) ?: return@setItems
                lifecycleScope.launch { bindSeason(chosen) }
            }
            .show()
    }

    private fun playPrimary() {
        if (SystemClock.elapsedRealtime() < playReadyAt) return
        val ch = channel ?: return
        if (bucket == CatalogDb.SERIES) {
            val target = allEpisodes.firstOrNull { (it.season ?: 1) == selectedSeason } ?: allEpisodes.firstOrNull()
            if (target != null) {
                SeriesPlay.open(this, playlistId, allEpisodes, target)
            } else {
                startActivity(EpisodesActivity.intent(this, playlistId, ch))
            }
            return
        }
        val app = application as OlympusIptvApp
        app.playbackQueue = listOf(ch)
        startActivity(
            PlayerActivity.intent(
                this,
                channel = ch,
                channelMeta = detail?.genres?.joinToString(", ").orEmpty(),
                channelNext = "",
                startIndex = 0,
                playlistId = playlistId
            )
        )
    }

    private fun openTrailer() {
        val key = detail?.trailerKey?.takeIf { it.length == 11 }
            ?: detail?.trailerUrl?.let { youtubeId(it) }
        if (key.isNullOrBlank()) {
            Toast.makeText(this, R.string.trailer_missing, Toast.LENGTH_LONG).show()
            return
        }
        val title = detail?.title?.ifBlank { null } ?: channel?.name ?: "Trailer"
        binding.btnHeroTrailer.isEnabled = false
        lifecycleScope.launch {
            val url = withContext(Dispatchers.IO) { runCatching { YtmApi.audio(key) }.getOrNull() }
            if (isDestroyed) return@launch
            binding.btnHeroTrailer.isEnabled = true
            if (url.isNullOrBlank()) {
                Toast.makeText(this@MediaDetailActivity, R.string.trailer_missing, Toast.LENGTH_LONG).show()
                return@launch
            }
            val trailer = Channel(
                id = "trailer-$key",
                name = "$title trailer",
                streamUrl = url,
                logoUrl = detail?.backdropUrl ?: posterUrl,
                kind = ContentKind.VOD,
                userAgent = YtmApi.playbackAgent(),
                httpReferer = "https://www.youtube.com/"
            )
            val app = application as OlympusIptvApp
            app.playbackQueue = listOf(trailer)
            startActivity(
                PlayerActivity.intent(
                    this@MediaDetailActivity,
                    channel = trailer,
                    channelMeta = "Trailer",
                    channelNext = "",
                    startIndex = 0,
                    playlistId = playlistId
                )
            )
        }
    }

    private fun youtubeId(url: String): String? {
        Regex("""[?&]v=([\w-]{11})""").find(url)?.groupValues?.getOrNull(1)?.let { return it }
        return Regex("""youtu\.be/([\w-]{11})""").find(url)?.groupValues?.getOrNull(1)
    }

    private fun toggleFavorite() {
        val ch = channel ?: return
        val app = application as OlympusIptvApp
        val key = Favorites.keyFor(ch, if (bucket == CatalogDb.SERIES) Favorites.SERIES else Favorites.VOD)
        isFavorite = !isFavorite
        paintFavoriteIcon()
        lifecycleScope.launch(Dispatchers.IO) {
            app.playlistStore.setFavorite(playlistId, key, isFavorite)
        }
        Toast.makeText(
            this,
            if (isFavorite) "Added to Favorites" else "Removed from Favorites",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun paintFavoriteIcon() {
        binding.btnHeroFavorite.setImageResource(
            if (isFavorite) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline
        )
    }

    private fun toggleWatched() {
        val app = application as OlympusIptvApp
        isWatched = !isWatched
        binding.btnHeroWatched.setColorFilter(
            if (isWatched) 0xFF73B56E.toInt() else getColor(R.color.text_primary)
        )
        lifecycleScope.launch(Dispatchers.IO) {
            if (bucket == CatalogDb.SERIES) {
                val ids = allEpisodes.filter { (it.season ?: 1) == selectedSeason }.map { it.id }
                if (isWatched) app.catalogDb.markWatchedAll(playlistId, itemId, selectedSeason, ids)
                else app.catalogDb.clearWatched(playlistId, ids)
            } else {
                if (isWatched) app.catalogDb.markWatched(playlistId, itemId, null, null)
                else app.catalogDb.clearWatched(playlistId, listOf(itemId))
            }
        }
    }

    private fun showMoreMenu() {
        val ch = channel ?: return
        val item = WatchQueue.itemFor(ch, bucket == CatalogDb.SERIES)
        val options = arrayOf("Add to Watch Queue", "View All Episodes")
        AlertDialog.Builder(this)
            .setTitle(Titles.clean(ch.name))
            .setItems(options) { _, which ->
                when (which) {
                    0 -> if (item != null) WatchQueue.offer(this, playlistId, item)
                    1 -> if (bucket == CatalogDb.SERIES) startActivity(EpisodesActivity.intent(this, playlistId, ch))
                }
            }
            .show()
    }

    private class EpisodeCarouselAdapter(
        private val episodes: List<Channel>,
        private val metaByNumber: Map<Int, MediaDetailMetadata.EpisodeInfo>,
        private val watchedIds: Set<String>,
        private val fallbackBackdrop: String?,
        private val onPlayEpisode: (Channel) -> Unit,
        private val onFocusEpisode: (Channel, MediaDetailMetadata.EpisodeInfo?) -> Unit
    ) : RecyclerView.Adapter<EpisodeCarouselAdapter.VH>() {

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val still: ImageView = view.findViewById(R.id.epStill)
            val watched: ImageView = view.findViewById(R.id.epWatchedBadge)
            val heading: TextView = view.findViewById(R.id.epHeading)
            val meta: TextView = view.findViewById(R.id.epMeta)
            val overview: TextView = view.findViewById(R.id.epOverview)
            val hoverOverlay: View? = view.findViewById(R.id.epHoverOverlay)
            val btnWatched: View? = view.findViewById(R.id.btnEpWatched)
            val btnFavorite: View? = view.findViewById(R.id.btnEpFavorite)
            val btnMore: View? = view.findViewById(R.id.btnEpMore)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_emby_episode, parent, false)
            val density = parent.resources.displayMetrics.density
            v.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (12 * density).toInt()
            }
            return VH(v)
        }

        override fun getItemCount(): Int = episodes.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ep = episodes[position]
            val s = ep.season ?: 1
            val eNum = ep.number ?: (position + 1)
            val info = metaByNumber[eNum]
            val cleanTitle = info?.title?.takeIf { it.isNotBlank() } ?: Titles.clean(ep.name)
            val code = "S${s.toString().padStart(2, '0')}E${eNum.toString().padStart(2, '0')}"
            holder.heading.text = "$code - $cleanTitle"

            val metaParts = ArrayList<String>(2)
            info?.airDate?.takeIf { it.isNotBlank() }?.let { metaParts.add(it) } ?: ep.aired?.takeIf { it.isNotBlank() }?.let { metaParts.add(it) }
            info?.runtimeMinutes?.takeIf { it > 0 }?.let { metaParts.add("${it}m") }
                ?: ep.runtime?.takeIf { it.isNotBlank() }?.let { metaParts.add(it) }
            holder.meta.text = metaParts.joinToString("   ")
            val overview = info?.overview?.takeIf { it.isNotBlank() } ?: ep.blurb.orEmpty()
            holder.overview.text = overview
            holder.overview.visibility = if (overview.isBlank()) View.GONE else View.VISIBLE
            holder.watched.visibility = if (ep.id in watchedIds) View.VISIBLE else View.GONE

            val img = info?.stillUrl ?: ep.logoUrl ?: fallbackBackdrop
            holder.still.load(img) {
                placeholder(R.drawable.ic_channel_placeholder)
                error(R.drawable.ic_channel_placeholder)
            }
            holder.itemView.setOnFocusChangeListener { _, hasFocus ->
                holder.hoverOverlay?.visibility = if (hasFocus) View.VISIBLE else View.GONE
                if (hasFocus) onFocusEpisode(ep, info)
            }
            holder.itemView.setOnClickListener { onPlayEpisode(ep) }
        }
    }

    private class CastAdapter(
        private val cast: List<MediaDetailMetadata.CastMember>
    ) : RecyclerView.Adapter<CastAdapter.VH>() {

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val photo: ImageView = view.findViewById(R.id.castPhoto)
            val name: TextView = view.findViewById(R.id.castName)
            val role: TextView = view.findViewById(R.id.castRole)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_emby_cast, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = cast.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val member = cast[position]
            holder.name.text = member.name
            holder.role.text = member.role
            holder.photo.load(member.photoUrl) {
                placeholder(R.drawable.ic_person_placeholder)
                error(R.drawable.ic_person_placeholder)
            }
        }
    }

    companion object {
        private const val EXTRA_PLAYLIST_ID = "playlist_id"
        private const val EXTRA_ITEM_ID = "item_id"
        private const val EXTRA_BUCKET = "bucket"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_LOGO = "logo"
        private const val EXTRA_SERVICE = "service"
        private const val EXTRA_SEASON = "season"

        fun intent(
            context: Context,
            playlistId: String,
            itemId: String,
            bucket: String,
            name: String,
            logoUrl: String? = null,
            service: String = "",
            season: Int = -1
        ): Intent = Intent(context, MediaDetailActivity::class.java)
            .putExtra(EXTRA_PLAYLIST_ID, playlistId)
            .putExtra(EXTRA_ITEM_ID, itemId)
            .putExtra(EXTRA_BUCKET, bucket)
            .putExtra(EXTRA_NAME, name)
            .putExtra(EXTRA_LOGO, logoUrl)
            .putExtra(EXTRA_SERVICE, service)
            .putExtra(EXTRA_SEASON, season)
    }
}
