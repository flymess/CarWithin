/*
 * CarWithin - Voge 250RR diagnostic build
 * Copyright (C) 2026 xmz28
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Wire facts re-implemented from App/PxcConnection.swift, App/EasyConnDiscovery.swift and
 * App/TailingProtocol.swift (same project, GPL-3.0). No upstream AGPL source is copied.
 */
package com.example.carwithin

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * ISO-8601-ish line log: "timestamp | LEVEL | event | detail". Never logs hotspot passwords.
 *
 * v9: lines are queued in memory and drained by one background thread every
 * [DEFAULT_FLUSH_INTERVAL_MS] through a keep-open buffered writer. The old implementation
 * ran open/write/close (+fsync) for every line; at ~70 aux polls per second that was the
 * dominant source of phone jank. [share] and [clear] flush the queue synchronously first,
 * so exported content is always complete and ordered.
 */
internal class VogeDiagLogger private constructor(
    private val context: Context?,
    private val fileProvider: () -> File,
    private val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
) {
    private val lock = Object()
    private val recent = ArrayDeque<String>()
    private val pending = ArrayDeque<String>()
    private var writer: BufferedWriter? = null
    private var flushThread: Thread? = null
    private val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT).apply {
        timeZone = TimeZone.getDefault()
    }

    fun log(level: String, event: String, detail: String) {
        val safe = detail.replace('\r', ' ').replace('\n', ' ')
        synchronized(lock) {
            val line = "${stamp.format(Date())} | $level | $event | $safe"
            recent.addLast(line)
            while (recent.size > RECENT_CAPACITY) recent.removeFirst()
            pending.addLast(line)
            // Bound memory if the log file stays unwritable for a long time.
            while (pending.size > MAX_PENDING_LINES) pending.removeFirst()
            if (flushThread == null) {
                // One marker line so an exported log proves the batching is active.
                val marker = "${stamp.format(Date())} | INFO | PXC_LOG_BATCH | mode=async flushIntervalMs=$flushIntervalMs maxPendingLines=$MAX_PENDING_LINES writer=keep-open"
                recent.addLast(marker)
                while (recent.size > RECENT_CAPACITY) recent.removeFirst()
                pending.addLast(marker)
                flushThread = Thread({ flushLoop() }, "voge-diag-log").apply {
                    isDaemon = true
                    start()
                }
            }
        }
    }

    fun recentLines(limit: Int = 30): List<String> = synchronized(lock) { recent.takeLast(limit).reversed() }

    fun file(): File = fileProvider()

    /** Write every queued line to disk now; safe to call from any thread. */
    fun flush() {
        synchronized(lock) { flushLocked() }
    }

    /** Truncate the diagnostic log; used when a huge file cannot be shared. */
    fun clear() {
        synchronized(lock) {
            flushLocked()
            runCatching { writer?.close() }
            writer = null
            recent.clear()
            runCatching { fileProvider().writeText("") }
        }
    }

    fun share() {
        flush()
        val f = fileProvider()
        if (!f.exists()) f.writeText("(no diagnostic events yet)\n")
        log("INFO", "PXC_LOG_FLUSH", "share file=${f.name} bytes=${f.length()}")
        flush()
        val ctx = context ?: return
        val uri: Uri = try {
            FileProvider.getUriForFile(ctx, "${ctx.packageName}.vogediag", f)
        } catch (_: Exception) {
            @Suppress("DEPRECATION")
            Uri.fromFile(f)
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "CarWithin 无极 250RR 诊断日志")
            putExtra(Intent.EXTRA_TEXT, "发现时间：${stamp.format(Date())}\n请附上 voge_diag.log")
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(intent, "导出无极诊断日志").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun flushLoop() {
        while (true) {
            try {
                Thread.sleep(flushIntervalMs)
            } catch (_: InterruptedException) {
                return
            }
            runCatching { flush() }
        }
    }

    /** Requires [lock]. Writes queued lines through the keep-open writer. */
    private fun flushLocked() {
        if (pending.isEmpty()) return
        try {
            val out = writer ?: BufferedWriter(
                OutputStreamWriter(FileOutputStream(fileProvider(), true), Charsets.UTF_8)
            ).also { writer = it }
            while (pending.isNotEmpty()) {
                out.write(pending.removeFirst())
                out.write("\n")
            }
            out.flush()
        } catch (_: Exception) {
            runCatching { writer?.close() }
            writer = null
        }
    }

    companion object {
        internal const val DEFAULT_FLUSH_INTERVAL_MS = 500L
        internal const val RECENT_CAPACITY = 200
        internal const val MAX_PENDING_LINES = 20_000

        @Volatile
        private var instance: VogeDiagLogger? = null

        @JvmStatic
        fun get(context: Context): VogeDiagLogger = instance ?: synchronized(this) {
            instance ?: run {
                val app = context.applicationContext
                VogeDiagLogger(
                    app,
                    { File(app.getExternalFilesDir(null), "voge_diag.log") },
                ).also { instance = it }
            }
        }

        /** Off-device factory (unit tests): logs to an explicit file, no Android Context needed. */
        internal fun forFile(file: File, flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS): VogeDiagLogger =
            VogeDiagLogger(null, { file }, flushIntervalMs)
    }
}
