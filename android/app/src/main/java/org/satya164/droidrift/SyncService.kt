package org.satya164.droidrift

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.text.Html
import android.view.WindowManager
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

private val KEY_PATTERN = Regex("[A-Z2-7]{20}")

fun normalizeKey(value: String) = value.uppercase(Locale.ROOT).filter { it != '-' && !it.isWhitespace() }

fun groupKey(value: String) = normalizeKey(value).chunked(4).joinToString("-")

fun validKey(value: String) = normalizeKey(value).matches(KEY_PATTERN)

// We keep the address unresolved, so checking it on the main thread doesn't do a DNS lookup.
fun parseAddress(address: String): InetSocketAddress? {
    val host = address.substringBeforeLast(':', "").removeSurrounding("[", "]")
    val port = address.substringAfterLast(':').toIntOrNull()

    if (host.isBlank() || port == null || port !in 1..65535) {
        return null
    }

    return InetSocketAddress.createUnresolved(host, port)
}

fun validPairing(address: String, key: String) = parseAddress(address.trim()) != null && validKey(key)

private val ClipData.sensitive: Boolean
    get() = description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true

const val PREFERENCES = "sync"
const val ADDRESS = "address"
const val KEY = "key"
const val ENABLED = "enabled"
const val NOTIFICATIONS_DENIED = "notificationsDenied"

private const val EXTRA_MANUAL = "manual"
private const val NOTIFICATION_ID = 1
private const val CHANNEL_ID = "sync"
private const val PROBLEMS_CHANNEL_ID = "problems"
private const val IMAGE_RETENTION = 60 * 60 * 1000L
private const val KEY_SIZE = 16
private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
private const val UNTRUSTED_FRAME_LIMIT = 1024
private const val CLIP_LIMIT = 20 * 1024 * 1024
private const val NONCE_SIZE = 12
private const val TAG_SIZE = 16
private const val TIMESTAMP_SIZE = 8
private const val TYPE_SIZE = 1
private const val LENGTH_SIZE = 4
private const val MIN_FRAME_SIZE = NONCE_SIZE + TAG_SIZE + TIMESTAMP_SIZE + TYPE_SIZE
private const val FRAME_LIMIT = CLIP_LIMIT + 2 * TIMESTAMP_SIZE + TYPE_SIZE + 3 * LENGTH_SIZE + NONCE_SIZE + TAG_SIZE
private const val NAME_MESSAGE = 0
private const val CLIP_MESSAGE = 1
private const val CLOCK_WINDOW = 30_000
private const val MAX_IMAGE_SIDE = 4096
private const val MAC_TO_PHONE: Byte = 0
private const val PHONE_TO_MAC: Byte = 1
private const val CLIP_LABEL = "DroidRift"
private const val HANDSHAKE_TIMEOUT = 10_000
private const val CONNECT_TIMEOUT = 5000
private const val RECONNECT_DELAY = 3000L
private const val LOG_ACCESS_CHECK_DELAY = 2000L
private const val AWAKE_PING_INTERVAL = 60_000L
private const val LOCKED_PING_INTERVAL = 15 * 60_000L
private const val SYSTEM_UID = "1000"
private const val LOG_PROBE_LINES = "200"
private const val PING_TIMEOUT = 10_000L

sealed interface Connection {
    data object Connecting : Connection
    data class Connected(val name: String) : Connection
    data class Failed(@StringRes val message: Int, @StringRes val hint: Int, val alert: Boolean) : Connection

    fun text(context: Context): String = when (this) {
        Connecting -> context.getString(R.string.connecting)
        is Connected -> if (name.isEmpty()) {
            context.getString(R.string.connected)
        } else {
            context.getString(R.string.connected_to, name)
        }
        is Failed -> context.getString(message)
    }
}

private class Session(val socket: Socket, val key: SecretKeySpec)

private class SyncException(val failure: Connection.Failed) : IOException()

private val INVALID_DATA = Connection.Failed(R.string.invalid_data, R.string.invalid_data_hint, alert = true)

