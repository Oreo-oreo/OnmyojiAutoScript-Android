package com.oas.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import com.chaquo.python.PyObject
import com.oas.android.engine.PythonHost
import com.oas.android.engine.TaskEngine
import com.oas.android.engine.putTaskSummary
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

object RemoteSyncState {
    @Volatile var enabled: Boolean = false
    @Volatile var online: Boolean = false
    @Volatile var statusText: String = "未开启远程同步"
    @Volatile var lastSyncAtMs: Long = 0L

    private val listeners = CopyOnWriteArraySet<Runnable>()

    fun addListener(listener: Runnable) {
        listeners.add(listener)
    }

    fun removeListener(listener: Runnable) {
        listeners.remove(listener)
    }

    internal fun update(enabled: Boolean, online: Boolean, statusText: String, touchSyncTime: Boolean = false) {
        this.enabled = enabled
        this.online = online
        this.statusText = statusText
        if (touchSyncTime) this.lastSyncAtMs = System.currentTimeMillis()
        for (listener in listeners) {
            try {
                listener.run()
            } catch (_: Throwable) {
            }
        }
    }
}

class RemoteSyncService : Service() {
    private val running = AtomicBoolean(false)
    @Volatile private var workerThread: Thread? = null
    @Volatile private var forceFullNextPoll = true
    @Volatile private var uploadedSchemaSha = ""
    @Volatile private var lastConfigDigest = ""
    private lateinit var session: DeviceSession

    override fun onCreate() {
        super.onCreate()
        session = (application as OasApp).session
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "OASA 远程控制台", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        ensureForegroundNotification("正在同步远程配置控制台")

        if (action == ACTION_STOP) {
            running.set(false)
            workerThread?.interrupt()
            RemoteSyncState.update(false, false, "远程同步已停止")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val prefs = getSharedPreferences("MainActivity", 0)
        val enabled = prefs.getBoolean(PREF_ENABLED, false)
        val url = normalizeBaseUrl(prefs.getString(PREF_URL, "") ?: "")
        val token = (prefs.getString(PREF_TOKEN, "") ?: "").trim()
        if (!enabled || url.isEmpty() || token.isEmpty()) {
            running.set(false)
            workerThread?.interrupt()
            RemoteSyncState.update(enabled, false, if (!enabled) "未开启远程同步" else "请填写服务器地址和访问密钥")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (action == ACTION_SYNC_NOW) {
            forceFullNextPoll = true
            lastConfigDigest = ""
            uploadedSchemaSha = ""
            Thread({ runSingleQuickSync() }, "oas-remote-sync-once").start()
        }

        if (running.compareAndSet(false, true)) {
            val thread = Thread({ loop() }, "oas-remote-sync")
            workerThread = thread
            thread.start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        workerThread?.interrupt()
        super.onDestroy()
    }

    private fun ensureForegroundNotification(content: String) {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, RemoteSyncService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(this, 2, stopIntent, PendingIntent.FLAG_IMMUTABLE)
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_oasa)
            .setContentTitle("OASA 远程控制台在线")
            .setContentText(content)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "断开", stopPending).build())
            .build()
        startForeground(NOTIFICATION_ID, notif)
    }

    private fun loop() {
        var backoffMs = 2000L
        while (running.get() && !Thread.currentThread().isInterrupted) {
            val prefs = getSharedPreferences("MainActivity", 0)
            val enabled = prefs.getBoolean(PREF_ENABLED, false)
            val baseUrl = normalizeBaseUrl(prefs.getString(PREF_URL, "") ?: "")
            val token = (prefs.getString(PREF_TOKEN, "") ?: "").trim()
            if (!enabled || baseUrl.isEmpty() || token.isEmpty()) {
                RemoteSyncState.update(enabled, false, "远程同步已关闭")
                break
            }
            try {
                pollOnce(baseUrl, token, timeoutSec = 20)
                backoffMs = 2000L
            } catch (e: InterruptedException) {
                break
            } catch (e: Throwable) {
                val msg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                RemoteSyncState.update(true, false, "连接失败：$msg")
                try {
                    Thread.sleep(backoffMs)
                } catch (_: InterruptedException) {
                    break
                }
                backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
            }
        }
        running.set(false)
    }

