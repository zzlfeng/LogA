package com.loga.ui

import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.loga.CrashUploadStatus
import com.loga.repository.CrashRecordItem
import com.loga.ui.databinding.LogaItemCrashRecordBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CrashRecordAdapter(
    private val onViewDetail: (CrashRecordItem) -> Unit,
    private val onExport: (CrashRecordItem) -> Unit,
    private val onUpload: (CrashRecordItem) -> Unit,
    private val onDelete: (CrashRecordItem) -> Unit
) : RecyclerView.Adapter<CrashRecordAdapter.ViewHolder>() {

    private val items = ArrayList<CrashRecordItem>()
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun submitList(newItems: List<CrashRecordItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = LogaItemCrashRecordBinding.inflate(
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
        private val binding: LogaItemCrashRecordBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: CrashRecordItem) {
            val report = item.report
            val timeStr = timeFormat.format(Date(report.timestamp))
            val tagPart = if (report.deviceTag.isNotBlank() && report.deviceTag != "unknown") {
                " | 设备: ${report.deviceTag}"
            } else {
                ""
            }
            binding.logaTvCrashTime.text = "$timeStr$tagPart | 版本: ${report.appVersion}"

            val (statusLabel, statusBgColor) = when (item.uploadStatus) {
                CrashUploadStatus.PENDING -> "待上传" to Color.parseColor("#FB8C00")
                CrashUploadStatus.UPLOADED -> "已上传" to Color.parseColor("#43A047")
                CrashUploadStatus.FAILED -> "上传失败" to Color.parseColor("#E53935")
                CrashUploadStatus.SKIPPED_DUPLICATE -> "去重跳过" to Color.parseColor("#757575")
            }
            binding.logaTvCrashUploadStatus.text = statusLabel
            binding.logaTvCrashUploadStatus.setBackgroundColor(statusBgColor)

            val headline = if (!report.exitReason.isNullOrBlank()) {
                "上次退出原因: ${report.exitReason}"
            } else {
                report.stackTrace.lineSequence().firstOrNull()?.trim() ?: "未知异常"
            }
            binding.logaTvCrashSummary.text = headline

            val frameLabel = item.firstAppFrame ?: "未匹配到宿主包名堆栈帧 (线程: ${report.threadName})"
            binding.logaTvCrashFirstFrame.text = "定位帧: $frameLabel"

            binding.logaBtnCrashDetail.setOnClickListener { onViewDetail(item) }
            binding.logaBtnCrashExport.setOnClickListener { onExport(item) }
            binding.logaBtnCrashUpload.setOnClickListener { onUpload(item) }
            binding.logaBtnCrashDelete.setOnClickListener { onDelete(item) }
        }
    }
}