class SyncService : Service() {
    companion object {
        var connection by mutableStateOf<Connection>(Connection.Connecting)
            private set

        var instance by mutableStateOf<SyncService?>(null)
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor()

    private lateinit var notification: Notification.Builder

    private var status = ""
    private var logAccessState by mutableStateOf(true)

    var logAccessNeeded: Boolean
        get() = logAccessState
        private set(value) {
            logAccessState = value

            updateStatus()
        }

    private var lastChange = 0L
    private var cachedClip: ClipData? = null

    // When a clipboard read is denied, we normally see a denial in logcat.
    // If no line arrives within LOG_ACCESS_CHECK_DELAY, we assume we lost log
    // access because one-time approval expired, so we ask to open the app.
    private val reportLogAccessLost = Runnable {
        logAccessNeeded = true
    }

    private lateinit var clipboard: ClipboardManager
    private var logcat: Process? = null

    @Volatile private var active = true

    @Volatile private var session: Session? = null

    // We close sockets on purpose to reconnect or after an unanswered ping,
    // so we show the state we chose for them instead of the read error.
    @Volatile private var closing: Pair<Socket, Connection>? = null

    @Volatile private var lastReceived = SystemClock.elapsedRealtime()

    private val connectedSession: Session?
        get() = session.takeIf { Companion.connection is Connection.Connected }

    private val deviceName: String
        get() = Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL

    // We may never receive the Mac's close, so we ping and expect an answer,
    // more often while we have the screen on.
    private val ping = object : Runnable {
        override fun run() {
            val current = connectedSession

            if (current != null) {
                val payload = namePayload()

                writer.execute {
                    val sentAt = SystemClock.elapsedRealtime()

                    if (send(current, NAME_MESSAGE, payload)) {
                        handler.postDelayed({
                            if (session === current && lastReceived < sentAt) {
                                closing = current.socket to Connection.Failed(
                                    R.string.timed_out, R.string.pairing_hint_unreachable, alert = false
                                )

                                current.socket.close()
                            }
                        }, PING_TIMEOUT)
                    }
                }
            }

            val interval = if (getSystemService(PowerManager::class.java).isInteractive) {
                AWAKE_PING_INTERVAL
            } else {
                LOCKED_PING_INTERVAL
            }

            handler.postDelayed(this, interval)
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            handler.removeCallbacks(ping)
            ping.run()
        }
    }

    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        readClipboard()
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()

        instance = this

        val notifications = getSystemService(NotificationManager::class.java)

        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        )

        notifications.createNotificationChannel(
            NotificationChannel(
                PROBLEMS_CHANNEL_ID, getString(R.string.problems_notification_channel), NotificationManager.IMPORTANCE_DEFAULT
            )
        )

        notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
                )
            )
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(0xFF1FAF62.toInt())

        updateStatus(Connection.Connecting)
        startForeground(NOTIFICATION_ID, notification.build())

        registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_ON), RECEIVER_NOT_EXPORTED)
        handler.post(ping)

        clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.addPrimaryClipChangedListener(listener)

        Thread {
            while (active) {
                val socket = Socket()
                var closedState: Connection? = null

                try {
                    socket.use {
                        val preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
                        val address = preferences.getString(ADDRESS, "") ?: ""
                        val pairingKey = preferences.getString(KEY, "") ?: ""

                        // We derive a 128-bit AES key from the shorter
                        // pairing key, which is easier to type.
                        val key = SecretKeySpec(
                            MessageDigest.getInstance("SHA-256").digest(pairingKey.toByteArray()).copyOf(KEY_SIZE), "AES"
                        )

                        val endpoint = parseAddress(address)
                            ?: throw SyncException(Connection.Failed(R.string.invalid_address, R.string.pairing_hint, alert = true))

                        val current = Session(socket, key)

                        session = current

                        // We check again because onDestroy may have closed the previous session.
                        if (!active) {
                            return@Thread
                        }

                        socket.connect(InetSocketAddress(endpoint.hostString, endpoint.port), CONNECT_TIMEOUT)

                        postIfActive {
                            if (session === current) {
                                val payload = namePayload()

                                writer.execute {
                                    send(current, NAME_MESSAGE, payload)
                                }
                            }
                        }

                        // We count incoming chunks so long transfers keep the connection alive.
                        val stream = object : FilterInputStream(socket.getInputStream()) {
                            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                                val count = `in`.read(bytes, offset, length)

                                if (count > 0) {
                                    lastReceived = SystemClock.elapsedRealtime()
                                }

                                return count
                            }
                        }

                        val input = DataInputStream(BufferedInputStream(stream))

                        socket.soTimeout = HANDSHAKE_TIMEOUT

                        var handshaken = false

                        while (active) {
                            val length = input.readInt()

                            if (length !in MIN_FRAME_SIZE..FRAME_LIMIT ||
                                (!handshaken && length > UNTRUSTED_FRAME_LIMIT)
                            ) {
                                throw SyncException(INVALID_DATA)
                            }

                            val combined = ByteArray(length).also { input.readFully(it) }
                            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)

                            cipher.init(
                                Cipher.DECRYPT_MODE, key,
                                GCMParameterSpec(TAG_SIZE * 8, combined.copyOfRange(0, NONCE_SIZE))
                            )

                            cipher.updateAAD(byteArrayOf(MAC_TO_PHONE))

                            val plaintext = try {
                                cipher.doFinal(combined, NONCE_SIZE, combined.size - NONCE_SIZE)
                            } catch (exception: AEADBadTagException) {
                                throw IOException(exception)
                            }

                            val frame = DataInputStream(ByteArrayInputStream(plaintext))
                            val timestamp = frame.readLong()

                            if (abs(timestamp - System.currentTimeMillis()) > CLOCK_WINDOW) {
                                if (!handshaken) {
                                    throw SyncException(
                                        Connection.Failed(R.string.clock_mismatch, R.string.clock_mismatch_hint, alert = true)
                                    )
                                }

                                continue
                            }

                            val type = frame.readUnsignedByte()

                            if (frame.available() < TIMESTAMP_SIZE) {
                                throw SyncException(INVALID_DATA)
                            }

                            if (type == NAME_MESSAGE) {
                                socket.soTimeout = 0

                                val firstName = !handshaken
                                handshaken = true

                                val remoteChange = frame.readLong()
                                val name = frame.readBytes().decodeToString()

                                postIfActive {
                                    if (session === current) {
                                        updateStatus(Connection.Connected(name))

                                        val clip = cachedClip

                                        if (
                                            firstName && lastChange > remoteChange && clip != null &&
                                            !clip.sensitive
                                        ) {
                                            sendClip(current, clip.getItemAt(0), lastChange)
                                        }
                                    }
                                }

                                continue
                            }

                            if (type != CLIP_MESSAGE || !handshaken) {
                                throw SyncException(INVALID_DATA)
                            }

                            val copiedAt = frame.readLong()
                            val plainText = frame.field().takeIf { it.isNotEmpty() }?.decodeToString()
                            val html = frame.field().takeIf { it.isNotEmpty() }?.decodeToString()
                            val text = plainText ?: html?.let {
                                Html.fromHtml(it, Html.FROM_HTML_MODE_LEGACY).toString()
                            }

                            val png = frame.field().takeIf { it.isNotEmpty() }

                            val directory = File(cacheDir, "clipboard")
                            val uri = if (png != null) {
                                directory.mkdirs()

                                // We keep images for an hour for clipboard history apps with older URIs,
                                // matching the usual clipboard retention period.
                                val cutoff = System.currentTimeMillis() - IMAGE_RETENTION

                                directory.listFiles()?.forEach {
                                    if (it.lastModified() < cutoff) {
                                        it.delete()
                                    }
                                }

                                val file = File(directory, "${UUID.randomUUID()}.png")

                                file.writeBytes(png)

                                FileProvider.getUriForFile(this, "$packageName.clipboard", file)
                            } else {
                                null
                            }

                            val types = listOfNotNull(
                                text?.let { ClipDescription.MIMETYPE_TEXT_PLAIN },
                                html?.let { ClipDescription.MIMETYPE_TEXT_HTML },
                                png?.let { "image/png" }
                            )

                            if (types.isNotEmpty()) {
                                val clip = ClipData(
                                    ClipDescription(CLIP_LABEL, types.toTypedArray()),
                                    ClipData.Item(text, html, null, uri)
                                )

                                postIfActive {
                                    if (session !== current || copiedAt <= lastChange) {
                                        return@postIfActive
                                    }

                                    try {
                                        clipboard.setPrimaryClip(clip)
                                        cachedClip = clip
                                        lastChange = copiedAt
                                    } catch (_: RuntimeException) {
                                        // We skip clips that exceed the Binder transaction limit.
                                    }
                                }
                            }
                        }
                    }
                } catch (exception: IOException) {
                    closedState = closing?.takeIf { it.first === socket }?.second

                    if (closedState != null) {
                        closing = null
                    }

                    postIfActive {
                        val cause = exception.cause

                        val state = when {
                            closedState != null -> closedState
                            exception is SyncException -> exception.failure
                            cause is AEADBadTagException -> Connection.Failed(R.string.wrong_key, R.string.pairing_hint_wrong_key, alert = true)
                            exception is SocketTimeoutException ->
                                Connection.Failed(R.string.timed_out, R.string.pairing_hint_unreachable, alert = false)
                            exception is UnknownHostException ->
                                Connection.Failed(R.string.unknown_host, R.string.pairing_hint_unreachable, alert = false)
                            else -> Connection.Failed(R.string.unreachable, R.string.pairing_hint_unreachable, alert = false)
                        }

                        updateStatus(state)
                    }
                } finally {
                    session = null
                }

                if (active && closedState == null) {
                    Thread.sleep(RECONNECT_DELAY)
                }
            }
        }.start()
    }

    fun startLogcat() {
        val previous = logcat
        logcat = null
        previous?.destroy()

        handler.removeCallbacks(reportLogAccessLost)

        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

        // We print each line's UID because other apps can log with the same tag.
        // Printable mode escapes line breaks inside messages, so a message can't
        // forge a second line with the system UID.
        val process = ProcessBuilder(
            "logcat", "-v", "uid", "-v", "printable", "-T", timestamp, "ClipboardService:E", "*:S"
        ).start()

        logcat = process

        // A declined logcat still shows our own lines, so we look for another UID.
        // While the dialog is open, we may get an empty dump. We check again
        // the next time we are on screen.
        Thread {
            val uid = android.os.Process.myUid().toString()
            val allowed = try {
                ProcessBuilder("logcat", "-d", "-v", "uid", "-t", LOG_PROBE_LINES).start()
                    .inputStream.bufferedReader().useLines { lines ->
                        lines.any { line ->
                            val column = line.trim().split(Regex("\\s+")).getOrNull(2)

                            column != null && column != uid &&
                                !line.startsWith("---------")
                        }
                    }
            } catch (_: IOException) {
                false
            }

            postIfActive {
                if (logcat === process) {
                    logAccessNeeded = !allowed
                }
            }
        }.start()

        Thread {
            try {
                // A background clipboard read is denied and logged with our package name,
                // so we open an invisible activity to read it instead.
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.split(Regex("\\s+")).getOrNull(2) == SYSTEM_UID && line.contains(packageName)) {
                            postIfActive {
                                if (logcat !== process) {
                                    return@postIfActive
                                }

                                handler.removeCallbacks(reportLogAccessLost)
                                logAccessNeeded = false

                                if (Settings.canDrawOverlays(this)) {
                                    startActivity(
                                        Intent(this, ClipboardReadActivity::class.java)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                // We also reach here when we destroy logcat on purpose.
            } finally {
                postIfActive {
                    if (logcat === process) {
                        logcat = null
                        logAccessNeeded = true
                    }
                }
            }
        }.start()
    }

    private fun postIfActive(block: () -> Unit) {
        handler.post {
            if (active) {
                block()
            }
        }
    }

    private fun namePayload(): ByteArray {
        val name = deviceName.toByteArray()

        return ByteBuffer.allocate(TIMESTAMP_SIZE + name.size).putLong(lastChange).put(name).array()
    }

    private fun DataInputStream.field(): ByteArray {
        if (available() < LENGTH_SIZE) {
            throw SyncException(INVALID_DATA)
        }

        val length = readInt()

        if (length < 0 || length > available()) {
            throw SyncException(INVALID_DATA)
        }

        return ByteArray(length).also { readFully(it) }
    }

    private fun send(current: Session, type: Int, payload: ByteArray): Boolean {
        val bytes = ByteArrayOutputStream()
        val frame = DataOutputStream(bytes)

        frame.writeLong(System.currentTimeMillis())
        frame.writeByte(type)
        frame.write(payload)

        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)

        cipher.init(Cipher.ENCRYPT_MODE, current.key)

        // We bind the direction so a peer cannot echo our own frames back to us.
        cipher.updateAAD(byteArrayOf(PHONE_TO_MAC))

        val combined = cipher.iv + cipher.doFinal(bytes.toByteArray())

        try {
            val output = current.socket.getOutputStream()

            output.write(ByteBuffer.allocate(LENGTH_SIZE + combined.size).putInt(combined.size).put(combined).array())
            output.flush()
        } catch (_: IOException) {
            current.socket.close()

            return false
        }

        return true
    }

    private fun updateStatus(connection: Connection = Companion.connection) {
        val problem = when {
            !Settings.canDrawOverlays(this) -> getString(R.string.status_overlay_not_allowed)
            checkSelfPermission(Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED ->
                getString(R.string.status_log_access_not_allowed)
            logAccessNeeded -> getString(R.string.status_one_time_access_needed)
            connection is Connection.Failed && connection.alert -> connection.text(this)
            else -> null
        }

        val text = problem ?: connection.text(this)

        val process = ActivityManager.RunningAppProcessInfo()

        ActivityManager.getMyMemoryState(process)

        val background = process.importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        val changed = status != text

        Companion.connection = connection
        status = text

        notification
            .setContentText(status)
            .setChannelId(if (problem != null && background) PROBLEMS_CHANNEL_ID else CHANNEL_ID)

        if (changed) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification.build())
        }
    }

    fun reconnect() {
        closing = session?.socket?.let { it to Connection.Connecting }
        session = null

        updateStatus(Connection.Connecting)
        closing?.first?.close()
    }

    fun readClipboard(focused: Boolean = false, manual: Boolean = false, onSent: ((Int) -> Unit)? = null) {
        val clip = clipboard.primaryClip

        handler.removeCallbacks(reportLogAccessLost)

        if (clip == null) {
            if (!focused) {
                handler.postDelayed(reportLogAccessLost, LOG_ACCESS_CHECK_DELAY)
            }

            onSent?.invoke(R.string.clipboard_empty)

            return
        }

        // In the background we miss our listener callback and get a denial log,
        // so we recognize our own clips by label.
        if (!manual && clip.description.label == CLIP_LABEL) {
            onSent?.invoke(R.string.send_to_mac_failed)

            return
        }

        val copiedAt = System.currentTimeMillis()
        lastChange = copiedAt
        cachedClip = clip

        val current = connectedSession

        if ((!manual && clip.sensitive) || current == null) {
            onSent?.invoke(R.string.not_connected)

            return
        }

        sendClip(current, clip.getItemAt(0), copiedAt, onSent)
    }

    fun sendShared(intent: Intent, onSent: ((Int) -> Unit)? = null) {
        val current = connectedSession

        if (current == null) {
            onSent?.invoke(R.string.not_connected)

            return
        }

        val copiedAt = System.currentTimeMillis()
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)

        // ClipData.Item throws for HTML without plain text, which other apps may still share.
        // Android also requires EXTRA_TEXT with EXTRA_HTML_TEXT, so we drop HTML without it.
        val item = ClipData.Item(
            text,
            text?.let { intent.getStringExtra(Intent.EXTRA_HTML_TEXT) },
            null,
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        )

        sendClip(current, item, copiedAt) { message ->
            if (message == R.string.sent_to_mac && copiedAt > lastChange) {
                lastChange = copiedAt
                cachedClip = null
            }

            onSent?.invoke(message)
        }
    }

    private fun sendClip(current: Session, item: ClipData.Item, copiedAt: Long, onSent: ((Int) -> Unit)? = null) {
        val text = item.text?.toString()
        val html = item.htmlText
        val uri = item.uri

        writer.execute {
            var message = R.string.send_to_mac_failed

            try {
                if (session !== current) {
                    message = R.string.not_connected

                    return@execute
                }

                val png = try {
                    val mime = uri?.let { contentResolver.getType(it) }

                    when {
                        uri == null -> null

                        mime == "image/png" -> {
                            val bytes = contentResolver.openInputStream(uri)?.use { it.readNBytes(CLIP_LIMIT + 1) }

                            if (bytes != null && bytes.size > CLIP_LIMIT) {
                                message = R.string.too_large

                                return@execute
                            }

                            bytes
                        }

                        mime?.startsWith("image/") == true -> {
                            val bitmap = ImageDecoder.decodeBitmap(
                                ImageDecoder.createSource(contentResolver, uri)
                            ) { decoder, info, _ ->
                                val longest = maxOf(info.size.width, info.size.height)

                                if (longest > MAX_IMAGE_SIDE) {
                                    decoder.setTargetSize(
                                        maxOf(1, (info.size.width.toLong() * MAX_IMAGE_SIDE / longest).toInt()),
                                        maxOf(1, (info.size.height.toLong() * MAX_IMAGE_SIDE / longest).toInt())
                                    )
                                }
                            }

                            val bytes = ByteArrayOutputStream()

                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)
                            bitmap.recycle()

                            bytes.toByteArray()
                        }

                        else -> null
                    }
                } catch (_: SecurityException) {
                    return@execute
                } catch (_: IOException) {
                    return@execute
                }

                val fields = listOf(text.orEmpty().toByteArray(), html.orEmpty().toByteArray(), png ?: ByteArray(0))

                if (fields.all { it.isEmpty() }) {
                    message = R.string.unsupported_content

                    return@execute
                }

                if (fields.sumOf { it.size } > CLIP_LIMIT) {
                    message = R.string.too_large

                    return@execute
                }

                val bytes = ByteArrayOutputStream()
                val frame = DataOutputStream(bytes)

                frame.writeLong(copiedAt)

                fields.forEach { field ->
                    frame.writeInt(field.size)
                    frame.write(field)
                }

                if (send(current, CLIP_MESSAGE, bytes.toByteArray())) {
                    message = R.string.sent_to_mac
                }
            } finally {
                // We use a fresh handler because onDestroy clears callbacks, leaving the caller waiting.
                Handler(Looper.getMainLooper()).post { onSent?.invoke(message) }
            }
        }
    }

    override fun onDestroy() {
        active = false

        handler.removeCallbacksAndMessages(null)
        unregisterReceiver(screenReceiver)

        session?.socket?.close()
        session = null
        logcat?.destroy()
        logcat = null
        writer.shutdown()
        clipboard.removePrimaryClipChangedListener(listener)

        connection = Connection.Connecting
        instance = null

        super.onDestroy()
    }
}

class ClipboardReadActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        window.setLayout(1, 1)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)

        if (hasFocus) {
            val manual = intent.getBooleanExtra(EXTRA_MANUAL, false)

            val onSent: ((Int) -> Unit)? = if (manual) {
                { message ->
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                }
            } else {
                null
            }

            val service = SyncService.instance

            if (service == null) {
                onSent?.invoke(R.string.not_connected)
            } else {
                service.readClipboard(focused = true, manual = manual, onSent = onSent)
            }

            finish()
        }
    }
}

fun Context.canSync(): Boolean {
    val preferences = getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    return Settings.canDrawOverlays(this) &&
        checkSelfPermission(Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED &&
        validPairing(
            preferences.getString(ADDRESS, "") ?: "",
            preferences.getString(KEY, "") ?: ""
        )
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val enabled = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(ENABLED, true)

        if (enabled && context.canSync()) {
            context.startForegroundService(Intent(context, SyncService::class.java))
        }
    }
}

class SendClipboardTile : TileService() {
    override fun onStartListening() {
        qsTile.state = if (SyncService.connection is Connection.Connected) {
            Tile.STATE_INACTIVE
        } else {
            Tile.STATE_UNAVAILABLE
        }

        qsTile.updateTile()
    }

    override fun onClick() {
        val intent = Intent(this, ClipboardReadActivity::class.java)
            .putExtra(EXTRA_MANUAL, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        val launch = {
            TileServiceCompat.startActivityAndCollapse(
                this,
                PendingIntentActivityWrapper(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT, false)
            )
        }

        if (isLocked) {
            unlockAndRun { launch() }
        } else {
            launch()
        }
    }
}

class SendToMacActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val service = SyncService.instance

        if (service == null || SyncService.connection !is Connection.Connected) {
            Toast.makeText(this, R.string.not_connected, Toast.LENGTH_SHORT).show()
            finish()

            return
        }

        service.sendShared(intent) { message ->
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

            finish()
        }
    }
}
