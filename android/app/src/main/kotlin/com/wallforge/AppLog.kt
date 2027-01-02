package com.wallforge

import android.content.Context
import android.util.Log
import `in`.dragonbra.javasteam.enums.EResult
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// All file operations, including clear and read, are ordered on the same worker.
internal val logVersion = "${BuildConfig.VERSION_NAME}+${BuildConfig.VERSION_CODE}" +
    if (BuildConfig.TRANSFER_LOGS) "-D3" else ""

internal val defaultLogLimit = if (BuildConfig.TRANSFER_LOGS) 4 * 1024 * 1024 else 1536 * 1024
internal val defaultLogMaxRows = if (BuildConfig.TRANSFER_LOGS) 12_000 else 6_000

internal class LogFiles(
    private val root: File,
    limit: Int = defaultLogLimit,
    private val maxRows: Int = defaultLogMaxRows,
) {
    private companion object {
        const val MAGIC_V2 = -0x57464C32 // negative sentinel; v1 header starts with non-negative head
        const val HEADER_V1 = 8
        const val HEADER_V2 = 16
        const val LEGACY_CAPACITY = 1536 * 1024 - HEADER_V1
    }

    private val file = root.resolve("diagnostics.ring")
    private val capacity = (limit - HEADER_V2).coerceAtLeast(64)
    private val format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
    private val sizes = ArrayDeque<Int>()
    private var head = 0
    private var used = 0
    private var indexed = false

    private data class RingSnapshot(val bytes: ByteArray, val headerSize: Int, val storedCapacity: Int)

    private fun RandomAccessFile.readSnapshot(): RingSnapshot {
        seek(0)
        val firstInt = readInt()
        val headerSize: Int
        val storedCapacity: Int
        if (firstInt == MAGIC_V2) {
            if (length() < HEADER_V2) throw IOException()
            headerSize = HEADER_V2
            storedCapacity = readInt()
            head = readInt()
            used = readInt()
            if (storedCapacity !in 64..(64 * 1024 * 1024)) throw IOException()
        } else {
            headerSize = HEADER_V1
            val availableTotal = (length() - HEADER_V1).coerceAtLeast(0L)
            storedCapacity = maxOf(LEGACY_CAPACITY, availableTotal.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            head = firstInt
            used = readInt()
        }
        if (head !in 0 until storedCapacity || used !in 0..storedCapacity) throw IOException()
        // Until the first wrap, a stale length can point past the last committed byte.
        val available = length() - headerSize
        if (available < storedCapacity) used = used.coerceAtMost((available - head).coerceAtLeast(0).toInt())
        val data = ByteArray(used)
        val first = minOf(used, storedCapacity - head)
        seek((headerSize + head).toLong())
        readFully(data, 0, first)
        seek(headerSize.toLong())
        readFully(data, first, used - first)
        val trimmed = if (data.isEmpty() || data.last() == '\n'.code.toByte()) data
            else data.copyOf(data.lastIndexOf('\n'.code.toByte()) + 1)
        return RingSnapshot(trimmed, headerSize, storedCapacity)
    }

    private fun RandomAccessFile.saveHeader() {
        seek(0)
        write(
            ByteBuffer.allocate(HEADER_V2)
                .putInt(MAGIC_V2)
                .putInt(capacity)
                .putInt(head)
                .putInt(used)
                .array(),
        )
    }

    private fun RandomAccessFile.indexRows() {
        sizes.clear()
        head = 0
        used = 0
        if (length() >= HEADER_V1) {
            val snapshot = try {
                readSnapshot()
            } catch (_: IOException) {
                setLength(0)
                head = 0
                used = 0
                null
            }
            if (snapshot != null) {
                val bytes = snapshot.bytes
                var start = 0
                for (i in bytes.indices) if (bytes[i] == '\n'.code.toByte()) {
                    sizes.addLast(i + 1 - start)
                    start = i + 1
                }
                used = start
                if (snapshot.headerSize != HEADER_V2 || snapshot.storedCapacity != capacity) {
                    // Rewrite legacy v1 or resized ring linearly into the current v2 layout.
                    var drop = 0
                    while (sizes.size > maxRows || used - drop > capacity) {
                        drop += sizes.removeFirst()
                    }
                    val kept = if (drop == 0 && start == bytes.size) bytes else bytes.copyOfRange(drop, start)
                    head = 0
                    used = kept.size
                    setLength((HEADER_V2 + kept.size).toLong())
                    seek(HEADER_V2.toLong())
                    write(kept)
                    saveHeader()
                }
            }
        }
        indexed = true
    }

    fun append(entry: Diagnostic, time: Long) {
        val stamp = format.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))
        val level = if (entry.fault == null) "I" else "E"
        val version = logVersion
        val line = "$stamp\t$version\t$level\t${entry.event.area}\t${entry.text()}\n".toByteArray()
        if (line.size > capacity) throw IOException()
        try {
            RandomAccessFile(file, "rw").use { out ->
                if (!indexed || out.length() < HEADER_V2) out.indexRows()
                val previous = used
                while (sizes.size >= maxRows || used + line.size > capacity) {
                    val removed = sizes.removeFirst()
                    head = (head + removed) % capacity
                    used -= removed
                }
                // Commit eviction before overwriting any part of the oldest row.
                if (used < previous || out.length() < HEADER_V2) out.saveHeader()
                val tail = (head + used) % capacity
                val first = minOf(line.size, capacity - tail)
                out.seek((HEADER_V2 + tail).toLong())
                out.write(line, 0, first)
                if (first < line.size) {
                    out.seek(HEADER_V2.toLong())
                    out.write(line, first, line.size - first)
                }
                used += line.size
                sizes.addLast(line.size)
                out.saveHeader()
            }
        } catch (error: IOException) {
            indexed = false
            throw error
        }
    }

    fun read(): List<List<String>> {
        if (file.length() < HEADER_V1) return emptyList()
        val data = try {
            RandomAccessFile(file, "r").use { it.readSnapshot().bytes }
        } catch (_: IOException) {
            indexed = false
            runCatching { file.delete() }
            sizes.clear()
            head = 0
            used = 0
            return emptyList()
        }
        return data.decodeToString().lineSequence().map { it.split('\t') }.filter { it.size == 5 }.toList()
    }

    fun clear() {
        if (file.exists() && !file.delete()) throw IOException()
        indexed = false
        sizes.clear()
        TransferFiles(root).clear()
    }
}

