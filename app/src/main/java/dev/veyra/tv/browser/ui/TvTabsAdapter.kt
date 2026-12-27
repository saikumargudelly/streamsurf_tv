package dev.veyra.tv.browser.ui

import android.content.res.ColorStateList
import androidx.core.content.ContextCompat
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import dev.veyra.tv.browser.R
import dev.veyra.tv.browser.navigation.UrlHandler
import dev.veyra.tv.browser.storage.HeroThumbnailCache
import dev.veyra.tv.browser.storage.TabSession
import dev.veyra.tv.browser.ui.ott.OttPlatformRegistry

/**
 * Virtualized horizontal RecyclerView adapter for the Tabs sub-screen.
 * Uses single-focus 260dp x 176dp cards (no nested focusable close buttons):
 * DPAD_LEFT/RIGHT moves between cards, DPAD_UP reaches + New Tab, and
 * long-press OK or KEYCODE_MENU opens the tab options drawer.
 */
class TvTabsAdapter(
    private val bindFavicon: (ImageView, String) -> Unit,
    private val onSwitchTab: (TabSession) -> Unit,
    private val onTabOptions: (TabSession) -> Unit
) : ListAdapter<TabSession, TvTabsAdapter.TabViewHolder>(DIFF_CALLBACK) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TabViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_tab_card, parent, false)
        return TabViewHolder(view)
    }

    override fun onBindViewHolder(holder: TabViewHolder, position: Int) {
        val tab = getItem(position)
        val context = holder.itemView.context

        holder.titleView.text = tab.title.ifBlank { UrlHandler.extractDisplayHost(tab.url) }
        holder.hostView.text = UrlHandler.extractDisplayHost(tab.url).ifBlank { tab.url }
        holder.activeBadge.visibility = if (tab.isActive) View.VISIBLE else View.GONE

        bindFavicon(holder.faviconView, tab.url)

        val thumb = HeroThumbnailCache.get(context, tab.url) { loaded ->
            val pos = holder.adapterPosition
            if (!loaded.isRecycled && pos != RecyclerView.NO_POSITION && getItem(pos).url == tab.url) {
                holder.previewView.imageTintList = null
                holder.previewView.setPadding(0, 0, 0, 0)
                holder.previewView.scaleType = ImageView.ScaleType.CENTER_CROP
                holder.previewView.setImageBitmap(loaded)
            }
        }
        if (thumb != null && !thumb.isRecycled) {
            holder.previewView.imageTintList = null
            holder.previewView.setPadding(0, 0, 0, 0)
            holder.previewView.scaleType = ImageView.ScaleType.CENTER_CROP
            holder.previewView.setImageBitmap(thumb)
        } else {
            val ott = OttPlatformRegistry.findByUrl(tab.url)
            if (ott != null) {
                holder.previewView.imageTintList = null
                val pad = (26 * context.resources.displayMetrics.density).toInt()
                holder.previewView.setPadding(pad, pad, pad, pad)
                holder.previewView.scaleType = ImageView.ScaleType.FIT_CENTER
                holder.previewView.setImageResource(ott.iconResId)
            } else {
                holder.previewView.setPadding(0, 0, 0, 0)
                holder.previewView.scaleType = ImageView.ScaleType.CENTER_INSIDE
                holder.previewView.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.border_strong))
                holder.previewView.setImageResource(R.drawable.ic_ref_globe)
            }
        }

        holder.cardRoot.nextFocusUpId = R.id.btnTabsNewTab
        holder.cardRoot.setOnClickListener { onSwitchTab(tab) }
        holder.cardRoot.setOnLongClickListener {
            onTabOptions(tab)
            true
        }
        holder.cardRoot.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_UP) {
                onTabOptions(tab)
                true
            } else {
                false
            }
        }
    }

    class TabViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val cardRoot: View = itemView.findViewById(R.id.cardTabRoot)
        val previewView: ImageView = itemView.findViewById(R.id.imgTabPreview)
        val activeBadge: TextView = itemView.findViewById(R.id.tvTabActiveBadge)
        val faviconView: ImageView = itemView.findViewById(R.id.imgTabFavicon)
        val titleView: TextView = itemView.findViewById(R.id.tvTabTitle)
        val hostView: TextView = itemView.findViewById(R.id.tvTabHost)

        init {
            TvMotionHelper.attachTvFocusAnimation(cardRoot, scaleFactor = 1.03f, elevationDp = 0f)
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<TabSession>() {
            override fun areItemsTheSame(oldItem: TabSession, newItem: TabSession): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: TabSession, newItem: TabSession): Boolean =
                oldItem == newItem
        }
    }
}
