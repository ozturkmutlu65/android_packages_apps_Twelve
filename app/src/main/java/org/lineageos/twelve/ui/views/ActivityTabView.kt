/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.ui.views

import android.content.Context
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import org.lineageos.twelve.R
import org.lineageos.twelve.models.ActivityTab
import org.lineageos.twelve.models.Album
import org.lineageos.twelve.models.Artist
import org.lineageos.twelve.models.Audio
import org.lineageos.twelve.models.Genre
import org.lineageos.twelve.models.MediaItem
import org.lineageos.twelve.models.Playlist
import org.lineageos.twelve.models.areContentsTheSame
import org.lineageos.twelve.models.areItemsTheSame
import org.lineageos.twelve.ui.recyclerview.SimpleListAdapter

class ActivityTabView(context: Context) : FrameLayout(context) {
    // Views
    private val cardView by lazy { findViewById<MaterialCardView>(R.id.cardView) }
    private val recyclerView by lazy { findViewById<RecyclerView>(R.id.recyclerView) }
    private val titleTextView by lazy { findViewById<TextView>(R.id.titleTextView) }

    // RecyclerView
    private val featuredAdapter = createAdapter(::FeaturedMediaItemView)
    private val sectionAdapter = createAdapter(::SectionMediaItemView)

    // Callbacks
    private var onItemClickListener: (item: MediaItem<*>) -> Unit = { _ -> }
    private var onItemLongClickListener: (item: MediaItem<*>) -> Boolean = { _ -> false }

    init {
        inflate(context, R.layout.view_activity_tab, this)

        recyclerView.adapter = sectionAdapter
    }

    fun setOnItemClickListener(listener: ((item: MediaItem<*>) -> Unit)?) {
        onItemClickListener = listener ?: {}
    }

    fun setOnItemLongClickListener(
        listener: ((item: MediaItem<*>) -> Boolean)?
    ) {
        onItemLongClickListener = listener ?: { false }
    }

    /**
     * @param featured Show big poster cards on the plain background instead of a tinted section
     */
    fun setActivityTab(activityTab: ActivityTab, featured: Boolean = false) {
        titleTextView.text = activityTab.title.getString(resources)

        val adapter = when (featured) {
            true -> featuredAdapter
            false -> sectionAdapter
        }
        if (recyclerView.adapter !== adapter) {
            recyclerView.adapter = adapter
        }

        applyStyle(featured)

        adapter.submitList(activityTab.items)
        recyclerView.isVisible = activityTab.items.isNotEmpty()
    }

    private fun applyStyle(featured: Boolean) {
        val density = resources.displayMetrics.density

        cardView.setCardBackgroundColor(
            when (featured) {
                true -> android.graphics.Color.TRANSPARENT
                false -> resolveColor(com.google.android.material.R.attr.colorPrimaryFixedDim)
            }
        )
        cardView.updateLayoutParams<ViewGroup.MarginLayoutParams> {
            val horizontal = ((if (featured) 0 else 16) * density).toInt()
            marginStart = horizontal
            marginEnd = horizontal
        }

        titleTextView.setTextColor(
            resolveColor(
                when (featured) {
                    true -> com.google.android.material.R.attr.colorOnSurface
                    false -> com.google.android.material.R.attr.colorOnPrimaryFixed
                }
            )
        )

        recyclerView.updatePadding(
            left = ((if (featured) 18 else 20) * density).toInt(),
            right = ((if (featured) 18 else 20) * density).toInt(),
        )
    }

    private fun resolveColor(@AttrRes attr: Int) = TypedValue().let {
        context.theme.resolveAttribute(attr, it, true)
        it.data
    }

    private fun <V : BaseMediaItemView> createAdapter(
        factory: (Context) -> V,
    ): SimpleListAdapter<MediaItem<*>, V> = object : SimpleListAdapter<MediaItem<*>, V>(
        mediaItemDiffCallback,
        factory,
    ) {
        override fun ViewHolder.onPrepareView() {
            view.setOnClickListener {
                item?.let {
                    onItemClickListener(it)
                }
            }
            view.setOnLongClickListener {
                item?.let {
                    onItemLongClickListener(it)
                } ?: false
            }
        }

        override fun ViewHolder.onBindView(item: MediaItem<*>) {
            view.setItem(item)
        }
    }

    companion object {
        private val mediaItemDiffCallback = object : DiffUtil.ItemCallback<MediaItem<*>>() {
            override fun areItemsTheSame(
                oldItem: MediaItem<*>,
                newItem: MediaItem<*>,
            ) = when (oldItem) {
                is Album -> oldItem.areItemsTheSame<Album>(newItem)
                is Artist -> oldItem.areItemsTheSame<Artist>(newItem)
                is Audio -> oldItem.areItemsTheSame<Audio>(newItem)
                is Genre -> oldItem.areItemsTheSame<Genre>(newItem)
                is Playlist -> oldItem.areItemsTheSame<Playlist>(newItem)
            }

            override fun areContentsTheSame(
                oldItem: MediaItem<*>,
                newItem: MediaItem<*>,
            ) = when (oldItem) {
                is Album -> oldItem.areContentsTheSame<Album>(newItem)
                is Artist -> oldItem.areContentsTheSame<Artist>(newItem)
                is Audio -> oldItem.areContentsTheSame<Audio>(newItem)
                is Genre -> oldItem.areContentsTheSame<Genre>(newItem)
                is Playlist -> oldItem.areContentsTheSame<Playlist>(newItem)
            }
        }
    }
}