    private fun runSingleQuickSync() {
        val prefs = getSharedPreferences("MainActivity", 0)
        val baseUrl = normalizeBaseUrl(prefs.getString(PREF_URL, "") ?: "")
        val token = (prefs.getString(PREF_TOKEN, "") ?: "").trim()
        if (baseUrl.isEmpty() || token.isEmpty()) return
        try {
            pollOnce(baseUrl, token, timeoutSec = 1)
        } catch (_: Throwable) {
        }
    }

    private fun engine(): PyObject {
        val prefs = getSharedPreferences("MainActivity", 0)
        val pkg = prefs.getString("package", "com.netease.onmyoji") ?: "com.netease.onmyoji"
        return TaskEngine.initialize(applicationContext, PythonHost(session, pkg))
    }

    private fun pollOnce(baseUrl: String, token: String, timeoutSec: Int) {
        val runtimeInfo = RuntimeUpdater.localRuntimeInfo(applicationContext)
        val prefs = getSharedPreferences("MainActivity", 0)
        val preset = prefs.getString("activePreset", "android") ?: "android"
        val snapshot = JSONObject(engine().callAttr("remote_state_snapshot", preset).toString())

        ensureSchemaUploaded(baseUrl, token, runtimeInfo, snapshot.optString("activePreset", preset))

        val payload = buildPollPayload(runtimeInfo, snapshot, forceFullNextPoll, timeoutSec)
        val resp = httpJson("POST", "$baseUrl/api/device/poll", token, payload, readTimeoutMs = (timeoutSec + 12) * 1000)
        forceFullNextPoll = false

        val needSchema = !resp.optBoolean("hasSchema", true)
        if (needSchema) {
            uploadedSchemaSha = ""
            ensureSchemaUploaded(baseUrl, token, runtimeInfo, snapshot.optString("activePreset", preset))
        }

        RemoteSyncState.update(true, true, "已连接 · ${Build.MODEL}", touchSyncTime = true)

        val cmds = resp.optJSONArray("commands")
        if (cmds != null && cmds.length() > 0) {
            for (i in 0 until cmds.length()) {
                val cmd = cmds.optJSONObject(i) ?: continue
                handleCommand(baseUrl, token, cmd)
            }
        }
    }

    private fun ensureSchemaUploaded(baseUrl: String, token: String, runtimeInfo: LocalRuntimeInfo, preset: String) {
        val sha = runtimeInfo.sha256.trim()
        if (sha.isEmpty() || sha == uploadedSchemaSha) return
        val status = httpJson(
            "GET",
            "$baseUrl/api/device/schema_status?runtimeSha256=$sha",
            token,
            null,
            readTimeoutMs = 10_000
        )
        if (!status.optBoolean("hasSchema", false)) {
            val bundle = JSONObject(engine().callAttr("remote_schema_bundle", preset).toString())
            val req = JSONObject()
                .put("runtimeSha256", sha)
                .put("runtimeVersion", runtimeInfo.version)
                .put("labels", bundle.optJSONObject("labels") ?: JSONObject())
                .put("schemas", bundle.optJSONObject("schemas") ?: JSONObject())
            httpJson("POST", "$baseUrl/api/device/register_schemas", token, req, readTimeoutMs = 20_000)
        }
        uploadedSchemaSha = sha
    }