internal object AppLog {
    private val worker = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    @Volatile private var store: LogFiles? = null
    @Volatile private var transfers: TransferFiles? = null
    @Volatile private var appContext: Context? = null
    private val last = mutableMapOf<Pair<Event, Fault?>, Long>()
    private val noisy = setOf(Event.COVER, Event.AVATAR, Event.LOCAL_COVER, Event.LOOKUP, Event.THUMBNAIL,
        Event.COVER_CACHE, Event.COVER_QUEUE, Event.COVER_FETCH,
        Event.FRAMEWORK, Event.ASYNC, Event.PLAYBACK, Event.SAVE_COVER, Event.FOLDER,
        Event.WEB_FAILED, Event.WALLPAPER_PICKER, Event.WALLPAPER_FALLBACK, Event.WALLPAPER_PICKER_FAILED)
    private var writeFailed = false

    fun initialize(context: Context, recordStart: Boolean = true) {
        if (store != null) return
        val app = context.applicationContext
        appContext = app
        PrivacyLog.init(app)
        if (BuildConfig.TRANSFER_LOGS) transfers = TransferFiles(context.noBackupFilesDir)
        store = LogFiles(context.noBackupFilesDir)
        if (recordStart) record(Event.START)
    }

    fun record(event: Event, error: Throwable? = null) {
        write(Diagnostic(event, error?.let(Fault::of)))
        if (error != null && BuildConfig.PRIVATE_DIAGNOSTICS) {
            val detail = buildString {
                append(error.javaClass.simpleName)
                if (error is UserFailure && error.steamResult != null) append(" steam=${error.steamResult}")
                error.message?.takeIf(String::isNotBlank)?.let {
                    append(": ").append(PrivacyLog.scrubSecretText(it).take(240))
                }
            }
            PrivacyLog.debug("${event.area}/${event.title}", detail, failed = true)
        }
    }

    // A provider-only process has no activity and must not create a synthetic launch event.
    suspend fun snapshot(root: File): Pair<List<List<String>>, Boolean> = withContext(worker) {
        (store ?: LogFiles(root)).read() to writeFailed
    }

    suspend fun transferSnapshot(root: File) = withContext(worker) {
        (transfers ?: TransferFiles(root)).snapshot() to writeFailed
    }

    fun transfer(task: Int, detail: String) {
        val files = transfers ?: return
        val time = System.currentTimeMillis()
        worker.executor.execute {
            try {
                files.append(time, task, detail)
            } catch (_: IOException) {
                writeFailed = true
            }
        }
    }

