package com.mycloner.app.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mycloner.app.R
import com.mycloner.app.core.Engine
import com.mycloner.app.core.HostApp
import com.mycloner.app.core.IconCache
import com.mycloner.app.core.Space
import com.mycloner.app.databinding.ActivityAppPickerBinding
import com.mycloner.app.databinding.ItemHostAppBinding

/** The searchable list of the apps installed on this phone; picking one clones it into a space. */
class AppPickerActivity : BaseActivity() {
    private lateinit var binding: ActivityAppPickerBinding
    private val adapter = HostAppsAdapter(::onPicked)

    /** The space to clone into, or [ASK_FOR_SPACE]. */
    private var targetUserId = ASK_FOR_SPACE
    private var apps: List<HostApp> = emptyList()
    private var spaceIds: List<Int> = emptyList()
    private var loaded = false
    private var cloning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAppPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        targetUserId = intent.getIntExtra(EXTRA_USER_ID, ASK_FOR_SPACE)

        if (targetUserId >= 0) {
            binding.title.text = getString(R.string.clone_into_space, Space.numberOf(targetUserId))
        }
        binding.buttonBack.setOnClickListener { finish() }
        binding.apps.layoutManager = LinearLayoutManager(this)
        binding.apps.itemAnimator = null
        binding.apps.adapter = adapter

        binding.search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = filter()
        })
        binding.switchSystem.setOnCheckedChangeListener { _, _ -> filter() }

        load()
    }

    private fun load() {
        val notReady = getString(R.string.engine_not_ready)
        background({
            if (!Engine.awaitReady()) {
                throw Engine.EngineException(notReady)
            }
            Engine.listHostApps() to Engine.userIds()
        }) { result ->
            binding.progress.visibility = View.GONE
            result.onSuccess { (hostApps, ids) ->
                apps = hostApps
                spaceIds = ids
                loaded = true
                filter()
            }.onFailure {
                binding.empty.text = getString(R.string.apps_load_failed)
                binding.empty.visibility = View.VISIBLE
            }
        }
    }

    private fun filter() {
        if (!loaded) {
            return
        }
        val query = binding.search.text?.toString()?.trim()?.lowercase().orEmpty()
        val withSystem = binding.switchSystem.isChecked
        val shown = apps.filter { app ->
            (withSystem || !app.isSystem) &&
                (query.isEmpty() || app.label.lowercase().contains(query) || app.packageName.lowercase().contains(query))
        }
        adapter.submit(shown)
        binding.count.text = resources.getQuantityString(R.plurals.app_count, shown.size, shown.size)
        binding.empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
    }

    // ---------------------------------------------------------------------------------------
    // Cloning
    // ---------------------------------------------------------------------------------------

    private fun onPicked(app: HostApp) {
        if (cloning) {
            return
        }
        if (targetUserId >= 0) {
            val number = Space.numberOf(targetUserId)
            if (number in app.clonedInSpaces) {
                toast(getString(R.string.already_cloned, app.label, number))
            } else {
                clone(app, targetUserId)
            }
            return
        }
        chooseSpace(app)
    }

    private fun chooseSpace(app: HostApp) {
        // One row per space, then "New space". A space that already holds the app cannot be picked.
        val taken = spaceIds.map { Space.numberOf(it) in app.clonedInSpaces } + false
        val rows = spaceIds.map { userId ->
            val number = Space.numberOf(userId)
            if (number in app.clonedInSpaces) {
                getString(R.string.choose_space_item_taken, number)
            } else {
                getString(R.string.choose_space_item, number)
            }
        } + getString(R.string.choose_space_new)

        val rowsAdapter = object : ArrayAdapter<String>(this, R.layout.item_choice, rows) {
            override fun areAllItemsEnabled(): Boolean = false
            override fun isEnabled(position: Int): Boolean = !taken[position]
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                super.getView(position, convertView, parent).apply { alpha = if (taken[position]) 0.4f else 1f }
        }
        track(
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.choose_space_title, app.label))
                .setAdapter(rowsAdapter) { _, which ->
                    clone(app, spaceIds.getOrNull(which) ?: NEW_SPACE)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        )
    }

    private fun clone(app: HostApp, userId: Int) {
        if (cloning) {
            return
        }
        cloning = true
        val progress = showProgress(
            if (userId == NEW_SPACE) {
                getString(R.string.cloning_new_space, app.label)
            } else {
                getString(R.string.cloning, app.label, Space.numberOf(userId))
            }
        )
        val appContext = applicationContext
        background({
            val target = if (userId == NEW_SPACE) Engine.createSpace() else userId
            try {
                Engine.clone(app.packageName, target)
            } catch (e: Throwable) {
                if (userId == NEW_SPACE) {
                    // Do not leave behind the space that was made only for this clone.
                    runCatching { Engine.deleteSpace(appContext, target) }
                }
                throw e
            }
            target
        }) { result ->
            cloning = false
            progress.dismiss()
            result.onSuccess { target ->
                toast(getString(R.string.cloned, app.label, Space.numberOf(target)))
                setResult(RESULT_OK)
                finish()
            }.onFailure {
                showError(getString(R.string.clone_failed_title), it)
            }
        }
    }

    companion object {
        /** Ask which space to clone into once an app is picked. */
        const val ASK_FOR_SPACE = -1
        private const val NEW_SPACE = -2
        private const val EXTRA_USER_ID = "user_id"

        fun intent(context: Context, userId: Int): Intent =
            Intent(context, AppPickerActivity::class.java).putExtra(EXTRA_USER_ID, userId)
    }
}

private class HostAppsAdapter(private val onPicked: (HostApp) -> Unit) : RecyclerView.Adapter<HostAppsAdapter.Holder>() {
    private var apps: List<HostApp> = emptyList()

    fun submit(shown: List<HostApp>) {
        apps = shown
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = apps.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemHostAppBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(apps[position])

    inner class Holder(private val binding: ItemHostAppBinding) : RecyclerView.ViewHolder(binding.root) {

        init {
            binding.root.setOnClickListener {
                apps.getOrNull(bindingAdapterPosition)?.let(onPicked)
            }
        }

        fun bind(app: HostApp) {
            binding.label.text = app.label
            binding.packageName.text = app.packageName
            IconCache.load(binding.icon, app.info)
            val spaces = app.clonedInSpaces
            if (spaces.isEmpty()) {
                binding.clonedIn.visibility = View.GONE
            } else {
                binding.clonedIn.visibility = View.VISIBLE
                binding.clonedIn.text = binding.root.resources.getQuantityString(
                    R.plurals.cloned_in, spaces.size, spaces.joinToString(", "),
                )
            }
        }
    }
}
