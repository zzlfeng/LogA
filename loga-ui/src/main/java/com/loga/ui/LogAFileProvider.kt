package com.loga.ui

import androidx.core.content.FileProvider

/**
 * LogA 专用 FileProvider 子类，authority 为 `${applicationId}.loga.fileprovider`，
 * 避免与宿主应用自身声明的 `androidx.core.content.FileProvider` 发生清单合并冲突。
 */
class LogAFileProvider : FileProvider()
