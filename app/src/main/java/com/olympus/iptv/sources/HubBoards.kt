package com.olympus.iptv.sources

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.olympus.iptv.ui.browse.ListDiff
import java.util.concurrent.atomic.AtomicInteger
import coil3.load
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.error
import coil3.request.placeholder
import com.olympus.iptv.R
import com.olympus.iptv.databinding.ItemGameCardBinding
import com.olympus.iptv.databinding.ItemMusicCardBinding
import com.olympus.iptv.databinding.ItemMusicShelfBinding
import com.olympus.iptv.databinding.ItemSportsDayBinding
import com.olympus.iptv.databinding.ItemSportsHeroBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MusicShelfAdapter(
    private val onClick: (MusicCard) -> Unit
) : RecyclerView.Adapter<MusicShelfAdapter.Holder>() {
    private val shelves = ArrayList<MusicShelf>()
    private val submitGeneration = AtomicInteger()

    fun submit(next: List<MusicShelf>) {
        val old = shelves.toList()
        if (old == next) return
        val token = submitGeneration.incrementAndGet()
        ListDiff.dispatch(
            submitGeneration,
            token,
            old,
            next,
            sameItem = { left, right -> left.title == right.title },
            sameContent = { left, right -> left == right }
        ) { diff, rows ->
            shelves.clear()
            shelves.addAll(rows)
            diff.dispatchUpdatesTo(this)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemMusicShelfBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding, onClick)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val shelf = shelves[position]
        holder.binding.shelfTitle.text = shelf.title
        holder.binding.shelfTitle.visibility = if (shelf.title.isBlank()) View.GONE else View.VISIBLE
        holder.cards.submit(shelf.cards)
    }

    override fun getItemCount(): Int = shelves.size

    class Holder(val binding: ItemMusicShelfBinding, onClick: (MusicCard) -> Unit) : RecyclerView.ViewHolder(binding.root) {
        val cards = MusicCardAdapter(onClick)

        init {
            binding.shelfRow.layoutManager = LinearLayoutManager(binding.root.context, LinearLayoutManager.HORIZONTAL, false)
            binding.shelfRow.adapter = cards
            binding.shelfRow.itemAnimator = null
        }
    }
}

