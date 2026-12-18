package com.olympus.iptv.sources

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.olympus.iptv.R
import com.olympus.iptv.databinding.ActivitySourceFormBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class SourceFormActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySourceFormBinding
    private val kind by lazy { intent.getStringExtra(EXTRA_KIND).orEmpty() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySourceFormBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.formTitle.text = titleFor()
        binding.formLead.text = leadFor()
        if (kind == KIND_REQUEST) {
            binding.formUser.visibility = View.GONE
            binding.formSecret.hint = getString(R.string.source_api_key)
        }
        if (kind == KIND_EMBY_CONNECT) {
            binding.formAddress.visibility = View.GONE
            binding.formUser.hint = getString(R.string.source_email)
            binding.formSecret.hint = getString(R.string.source_secret)
        }
        val book = SourcesStore.read(this)
        when (kind) {
            KIND_MUSIC -> {
                binding.formAddress.setText(book.music?.url.orEmpty())
                binding.formUser.setText(book.music?.username.orEmpty())
            }
            KIND_REQUEST -> binding.formAddress.setText(book.jellyseerr?.url.orEmpty())
        }
        binding.formSave.setOnClickListener { save() }
        if (kind == KIND_EMBY_CONNECT) binding.formUser.requestFocus() else binding.formAddress.requestFocus()
    }

    private fun titleFor(): String = when (kind) {
        KIND_MUSIC -> getString(R.string.source_music_server)
        KIND_REQUEST -> getString(R.string.source_add_request)
        KIND_EMBY_CONNECT -> getString(R.string.source_emby_connect)
        KIND_EMBY -> getString(R.string.source_emby_server)
        else -> getString(R.string.source_add_jellyfin)
    }

    private fun leadFor(): String = when (kind) {
        KIND_MUSIC -> getString(R.string.music_sign_in)
        KIND_REQUEST -> "Jellyseerr uses the server address and an API key."
        KIND_EMBY_CONNECT -> getString(R.string.source_emby_connect_lead)
        KIND_EMBY -> getString(R.string.source_emby_server_lead)
        else -> "Jellyfin. The password is checked before it is saved."
    }

    private fun save() {
        val address = binding.formAddress.text?.toString().orEmpty().trim()
        val user = binding.formUser.text?.toString().orEmpty().trim()
        val secret = binding.formSecret.text?.toString().orEmpty()
        binding.formStatus.text = getString(R.string.source_checking)
        binding.formSave.isEnabled = false
        lifecycleScope.launch {
            val error = runCatching { withContext(Dispatchers.IO) { store(address, user, secret) } }.exceptionOrNull()
            binding.formSave.isEnabled = true
            if (error != null) {
                binding.formStatus.text = error.message
            } else {
                finish()
            }
        }
    }

    private fun store(address: String, user: String, secret: String) {
        val book = SourcesStore.read(this)
        when (kind) {
            KIND_MUSIC -> {
                val link = MusicLink(sourceUrl(address), user, secret)
                MusicApi.ping(link)
                SourcesStore.write(this, book.copy(music = link))
            }
            KIND_REQUEST -> {
                val link = JellyseerrApi.check(address, secret)
                SourcesStore.write(this, book.copy(jellyseerr = link))
            }
            KIND_EMBY_CONNECT -> {
                val deviceId = book.servers().firstOrNull()?.deviceId?.takeIf { it.isNotBlank() }
                    ?: UUID.randomUUID().toString()
                val links = EmbyConnect.signIn(user, secret, deviceId).map { it.copy(kind = "emby") }
                val urls = links.map { it.url }.toSet()
                val next = book.servers().filterNot { it.url in urls } + links
                SourcesStore.write(this, book.copy(jellyfin = next))
            }
            else -> {
                val deviceId = book.servers().firstOrNull()?.deviceId?.takeIf { it.isNotBlank() }
                    ?: UUID.randomUUID().toString()
                val savedKind = if (kind == KIND_EMBY) "emby" else "jellyfin"
                val link = JellyfinApi.signIn(address, user, secret, deviceId).copy(kind = savedKind)
                val next = book.servers().filterNot { it.url == link.url } + link
                SourcesStore.write(this, book.copy(jellyfin = next))
            }
        }
    }

    companion object {
        const val KIND_JELLYFIN = "jellyfin"
        const val KIND_EMBY = "emby"
        const val KIND_EMBY_CONNECT = "emby-connect"
        const val KIND_MUSIC = "music"
        const val KIND_REQUEST = "request"
        private const val EXTRA_KIND = "kind"

        fun intent(context: Context, kind: String): Intent =
            Intent(context, SourceFormActivity::class.java).putExtra(EXTRA_KIND, kind)
    }
}
