package com.loga.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.loga.ui.databinding.LogaActivityViewerBinding

/**
 * 开箱即用的日志与崩溃查看器 Activity，供宿主应用通过 [launch] 一键打开。
 */
class LogViewerActivity : AppCompatActivity() {

    private lateinit var binding: LogaActivityViewerBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = LogaActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val title = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }
        if (title != null) {
            binding.logaTvTitle.text = title
        }
        binding.logaBtnBack.setOnClickListener { finish() }

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.loga_fragment_container, LogViewerFragment.newInstance())
                .commit()
        }
    }

    companion object {
        private const val EXTRA_TITLE = "loga_viewer_title"

        @JvmStatic
        @JvmOverloads
        fun createIntent(context: Context, title: String? = null): Intent {
            return Intent(context, LogViewerActivity::class.java).apply {
                if (!title.isNullOrBlank()) {
                    putExtra(EXTRA_TITLE, title)
                }
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        }

        @JvmStatic
        @JvmOverloads
        fun launch(context: Context, title: String? = null) {
            context.startActivity(createIntent(context, title))
        }
    }
}
