package com.loga.ui

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.loga.LogLevel
import com.loga.repository.CrashRecordItem
import com.loga.repository.LogFileItem
import com.loga.ui.databinding.LogaFragmentViewerBinding
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * 独立可复用的日志与崩溃查看器 Fragment：
 * - 支持运行日志（多文件切换、等级多选过滤、Tag 过滤、300ms 防抖关键词搜索高亮、流式分页加载更多）
 * - 支持崩溃记录标签页（展示上次退出原因、首个宿主应用堆栈帧、上传状态、详情弹窗、单条导出与上传）
 * - 支持 30 分钟临时详细日志开关、FileProvider zip 导出分享、删除与清空
 */
class LogViewerFragment : Fragment() {

    private var _binding: LogaFragmentViewerBinding? = null
    private val viewModel: LogViewModel by viewModels()

    private val logEntryAdapter = LogEntryAdapter()
    private lateinit var crashRecordAdapter: CrashRecordAdapter

    private var spinnerFiles: List<LogFileItem> = emptyList()
    private var suppressSpinnerCallback = false
    private var suppressVerboseCallback = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val binding = LogaFragmentViewerBinding.inflate(inflater, container, false)
        _binding = binding
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        initView()
        observeViewModel()
        viewModel.loadInitialData()
    }

    private fun initView() {
        val binding = _binding ?: return

        binding.logaRvLogEntries.layoutManager = LinearLayoutManager(requireContext())
        binding.logaRvLogEntries.adapter = logEntryAdapter

        crashRecordAdapter = CrashRecordAdapter(
            onViewDetail = { item -> showCrashDetailDialog(item) },
            onExport = { item -> viewModel.exportSingleCrash(item) },
            onUpload = { item -> viewModel.triggerUploadCrash(item) },
            onDelete = { item -> confirmDeleteCrash(item) }
        )
        binding.logaRvCrashRecords.layoutManager = LinearLayoutManager(requireContext())
        binding.logaRvCrashRecords.adapter = crashRecordAdapter

        binding.logaBtnTabAppLogs.setOnClickListener {
            viewModel.switchTab(LogViewerTab.APP_LOGS)
        }
        binding.logaBtnTabCrashRecords.setOnClickListener {
            viewModel.switchTab(LogViewerTab.CRASH_RECORDS)
        }

        binding.logaCbVerboseLog.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressVerboseCallback) {
                viewModel.setVerboseLoggingEnabled(isChecked)
            }
        }

        binding.logaBtnRefreshLogs.setOnClickListener {
            viewModel.loadInitialData()
        }
        binding.logaBtnExportLogs.setOnClickListener {
            viewModel.exportSelectedOrAllLogs()
        }
        binding.logaBtnUploadLogs.setOnClickListener {
            viewModel.triggerUploadCurrentLog()
        }
        binding.logaBtnDeleteCurrentLog.setOnClickListener {
            confirmDeleteSelectedLog()
        }
        binding.logaBtnClearAllLogs.setOnClickListener {
            confirmClearAllLogs()
        }
        binding.logaBtnLoadMoreLogs.setOnClickListener {
            viewModel.loadMoreEntries()
        }

        binding.logaSpinnerLogFiles.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerCallback) return
                val item = spinnerFiles.getOrNull(position) ?: return
                viewModel.selectLogFile(item)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.logaCbLevelV.setOnCheckedChangeListener { _, checked ->
            viewModel.toggleSelectedLevel(LogLevel.VERBOSE, checked)
        }
        binding.logaCbLevelD.setOnCheckedChangeListener { _, checked ->
            viewModel.toggleSelectedLevel(LogLevel.DEBUG, checked)
        }
        binding.logaCbLevelI.setOnCheckedChangeListener { _, checked ->
            viewModel.toggleSelectedLevel(LogLevel.INFO, checked)
        }
        binding.logaCbLevelW.setOnCheckedChangeListener { _, checked ->
            viewModel.toggleSelectedLevel(LogLevel.WARN, checked)
        }
        binding.logaCbLevelE.setOnCheckedChangeListener { _, checked ->
            viewModel.toggleSelectedLevel(LogLevel.ERROR, checked)
        }

        binding.logaEtTagFilter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                viewModel.setTagFilter(s?.toString().orEmpty())
            }
        })

        binding.logaEtKeywordSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                viewModel.onKeywordInputChanged(s?.toString().orEmpty())
            }
        })
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        renderUiState(state)
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is LogViewerEvent.ShowMessage -> {
                                context?.let { Toast.makeText(it, event.message, Toast.LENGTH_SHORT).show() }
                            }
                            is LogViewerEvent.ShareZipFile -> {
                                shareZipViaFileProvider(event.zipFile)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun renderUiState(state: LogViewerUiState) {
        val binding = _binding ?: return

        val isAppLogTab = state.activeTab == LogViewerTab.APP_LOGS
        binding.logaLayoutAppLogsSection.visibility = if (isAppLogTab) View.VISIBLE else View.GONE
        binding.logaLayoutCrashRecordsSection.visibility = if (isAppLogTab) View.GONE else View.VISIBLE
        binding.logaBtnUploadLogs.visibility = if (isAppLogTab) View.VISIBLE else View.GONE
        binding.logaBtnDeleteCurrentLog.visibility = if (isAppLogTab) View.VISIBLE else View.GONE
        binding.logaBtnClearAllLogs.visibility = if (isAppLogTab) View.VISIBLE else View.GONE

        binding.logaBtnTabAppLogs.setTextColor(
            if (isAppLogTab) Color.parseColor("#1976D2") else Color.parseColor("#555555")
        )
        binding.logaBtnTabCrashRecords.setTextColor(
            if (!isAppLogTab) Color.parseColor("#1976D2") else Color.parseColor("#555555")
        )
        binding.logaBtnTabCrashRecords.text = "崩溃记录 (${state.crashRecords.size})"

        suppressVerboseCallback = true
        binding.logaCbVerboseLog.isChecked = state.isVerboseEnabled
        suppressVerboseCallback = false

        if (spinnerFiles != state.logFiles) {
            spinnerFiles = state.logFiles
            val labels = if (state.logFiles.isEmpty()) {
                listOf("无日志文件")
            } else {
                state.logFiles.map { item ->
                    val kb = (item.sizeBytes / 1024L).coerceAtLeast(1L)
                    "${item.name} (${kb}KB)"
                }
            }
            suppressSpinnerCallback = true
            val adapter = ArrayAdapter(
                requireContext(),
                android.R.layout.simple_spinner_item,
                labels
            ).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            binding.logaSpinnerLogFiles.adapter = adapter
            val selectedIdx = state.logFiles.indexOfFirst {
                it.file.absolutePath == state.selectedLogFile?.file?.absolutePath
            }
            if (selectedIdx >= 0) {
                binding.logaSpinnerLogFiles.setSelection(selectedIdx, false)
            }
            suppressSpinnerCallback = false
        }

        logEntryAdapter.submitList(state.logEntries, state.query.keyword)

        val fileTitle = state.selectedLogFile?.name ?: "无文件"
        binding.logaTvLogCountSummary.text = String.format(
            Locale.US,
            "当前文件: %s | 展示 %d / 匹配 %d 条",
            fileTitle,
            state.logEntries.size,
            state.totalMatchedEntries
        )
        binding.logaBtnLoadMoreLogs.visibility = if (state.hasMoreEntries) View.VISIBLE else View.GONE

        crashRecordAdapter.submitList(state.crashRecords)
        binding.logaTvCrashEmptyHint.visibility =
            if (state.crashRecords.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showCrashDetailDialog(item: CrashRecordItem) {
        val ctx = context ?: return
        val padding = (16 * resources.displayMetrics.density).toInt()
        val textView = TextView(ctx).apply {
            text = item.report.toReadableText()
            textSize = 11f
            setTextColor(Color.parseColor("#222222"))
            setTextIsSelectable(true)
            setPadding(padding, padding, padding, padding)
        }
        val scrollView = ScrollView(ctx).apply {
            addView(textView)
        }
        AlertDialog.Builder(ctx)
            .setTitle(item.jsonFile.nameWithoutExtension)
            .setView(scrollView)
            .setPositiveButton("关闭", null)
            .setNeutralButton("导出Zip") { _, _ ->
                viewModel.exportSingleCrash(item)
            }
            .show()
    }

    private fun confirmDeleteSelectedLog() {
        val ctx = context ?: return
        val selected = viewModel.uiState.value.selectedLogFile ?: return
        AlertDialog.Builder(ctx)
            .setTitle("删除确认")
            .setMessage("确认删除日志文件 ${selected.name}？")
            .setPositiveButton("删除") { _, _ ->
                viewModel.deleteSelectedLogFile()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmClearAllLogs() {
        val ctx = context ?: return
        AlertDialog.Builder(ctx)
            .setTitle("清空确认")
            .setMessage("确认清空全部运行日志？（崩溃记录将保留）")
            .setPositiveButton("清空") { _, _ ->
                viewModel.clearAllRegularLogs()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDeleteCrash(item: CrashRecordItem) {
        val ctx = context ?: return
        AlertDialog.Builder(ctx)
            .setTitle("删除确认")
            .setMessage("确认删除崩溃记录 ${item.jsonFile.nameWithoutExtension}？")
            .setPositiveButton("删除") { _, _ ->
                viewModel.deleteCrashRecord(item)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun shareZipViaFileProvider(zipFile: File) {
        val ctx = context ?: return
        try {
            val authority = "${ctx.packageName}.loga.fileprovider"
            val uri = FileProvider.getUriForFile(ctx, authority, zipFile)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "导出/分享日志 (${zipFile.name})"))
        } catch (_: Exception) {
            Toast.makeText(ctx, "已导出至: ${zipFile.absolutePath}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        @JvmStatic
        fun newInstance(): LogViewerFragment = LogViewerFragment()
    }
}