class MusicCardAdapter(
    private val onClick: (MusicCard) -> Unit
) : RecyclerView.Adapter<MusicCardAdapter.Holder>() {
    private val cards = ArrayList<MusicCard>()
    private val submitGeneration = AtomicInteger()

    fun submit(next: List<MusicCard>) {
        val old = cards.toList()
        if (old == next) return
        val token = submitGeneration.incrementAndGet()
        ListDiff.dispatch(
            submitGeneration,
            token,
            old,
            next,
            sameItem = { left, right -> left.videoId == right.videoId && left.browseId == right.browseId && left.title == right.title },
            sameContent = { left, right -> left == right }
        ) { diff, rows ->
            cards.clear()
            cards.addAll(rows)
            diff.dispatchUpdatesTo(this)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemMusicCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val card = cards[position]
        holder.binding.musicTitle.text = card.title
        holder.binding.musicSubtitle.text = card.subtitle
        holder.binding.musicSubtitle.visibility = if (card.subtitle.isBlank()) View.GONE else View.VISIBLE
        if (holder.binding.musicArt.tag == card.art) {
            holder.binding.musicCard.setOnClickListener { onClick(card) }
            return
        }
        holder.binding.musicArt.tag = card.art
        if (card.art.isBlank()) {
            holder.binding.musicArt.setImageResource(R.drawable.ic_nav_music)
        } else {
            holder.binding.musicArt.load(card.art) {
                httpHeaders(MUSIC_ART_HEADERS)
                placeholder(R.drawable.bg_cover)
                error(R.drawable.ic_nav_music)
            }
        }
        holder.binding.musicCard.setOnClickListener { onClick(card) }
    }

    override fun getItemCount(): Int = cards.size

    class Holder(val binding: ItemMusicCardBinding) : RecyclerView.ViewHolder(binding.root)
}

class SportsPageAdapter(
    private val onGame: (SportsGame) -> Unit,
    private val onHold: (SportsGame) -> Unit,
    private val onSeeAll: (String) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    data class Day(val label: String, val games: List<SportsGame>)

    private var hero: SportsGame? = null
    private var injuries: String = ""
    private val days = ArrayList<Day>()

    fun submit(hero: SportsGame?, injuries: String, days: List<Day>) {
        this.hero = hero
        this.injuries = injuries
        this.days.clear()
        this.days.addAll(days)
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int = if (hero != null && position == 0) HERO else DAY

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == HERO) {
            HeroHolder(ItemSportsHeroBinding.inflate(inflater, parent, false))
        } else {
            DayHolder(ItemSportsDayBinding.inflate(inflater, parent, false), onGame, onHold)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is HeroHolder) {
            val game = hero ?: return
            holder.bind(game, injuries, onGame, onHold)
        } else if (holder is DayHolder) {
            val day = days[if (hero == null) position else position - 1]
            holder.bind(day, onSeeAll)
        }
    }

    override fun getItemCount(): Int = days.size + if (hero == null) 0 else 1

    private class HeroHolder(val binding: ItemSportsHeroBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(game: SportsGame, injuries: String, onGame: (SportsGame) -> Unit, onHold: (SportsGame) -> Unit) {
            binding.heroAwayName.text = game.away.short
            binding.heroHomeName.text = game.home.short
            binding.heroAwayRecord.text = game.away.record
            binding.heroHomeRecord.text = game.home.record
            binding.heroWhen.text = if (game.state == "pre") clock(game.startMs) else game.status.ifBlank { clock(game.startMs) }
            binding.heroStatus.text = if (game.state == "pre") startsIn(game.startMs) else game.leagueName
            binding.heroBroadcast.text = game.broadcast
            binding.heroInjuries.text = injuries
            binding.heroInjuries.visibility = if (injuries.isBlank()) View.GONE else View.VISIBLE
            loadLogo(binding.heroAwayLogo, game.away.logo)
            loadLogo(binding.heroHomeLogo, game.home.logo)
            binding.heroCard.setOnClickListener { onGame(game) }
            binding.heroCard.setOnLongClickListener {
                onHold(game)
                true
            }
        }
    }

    private class DayHolder(
        val binding: ItemSportsDayBinding,
        onGame: (SportsGame) -> Unit,
        onHold: (SportsGame) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {
        val cards = GameCardAdapter(onGame, onHold)

        init {
            binding.dayRow.layoutManager = LinearLayoutManager(binding.root.context, LinearLayoutManager.HORIZONTAL, false)
            binding.dayRow.adapter = cards
            binding.dayRow.itemAnimator = null
        }

        fun bind(day: Day, onSeeAll: (String) -> Unit) {
            binding.dayTitle.text = day.label
            binding.dayCount.text = day.games.size.toString()
            binding.dayAll.setOnClickListener { onSeeAll(day.label) }
            cards.submit(day.games)
        }
    }

    companion object {
        private const val HERO = 0
        private const val DAY = 1
    }
}

class GameCardAdapter(
    private val onGame: (SportsGame) -> Unit,
    private val onHold: (SportsGame) -> Unit
) : RecyclerView.Adapter<GameCardAdapter.Holder>() {
    private val games = ArrayList<SportsGame>()
    private val submitGeneration = AtomicInteger()

    fun submit(next: List<SportsGame>) {
        val old = games.toList()
        if (old == next) return
        val token = submitGeneration.incrementAndGet()
        ListDiff.dispatch(
            submitGeneration,
            token,
            old,
            next,
            sameItem = { left, right -> left.id == right.id },
            sameContent = { left, right -> left == right }
        ) { diff, rows ->
            games.clear()
            games.addAll(rows)
            diff.dispatchUpdatesTo(this)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemGameCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val game = games[position]
        holder.binding.gameLeague.text = game.leagueName
        holder.binding.gameWhen.text = if (game.state == "pre") clock(game.startMs) else game.status
        holder.binding.gameAway.text = game.away.short
        holder.binding.gameHome.text = game.home.short
        holder.binding.gameAwayRecord.text = game.away.record.ifBlank { game.away.score }
        holder.binding.gameHomeRecord.text = game.home.record.ifBlank { game.home.score }
        holder.binding.gameBroadcast.text = game.broadcast
        loadLogo(holder.binding.gameLeagueLogo, game.leagueLogo)
        loadLogo(holder.binding.gameAwayLogo, game.away.logo)
        loadLogo(holder.binding.gameHomeLogo, game.home.logo)
        holder.binding.gameCard.setOnClickListener { onGame(game) }
        holder.binding.gameCard.setOnLongClickListener {
            onHold(game)
            true
        }
    }

    override fun getItemCount(): Int = games.size

    class Holder(val binding: ItemGameCardBinding) : RecyclerView.ViewHolder(binding.root)
}

private val MUSIC_ART_HEADERS: NetworkHeaders = NetworkHeaders.Builder()
    .set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36")
    .set("Referer", "https://music.youtube.com/")
    .build()

private fun loadLogo(view: android.widget.ImageView, url: String) {
    if (view.tag == url) return
    view.tag = url
    if (url.isBlank()) {
        view.setImageDrawable(null)
        return
    }
    view.load(url) {
        placeholder(R.drawable.bg_cover)
        error(R.drawable.bg_cover)
    }
}

private val easternClock: SimpleDateFormat = SimpleDateFormat("h:mm a", Locale.US).apply {
    timeZone = java.util.TimeZone.getTimeZone("America/New_York")
}

private fun clock(ms: Long): String {
    if (ms <= 0L) return ""
    return easternClock.format(Date(ms))
}

private fun startsIn(ms: Long): String {
    val delta = ms - System.currentTimeMillis()
    if (delta <= 0L) return ""
    val hours = delta / 3_600_000L
    val mins = (delta % 3_600_000L) / 60_000L
    return if (hours > 0) "Starts in ${hours}h ${mins}m" else "Starts in ${mins}m"
}
