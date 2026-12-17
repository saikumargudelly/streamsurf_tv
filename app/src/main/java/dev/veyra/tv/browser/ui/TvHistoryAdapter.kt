package dev.veyra.tv.browser.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import dev.veyra.tv.browser.R
import dev.veyra.tv.browser.navigation.UrlHandler
import dev.veyra.tv.browser.storage.HistoryItem
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Virtualized RecyclerView adapter for the History sub-screen.
 * Provides deterministic DPAD_RIGHT (row -> delete), DPAD_LEFT (delete -> row),
 * and DPAD_UP (row 0 -> Clear History) navigation.
 */
class TvHistoryAdapter(
    private val bindIcon: (ImageView, String) -> Unit,
    private val onOpenUrl: (String) -> Unit,
    private val onDeleteItem: (HistoryItem) -> Unit
) : ListAdapter<HistoryItem, TvHistoryAdapter.HistoryViewHolder>(DIFF_CALLBACK) {

    private val dateFormat = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault())

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HistoryViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_history_row, parent, false)
        return HistoryViewHolder(view)
    }

    override fun onBindViewHolder(holder: HistoryViewHolder, position: Int) {
        val item = getItem(position)
        holder.titleView.text = item.title.ifBlank { UrlHandler.extractDisplayHost(item.url) }
        val host = UrlHandler.extractDisplayHost(item.url).ifBlank { item.url }
        val time = dateFormat.format(Date(item.visitedAt))
        holder.metaView.text = "$host  •  $time"
        bindIcon(holder.iconView, item.url)

        val upTarget = if (position == 0) R.id.btnClearHistory else View.NO_ID
        holder.rowRoot.nextFocusUpId = upTarget
        holder.btnDelete.nextFocusUpId = upTarget
        holder.rowRoot.nextFocusDownId = View.NO_ID
        holder.btnDelete.nextFocusDownId = View.NO_ID

        holder.rowRoot.setOnClickListener { onOpenUrl(item.url) }
        holder.btnDelete.setOnClickListener { onDeleteItem(item) }
    }

    class HistoryViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val rowRoot: View = itemView.findViewById(R.id.rowHistoryRoot)
        val iconView: ImageView = itemView.findViewById(R.id.imgHistoryIcon)
        val titleView: TextView = itemView.findViewById(R.id.tvHistoryTitle)
        val metaView: TextView = itemView.findViewById(R.id.tvHistoryMeta)
        val btnDelete: ImageButton = itemView.findViewById(R.id.btnHistoryDelete)

        init {
            TvMotionHelper.attachTvFocusAnimation(rowRoot, scaleFactor = 1.01f, elevationDp = 0f)
            TvMotionHelper.attachTvFocusAnimation(btnDelete, scaleFactor = 1.08f, elevationDp = 0f)
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<HistoryItem>() {
            override fun areItemsTheSame(oldItem: HistoryItem, newItem: HistoryItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: HistoryItem, newItem: HistoryItem): Boolean =
                oldItem == newItem
        }
    }
}