    private fun buildPollPayload(
        runtimeInfo: LocalRuntimeInfo,
        snapshot: JSONObject,
        forceFull: Boolean,
        timeoutSec: Int
    ): JSONObject {
        val prefs = getSharedPreferences("MainActivity", 0)
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "android-oas"
        val bridgeAlive = session.bridge != null
        var envReady = false
        var screenLabel = "未连接"
        if (bridgeAlive) {
            try {
                val st = JSONObject(session.requireBridge().status())
                envReady = st.optInt("displayId", -1) >= 0
                screenLabel = if (envReady) "${st.optInt("width")} × ${st.optInt("height")}" else "未创建"
            } catch (_: Throwable) {
            }
        }

        val pyLogs = snapshot.optJSONArray("pythonLogs") ?: JSONArray()
        val sessionLogs = session.recentLogsSnapshot()
        val mergedLogs = mergeLogs(pyLogs, sessionLogs)

        val presetValues = snapshot.optJSONObject("presetValues") ?: JSONObject()
        val digest = sha256Hex(presetValues.toString())
        val includePresetValues = forceFull || digest != lastConfigDigest
        if (includePresetValues) {
            lastConfigDigest = digest
        }

        val obj = JSONObject()
            .put("deviceId", deviceId)
            .put("deviceName", "${Build.BRAND} ${Build.MODEL}".trim())
            .put("appVersion", "OASA ${BuildConfig.VERSION_NAME}")
            .put("runtimeVersion", runtimeInfo.version)
            .put("runtimeSha256", runtimeInfo.sha256)
            .put("connected", bridgeAlive)
            .put("environmentReady", envReady)
            .put("screenLabel", screenLabel)
            .put("primaryMode", prefs.getBoolean("primaryMode", false))
            .put("gamePackage", prefs.getString("package", "com.netease.onmyoji") ?: "com.netease.onmyoji")
            .put("active", session.taskActive.get() || snapshot.optBoolean("active", false))
            .put("stopping", false)
            .put("runningTask", snapshot.optString("runningTask", ""))
            .put("message", session.message ?: "")
            .put("activePreset", snapshot.optString("activePreset", "android"))
            .put("presets", snapshot.optJSONArray("presets") ?: JSONArray())
            .put("dashboard", snapshot.optJSONArray("dashboard") ?: JSONArray())
            .put("logs", mergedLogs)
            .put("errorLogs", snapshot.optJSONArray("errorLogs") ?: JSONArray())
            .put("timeout", timeoutSec)
            .put("appVersionCode", BuildConfig.VERSION_CODE)
            .put("capabilities", JSONArray().put("check_update").put("apply_runtime_update"))
        if (includePresetValues) {
            obj.put("presetValues", presetValues)
        }
        return obj
    }

    private fun mergeLogs(pyLogs: JSONArray, sessionLogs: List<String>): JSONArray {
        val result = ArrayList<String>(160)
        val seen = HashSet<String>(180)
        for (i in 0 until pyLogs.length()) {
            val line = pyLogs.optString(i, "")
            if (line.isNotEmpty() && seen.add(line)) result.add(line)
        }
        for (line in sessionLogs) {
            if (line.isNotEmpty() && seen.add(line)) result.add(line)
        }
        val tail = if (result.size > 150) result.subList(result.size - 150, result.size) else result
        val arr = JSONArray()
        for (line in tail) arr.put(line)
        return arr
    }

