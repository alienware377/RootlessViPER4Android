package me.timschneeberger.rootlessjamesdsp.activity

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContract
import androidx.appcompat.widget.SearchView
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.api.SquigClient
import me.timschneeberger.rootlessjamesdsp.databinding.ActivitySquigSelectorBinding
import me.timschneeberger.rootlessjamesdsp.matcheq.Squig
import me.timschneeberger.rootlessjamesdsp.matcheq.SquigDb
import me.timschneeberger.rootlessjamesdsp.matcheq.SquigHit
import me.timschneeberger.rootlessjamesdsp.matcheq.SquigPhone
import me.timschneeberger.rootlessjamesdsp.matcheq.SquigVariant
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.hideKeyboardFrom
import timber.log.Timber
import java.io.Serializable

/**
 * Searches the measurements on squig.link and returns the one picked.
 *
 * The phone books of every site (or of the one site picked) are read the first
 * time something is typed, a handful at a time, and results show up as they
 * arrive. After that the search runs on the phone, as you type.
 */
class SquigSelectorActivity : BaseActivity() {

    private lateinit var binding: ActivitySquigSelectorBinding
    private lateinit var client: SquigClient
    private val adapter = ResultAdapter()

    private var databases: List<SquigDb> = emptyList()
    private val books = LinkedHashMap<SquigDb, List<SquigPhone>>()
    private val failed = HashSet<SquigDb>()
    /** Site name to search, or null for all of them. */
    private var site: String? = null

    private var sitesJob: Job? = null
    private var booksJob: Job? = null
    private var searchJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySquigSelectorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        client = SquigClient(this)
        site = savedInstanceState?.getString(STATE_SITE)

        val llm = LinearLayoutManager(this)
        binding.resultList.layoutManager = llm
        binding.resultList.addItemDecoration(DividerItemDecoration(this, llm.orientation))
        binding.resultList.adapter = adapter
        adapter.onClick = ::pick

