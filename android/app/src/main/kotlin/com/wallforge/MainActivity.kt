package com.wallforge

import android.content.Context
import android.content.Intent
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.authentication.AuthenticationException
import `in`.dragonbra.javasteam.util.log.LogManager
import java.security.GeneralSecurityException
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

internal fun shouldRequestNotificationPermission(apiLevel: Int, granted: Boolean, alreadyRequested: Boolean) =
    apiLevel >= 33 && !granted && !alreadyRequested

private const val NOTIFICATION_PERMISSION_REQUEST = 4318
private val workshopQueries = setOf(
    "workshopQuery", "workshopSubscriptions", "workshopDescription", "workshopAuthorFiles", "workshopItemRating",
)

class MainActivity : FlutterActivity(), EventChannel.StreamHandler {
    private var listener: EventChannel.EventSink? = null
    private val videoWallpaper by lazy(LazyThreadSafetyMode.NONE) {
        VideoWallpaperController(applicationContext, this, wallpaperPicker)
    }
    private val sceneWallpaper by lazy(LazyThreadSafetyMode.NONE) {
        SceneWallpaperController(applicationContext, this)
    }
    private val webWallpaper by lazy { WebWallpaperController(applicationContext, this, wallpaperPicker) }
    private val queries = mutableMapOf<Int, Job>()
    private var folderPicker: MethodChannel.Result? = null
    private val folderRequest = 4319
    private var webPreviewResult: MethodChannel.Result? = null
    private val webPreviewRequest = 4320
    private var webPreviewDraft: Map<String, Any> = emptyMap()
    private val movie by lazy { MovieWindow(this) }
    private val wallpaperPicker by lazy { LiveWallpaperPicker(this, applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wallpaperPicker.restore(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        wallpaperPicker.save(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) movie.focus()
    }

    override fun onResume() {
        super.onResume()
        RuntimeState.onHostResumed(applicationContext)
        wallpaperPicker.onHostResumed()
    }

    override fun onPause() {
        RuntimeState.onHostPaused()
        wallpaperPicker.onHostPaused()
        super.onPause()
    }

    override fun onDestroy() {
        wallpaperPicker.destroy()
        super.onDestroy()
    }

    override fun configureFlutterEngine(engine: FlutterEngine) {
        super.configureFlutterEngine(engine)
        AppLog.initialize(applicationContext)
        val messenger = engine.dartExecutor.binaryMessenger
        EventChannel(messenger,"com.wallforge/events.v1").setStreamHandler(this)
        MethodChannel(messenger,"com.wallforge/app.v1").setMethodCallHandler(::handle)
        MethodChannel(messenger, "com.wallforge/log.v1").setMethodCallHandler { call, result ->
            if (call.method == "export" || call.method == "share") {
                LogExportController(applicationContext, this).handle(call, result)
            } else {
                AppLog.handle(call, result)
            }
        }
    }
    override fun onStart() {
        super.onStart()
        AppLog.record(Event.FOREGROUND)
    }
    override fun onStop() {
        AppLog.record(Event.BACKGROUND)
        super.onStop()
    }
    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        listener = events
        RuntimeState.sink = events
        RuntimeState.emit()
    }
    override fun onCancel(arguments: Any?) {
        if(RuntimeState.sink === listener) RuntimeState.sink = null
        listener = null
    }
    override fun cleanUpFlutterEngine(engine: FlutterEngine) {
        onCancel(null)
        queries.values.toList().forEach { it.cancel() }
        folderPicker?.success(false)
        folderPicker = null
        if (Build.VERSION.SDK_INT < 29) sceneWallpaper.finishPicker(null)
        webPreviewResult?.success(webPreviewDraft + ("applied" to false))
        webPreviewResult = null
        webPreviewDraft = emptyMap()
        super.cleanUpFlutterEngine(engine)
    }

    @Deprecated("FlutterActivity uses onActivityResult for external results")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (wallpaperPicker.onActivityResult(requestCode, resultCode)) return
        if (requestCode == SceneWallpaperController.SAVE_REQUEST) {
            sceneWallpaper.finishPicker(data?.data?.takeIf { resultCode == RESULT_OK })
            return
        }
        if (requestCode == webPreviewRequest) {
            val result = webPreviewResult ?: return
            webPreviewResult = null
            val draft = if (data != null && data.hasExtra("rotation")) previewDraft(data) else webPreviewDraft
            result.success(draft +
                ("applied" to (resultCode == RESULT_OK && data?.getBooleanExtra("applied", false) == true)))
            webPreviewDraft = emptyMap()
            return
        }
        if (requestCode != folderRequest) return
        val result = folderPicker ?: return
        val tree = data?.data?.takeIf { resultCode == RESULT_OK }
        if (tree == null) {
            folderPicker = null
            result.success(false)
            return
        }
        RuntimeState.scope.launch {
            val error = try {
                RuntimeState.folderLock.withLock {
                    withContext(Dispatchers.IO) { DownloadFolder(applicationContext).select(tree) }
                }
                AppLog.record(Event.CHOOSE_FOLDER)
                null
            } catch (e: Exception) {
                AppLog.record(Event.CHOOSE_FOLDER, e)
                (e as? UserFailure)?.message ?: "无法设置下载文件夹"
            }
            if (folderPicker !== result) return@launch
            folderPicker = null
            if (error == null) result.success(true) else result.error("FAILED", error, null)
        }
    }