    private fun handleCommand(baseUrl: String, token: String, cmd: JSONObject) {
        val cmdId = cmd.optString("id", "")
        val type = cmd.optString("type", "")
        val payload = cmd.optJSONObject("payload") ?: JSONObject()
        val ack = JSONObject().put("commandId", cmdId)
        try {
            var statePatch: JSONObject? = null
            var resultObj: Any = JSONObject().put("ok", true)

            when (type) {
                "sync_snapshot" -> {
                    forceFullNextPoll = true
                    lastConfigDigest = ""
                    statePatch = buildSnapshotPatch()
                }
                "save_task_config" -> {
                    val taskId = payload.getString("taskId")
                    val preset = payload.optString("preset", activePreset())
                    val value = payload.getJSONObject("value")
                    val runAfter = payload.optBoolean("runAfter", false)
                    engine().callAttr("save_task_config", taskId, value.toString(), preset)
                    syncAndroidPrefs(preset)
                    if (runAfter && !session.taskActive.get()) {
                        startScriptRemotely(preset, taskId)
                    }
                    statePatch = buildSnapshotPatch(preset)
                }
                "set_task_enabled" -> {
                    val taskId = payload.getString("taskId")
                    val preset = payload.optString("preset", activePreset())
                    val enabled = payload.getBoolean("enabled")
                    engine().callAttr("set_task_enabled", taskId, enabled, preset)
                    syncAndroidPrefs(preset)
                    statePatch = buildSnapshotPatch(preset)
                }
                "quick_run_task" -> {
                    val taskId = payload.getString("taskId")
                    val preset = payload.optString("preset", activePreset())
                    engine().callAttr("quick_run_task", taskId, preset)
                    syncAndroidPrefs(preset)
                    statePatch = buildSnapshotPatch(preset)
                }
                "quick_wait_task" -> {
                    val taskId = payload.getString("taskId")
                    val preset = payload.optString("preset", activePreset())
                    engine().callAttr("quick_wait_task", taskId, preset)
                    syncAndroidPrefs(preset)
                    statePatch = buildSnapshotPatch(preset)
                }
                "bulk_quick_schedule" -> {
                    val preset = payload.optString("preset", activePreset())
                    val runNow = payload.getBoolean("runNow")
                    engine().callAttr("bulk_quick_schedule", runNow, preset)
                    syncAndroidPrefs(preset)
                    statePatch = buildSnapshotPatch(preset)
                }
                "select_preset" -> {
                    val preset = payload.getString("preset")
                    val bundle = JSONObject(engine().callAttr("set_active_config", preset).toString())
                    applyBundleToPrefs(bundle)
                    statePatch = buildSnapshotPatch(preset)
                }
                "create_preset" -> {
                    val name = payload.getString("name")
                    val source = optNullableString(payload, "source")
                    val importJson = optNullableString(payload, "importJson")
                    val bundle = JSONObject(engine().callAttr("create_preset", name, source, importJson).toString())
                    applyBundleToPrefs(bundle)
                    statePatch = buildSnapshotPatch(name)
                }
                "apply_preset_json" -> {
                    val preset = payload.getString("preset")
                    val importJson = payload.getString("importJson")
                    val snap = JSONObject(engine().callAttr("remote_apply_preset_json", preset, importJson).toString())
                    syncAndroidPrefs(preset, snap)
                    statePatch = snap
                }
                "get_error_log" -> {
                    val errorId = payload.getString("errorId")
                    val raw = JSONObject(engine().callAttr("get_error_log", errorId).toString())
                    val meta = raw.optJSONObject("meta") ?: JSONObject()
                    val detail = JSONObject()
                        .put("id", meta.optString("id", errorId))
                        .put("timeText", meta.optString("timeText", ""))
                        .put("task", meta.optString("task", ""))
                        .put("taskLabel", meta.optString("taskLabel", ""))
                        .put("logText", raw.optString("logText", ""))
                    resultObj = detail
                    statePatch = JSONObject().put("errorDetail", detail)
                }
                "start_script" -> {
                    val preset = optNullableString(payload, "preset") ?: activePreset()
                    val task = optNullableString(payload, "task")
                    startScriptRemotely(preset, task)
                    statePatch = buildSnapshotPatch(preset)
                }
                "stop_script" -> {
                    session.update("远程请求停止任务…")
                    stopService(Intent(this, MonitorService::class.java))
                    TaskEngine.requestStop()
                    statePatch = buildSnapshotPatch()
                }
                "check_update" -> {
                    resultObj = remoteCheckUpdate()
                }
                "apply_runtime_update" -> {
                    resultObj = remoteApplyRuntimeUpdate(payload.optBoolean("force", false))
                }
                else -> throw IllegalArgumentException("未知远程指令：$type")
            }

            ack.put("ok", true).put("result", resultObj)
            if (statePatch != null) {
                ack.put("statePatch", statePatch)
            }
        } catch (e: Throwable) {
            ack.put("ok", false).put("error", e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName)
        }
        try {
            httpJson("POST", "$baseUrl/api/device/ack", token, ack, readTimeoutMs = 10_000)
        } catch (_: Throwable) {
        }
    }

