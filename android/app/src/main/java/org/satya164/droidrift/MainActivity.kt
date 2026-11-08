package org.satya164.droidrift

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallExtendedFloatingActionButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.core.graphics.ColorUtils
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
        val command = "adb shell pm grant $packageName android.permission.READ_LOGS"

        setContent {
            var enabled by remember { mutableStateOf(preferences.getBoolean(ENABLED, true)) }
            var address by remember { mutableStateOf(preferences.getString(ADDRESS, "") ?: "") }
            var key by remember { mutableStateOf(groupKey(preferences.getString(KEY, "") ?: "")) }

            // We check permissions again on every lifecycle change (e.g. after returning from Settings).
            val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()

            val notifications = remember(lifecycle) {
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            }

            // A dismissed dialog also comes back as not granted, so we only remember
            // a denial once Android has offered a rationale for the permission.
            val notificationPermission = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                val denied = !granted && (
                    preferences.getBoolean(NOTIFICATIONS_DENIED, false) ||
                        shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
                    )

                preferences.edit {
                    putBoolean(NOTIFICATIONS_DENIED, denied)
                }
            }

            val snackbarHostState = remember { SnackbarHostState() }
            val scope = rememberCoroutineScope()
            val paired = validPairing(address, key)

            val overlay = remember(lifecycle) {
                Settings.canDrawOverlays(this)
            }

            val logs = remember(lifecycle) {
                checkSelfPermission(Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED
            }

            val unusedAppExempt = remember(lifecycle) {
                packageManager.isAutoRevokeWhitelisted
            }

            var draft by rememberSaveable {
                mutableStateOf<Pair<String, String>?>(
                    if (paired) null else address to key
                )
            }
            var showPairingErrors by rememberSaveable { mutableStateOf(false) }

            val addressFocusRequester = remember { FocusRequester() }

            val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)

            MaterialTheme(colorScheme = colors) {
                val focusManager = LocalFocusManager.current

                val pairing = draft ?: (address to key)

                val savePairing: (Pair<String, String>) -> Unit = save@{ submitted ->
                    if (!validPairing(submitted.first, submitted.second)) {
                        showPairingErrors = true

                        return@save
                    }

                    showPairingErrors = false

                    address = submitted.first.trim()
                    key = groupKey(submitted.second)

                    preferences.edit {
                        putString(ADDRESS, address)
                        putString(KEY, normalizeKey(key))
                    }

                    draft = null
                    focusManager.clearFocus()
                    SyncService.instance?.reconnect()
                }

                val addressInvalid = showPairingErrors && parseAddress(pairing.first.trim()) == null
                val keyInvalid = showPairingErrors && !validKey(pairing.second)

                val ready = remember(lifecycle, address, key) { canSync() }
                val running = SyncService.instance != null
                val connection = SyncService.connection
                val connectionError = running && connection is Connection.Failed
                val editing = draft != null || connectionError

                LaunchedEffect(ready, enabled, running) {
                    if (ready && enabled && !running) {
                        startForegroundService(Intent(this@MainActivity, SyncService::class.java))
                    }
                }

                LaunchedEffect(lifecycle, running) {
                    val service = SyncService.instance

                    if (lifecycle == Lifecycle.State.RESUMED && service?.logAccessNeeded == true) {
                        // We only get the log access dialog while we're on screen.
                        // Otherwise we get a silent denial.
                        service.startLogcat()
                    }
                }

                Scaffold(
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                    floatingActionButton = {
                        if (connection is Connection.Connected) {
                            SmallExtendedFloatingActionButton(
                                text = { Text(stringResource(R.string.send_clipboard)) },
                                icon = { Icon(painterResource(R.drawable.ic_content_paste_go), null) },
                                onClick = {
                                    SyncService.instance?.readClipboard(focused = true, manual = true) { message ->
                                        scope.launch {
                                            snackbarHostState.showSnackbar(getString(message))
                                        }
                                    }
                                }
                            )
                        }
                    },
                    topBar = {
                        TopAppBar(
                            title = { Text(stringResource(R.string.app_name)) },
                            subtitle = {
                                Text(
                                    when {
                                        !running -> stringResource(R.string.stopped)
                                        connectionError -> stringResource(R.string.not_connected)
                                        else -> connection.text(this@MainActivity)
                                    }
                                )
                            },
                            actions = {
                                Switch(
                                    checked = running,
                                    onCheckedChange = { checked ->
                                        enabled = checked

                                        preferences.edit {
                                            putBoolean(ENABLED, checked)
                                        }

                                        if (!checked) {
                                            stopService(Intent(this@MainActivity, SyncService::class.java))
                                        }
                                    },
                                    enabled = ready || running,
                                    modifier = Modifier
                                        .padding(end = 12.dp)
                                        .semantics { contentDescription = getString(R.string.sync) }
                                )
                            },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainer
                            )
                        )
                    }
                ) { padding ->
                    Column(
                        Modifier
                            .fillMaxSize()
                            .padding(padding)
                            .consumeWindowInsets(padding)
                            .imePadding()
                            .verticalScroll(rememberScrollState())
                            // We leave room so the last step can scroll above the send button.
                            .padding(bottom = if (connection is Connection.Connected) 88.dp else 0.dp)
                    ) {
                        Step(
                            number = 1,
                            title = stringResource(R.string.mac),
                            hint = if (connectionError) {
                                stringResource(connection.hint)
                            } else {
                                stringResource(R.string.pairing_hint)
                            },
                            status = if (connectionError) connection.text(this@MainActivity) else address.ifBlank { stringResource(R.string.not_set) },
                            done = paired && !connectionError,
                            visible = editing,
                            trailingContent = if (address.isNotBlank() || draft != null) {
                                {
                                    IconButton(onClick = {
                                        if (!editing) {
                                            draft = address to key
                                        } else {
                                            savePairing(pairing)
                                        }
                                    }) {
                                        Icon(
                                            painterResource(
                                                if (editing) R.drawable.ic_check else R.drawable.ic_edit
                                            ),
                                            contentDescription = if (editing) stringResource(R.string.save_pairing) else stringResource(R.string.edit_pairing),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            } else {
                                null
                            }
                        ) {
                            LaunchedEffect(draft != null) {
                                if (draft != null) {
                                    addressFocusRequester.requestFocus()
                                }
                            }

                            OutlinedTextField(
                                value = pairing.first,
                                onValueChange = {
                                    showPairingErrors = false

                                    draft = it to (draft?.second ?: key)
                                },
                                label = { Text(stringResource(R.string.address)) },
                                isError = addressInvalid,
                                supportingText = if (addressInvalid) {
                                    { Text(stringResource(R.string.address_error)) }
                                } else {
                                    null
                                },
                                trailingIcon = {
                                    IconButton(onClick = {
                                        GmsBarcodeScanning.getClient(
                                            this@MainActivity,
                                            GmsBarcodeScannerOptions.Builder()
                                                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                                                .build()
                                        ).startScan().addOnSuccessListener { barcode ->
                                            val scanned = barcode.rawValue?.let { parsePairingUri(it) }

                                            if (scanned != null) {
                                                savePairing(scanned)
                                            } else {
                                                scope.launch {
                                                    snackbarHostState.showSnackbar(getString(R.string.invalid_qr_code))
                                                }
                                            }
                                        }.addOnFailureListener {
                                            scope.launch {
                                                snackbarHostState.showSnackbar(getString(R.string.scanner_failed))
                                            }
                                        }
                                    }) {
                                        Icon(
                                            painterResource(R.drawable.ic_qr_code_scanner),
                                            contentDescription = stringResource(R.string.scan_qr_code),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Uri,
                                    autoCorrectEnabled = false,
                                    imeAction = ImeAction.Done
                                ),
                                keyboardActions = KeyboardActions(onDone = {
                                    savePairing(pairing)
                                }),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(addressFocusRequester)
                            )

                            OutlinedTextField(
                                value = pairing.second,
                                onValueChange = {
                                    showPairingErrors = false

                                    draft = (draft?.first ?: address) to it
                                },
                                label = { Text(stringResource(R.string.key)) },
                                isError = keyInvalid,
                                supportingText = if (keyInvalid) {
                                    { Text(stringResource(R.string.key_error)) }
                                } else {
                                    null
                                },
                                placeholder = { Text(stringResource(R.string.key_placeholder)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Ascii,
                                    autoCorrectEnabled = false,
                                    capitalization = KeyboardCapitalization.Characters,
                                    imeAction = ImeAction.Done
                                ),
                                keyboardActions = KeyboardActions(onDone = {
                                    savePairing(pairing)
                                }),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        Step(
                            number = 2,
                            title = stringResource(R.string.display_over_other_apps),
                            hint = stringResource(R.string.overlay_hint),
                            status = if (overlay) stringResource(R.string.allowed) else stringResource(R.string.not_allowed),
                            done = overlay
                        ) {
                            StepButton(R.drawable.ic_open_in_new, stringResource(R.string.open_settings)) {
                                startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        "package:$packageName".toUri()
                                    )
                                )
                            }
                        }

                        val logAccessNeeded = running && SyncService.instance?.logAccessNeeded == true

                        Step(
                            number = 3,
                            title = stringResource(R.string.log_access),
                            hint = if (logs && logAccessNeeded) {
                                stringResource(R.string.log_access_consent_hint)
                            } else {
                                stringResource(R.string.log_access_hint)
                            },
                            status = when {
                                !logs -> stringResource(R.string.not_allowed)
                                logAccessNeeded -> stringResource(R.string.one_time_access_needed)
                                else -> stringResource(R.string.allowed)
                            },
                            done = logs && !logAccessNeeded
                        ) {
                            if (!logs) {
                                Text(stringResource(R.string.run_adb_command), style = MaterialTheme.typography.bodyMedium)

                                Text(
                                    command,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 13.sp
                                    )
                                )

                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    StepButton(R.drawable.ic_content_copy, stringResource(R.string.copy)) {
                                        getSystemService(ClipboardManager::class.java)
                                            .setPrimaryClip(ClipData.newPlainText(getString(R.string.log_access_clip_label), command))
                                    }

                                    StepButton(R.drawable.ic_share, stringResource(R.string.share)) {
                                        startActivity(
                                            Intent.createChooser(
                                                Intent(Intent.ACTION_SEND)
                                                    .setType(ClipDescription.MIMETYPE_TEXT_PLAIN)
                                                    .putExtra(Intent.EXTRA_TEXT, command),
                                                null
                                            )
                                        )
                                    }
                                }
                            }
                        }

                        Step(
                            number = 4,
                            title = stringResource(R.string.notifications),
                            hint = stringResource(R.string.notifications_hint),
                            status = if (notifications) stringResource(R.string.allowed) else stringResource(R.string.not_allowed),
                            done = notifications
                        ) {
                            StepButton(R.drawable.ic_notifications, stringResource(R.string.allow)) {
                                // After a second denial we can't show the dialog again, so we open settings.
                                if (
                                    preferences.getBoolean(NOTIFICATIONS_DENIED, false) &&
                                    !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
                                ) {
                                    startActivity(
                                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                                    )
                                } else {
                                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            }
                        }

                        Step(
                            number = 5,
                            title = stringResource(R.string.keep_active_when_unused),
                            hint = stringResource(R.string.keep_active_hint),
                            status = if (unusedAppExempt) stringResource(R.string.enabled) else stringResource(R.string.disabled),
                            done = unusedAppExempt,
                            last = true
                        ) {
                            StepButton(R.drawable.ic_open_in_new, stringResource(R.string.open_settings)) {
                                startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        "package:$packageName".toUri()
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun parsePairingUri(value: String): Pair<String, String>? {
    val uri = value.toUri()

    if (uri.scheme != "droidrift") {
        return null
    }

    val host = uri.host ?: return null
    val address = "$host:${uri.port}"
    val key = uri.getQueryParameter("key") ?: return null

    if (!validPairing(address, key)) {
        return null
    }

    return address to normalizeKey(key)
}

@Composable
private fun Step(
    number: Int,
    title: String,
    hint: String,
    status: String,
    done: Boolean,
    visible: Boolean = !done,
    trailingContent: (@Composable () -> Unit)? = null,
    last: Boolean = false,
    content: @Composable () -> Unit
) {
    val colors = MaterialTheme.colorScheme

    // Material 3 has no success role, so we shift a green toward the primary color to fit dynamic color.
    val dark = isSystemInDarkTheme()
    val successHsl = FloatArray(3)
    val primaryHsl = FloatArray(3)

    ColorUtils.colorToHSL((if (dark) Color(0xFF6DD58C) else Color(0xFF146C2E)).toArgb(), successHsl)
    ColorUtils.colorToHSL(colors.primary.toArgb(), primaryHsl)

    val difference = (primaryHsl[0] - successHsl[0] + 540f) % 360f - 180f

    successHsl[0] = (successHsl[0] + (difference / 2).coerceIn(-15f, 15f) + 360f) % 360f

    val success = Color(ColorUtils.HSLToColor(successHsl))
    val onSuccess = if (dark) Color(0xFF00391A) else Color.White

    val circle = if (done) success else colors.errorContainer
    val foreground = if (done) onSuccess else colors.onErrorContainer

    Box {
        if (!last) {
            Box(
                Modifier
                    .matchParentSize()
                    .padding(start = 30.dp, top = 36.dp)
                    .drawBehind {
                        drawLine(
                            colors.outlineVariant,
                            Offset.Zero,
                            Offset(0f, size.height + 36.dp.toPx()),
                            2.dp.toPx()
                        )
                    }
            )
        }

        Column {
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                supportingContent = {
                    Text(status, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                trailingContent = trailingContent,
                leadingContent = {
                    Box(
                        Modifier
                            .size(28.dp)
                            .background(circle, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        if (done) {
                            Icon(
                                painterResource(R.drawable.ic_check),
                                contentDescription = null,
                                tint = foreground,
                                modifier = Modifier.size(18.dp)
                            )
                        } else {
                            Text(
                                number.toString(),
                                color = foreground,
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }
            ) {
                Text(title)
            }

            AnimatedVisibility(
                visible = visible,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Column(
                    modifier = Modifier.padding(start = 56.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    content()

                    Text(
                        hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun StepButton(@DrawableRes icon: Int, text: String, onClick: () -> Unit) {
    FilledTonalButton(
        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
        onClick = onClick
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(ButtonDefaults.IconSize)
        )

        Spacer(Modifier.size(ButtonDefaults.IconSpacing))

        Text(text)
    }
}