    fun write(entry: Diagnostic) {
        val files = store ?: return
        val time = System.currentTimeMillis()
        worker.executor.execute {
            if (entry.event in noisy) {
                val key = entry.event to entry.fault
                if (last[key]?.let { time - it in 0L until 5000L } == true) return@execute
                last[key] = time
            }
            try {
                files.append(entry, time)
            } catch (_: Exception) {
                writeFailed = true
            }
            if (entry.event.area == "登录" || entry.event.area == "下载") {
                Log.i("WallForgeSteam", "${entry.event.name.lowercase()} ${entry.text()}")
            }
        }
    }

    fun handle(call: MethodCall, result: MethodChannel.Result) {
        if (call.method == "event") {
            (call.arguments as? Map<*, *>)?.let(Diagnostic::fromFlutter)?.let(::write)
            return result.success(null)
        }
        RuntimeState.scope.launch {
            try {
                val rows = withContext(worker) {
                    val files = requireNotNull(store)
                    when (call.method) {
                        "read" -> mapOf(
                            "rows" to (files.read() + PrivacyLog.rows(requireNotNull(appContext)))
                                .sortedBy { it.firstOrNull().orEmpty() },
                            "incomplete" to writeFailed,
                        )
                        "clear" -> {
                            files.clear()
                            PrivacyLog.clear(requireNotNull(appContext))
                            writeFailed = false
                            last.clear()
                            null
                        }
                        "privacyStatus" -> PrivacyLog.status(requireNotNull(appContext))
                        "privacySetEnabled" -> PrivacyLog.setEnabled(
                            requireNotNull(appContext),
                            call.argument<Boolean>("enabled") == true,
                        )
                        else -> throw IllegalArgumentException()
                    }
                }
                result.success(rows)
            } catch (_: Exception) {
                result.error("LOG_IO", "日志操作失败", null)
            }
        }
    }

    fun operation(call: MethodCall, started: Long, result: Any? = null, error: Exception? = null) {
        val event = when (call.method) {
            "library" -> Event.LIBRARY
            "downloadCover", "saveVideoCover" -> if (error != null) Event.SAVE_COVER else return
            "downloadFolderGet" -> if (error != null || result == null) Event.FOLDER else return
            "downloadFolderChoose" -> Event.CHOOSE_FOLDER
            "downloadFolderReset" -> Event.RESET_FOLDER
            "deleteVideo", "deleteItem" -> Event.DELETE
            "appearanceSet" -> Event.APPEARANCE
            "layoutSet" -> Event.LAYOUT
            "filtersSet" -> Event.FILTERS
            "filtersGet" -> Event.LOAD_FILTERS
            "appearanceGet" -> Event.LOAD_THEME
            "layoutGet" -> Event.LOAD_LAYOUT
            "workshopQuery" -> Event.STEAM_QUERY
            "workshopSubscriptions" -> Event.SUBSCRIPTIONS
            "workshopSubscription", "workshopSubscriptionStatuses" -> Event.SUBSCRIPTION_STATUS
            "setWorkshopSubscription" -> if ((call.arguments as? Map<*, *>)?.get("subscribed") == false)
                Event.UNSUBSCRIBE else Event.SUBSCRIBE
            "logout" -> Event.LOGOUT
            "cancelLogin" -> Event.CANCEL_LOGIN
            "playExternal" -> Event.EXTERNAL
            "login", "guard", "reconnect" -> if (error != null) Event.LOGIN_FAILED else return
            "download", "pauseDownload", "cancel" -> if (error != null) Event.ENQUEUE else return
            else -> return
        }
        val steamResult = when (event) {
            Event.SUBSCRIPTIONS, Event.SUBSCRIPTION_STATUS, Event.SUBSCRIBE, Event.UNSUBSCRIBE ->
                if (error == null) EResult.OK else (error as? UserFailure)?.steamResult
            else -> null
        }
        write(Diagnostic(event, error?.let(Fault::of), ms = elapsedMs(started), steamResult = steamResult))
        if (error != null && BuildConfig.PRIVATE_DIAGNOSTICS) {
            val detail = buildString {
                append("method=${call.method} ")
                append(error.javaClass.simpleName)
                if (steamResult != null) append(" steam=$steamResult")
                error.message?.takeIf(String::isNotBlank)?.let {
                    append(": ").append(PrivacyLog.scrubSecretText(it).take(240))
                }
            }
            PrivacyLog.debug("${event.area}/${event.title}", detail, failed = true)
        }
    }
}

internal fun elapsedMs(started: Long) = (System.nanoTime() - started) / 1_000_000