    private fun updateInfoJson(info: RemoteUpdateInfo): JSONObject {
        val local = RuntimeUpdater.localRuntimeInfo(applicationContext)
        return JSONObject()
            .put("localRuntimeVersion", local.version)
            .put("localRuntimeSha256", local.sha256)
            .put("localAppVersion", BuildConfig.VERSION_NAME)
            .put("localAppVersionCode", BuildConfig.VERSION_CODE)
            .put("runtimeVersion", info.runtimeVersion)
            .put("runtimeSha256", info.runtimeSha256)
            .put("appVersion", info.appVersion)
            .put("appVersionCode", info.appVersionCode)
            .put("hasRuntimeUpdate", info.hasRuntimeUpdate)
            .put("hasAppUpdate", info.hasAppUpdate)
            .put("usedFallback", info.usedFallback)
    }

    private fun remoteCheckUpdate(): JSONObject {
        val prefs = getSharedPreferences("MainActivity", 0)
        val url = prefs.getString("updateManifestUrl", RuntimeUpdater.DEFAULT_MANIFEST_URL) ?: RuntimeUpdater.DEFAULT_MANIFEST_URL
        val mirror = prefs.getString("updateMirrorPrefix", "") ?: ""
        return updateInfoJson(RuntimeUpdater.checkUpdate(applicationContext, url, mirror))
    }

    /** Download + verify + unpack the runtime archive (config/ and log/ are preserved by RuntimeUpdater).
     *  Takes effect after the app restarts, exactly like the in-app update button. */
    private fun remoteApplyRuntimeUpdate(force: Boolean): JSONObject {
        if (session.taskActive.get() && !force) {
            throw IllegalStateException("脚本正在运行，请先停止脚本再更新")
        }
        val prefs = getSharedPreferences("MainActivity", 0)
        val url = prefs.getString("updateManifestUrl", RuntimeUpdater.DEFAULT_MANIFEST_URL) ?: RuntimeUpdater.DEFAULT_MANIFEST_URL
        val mirror = prefs.getString("updateMirrorPrefix", "") ?: ""
        val info = RuntimeUpdater.checkUpdate(applicationContext, url, mirror)
        if (!info.hasRuntimeUpdate) {
            return updateInfoJson(info).put("applied", false).put("message", "脚本已是最新版本")
        }
        session.update("远程更新脚本包：${info.runtimeVersion}…")
        RuntimeUpdater.applyRuntimeUpdate(applicationContext, info, mirror) { _, text -> session.update(text) }
        session.update("脚本已更新到 ${info.runtimeVersion}，重启应用后生效")
        return updateInfoJson(info.copy(hasRuntimeUpdate = false))
            .put("applied", true)
            .put("needRestart", true)
            .put("message", "脚本已更新到 ${info.runtimeVersion}，重启应用后生效")
    }

    private fun startScriptRemotely(preset: String, task: String?) {
        if (session.taskActive.get()) {
            throw IllegalStateException("脚本已在运行中")
        }
        val bridge = session.requireBridge()
        val prefs = getSharedPreferences("MainActivity", 0)
        val primaryMode = prefs.getBoolean("primaryMode", false)
        val dpi = prefs.getInt("dpi", 240)
        val pkg = prefs.getString("package", "com.netease.onmyoji") ?: "com.netease.onmyoji"
        val status = JSONObject(bridge.status())
        if (status.optInt("displayId", -1) < 0) {
            if (primaryMode) bridge.usePrimaryDisplay() else bridge.createDisplay(dpi)
            session.primaryMode = primaryMode
        }
        session.update("远程启动配置：$preset")
        startForegroundService(
            Intent(this, MonitorService::class.java)
                .setAction(if (task == null) "engine-schedule" else "engine")
                .putExtra("package", pkg)
                .putExtra("engineTask", task)
                .putExtra("preset", preset)
        )
    }