        binding.searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                hideKeyboardFrom(binding.searchView)
                binding.searchView.clearFocus()
                search()
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                search()
                return true
            }
        })

        binding.siteFilter.setOnClickListener { chooseSite() }
        updateSiteButton()
        loadSites()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SITE, site)
    }

    private val query get() = binding.searchView.query?.toString().orEmpty()

    // ------------------------------------------------------------ loading

    private fun loadSites() {
        if (sitesJob?.isActive == true) return
        setBusy(true, getString(R.string.squig_loading_sites))
        sitesJob = lifecycleScope.launch {
            try {
                databases = withContext(Dispatchers.IO) { client.databases() }
                setBusy(false, null)
                if (query.isNotBlank()) search()
            } catch (e: Exception) {
                Timber.w(e, "squig site list")
                setBusy(false, null)
                fail(getString(R.string.squig_unreachable))
            }
        }
    }

    private fun scope(): List<SquigDb> = databases.filter { site == null || it.site == site }

    /** Reads the phone books in [scope] that are not in memory yet. */
    private fun loadBooks() {
        val missing = scope().filter { it !in books && it !in failed }
        if (missing.isEmpty() || booksJob?.isActive == true) return
        booksJob = lifecycleScope.launch {
            val total = missing.size
            var done = 0
            setBusy(true, getString(R.string.squig_loading_books, 0, total))
            val gate = Semaphore(PARALLEL)
            coroutineScope {
                missing.map { db ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            val book = try { client.phoneBook(db) } catch (e: Exception) {
                                Timber.w(e, "squig phone book ${db.baseUrl}")
                                null
                            }
                            withContext(Dispatchers.Main) {
                                if (book != null) books[db] = book else failed.add(db)
                                done++
                                binding.status.text = getString(R.string.squig_loading_books, done, total)
                                // Results show up while the rest are still coming in.
                                if (done % 10 == 0) search()
                            }
                        }
                    }
                }.awaitAll()
            }
            setBusy(false, null)
            search()
            val unreachable = missing.count { it in failed }
            if (unreachable == total) fail(getString(R.string.squig_unreachable))
            else if (unreachable > 0) binding.status.apply {
                text = resources.getQuantityString(R.plurals.squig_some_unreachable, unreachable, unreachable)
                isVisible = true
            }
        }
    }

    // ------------------------------------------------------------ search

    @SuppressLint("NotifyDataSetChanged")
    private fun search() {
        val q = query
        searchJob?.cancel()
        if (q.isBlank()) {
            adapter.hits = emptyList()
            adapter.notifyDataSetChanged()
            updateViews(getString(R.string.squig_enter_model))
            return
        }
        if (databases.isEmpty()) {
            loadSites()
            return
        }
        loadBooks()
        val snapshot = scope().mapNotNull { db -> books[db]?.let { db to it } }
        searchJob = lifecycleScope.launch {
            delay(120)
            val hits = withContext(Dispatchers.Default) { Squig.search(snapshot, q) { ensureActive() } }
            adapter.hits = hits
            adapter.notifyDataSetChanged()
            binding.resultList.scrollToPosition(0)
            updateViews(getString(if (booksJob?.isActive == true) R.string.squig_searching else R.string.squig_no_results))
        }
    }

    private fun updateViews(emptyText: String) {
        val empty = adapter.itemCount == 0
        binding.resultList.isVisible = !empty
        binding.emptyView.isVisible = empty
        binding.emptyViewText.text = emptyText
    }

    private fun setBusy(busy: Boolean, status: String?) {
        binding.progress.isVisible = busy
        binding.status.isVisible = status != null
        binding.status.text = status
    }

    private fun fail(text: String) {
        Snackbar.make(binding.root, text, Snackbar.LENGTH_LONG).setTextMaxLines(5).show()
    }

    // ------------------------------------------------------------ site filter

    private fun chooseSite() {
        if (databases.isEmpty()) {
            loadSites()
            return
        }
        val sites = databases.map { it.site }.distinct().sortedBy { it.lowercase() }
        val labels = listOf(getString(R.string.squig_all_sites)) + sites
        val checked = site?.let { sites.indexOf(it) + 1 } ?: 0
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.squig_site)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, which ->
                site = if (which == 0) null else sites[which - 1]
                updateSiteButton()
                d.dismiss()
                search()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateSiteButton() {
        binding.siteFilter.text = site?.let { getString(R.string.squig_site_named, it) }
            ?: getString(R.string.squig_all_sites)
    }

    // ------------------------------------------------------------ picking

    private fun pick(hit: SquigHit) {
        val variants = hit.phone.variants
        if (variants.size == 1) return finishWith(hit, variants[0])
        MaterialAlertDialogBuilder(this)
            .setTitle(hit.phone.fullName)
            .setItems(variants.map { it.label.ifBlank { it.file } }.toTypedArray()) { _, which ->
                finishWith(hit, variants[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun finishWith(hit: SquigHit, variant: SquigVariant) {
        val label = variant.label.trim()
        val name = when {
            hit.phone.variants.size < 2 || label.isEmpty() -> hit.phone.fullName
            // No suffix given, so the file name is what tells the versions apart.
            label == variant.file -> variant.file
            // Many sites write their suffixes in brackets already.
            label.startsWith("(") && label.endsWith(")") -> "${hit.phone.fullName} $label"
            else -> "${hit.phone.fullName} ($label)"
        }
        setResult(Activity.RESULT_OK, Intent()
            .putExtra(EXTRA_DB, hit.db)
            .putExtra(EXTRA_FILE, variant.file)
            .putExtra(EXTRA_NAME, name))
        finish()
    }

    private inner class ResultAdapter : RecyclerView.Adapter<ResultAdapter.Holder>() {
        var hits: List<SquigHit> = emptyList()
        var onClick: ((SquigHit) -> Unit)? = null

        override fun getItemCount() = hits.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
            LayoutInflater.from(parent.context).inflate(R.layout.item_autoeq_profile_list, parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val h = hits[position]
            holder.title.text = h.phone.fullName
            val count = h.phone.variants.size
            holder.subtitle.text = if (count > 1)
                resources.getQuantityString(R.plurals.squig_hit_variants, count, h.db.site, h.db.type, count)
            else getString(R.string.squig_hit, h.db.site, h.db.type)
            holder.itemView.setOnClickListener {
                hits.getOrNull(holder.bindingAdapterPosition)?.let { onClick?.invoke(it) }
            }
        }

        inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(R.id.title)
            val subtitle: TextView = v.findViewById(R.id.subtitle)
        }
    }

    /** A pick from squig.link: where it is, which file, and what to call it. */
    data class Pick(val db: SquigDb, val file: String, val name: String) : Serializable

    class Contract : ActivityResultContract<Unit, Pick?>() {
        override fun createIntent(context: Context, input: Unit) = Intent(context, SquigSelectorActivity::class.java)

        @Suppress("DEPRECATION")
        override fun parseResult(resultCode: Int, intent: Intent?): Pick? {
            if (resultCode != Activity.RESULT_OK || intent == null) return null
            val db = intent.getSerializableExtra(EXTRA_DB) as? SquigDb ?: return null
            val file = intent.getStringExtra(EXTRA_FILE) ?: return null
            return Pick(db, file, intent.getStringExtra(EXTRA_NAME) ?: file)
        }
    }

    companion object {
        private const val PARALLEL = 8
        private const val STATE_SITE = "site"
        const val EXTRA_DB = "db"
        const val EXTRA_FILE = "file"
        const val EXTRA_NAME = "name"
    }
}
