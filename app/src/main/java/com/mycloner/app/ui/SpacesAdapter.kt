package com.mycloner.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mycloner.app.R
import com.mycloner.app.core.Clone
import com.mycloner.app.core.IconCache
import com.mycloner.app.core.Space
import com.mycloner.app.databinding.ItemAddSpaceBinding
import com.mycloner.app.databinding.ItemCloneBinding
import com.mycloner.app.databinding.ItemSpaceBinding

/** The main screen: one numbered card per space, then the "Add space" button. */
class SpacesAdapter(private val listener: Listener) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    interface Listener {
        fun onCloneClick(clone: Clone)
        fun onCloneLongClick(clone: Clone)
        fun onAddApp(space: Space)
        fun onAddSpace()
    }

    private var spaces: List<Space> = emptyList()
    private var loaded = false

    /** The cells of all grids look the same, so the cards can hand them to each other. */
    private val cellPool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, 30) }

    init {
        setHasStableIds(true)
    }

    fun submit(newSpaces: List<Space>) {
        if (loaded && signature(newSpaces) == signature(spaces)) {
            // Nothing on screen would change; the fresh objects are still the ones to act on.
            spaces = newSpaces
            for (position in newSpaces.indices) {
                notifyItemChanged(position, KEEP_VIEWS)
            }
            return
        }
        spaces = newSpaces
        loaded = true
        notifyDataSetChanged()
    }

    fun positionOf(userId: Int): Int = spaces.indexOfFirst { it.userId == userId }

    private fun signature(list: List<Space>): List<Any> = list.map { space ->
        listOf(
            space.userId, space.spoofEnabled, space.deviceModel,
            space.clones.map { listOf(it.packageName, it.displayLabel, it.info.sourceDir) },
        )
    }

    override fun getItemCount(): Int = if (loaded) spaces.size + 1 else 0

    override fun getItemViewType(position: Int): Int = if (position < spaces.size) TYPE_SPACE else TYPE_ADD

    override fun getItemId(position: Int): Long =
        if (position < spaces.size) spaces[position].userId.toLong() else Long.MAX_VALUE

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_SPACE) {
            SpaceHolder(ItemSpaceBinding.inflate(inflater, parent, false))
        } else {
            AddHolder(ItemAddSpaceBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is SpaceHolder) {
            holder.bind(spaces[position])
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (holder is SpaceHolder && payloads.contains(KEEP_VIEWS)) {
            holder.rebind(spaces[position])
        } else {
            onBindViewHolder(holder, position)
        }
    }

    private inner class SpaceHolder(private val binding: ItemSpaceBinding) : RecyclerView.ViewHolder(binding.root) {
        private val clones = ClonesAdapter()
        private var space: Space? = null

        init {
            binding.grid.layoutManager = GridLayoutManager(binding.root.context, COLUMNS)
            binding.grid.setRecycledViewPool(cellPool)
            binding.grid.itemAnimator = null
            binding.grid.adapter = clones
            binding.buttonAddApp.setOnClickListener { space?.let(listener::onAddApp) }
        }

        fun bind(space: Space) {
            this.space = space
            val context = binding.root.context
            val count = space.clones.size
            binding.badge.text = space.number.toString()
            binding.title.text = context.getString(R.string.space_title, space.number)
            binding.subtitle.text = context.getString(
                R.string.subtitle_join,
                context.resources.getQuantityString(R.plurals.clone_count, count, count),
                if (space.spoofEnabled) {
                    context.getString(R.string.space_subtitle_spoofed, space.deviceModel)
                } else {
                    context.getString(R.string.space_subtitle_real)
                },
            )
            binding.buttonAddApp.contentDescription = context.getString(R.string.add_to_space, space.number)
            binding.grid.visibility = if (count == 0) View.GONE else View.VISIBLE
            binding.empty.visibility = if (count == 0) View.VISIBLE else View.GONE
            clones.submit(space.clones)
        }

        /** Same content as before: only swap in the fresh objects. */
        fun rebind(space: Space) {
            this.space = space
            clones.replace(space.clones)
        }
    }

    private inner class AddHolder(binding: ItemAddSpaceBinding) : RecyclerView.ViewHolder(binding.root) {
        init {
            binding.root.setOnClickListener { listener.onAddSpace() }
        }
    }

    /** The 3-column grid of one space. */
    private inner class ClonesAdapter : RecyclerView.Adapter<CloneHolder>() {
        private var clones: List<Clone> = emptyList()

        fun submit(newClones: List<Clone>) {
            clones = newClones
            notifyDataSetChanged()
        }

        fun replace(newClones: List<Clone>) {
            clones = newClones
        }

        fun cloneAt(position: Int): Clone? = clones.getOrNull(position)

        override fun getItemCount(): Int = clones.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CloneHolder =
            CloneHolder(ItemCloneBinding.inflate(LayoutInflater.from(parent.context), parent, false), this)

        override fun onBindViewHolder(holder: CloneHolder, position: Int) {
            holder.bind(clones[position])
        }
    }

    private inner class CloneHolder(
        private val binding: ItemCloneBinding,
        private val owner: ClonesAdapter,
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            // Looked up at click time, so a cell never acts on a clone object from an older load.
            binding.root.setOnClickListener {
                owner.cloneAt(bindingAdapterPosition)?.let(listener::onCloneClick)
            }
            binding.root.setOnLongClickListener {
                owner.cloneAt(bindingAdapterPosition)?.let(listener::onCloneLongClick)
                true
            }
        }

        fun bind(clone: Clone) {
            binding.label.text = clone.displayLabel
            binding.root.contentDescription = clone.displayLabel
            IconCache.load(binding.icon, clone.info)
        }
    }

    private companion object {
        const val COLUMNS = 3
        const val TYPE_SPACE = 0
        const val TYPE_ADD = 1
        val KEEP_VIEWS = Any()
    }
}