    private fun previewDraft(intent: Intent): Map<String, Any> = mapOf(
        "rotation" to intent.getIntExtra("rotation", 0),
        "frameMode" to (intent.getStringExtra("frameMode") ?: "adaptive"),
        "zoom" to intent.getDoubleExtra("zoom", 1.0),
        "panX" to intent.getDoubleExtra("panX", .5),
        "panY" to intent.getDoubleExtra("panY", .5),
        "networkMode" to (intent.getStringExtra("networkMode") ?: "off"),
    )

    @Suppress("DEPRECATION")
    private fun chooseFolder(result: MethodChannel.Result) {
        if (RuntimeState.scanningDownloads) throw UserFailure("请等待扫描完成")
        if (RuntimeState.busy) throw UserFailure("请先完成或取消当前下载")
        if (folderPicker != null) return result.success(false)
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                DownloadFolder.grantFlags or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            ), folderRequest)
            folderPicker = result
        } catch (_: ActivityNotFoundException) {
            throw UserFailure("系统文件夹选择器不可用")
        }
    }

    private fun requestNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        val preferences = getSharedPreferences("notification_permission", Context.MODE_PRIVATE)
        val alreadyRequested = preferences.getBoolean("requested", false)
        if (!shouldRequestNotificationPermission(
                Build.VERSION.SDK_INT,
                granted = false,
                alreadyRequested = alreadyRequested,
            )
        ) return
        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_PERMISSION_REQUEST)
        preferences.edit().putBoolean("requested", true).apply()
    }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        val app = applicationContext
        val runtime = RuntimeState
        runtime.scope.launch {
            val started = System.nanoTime()
            try {
                if (call.method == "webWallpaperPreview") {
                    if (webPreviewResult != null) {
                        result.success(null)
                        return@launch
                    }
                    val intent = webWallpaper.previewIntent(call)
                    webPreviewDraft = previewDraft(intent)
                    webPreviewResult = result
                    try {
                        startActivityForResult(intent, webPreviewRequest)
                    } catch (error: Exception) {
                        webPreviewResult = null
                        webPreviewDraft = emptyMap()
                        throw error
                    }
                    return@launch
                }
                val value: Any? = when(call.method) {
                    "requestNotificationPermission" -> {
                        requestNotificationPermissionOnce()
                        null
                    }
                    "usageNotice" -> {
                        val revision = requireNotNull(call.argument<Int>("revision"))
                        val accept = call.argument<Boolean>("accept") == true
                        val accepted = withContext(Dispatchers.IO) {
                            val prefs = app.getSharedPreferences("usage_notice", Context.MODE_PRIVATE)
                            if (accept) prefs.edit().putInt("revision", revision).commit()
                            else prefs.getInt("revision", 0) == revision
                        }
                        if (accepted) {
                            runtime.restore(app)
                            runtime.scope.launch(Dispatchers.IO) {
                                runCatching { runtime.folderLock.withLock { DownloadFolder(app).restore() } }
                                    .onFailure { AppLog.record(Event.FOLDER, it) }
                            }
                        }
                        accepted
                    }
                    "appVersion" -> "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
                    "library" -> withContext(Dispatchers.IO) {
                        mergeLibraryEntries(
                            VideoLibrary(app).orderedEntries(),
                            SceneLibrary(app).orderedEntries(),
                            WebLibrary(app).orderedEntries(),
                        )
                    }
                    "deleteItem" -> runtime.deleteItem(
                        app,
                        call.argument<String>("type").orEmpty(),
                        call.argument<String>("id").orEmpty(),
                        call.argument<String>("path").orEmpty(),
                    )
                    "webWallpaperGet", "webWallpaperPropsGet", "webWallpaperPropsSet",
                    "webWallpaperSet", "webWallpaperUpdate",
                    "webWallpaperOpenNotificationAccess" -> webWallpaper.handle(call)
                    "activeWallpaper" -> if (wallpaperPicker.isPending || webPreviewResult != null) null
                        else withContext(Dispatchers.IO) {
                            WallpaperTargets(app).active().map {
                                mapOf("type" to it.kind, "id" to it.id, "path" to it.video?.path)
                            }
                        }
                    "wallpaperRecoveryGet" -> if (wallpaperPicker.isPending || webPreviewResult != null) emptyList()
                        else withContext(Dispatchers.IO) {
                            val targets = WallpaperTargets(app)
                            targets.recoverable().map { item ->
                                mapOf(
                                    "type" to item.choice.kind,
                                    "id" to item.choice.id,
                                    "title" to targets.recoveryTitle(item.choice),
                                    "screens" to item.screens,
                                )
                            }
                        }
                    "wallpaperRecoveryIgnoreGet" -> app.getSharedPreferences("wallpaper_recovery", Context.MODE_PRIVATE)
                        .getString("ignored_signature", null)
                    "wallpaperRecoveryIgnoreSet" -> {
                        val signature = call.argument<String>("signature")?.takeIf(String::isNotEmpty)
                            ?: throw UserFailure("恢复状态无效")
                        app.getSharedPreferences("wallpaper_recovery", Context.MODE_PRIVATE)
                            .edit().putString("ignored_signature", signature).apply()
                        Unit
                    }
                    "wallpaperRecoveryIgnoreClear" -> {
                        app.getSharedPreferences("wallpaper_recovery", Context.MODE_PRIVATE)
                            .edit().remove("ignored_signature").apply()
                        Unit
                    }
                    "wallpaperRecoveryOpen" -> {
                        val screens = call.argument<Int>("screens")?.takeIf { it in 1..BOTH_SCREENS }
                            ?: throw UserFailure("壁纸目标无效")
                        val item = withContext(Dispatchers.IO) { WallpaperTargets(app).recovery(screens) }
                        if (item == null) true else {
                            if (wallpaperPicker.open(item.choice) { applied ->
                                result.success(applied)
                            }) return@launch
                            false
                        }
                    }
                    "wallpaperVideoGet" -> videoWallpaper.get(call)
                    "wallpaperVideoSet" -> videoWallpaper.set(call)
                    "wallpaperVideoUpdate" -> videoWallpaper.update(call)
                    "sceneWallpaperInfo" -> withContext(Dispatchers.IO) {
                        sceneWallpaper.info(call.argument<String>("id").orEmpty())
                    }
                    "sceneWallpaperExport" -> sceneWallpaper.export(call.argument<String>("id").orEmpty())
                    "sceneWallpaperOpenWe" -> sceneWallpaper.openWe(call.argument<String>("id"))
                    "saveVideoCover", "downloadCover" -> {
                        val id = call.argument<String>("id").orEmpty()
                        val path = call.argument<String>("path").orEmpty()
                        if (call.method == "downloadCover" && runtime.queue.attachCover(id, path)) null
                        else withContext(Dispatchers.IO) { VideoLibrary(app).saveCover(id, path) }
                    }
                    "downloadFolderGet" -> withContext(Dispatchers.IO) { DownloadFolder(app).name() }
                    "downloadFolderScan" -> {
                        if (folderPicker != null) throw UserFailure("请先完成文件夹选择")
                        runtime.scanFolder(app)
                    }
                    "downloadFolderChoose" -> return@launch chooseFolder(result)
                    "downloadFolderReset" -> {
                        if (runtime.busy || runtime.scanningDownloads || folderPicker != null) throw UserFailure("请先结束当前操作")
                        runtime.folderLock.withLock {
                            withContext(Dispatchers.IO) { DownloadFolder(app).reset() }
                        }
                    }
                    "deleteVideo" -> runtime.deleteItem(
                        app, "video", call.argument<String>("id").orEmpty(),
                        call.argument<String>("path").orEmpty(),
                    )
                    "appearanceGet" -> app.getSharedPreferences("appearance", Context.MODE_PRIVATE)
                        .getString("mode", "system")
                    "appearanceSet" -> {
                        val mode = call.argument<String>("mode")
                        if (mode !in setOf("system", "light", "dark")) throw UserFailure("外观模式无效")
                        app.getSharedPreferences("appearance", Context.MODE_PRIVATE)
                            .edit().putString("mode", mode).apply()
                        Unit
                    }
                    "filtersGet" -> {
                        val prefs = app.getSharedPreferences("browse_filters", Context.MODE_PRIVATE)
                        mapOf(
                            "selected" to prefs.getStringSet("selected", null)?.toList(),
                            "mobileOnly" to prefs.getBoolean("mobileOnly", false),
                            "sort" to prefs.getString("sort", null),
                            "browseSource" to prefs.getString("browse_source", null),
                        )
                    }
                    "browseSourceSet" -> {
                        val source = call.argument<String>("source")
                        if (source !in setOf("steam", "web")) throw UserFailure("浏览通道无效")
                        app.getSharedPreferences("browse_filters", Context.MODE_PRIVATE).edit()
                            .putString("browse_source", source).apply()
                        Unit
                    }
                    "filtersSet" -> {
                        app.getSharedPreferences("browse_filters", Context.MODE_PRIVATE).edit()
                            .putStringSet("selected", call.argument<List<String>>("selected")?.toSet())
                            .putBoolean("mobileOnly", call.argument<Boolean>("mobileOnly") == true)
                            .putString("sort", call.argument<String>("sort")).apply()
                        Unit
                    }
                    "localFavorites" -> {
                        val store = LocalFavorites.open(app)
                        val id = call.argument<String>("id")
                        if (id == null) store.ids() else store.setSaved(id, call.argument<Boolean>("saved") == true)
                    }
                    "localFavoriteCacheGet" -> LocalFavorites.open(app).cached()
                    "localFavoriteCachePut" -> LocalFavorites.open(app).merge(call.argument<Map<*, *>>("items").orEmpty())
                    "layoutGet" -> {
                        val prefs = app.getSharedPreferences("browse_layout", Context.MODE_PRIVATE)
                        mapOf(
                            "orientation" to (prefs.getString("orientation", "system") ?: "system"),
                            "portraitColumns" to prefs.getInt("portrait_columns", 3),
                            "landscapeColumns" to prefs.getInt("landscape_columns", 4),
                            "subscriptionsGrid" to prefs.getBoolean("subscriptions_grid", false),
                            "browseMode" to (prefs.getString("browse_mode", "infinite") ?: "infinite"),
                        )
                    }
                    "layoutSet" -> {
                        val orientation = call.argument<String>("orientation")
                        val columns = call.argument<Int>("portraitColumns")
                        val landscapeColumns = call.argument<Int>("landscapeColumns") ?: 4
                        val browseMode = call.argument<String>("browseMode") ?: "infinite"
                        if (orientation !in setOf("system", "portrait", "landscape")) {
                            throw UserFailure("屏幕方向设置无效")
                        }
                        if (columns !in setOf(2, 3, 4)) {
                            throw UserFailure("竖屏列数设置无效")
                        }
                        if (landscapeColumns !in setOf(2, 3, 4, 5, 6)) {
                            throw UserFailure("横屏列数设置无效")
                        }
                        if (browseMode !in setOf("infinite", "paged")) {
                            throw UserFailure("浏览方式设置无效")
                        }
                        app.getSharedPreferences("browse_layout", Context.MODE_PRIVATE)
                            .edit()
                            .putString("orientation", orientation)
                            .putInt("portrait_columns", columns!!)
                            .putInt("landscape_columns", landscapeColumns)
                            .putBoolean("subscriptions_grid", call.argument<Boolean>("subscriptionsGrid") == true)
                            .putString("browse_mode", browseMode)
                            .apply()
                        Unit
                    }
                    "workshopAuthor" -> {
                        val author = call.argument<String>("id")?.toLongOrNull()
                        val client = runtime.session?.takeIf { it.ready }
                        if (author == null || client == null) null else withContext(Dispatchers.IO) {
                            client.workshopAuthors(setOf(author))[author.toString()]
                        }
                    }
                    "cancelWorkshopQuery" -> {
                        queries[call.argument<Int>("requestId")]?.cancel()
                    }
                    "workshopSubscription", "setWorkshopSubscription" -> {
                        val id = call.argument<String>("id")?.toLongOrNull()?.takeIf { it > 0 }
                            ?: throw UserFailure("作品 ID 无效")
                        val revision = call.argument<Int>("sessionRevision")
                        if (revision != runtime.sessionRevision) throw UserFailure("Steam 登录已变更，请重新确认")
                        val desired = if (call.method == "setWorkshopSubscription") {
                            call.argument<Boolean>("subscribed") ?: throw UserFailure("请确认订阅操作")
                        } else null
                        withSteamAccount { it.subscription(id, desired) }
                    }
                    "workshopSubscriptionStatuses" -> {
                        val ids = call.argument<List<String>>("ids").orEmpty()
                            .mapNotNull { it.toLongOrNull() }.filter { it > 0 }.distinct().take(100)
                        if (ids.isEmpty()) emptyMap<String, Boolean>()
                        else withSteamAccount { it.subscriptionStatuses(ids) }
                    }
                    in workshopQueries -> {
                        val id = call.argument<Int>("requestId") ?: throw UserFailure("工坊请求无效")
                        queries[id] = coroutineContext.job
                        try {
                            when (call.method) {
                                "workshopSubscriptions" -> {
                                    val page = call.argument<Int>("page")!!
                                    val byUpdate = call.argument<Boolean>("byUpdate") == true
                                    withSteamAccount { it.subscriptions(page, byUpdate) }
                                }
                                "workshopDescription" -> queryWorkshopDescription(call)
                                "workshopAuthorFiles" -> queryAuthorFiles(call)
                                "workshopItemRating" -> {
                                    val itemId = call.argument<String>("id")?.toLongOrNull()?.takeIf { it > 0 }
                                        ?: throw UserFailure("作品 ID 无效")
                                    RuntimeState.queryWorkshopRating(app, itemId)
                                }
                                else -> queryWorkshop(call)
                            }
                        } finally {
                            queries.remove(id, coroutineContext.job)
                        }
                    }
                    "login", "reconnect" -> {
                        if (runtime.busy) throw UserFailure("请先完成或取消当前下载")
                        if (call.method == "reconnect") runtime.login(app, null, null, true)
                        else runtime.login(app,call.argument("username"),call.argument("password"))
                    }
                    "logout" -> runtime.logout(app)
                    "refreshProfile" -> runtime.refreshProfile(app)
                    "cancelLogin" -> runtime.cancelLogin()
                    "guard" -> {
                        val code = call.argument<String>("code").orEmpty()
                        if(code.isBlank() || runtime.session?.guard(code) != true) throw UserFailure("请检查验证码或重新登录")
                        Unit
                    }
                    "download" -> {
                        runtime.awaitRestoration()
                        runtime.requireDownloadOwnership()
                        if (runtime.scanningDownloads || folderPicker != null) throw UserFailure("请先完成文件夹操作")
                        val resumeAll = call.argument<Boolean>("resumeAll") == true
                        val resume = call.argument<Boolean>("resume") == true
                        val start = !runtime.busy
                        val count = if (resumeAll) {
                            runtime.queue.resumeAll()
                        } else {
                            val rows = call.argument<List<Map<String, Any?>>>("items").orEmpty()
                            val tasks = rows.map { row ->
                                val id = row["id"] as? String ?: ""
                                if (!VideoLibrary.validId(id)) throw UserFailure("工坊 ID 无效")
                                val title = (row["title"] as? String).orEmpty().take(250).ifBlank { "工坊 $id" }
                                val type = DownloadType.parse(row["type"] as? String)
                                if (type == DownloadType.WEB) {
                                    val rowTags = row["tags"] as? List<*>
                                    if (rowTags != null) {
                                        val features = webWallpaperCapabilities(rowTags.filterIsInstance<String>())
                                        WebWallpaperStore(app).setCapabilities(id, features.parallax, features.audio)
                                    }
                                }
                                DownloadTask(
                                    id,
                                    title,
                                    (row["estimate"] as? Number)?.toLong() ?: 0,
                                    (row["resolution"] as? String)?.take(32),
                                    type,
                                )
                            }
                            if (tasks.isEmpty()) throw UserFailure("请选择作品")
                            if (resume) {
                                if (tasks.size != 1) throw UserFailure("请选择单个任务继续")
                                runtime.queue.resume(tasks.first().id)
                            } else runtime.queue.enqueue(tasks)
                        }
                        if (start && count > 0) {
                            try {
                                requestNotificationPermissionOnce()
                                app.startForegroundService(Intent(app, DownloadService::class.java))
                            } catch (e: Exception) {
                                runtime.queue.stop()
                                runtime.emit()
                                throw UserFailure("无法启动下载，请回到轻幕点继续下载")
                            }
                        }
                        val saved = runtime.persistence.saved()
                        runtime.emit()
                        if (!saved) throw UserFailure("队列仅本次有效，请检查剩余空间")
                        count
                    }
                    "pauseDownload" -> {
                        runtime.awaitRestoration()
                        val all = call.argument<Boolean>("all") == true
                        val job = if (all) runtime.pauseAll()
                        else runtime.pause(call.argument<String>("id").orEmpty())
                        job?.join()
                        if (!runtime.persistence.saved()) throw UserFailure("队列未能保存，请检查剩余空间")
                        Unit
                    }
                    "cancel" -> {
                        runtime.cancel(app, call.argument<String>("id").orEmpty())?.join()
                        if (!runtime.persistence.saved()) throw UserFailure("队列未能保存，请检查剩余空间")
                        Unit
                    }
                    "movieFullscreen" -> movie.fullscreen(call.arguments == true)
                    "movieLevel" -> movie.level(call.argument<Boolean>("light") == true, call.argument("value"))
                    "openFeedbackEmail" -> {
                        val email = Uri.fromParts("mailto", "2532477028@qq.com", null)
                        try {
                            startActivity(Intent(Intent.ACTION_SENDTO, email))
                        } catch (_: ActivityNotFoundException) {
                            throw UserFailure("未找到邮件应用，请点右侧按钮复制邮箱地址")
                        }
                    }
                    "openExternalUrl" -> {
                        val raw = call.argument<String>("url")?.trim().orEmpty()
                        val uri = Uri.parse(raw)
                        val segments = uri.pathSegments.orEmpty()
                        val allowed = uri.scheme.equals("https", ignoreCase = true) &&
                            uri.userInfo.isNullOrEmpty() &&
                            uri.port == -1 &&
                            uri.host.equals("github.com", ignoreCase = true) &&
                            segments.size >= 2 &&
                            segments[0] == "feiniaonn" &&
                            segments[1] == "WallForge" &&
                            segments.none { it == ".." || it == "." }
                        if (!allowed) throw UserFailure("不支持打开该链接")
                        val view = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        try {
                            startActivity(view)
                        } catch (_: ActivityNotFoundException) {
                            throw UserFailure("手机上没有可用的浏览器")
                        }
                        Unit
                    }
                    "openWorkshopPage" -> {
                        val id = call.argument<String>("id").orEmpty()
                        if (!VideoLibrary.validId(id)) throw UserFailure("作品 ID 无效")
                        val uri = Uri.parse("https://steamcommunity.com/sharedfiles/filedetails/?id=$id")
                        val view = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        try {
                            startActivity(view)
                        } catch (_: ActivityNotFoundException) {
                            throw UserFailure("手机上没有可用的浏览器")
                        }
                        Unit
                    }
                    "playExternal" -> {
                        val path = call.argument<String>("path") ?: throw UserFailure("视频路径无效")
                        val (uri, mime) = withContext(Dispatchers.IO) { VideoLibrary(app).share(app, path) }
                        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri,mime)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        try {
                            startActivity(Intent.createChooser(view,"选择视频播放器").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        } catch (_: ActivityNotFoundException) {
                            throw UserFailure("手机上没有可用的视频播放器")
                        }
                        Unit
                    }
                    else -> return@launch result.notImplemented()
                }
                AppLog.operation(call, started, value)
                result.success(if(value == Unit) null else value)
            } catch(e: Exception) {
                if (!isActive && call.method in workshopQueries) {
                    return@launch result.success(null)
                }
                AppLog.operation(call, started, error = e)
                result.error(
                    if (e is SteamLinkLost && call.method in workshopQueries && call.method != "workshopSubscriptions")
                        "WORKSHOP_NETWORK" else "FAILED",
                    (e as? UserFailure)?.message ?: "操作失败，请检查网络后重试",
                    null,
                )
            }
        }
    }

    private suspend fun <T> withSteamAccount(request: suspend (SteamSession) -> T): T {
        val session = RuntimeState.verifiedSession()
        val result = withContext(Dispatchers.IO) {
            withTimeout(30000) {
                steamRequest(session::ready) { request(session) }
            }
        }
        if (RuntimeState.verifiedSession() !== session) throw UserFailure("Steam 登录已变更，请刷新")
        return result
    }

    private suspend fun queryWorkshop(call: MethodCall): Map<String, Any> {
        val request = workshopQuery(
            call.argument<String>("query").orEmpty(), call.argument<Int>("page")!!,
            call.argument<String>("sort").orEmpty(), call.argument("days"),
            call.argument<List<String>>("required").orEmpty(), call.argument<List<String>>("excluded").orEmpty(),
            call.argument<Boolean>("mobileOnly") == true,
            (call.argument<Int>("perPage") ?: 50).coerceIn(1, 100),
        )
        val app = applicationContext
        val existing = RuntimeState.session?.takeIf { it.ready }
        if (existing != null) {
            return withContext(Dispatchers.IO) {
                steamRequest(existing::ready) {
                    withTimeout(45000) { existing.queryWorkshop(request, anonymous = false) }
                }
            }
        }
        return RuntimeState.queryAnonymousWorkshop(app, request)
    }

    private suspend fun queryWorkshopDescription(call: MethodCall): String? {
        val itemId = call.argument<String>("id")?.toLongOrNull()?.takeIf { it > 0 }
            ?: throw UserFailure("作品 ID 无效")
        val app = applicationContext
        val existing = RuntimeState.session?.takeIf { it.ready }
        if (existing != null) {
            return withContext(Dispatchers.IO) {
                steamRequest(existing::ready) {
                    withTimeout(10000) { existing.workshopDescription(itemId) }
                }
            }
        }
        return RuntimeState.queryAnonymousWorkshopDescription(app, itemId)
    }

    private suspend fun queryAuthorFiles(call: MethodCall): Map<String, Any> {
        val (steamId, page, perPage) = authorFilesArguments((call.arguments as? Map<*, *>).orEmpty())
        val session = RuntimeState.session?.takeIf { it.ready } ?: throw SteamLinkLost("请先登录 Steam")
        val result = withContext(Dispatchers.IO) {
            steamRequest(session::ready) {
                withTimeout(30000) { session.authorWorkshop(steamId, page, perPage) }
            }
        }
        if (RuntimeState.session !== session || !session.ready) throw SteamLinkLost("Steam 连接已变更，请重试")
        return result
    }
}
