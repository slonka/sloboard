// SPDX-License-Identifier: GPL-3.0-only

package helium314.keyboard.keyboard.clipboard

import android.annotation.SuppressLint
import android.graphics.Typeface
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import helium314.keyboard.latin.ClipboardHistoryEntry
import helium314.keyboard.latin.ClipboardHistoryManager
import helium314.keyboard.latin.ClipboardSearch
import helium314.keyboard.latin.R
import helium314.keyboard.latin.common.ColorType
import helium314.keyboard.latin.settings.Settings

class ClipboardAdapter(
       val clipboardLayoutParams: ClipboardLayoutParams,
       val keyEventListener: OnKeyEventListener
) : RecyclerView.Adapter<ClipboardAdapter.ViewHolder>() {

    var clipboardHistoryManager: ClipboardHistoryManager? = null

    /** Only entries matching this text are shown, an empty query shows everything. */
    var searchQuery: String = ""
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    var caseSensitive: Boolean = false
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    val isFiltered: Boolean get() = searchQuery.isNotEmpty()

    var pinnedIconResId = 0
    var itemBackgroundId = 0
    var itemTypeFace: Typeface? = null
    var itemTextColor = 0
    var itemTextSize = 0f

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.clipboard_entry_key, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.setContent(getItem(position))
    }

    private var currentEntries: List<ClipboardHistoryEntry> = emptyList()

    private fun visibleEntries(): List<ClipboardHistoryEntry> {
        val manager = clipboardHistoryManager ?: return emptyList()
        val entries = (0 until manager.getHistorySize()).mapNotNull { manager.getHistoryEntry(it) }
        if (searchQuery.isEmpty()) return entries
        return entries.filter { entry ->
            ClipboardSearch.matches(entry.text, entry.mimeTypes, searchQuery, caseSensitive)
        }
    }

    private fun getItem(position: Int): ClipboardHistoryEntry? {
        if (position !in currentEntries.indices) currentEntries = visibleEntries()
        return currentEntries.getOrNull(position)
    }

    override fun getItemCount(): Int {
        currentEntries = visibleEntries()
        return currentEntries.size
    }

    private fun highlightColor(): Int = Settings.getValues().mColors.get(ColorType.SUGGESTION_TYPED_WORD)

    inner class ViewHolder(
            view: View
    ) : RecyclerView.ViewHolder(view), View.OnClickListener, View.OnTouchListener, View.OnLongClickListener {

        private val pinnedIconView: ImageView
        private val contentTextView: TextView
        private val contentImageView: ImageView
        private val deleteButton: ImageButton

        init {
            view.apply {
                setOnClickListener(this@ViewHolder)
                setOnTouchListener(this@ViewHolder)
                setOnLongClickListener(this@ViewHolder)
                setBackgroundResource(itemBackgroundId)
                isHapticFeedbackEnabled = false
            }
            Settings.getValues().mColors.setBackground(view, ColorType.KEY_BACKGROUND)
            pinnedIconView = view.findViewById<ImageView>(R.id.clipboard_entry_pinned_icon).apply {
                visibility = View.GONE
                setImageResource(pinnedIconResId)
            }
            contentTextView = view.findViewById<TextView>(R.id.clipboard_entry_text_content).apply {
                typeface = itemTypeFace
                setTextColor(itemTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, itemTextSize)
            }
            contentImageView = view.findViewById(R.id.clipboard_entry_image_content)
            deleteButton = view.findViewById<ImageButton>(R.id.clipboard_entry_delete).apply {
                setOnClickListener {
                    val position = bindingAdapterPosition
                    val id = itemView.tag as? Long
                    if (id != null && position != RecyclerView.NO_POSITION) keyEventListener.onDeleteClicked(id, position)
                }
            }
            clipboardLayoutParams.setItemProperties(view)
            val colors = Settings.getValues().mColors
            colors.setColor(pinnedIconView, ColorType.CLIPBOARD_PIN)
            colors.setColor(deleteButton, ColorType.KEY_ICON)
        }

        fun setContent(historyEntry: ClipboardHistoryEntry?) {
            if (historyEntry == null) return
            itemView.tag = historyEntry.id
            if (historyEntry.filename != null) {
                historyEntry.setImageAndDescription(contentImageView, contentTextView)
                val shownText = contentTextView.text
                if (!shownText.isNullOrEmpty() && searchQuery.isNotEmpty())
                    contentTextView.text = ClipboardSearch.highlight(shownText.toString(), searchQuery, caseSensitive, highlightColor(), shownText.length)
            } else if (searchQuery.isEmpty()) {
                contentTextView.text = historyEntry.text?.take(1000)
            } else {
                contentTextView.text = historyEntry.text?.let {
                    ClipboardSearch.highlight(it, searchQuery, caseSensitive, highlightColor(), 1000)
                }
            }
            pinnedIconView.visibility = if (historyEntry.isPinned) View.VISIBLE else View.GONE
            contentImageView.visibility = if (historyEntry.filename != null) View.VISIBLE else View.GONE
            contentTextView.visibility = if (contentTextView.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(view: View, event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                keyEventListener.onKeyDown(view.tag as Long)
            }
            return false
        }

        override fun onClick(view: View) {
            keyEventListener.onKeyUp(view.tag as Long)
        }

        override fun onLongClick(view: View): Boolean {
            clipboardHistoryManager?.toggleClipPinned(view.tag as Long)
            return true
        }
    }
}
