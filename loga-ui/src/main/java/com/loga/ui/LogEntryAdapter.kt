package com.loga.ui

import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.loga.LogEntry
import com.loga.LogLevel
import com.loga.ui.databinding.LogaItemLogEntryBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LogEntryAdapter : RecyclerView.Adapter<LogEntryAdapter.ViewHolder>() {

    private val items = ArrayList<LogEntry>()
    private var highlightKeyword: String = ""

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun submitList(newEntries: List<LogEntry>, keyword: String) {
        items.clear()
        items.addAll(newEntries)
        highlightKeyword = keyword.trim()
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = LogaItemLogEntryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(
        private val binding: LogaItemLogEntryBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(entry: LogEntry) {
            val timeStr = if (entry.timestampMillis > 0L) {
                timeFormat.format(Date(entry.timestampMillis))
            } else {
                ""
            }
            val headerText = "$timeStr ${entry.level.shortCode}/${entry.tag} [${entry.threadName}]"
            val bodyText = if (entry.throwableStack.isNullOrBlank()) {
                entry.message
            } else {
                "${entry.message}\n${entry.throwableStack}"
            }

            val levelColor = when (entry.level) {
                LogLevel.VERBOSE -> Color.parseColor("#888888")
                LogLevel.DEBUG -> Color.parseColor("#1976D2")
                LogLevel.INFO -> Color.parseColor("#2E7D32")
                LogLevel.WARN -> Color.parseColor("#EF6C00")
                LogLevel.ERROR -> Color.parseColor("#C62828")
            }

            binding.logaTvLogHeader.setTextColor(levelColor)
            binding.logaTvLogHeader.text = highlightIfNeeded(headerText, highlightKeyword)
            binding.logaTvLogMessage.text = highlightIfNeeded(bodyText, highlightKeyword)
        }
    }

    companion object {
        private val HIGHLIGHT_BG_COLOR = Color.parseColor("#FFF59D")

        fun highlightIfNeeded(text: String, keyword: String): CharSequence {
            if (keyword.isEmpty() || text.isEmpty()) return text
            val lowerText = text.lowercase(Locale.ROOT)
            val lowerKw = keyword.lowercase(Locale.ROOT)
            var startIdx = lowerText.indexOf(lowerKw)
            if (startIdx < 0) return text

            val spannable = SpannableString(text)
            while (startIdx >= 0) {
                val endIdx = (startIdx + lowerKw.length).coerceAtMost(text.length)
                spannable.setSpan(
                    BackgroundColorSpan(HIGHLIGHT_BG_COLOR),
                    startIdx,
                    endIdx,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                startIdx = lowerText.indexOf(lowerKw, endIdx)
            }
            return spannable
        }
    }
}