    private fun optNullableString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = obj.optString(key, "").trim()
        return if (v.isEmpty() || v == "null") null else v
    }

    private fun activePreset(): String =
        getSharedPreferences("MainActivity", 0).getString("activePreset", "android") ?: "android"

    private fun buildSnapshotPatch(preset: String = activePreset()): JSONObject {
        val snap = JSONObject(engine().callAttr("remote_state_snapshot", preset).toString())
        val presetValues = snap.optJSONObject("presetValues") ?: JSONObject()
        lastConfigDigest = sha256Hex(presetValues.toString())
        snap.put("active", session.taskActive.get() || snap.optBoolean("active", false))
        snap.put("message", session.message ?: "")
        snap.put("logs", mergeLogs(snap.optJSONArray("pythonLogs") ?: JSONArray(), session.recentLogsSnapshot()))
        return snap
    }

    private fun syncAndroidPrefs(preset: String, snapshotOpt: JSONObject? = null) {
        val snap = snapshotOpt ?: JSONObject(engine().callAttr("remote_state_snapshot", preset).toString())
        val nextActive = snap.optString("activePreset", preset)
        val dashRaw = (snap.optJSONArray("dashboard") ?: JSONArray()).toString()
        val presetsRaw = (snap.optJSONArray("presets") ?: JSONArray()).toString()
        getSharedPreferences("MainActivity", 0).edit()
            .putString("activePreset", nextActive)
            .putString("presetSummary", presetsRaw)
            .putTaskSummary(nextActive, dashRaw)
            .apply()
        session.notifyStateChanged()
    }

    private fun applyBundleToPrefs(bundle: JSONObject) {
        val nextActive = bundle.getString("active")
        val dashRaw = bundle.getJSONArray("dashboard").toString()
        val presetsRaw = bundle.getJSONArray("presets").toString()
        getSharedPreferences("MainActivity", 0).edit()
            .putString("activePreset", nextActive)
            .putString("presetSummary", presetsRaw)
            .putTaskSummary(nextActive, dashRaw)
            .apply()
        session.notifyStateChanged()
    }

    private fun httpJson(
        method: String,
        urlString: String,
        token: String,
        body: JSONObject?,
        readTimeoutMs: Int
    ): JSONObject {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8_000
            readTimeout = readTimeoutMs
            useCaches = false
            setRequestProperty("X-Auth-Token", token)
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        return try {
            if (body != null) {
                val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { readAllUtf8(it) }.orEmpty()
            if (code !in 200..299) {
                val err = runCatching { JSONObject(text).optString("detail") }.getOrNull().orEmpty()
                throw IllegalStateException(err.ifBlank { "HTTP $code" })
            }
            if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun readAllUtf8(stream: java.io.InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format(java.util.Locale.ROOT, "%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    companion object {
        const val DEFAULT_SERVER_URL = "http://115.159.116.65:12800"
        const val PREF_ENABLED = "remoteSyncEnabled"
        const val PREF_URL = "remoteServerUrl"
        const val PREF_TOKEN = "remoteAuthToken"

        private const val CHANNEL_ID = "oas_remote"
        private const val NOTIFICATION_ID = 2
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_SYNC_NOW = "sync_now"

        fun normalizeBaseUrl(raw: String): String = raw.trim().trimEnd('/')

        fun syncServiceState(context: Context, syncNow: Boolean = false) {
            val prefs = context.getSharedPreferences("MainActivity", 0)
            val enabled = prefs.getBoolean(PREF_ENABLED, false)
            val url = normalizeBaseUrl(prefs.getString(PREF_URL, "") ?: "")
            val token = (prefs.getString(PREF_TOKEN, "") ?: "").trim()
            if (enabled && url.isNotEmpty() && token.isNotEmpty()) {
                val intent = Intent(context, RemoteSyncService::class.java)
                    .setAction(if (syncNow) ACTION_SYNC_NOW else ACTION_START)
                context.startForegroundService(intent)
            } else {
                context.stopService(Intent(context, RemoteSyncService::class.java))
                RemoteSyncState.update(enabled, false, if (!enabled) "未开启远程同步" else "请填写服务器地址和访问密钥")
            }
        }
    }
}
