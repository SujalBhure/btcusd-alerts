package com.btcusd.alerts

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.btcusd.alerts.alarm.AlarmActivity
import com.btcusd.alerts.alarm.RingtonePlayer
import com.btcusd.alerts.alarm.SoundSettings
import com.btcusd.alerts.data.Alert
import com.btcusd.alerts.data.AlertBackup
import com.btcusd.alerts.data.AlertDb
import com.btcusd.alerts.data.BybitTradeSync
import com.btcusd.alerts.data.Feed
import com.btcusd.alerts.data.MARKETS
import com.btcusd.alerts.data.Market
import com.btcusd.alerts.data.PriceMonitorService
import com.btcusd.alerts.data.SyncManager
import com.btcusd.alerts.data.TradeProvider
import com.btcusd.alerts.data.TriggerDetector
import com.btcusd.alerts.data.UpdateChecker
import com.btcusd.alerts.data.WebhookAlertClient
import com.btcusd.alerts.data.fmtPrice
import com.btcusd.alerts.data.marketOf
import com.btcusd.alerts.ui.AppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class MainActivity : ComponentActivity() {
    private lateinit var db: AlertDb
    var resumeTick by mutableIntStateOf(0)
        private set

    override fun onResume() {
        super.onResume()
        resumeTick++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = AlertDb.get(this)

        PriceMonitorService.ensureAlertChannel(this)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        val svc = Intent(this, PriceMonitorService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc) else startService(svc)
        setContent { AppTheme { Home(db, resumeTick) } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Home(db: AlertDb, resumeTick: Int) {
    val scope = rememberCoroutineScope()
    val alerts by db.dao().observe().collectAsState(initial = emptyList())
    val ctx = LocalContext.current
    var quotes by remember { mutableStateOf(mapOf<String, Feed.Quote>()) }
    var vwaps by remember { mutableStateOf(mapOf<String, Double>()) }
    var sheetMarket by remember { mutableStateOf<Market?>(null) }
    var showSheet by remember { mutableStateOf(false) }
    var editingAlert by remember { mutableStateOf<Alert?>(null) }
    var showSound by remember { mutableStateOf(false) }
    var soundRefreshKey by remember { mutableIntStateOf(0) }
    var showTestRing by remember { mutableStateOf(false) }
    var showSyncSheet by remember { mutableStateOf(false) }
    var showTradeApiSheet by remember { mutableStateOf(false) }
    var tradeApiStatus by remember { mutableStateOf(BybitTradeSync.getStatus(ctx)) }
    var showWebhookSheet by remember { mutableStateOf(false) }
    var webhookStatus by remember { mutableStateOf(WebhookAlertClient.getLastStatus(ctx)) }
    var backupFeedback by remember { mutableStateOf<String?>(null) }

    // In-app update state
    var update by remember { mutableStateOf<UpdateChecker.Update?>(null) }
    var downloading by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableStateOf<UpdateChecker.DownloadProgress?>(null) }
    var downloadError by remember { mutableStateOf<String?>(null) }
    var downloadedApk by remember { mutableStateOf<File?>(null) }
    var waitingInstallPerm by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var upToDate by remember { mutableStateOf(false) }
    var checkError by remember { mutableStateOf<String?>(null) }

    var showAuto by remember { mutableStateOf(false) }
    var showPerms by remember { mutableStateOf(false) }
    var askedPerms by remember { mutableStateOf(false) }

    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    val exportBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            scope.launch {
                val res = AlertBackup.exportToUri(ctx, db, uri)
                backupFeedback = res.fold(
                    onSuccess = { count -> "✓ Exported $count alert(s) to backup file." },
                    onFailure = { err -> "Export failed: ${err.message}" }
                )
            }
        }
    }

    val importBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val res = AlertBackup.importFromUri(ctx, db, uri)
                backupFeedback = res.fold(
                    onSuccess = { count -> "✓ Restored $count alert(s) from backup." },
                    onFailure = { err -> "Restore failed: ${err.message}" }
                )
            }
        }
    }

    var soundKeyToPick by remember { mutableStateOf<String?>(null) }
    val pickAudio = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val key = soundKeyToPick ?: SoundSettings.KEY_UNIVERSAL
            SoundSettings.saveCustomAudio(ctx, uri, key)
            soundRefreshKey++
        }
        soundKeyToPick = null
    }

    LaunchedEffect(resumeTick) {
        if (!askedPerms) {
            askedPerms = true
            if (missingPerms(ctx).isNotEmpty()) showPerms = true
        }
        if (showPerms && missingPerms(ctx).isEmpty()) showPerms = false

        val pendingApk = downloadedApk
        if (waitingInstallPerm && pendingApk != null && pendingApk.exists() && UpdateChecker.canInstallPackages(ctx)) {
            waitingInstallPerm = false
            UpdateChecker.launchInstaller(ctx, pendingApk)
        }
        tradeApiStatus = BybitTradeSync.getStatus(ctx)
        webhookStatus = WebhookAlertClient.getLastStatus(ctx)
    }

    LaunchedEffect(Unit) {
        while (true) {
            webhookStatus = WebhookAlertClient.getLastStatus(ctx)
            delay(3_000)
        }
    }

    LaunchedEffect(Unit) {
        scope.launch(Dispatchers.IO) {
            runCatching { db.dao().cleanupFiredOnce() }
            AlertBackup.saveInternalMirror(ctx, db)
        }
        if (!UpdateChecker.snoozed(ctx)) {
            val res = UpdateChecker.checkForUpdate()
            if (res is UpdateChecker.CheckResult.Available) {
                update = res.update
            }
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            val fresh = MARKETS.mapNotNull { m -> Feed.quote(m)?.let { m.id to it } }.toMap()
            if (fresh.isNotEmpty()) quotes = fresh
            val freshVwaps = MARKETS.mapNotNull { m ->
                val v = Feed.vwap(m)
                if (v > 0.0) m.id to v else null
            }.toMap()
            if (freshVwaps.isNotEmpty()) vwaps = freshVwaps
            tradeApiStatus = BybitTradeSync.getStatus(ctx)
            delay(15_000)
        }
    }

    Scaffold(
        containerColor = Color(0xFF0B0E11)
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("BTC Alerts", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Medium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { backupFeedback = null; showPerms = true }, modifier = Modifier.size(38.dp)) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings & Permissions", tint = Color.White)
                    }
                    Button(
                        onClick = {
                            RingtonePlayer.stop(ctx)
                            showSound = true
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A3138), contentColor = Color.White),
                        shape = RoundedCornerShape(18.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) { Text("Sound", fontSize = 12.sp, maxLines = 1) }
                    Button(
                        onClick = { showTestRing = true },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A3138), contentColor = Color.White),
                        shape = RoundedCornerShape(18.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) { Text("Test ring", fontSize = 12.sp, maxLines = 1) }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val syncLabel = SyncManager.getLastStatus(ctx)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .background(Color(0xFF14181D), RoundedCornerShape(12.dp))
                        .clickable { showSyncSheet = true }
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text("🔄 PC Sync", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Text(syncLabel, color = Color(0xFF9E9E9E), fontSize = 11.sp, maxLines = 1)
                }
                val autoTradeEnabled = BybitTradeSync.isEnabled(ctx)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .background(if (autoTradeEnabled) Color(0xFF13221D) else Color(0xFF14181D), RoundedCornerShape(12.dp))
                        .border(1.dp, if (autoTradeEnabled) Color(0xFF0ECB81) else Color.Transparent, RoundedCornerShape(12.dp))
                        .clickable { showTradeApiSheet = true }
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(
                        "🔑 Auto Trade SL/TP",
                        color = if (autoTradeEnabled) Color(0xFF0ECB81) else Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        if (autoTradeEnabled) tradeApiStatus else "Bybit, Delta, Binance, OKX, MT5",
                        color = if (autoTradeEnabled) Color(0xFFA7F3D0) else Color(0xFF9E9E9E),
                        fontSize = 11.sp,
                        maxLines = 1
                    )
                }
            }
            val webhookEnabled = WebhookAlertClient.isEnabled(ctx)
            val webhookDisplayUrl = WebhookAlertClient.displayWebhookPostUrl(WebhookAlertClient.getTarget(ctx))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 8.dp)
                    .background(if (webhookEnabled) Color(0xFF121E2D) else Color(0xFF14181D), RoundedCornerShape(12.dp))
                    .border(1.dp, if (webhookEnabled) Color(0xFF2962FF) else Color.Transparent, RoundedCornerShape(12.dp))
                    .clickable { showWebhookSheet = true }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "📡 Chart Webhook Alerts",
                        color = if (webhookEnabled) Color(0xFF82B1FF) else Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        if (webhookEnabled && webhookDisplayUrl.isNotEmpty()) {
                            "$webhookStatus • $webhookDisplayUrl"
                        } else {
                            "Set alerts on chart (tp1, target, sl, entry) → auto ring"
                        },
                        color = if (webhookEnabled) Color(0xFFBBDEFB) else Color(0xFF9E9E9E),
                        fontSize = 11.sp,
                        maxLines = 1
                    )
                }
                Text(
                    if (webhookEnabled) "ON" else "SETUP",
                    color = if (webhookEnabled) Color(0xFF0ECB81) else Color(0xFFF7A600),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            LazyColumn(Modifier.weight(1f)) {
                items(MARKETS, key = { it.id }) { m ->
                    WatchRow(m, quotes[m.id], alerts.count { it.symbol == m.id && it.active }) {
                        sheetMarket = m
                        showSheet = true
                    }
                }
                item {
                    Text(
                        "Alerts (${alerts.size}) — tap alert to edit",
                        color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)
                    )
                }
                items(alerts, key = { "a" + it.id }) { a ->
                    AlertRow(
                        a = a,
                        liveVwap = vwaps[a.symbol] ?: 0.0,
                        onToggle = {
                            scope.launch(Dispatchers.IO) {
                                val sId = if (a.syncId.isNotEmpty()) a.syncId else UUID.randomUUID().toString().replace("-", "")
                                val now = System.currentTimeMillis()
                                val nextActive = !a.active
                                BybitTradeSync.markUserEdited(ctx, sId)
                                if (!nextActive) BybitTradeSync.noteManualDismiss(sId, a.targetPrice)
                                db.dao().update(a.copy(active = nextActive, syncId = sId, updatedAtMs = now))
                                AlertBackup.saveInternalMirror(ctx, db)
                                SyncManager.pushState(ctx, db)
                            }
                        },
                        onDelete = {
                            scope.launch(Dispatchers.IO) {
                                val now = System.currentTimeMillis()
                                if (a.syncId.isNotEmpty()) {
                                    BybitTradeSync.noteManualDismiss(a.syncId, a.targetPrice)
                                    db.dao().recordDeleted(a.syncId, now)
                                }
                                db.dao().delete(a)
                                AlertBackup.saveInternalMirror(ctx, db)
                                SyncManager.pushState(ctx, db)
                            }
                        },
                        onEdit = { editingAlert = a }
                    )
                }
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "BTC Alerts v${BuildConfig.VERSION_NAME}",
                            color = Color(0xFF9E9E9E), fontSize = 12.sp
                        )
                        TextButton(onClick = {
                            if (!checking) {
                                checking = true
                                scope.launch {
                                    when (val res = UpdateChecker.checkForUpdate()) {
                                        is UpdateChecker.CheckResult.Available -> {
                                            UpdateChecker.clearSnooze(ctx)
                                            downloading = false
                                            downloadProgress = null
                                            downloadError = null
                                            downloadedApk = null
                                            waitingInstallPerm = false
                                            update = res.update
                                        }
                                        is UpdateChecker.CheckResult.UpToDate -> upToDate = true
                                        is UpdateChecker.CheckResult.Error -> checkError = res.message
                                    }
                                    checking = false
                                }
                            }
                        }) { Text(if (checking) "Checking…" else "Check for updates", fontSize = 12.sp) }
                    }
                }
            }
        }
        val sm = sheetMarket
        if (showSheet && sm != null) {
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            ModalBottomSheet(
                onDismissRequest = { showSheet = false },
                sheetState = sheetState,
                containerColor = Color(0xFF14181D)
            ) {
                AlertSheet(
                    market = sm,
                    current = quotes[sm.id]?.last ?: 0.0,
                    cachedVwap = vwaps[sm.id] ?: 0.0,
                    soundRefreshKey = soundRefreshKey,
                    initialAlert = null,
                    onSave = { target, tone, onceMode, alertType, triggerCondition, timeframe ->
                        scope.launch(Dispatchers.IO) {
                            val sId = UUID.randomUUID().toString().replace("-", "")
                            val now = System.currentTimeMillis()
                            db.dao().insert(
                                Alert(
                                    symbol = sm.id,
                                    targetPrice = target,
                                    direction = "cross",
                                    oneShot = onceMode,
                                    ringtoneUri = tone,
                                    alertType = alertType,
                                    triggerCondition = triggerCondition,
                                    timeframe = timeframe,
                                    syncId = sId,
                                    updatedAtMs = now
                                )
                            )
                            AlertBackup.saveInternalMirror(ctx, db)
                            SyncManager.pushState(ctx, db)
                            withContext(Dispatchers.Main) { showSheet = false }
                        }
                    }
                )
            }
        }
        val ea = editingAlert
        if (ea != null) {
            val em = marketOf(ea.symbol)
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            ModalBottomSheet(
                onDismissRequest = { editingAlert = null },
                sheetState = sheetState,
                containerColor = Color(0xFF14181D)
            ) {
                AlertSheet(
                    market = em,
                    current = quotes[em.id]?.last ?: 0.0,
                    cachedVwap = vwaps[em.id] ?: 0.0,
                    soundRefreshKey = soundRefreshKey,
                    initialAlert = ea,
                    onSave = { target, tone, onceMode, alertType, triggerCondition, timeframe ->
                        scope.launch(Dispatchers.IO) {
                            val sId = if (ea.syncId.isNotEmpty()) ea.syncId else UUID.randomUUID().toString().replace("-", "")
                            val now = System.currentTimeMillis()
                            BybitTradeSync.markUserEdited(ctx, sId, target)
                            db.dao().update(
                                ea.copy(
                                    targetPrice = target,
                                    direction = "cross",
                                    oneShot = onceMode,
                                    ringtoneUri = tone,
                                    alertType = alertType,
                                    triggerCondition = triggerCondition,
                                    timeframe = timeframe,
                                    syncId = sId,
                                    updatedAtMs = now,
                                    active = true
                                )
                            )
                            AlertBackup.saveInternalMirror(ctx, db)
                            SyncManager.pushState(ctx, db)
                            withContext(Dispatchers.Main) { editingAlert = null }
                        }
                    },
                    onDelete = {
                        scope.launch(Dispatchers.IO) {
                            val now = System.currentTimeMillis()
                            if (ea.syncId.isNotEmpty()) {
                                BybitTradeSync.noteManualDismiss(ea.syncId, ea.targetPrice)
                                db.dao().recordDeleted(ea.syncId, now)
                            }
                            db.dao().delete(ea)
                            AlertBackup.saveInternalMirror(ctx, db)
                            SyncManager.pushState(ctx, db)
                            withContext(Dispatchers.Main) { editingAlert = null }
                        }
                    }
                )
            }
        }
        if (showSound) {
            ModalBottomSheet(
                onDismissRequest = {
                    RingtonePlayer.stop(ctx)
                    showSound = false
                },
                containerColor = Color(0xFF14181D)
            ) {
                SoundSettingsSheet(
                    refreshKey = soundRefreshKey,
                    onPickAudioForKey = { key ->
                        soundKeyToPick = key
                        pickAudio.launch("audio/*")
                    },
                    onSoundChanged = { soundRefreshKey++ },
                    onClose = {
                        RingtonePlayer.stop(ctx)
                        showSound = false
                    }
                )
            }
        }
        if (showTestRing) {
            ModalBottomSheet(
                onDismissRequest = { showTestRing = false },
                containerColor = Color(0xFF14181D)
            ) {
                TestRingSheet(
                    quotes = quotes,
                    onSelect = { m ->
                        val q = quotes[m.id]
                        val fallbackPrice = when (m.id) {
                            "BTCUSD" -> 62000.0
                            "XAUUSD" -> 3650.0
                            else -> 100.0
                        }
                        val price = q?.last ?: fallbackPrice
                        ctx.startActivity(Intent(ctx, AlarmActivity::class.java).apply {
                            putExtra("test", true)
                            putExtra("symbol", m.id)
                            putExtra("price", price)
                            putExtra("target", price)
                        })
                        showTestRing = false
                    }
                )
            }
        }
        if (showSyncSheet) {
            ModalBottomSheet(
                onDismissRequest = { showSyncSheet = false },
                containerColor = Color(0xFF14181D)
            ) {
                SyncSheet(
                    onDismiss = { showSyncSheet = false }
                )
            }
        }
        if (showTradeApiSheet) {
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            ModalBottomSheet(
                onDismissRequest = { showTradeApiSheet = false },
                sheetState = sheetState,
                containerColor = Color(0xFF14181D)
            ) {
                TradeApiSheet(
                    onStatusUpdated = { tradeApiStatus = it },
                    onDismiss = { showTradeApiSheet = false }
                )
            }
        }
        if (showWebhookSheet) {
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            ModalBottomSheet(
                onDismissRequest = { showWebhookSheet = false },
                sheetState = sheetState,
                containerColor = Color(0xFF14181D)
            ) {
                WebhookAlertsSheet(
                    onStatusUpdated = { webhookStatus = it },
                    onDismiss = { showWebhookSheet = false }
                )
            }
        }
        update?.let { u ->
            val startDownload: () -> Unit = {
                downloading = true
                downloadError = null
                downloadProgress = UpdateChecker.DownloadProgress(0L, u.sizeBytes)
                scope.launch {
                    when (val res = UpdateChecker.downloadUpdate(ctx, u) { p -> downloadProgress = p }) {
                        is UpdateChecker.DownloadResult.Ready -> {
                            downloading = false
                            downloadedApk = res.file
                            if (UpdateChecker.canInstallPackages(ctx)) {
                                val launched = UpdateChecker.launchInstaller(ctx, res.file)
                                if (!launched) {
                                    downloadError = "Could not open system package installer."
                                }
                            } else {
                                waitingInstallPerm = true
                            }
                        }
                        is UpdateChecker.DownloadResult.Error -> {
                            downloading = false
                            downloadError = res.message
                        }
                    }
                }
            }

            AlertDialog(
                onDismissRequest = {
                    if (!downloading) {
                        update = null
                        UpdateChecker.snooze24h(ctx)
                    }
                },
                properties = DialogProperties(
                    dismissOnBackPress = !downloading,
                    dismissOnClickOutside = !downloading
                ),
                title = {
                    Text(
                        when {
                            downloading -> "Downloading ${u.tag}…"
                            downloadedApk != null -> "Ready to update (${u.tag})"
                            else -> "Update available: ${u.tag}"
                        }
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val sizeText = if (u.sizeBytes > 0L) " • %.1f MB".format(u.sizeBytes / 1_048_576.0) else ""
                        Text(
                            "v${BuildConfig.VERSION_NAME} → ${u.tag}$sizeText",
                            color = Color(0xFFF7A600),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (u.releaseNotes.isNotBlank() && !downloading && downloadedApk == null) {
                            Text(
                                u.releaseNotes.take(400),
                                color = Color(0xFFB0B0B0),
                                fontSize = 12.sp
                            )
                        }
                        if (downloading) {
                            val p = downloadProgress
                            if (p != null && p.totalBytes > 0L && p.percent >= 0) {
                                LinearProgressIndicator(
                                    progress = { (p.bytesRead.toFloat() / p.totalBytes.toFloat()).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth().height(6.dp),
                                    color = Color(0xFFF7A600),
                                    trackColor = Color(0xFF2A3138)
                                )
                                Text(
                                    "${p.percent}% • %.2f / %.2f MB".format(
                                        p.bytesRead / 1_048_576.0,
                                        p.totalBytes / 1_048_576.0
                                    ),
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth().height(6.dp),
                                    color = Color(0xFFF7A600),
                                    trackColor = Color(0xFF2A3138)
                                )
                                Text("Downloading APK…", color = Color.White, fontSize = 13.sp)
                            }
                            Text(
                                "Keep BTC Alerts open. Your saved alerts stay untouched.",
                                color = Color(0xFF9E9E9E),
                                fontSize = 11.sp
                            )
                        }
                        if (downloadedApk != null && !downloading) {
                            if (!UpdateChecker.canInstallPackages(ctx)) {
                                Text(
                                    "APK verified! Allow 'Install unknown apps' for BTC Alerts to apply the update.",
                                    color = Color(0xFFF7A600),
                                    fontSize = 12.sp
                                )
                            } else {
                                Text(
                                    "APK downloaded and verified. Tap Update App if the installer prompt didn't open.",
                                    color = Color(0xFF0ECB81),
                                    fontSize = 12.sp
                                )
                            }
                        }
                        if (downloadError != null) {
                            Text(downloadError!!, color = Color(0xFFF6465D), fontSize = 12.sp)
                        }
                    }
                },
                confirmButton = {
                    val readyFile = downloadedApk
                    when {
                        downloading -> TextButton(onClick = {}, enabled = false) { Text("Downloading…") }
                        readyFile != null && !UpdateChecker.canInstallPackages(ctx) -> {
                            TextButton(onClick = {
                                waitingInstallPerm = true
                                UpdateChecker.openUnknownSourcesSettings(ctx)
                            }) { Text("Allow & Update") }
                        }
                        readyFile != null -> {
                            TextButton(onClick = { UpdateChecker.launchInstaller(ctx, readyFile) }) {
                                Text("Update App")
                            }
                        }
                        downloadError != null -> {
                            TextButton(onClick = startDownload) { Text("Retry") }
                        }
                        else -> {
                            TextButton(onClick = startDownload) { Text("Update now") }
                        }
                    }
                },
                dismissButton = {
                    if (!downloading) {
                        TextButton(onClick = {
                            update = null
                            downloadedApk = null
                            waitingInstallPerm = false
                            UpdateChecker.snooze24h(ctx)
                        }) { Text("Later") }
                    }
                }
            )
        }
        if (upToDate) {
            AlertDialog(
                onDismissRequest = { upToDate = false },
                title = { Text("You're up to date") },
                text = { Text("BTC Alerts v${BuildConfig.VERSION_NAME} is the latest version.") },
                confirmButton = {
                    TextButton(onClick = { upToDate = false }) { Text("OK") }
                }
            )
        }
        checkError?.let { err ->
            AlertDialog(
                onDismissRequest = { checkError = null },
                title = { Text("Update check failed") },
                text = { Text(err) },
                confirmButton = {
                    TextButton(onClick = { checkError = null }) { Text("OK") }
                }
            )
        }
        if (showPerms) {
            ModalBottomSheet(onDismissRequest = { showPerms = false }, containerColor = Color(0xFF14181D)) {
                PermSheet(
                    missing = missingPerms(ctx),
                    canInstallUpdates = UpdateChecker.canInstallPackages(ctx),
                    onGrantNotifications = {
                        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
                    },
                    onGrantOverlay = {
                        runCatching {
                            ctx.startActivity(Intent(
                                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${ctx.packageName}")
                            ))
                        }
                    },
                    onGrantBattery = {
                        runCatching {
                            ctx.startActivity(Intent(
                                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:${ctx.packageName}")
                            ))
                        }
                    },
                    onGrantFullscreen = {
                        runCatching {
                            ctx.startActivity(Intent(
                                android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS
                            ).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName))
                        }
                    },
                    onGrantUnknownApps = { UpdateChecker.openUnknownSourcesSettings(ctx) },
                    onAutostart = { showPerms = false; showAuto = true },
                    backupFeedback = backupFeedback,
                    onExportBackup = { exportBackup.launch("btc-alerts-backup.json") },
                    onImportBackup = { importBackup.launch(arrayOf("application/json", "*/*")) }
                )
            }
        }
        if (showAuto) {
            AlertDialog(
                onDismissRequest = { showAuto = false },
                title = { Text("Autostart help") },
                text = { Text("vivo / iQOO: Settings → Battery → Background power consumption → BTC Alerts → Allow. Then Settings → Apps → BTC Alerts → turn on Autostart. Also open Recents and lock BTC Alerts so swiping it away doesn't kill alerts.\n\nXiaomi: Settings → Apps → Manage apps → BTC Alerts → Autostart → on, Battery saver → No restrictions.\n\nSamsung: Settings → Battery → Background usage limits → Never sleeping apps → add BTC Alerts.") },
                confirmButton = {
                    TextButton(onClick = { showAuto = false }) { Text("Got it") }
                }
            )
        }
    }
}

@Composable
private fun WatchRow(m: Market, q: Feed.Quote?, activeCount: Int, onTap: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onTap).padding(horizontal = 20.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(contentAlignment = Alignment.TopEnd) {
                Box(
                    Modifier.size(48.dp).background(Color(m.badgeBg), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text(m.badge, color = Color(m.badgeFg), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
                if (activeCount > 0) {
                    Box(
                        Modifier.size(20.dp).background(Color(0xFF14181D), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Notifications, contentDescription = "alert set", tint = Color(0xFFF7A600), modifier = Modifier.size(13.dp))
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(m.label, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Medium)
                Text(m.desc, color = Color(0xFF9E9E9E), fontSize = 14.sp, maxLines = 1)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    if (q != null) fmtPrice(m, q.last) else "—",
                    color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Medium
                )
                if (q != null) {
                    val up = q.absChange >= 0
                    Text(
                        "${if (up) "+" else "−"}${fmtPrice(m, kotlin.math.abs(q.absChange))}  ${if (up) "+" else "−"}${"%.2f".format(kotlin.math.abs(q.chgPct))}%",
                        color = if (up) Color(0xFF0ECB81) else Color(0xFFF6465D), fontSize = 14.sp
                    )
                }
            }
        }
        HorizontalDivider(color = Color.White.copy(alpha = 0.08f), thickness = 1.dp)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AlertRow(
    a: Alert,
    liveVwap: Double,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    onEdit: () -> Unit
) {
    val m = marketOf(a.symbol)
    val ctx = LocalContext.current

    val (badgeBg, badgeBorder, badgeFg) = when (a.alertType.uppercase()) {
        "SL" -> Triple(Color(0x33F6465D), Color(0xFFF6465D), Color(0xFFF6465D))
        "TP" -> Triple(Color(0x330ECB81), Color(0xFF0ECB81), Color(0xFF0ECB81))
        "ENTRY" -> Triple(Color(0x332962FF), Color(0xFF2962FF), Color(0xFF82B1FF))
        "LEVEL" -> Triple(Color(0x33F7A600), Color(0xFFF7A600), Color(0xFFF7A600))
        else -> Triple(Color(0x33AB47BC), Color(0xFFAB47BC), Color(0xFFE1BEE7))
    }

    val trigConds = TriggerDetector.parseConditions(a.triggerCondition)
    val tfs = TriggerDetector.parseTimeframes(a.timeframe)
    val hasCandle = trigConds.any { it != TriggerDetector.COND_CROSS }
    val isMulti = trigConds.size > 1 || tfs.size > 1
    val tfDisplay = tfs.mapNotNull { it.toIntOrNull() }.sorted()
        .map { TriggerDetector.formatTimeframe(it.toString()) }
        .joinToString(",")
    val condShorts = trigConds.joinToString("/") {
        when (it) {
            TriggerDetector.COND_CROSS -> "CROSS"
            TriggerDetector.COND_PINBAR_BULL -> "BULL_PIN"
            TriggerDetector.COND_PINBAR_BEAR -> "BEAR_PIN"
            TriggerDetector.COND_ENGULF_BULL -> "BULL_ENGULF"
            TriggerDetector.COND_ENGULF_BEAR -> "BEAR_ENGULF"
            TriggerDetector.COND_RETEST_BOUNCE -> "BOUNCE"
            TriggerDetector.COND_RETEST_REJECT -> "REJECT"
            TriggerDetector.COND_PINBAR -> "PINBAR"
            TriggerDetector.COND_ENGULFING -> "ENGULF"
            TriggerDetector.COND_RETEST -> "RETEST"
            TriggerDetector.COND_ANY_TRIGGER -> "PATTERN"
            else -> it
        }
    }
    val isVwap = a.targetPrice <= 0.0
    val targetLabel = if (isVwap) {
        if (liveVwap > 0.0) "${m.id} @ ⚡ VWAP ($${fmtPrice(m, liveVwap)})"
        else "${m.id} @ ⚡ Dynamic VWAP"
    } else {
        "${m.id} @ $${fmtPrice(m, a.targetPrice)}"
    }

    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 4.dp)
            .background(Color(0xFF14181D), RoundedCornerShape(12.dp))
            .clickable(onClick = onEdit)
            .padding(14.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .background(badgeBg, RoundedCornerShape(6.dp))
                        .border(1.dp, badgeBorder, RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(a.alertType, color = badgeFg, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }

                Text(
                    targetLabel,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = a.active, onCheckedChange = { onToggle() })
                IconButton(onClick = onEdit, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.Edit, contentDescription = "Edit alert", tint = Color(0xFFB0B0B0), modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete", tint = Color(0xFF9E9E9E), modifier = Modifier.size(18.dp))
                }
            }
        }

        if (hasCandle || isMulti) {
            Spacer(Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val badgeText = if (hasCandle) "⚡ $condShorts ($tfDisplay)" else "⚡ $condShorts"
                Box(
                    modifier = Modifier
                        .background(Color(0x262962FF), RoundedCornerShape(6.dp))
                        .border(1.dp, Color(0xFF2962FF), RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                ) {
                    Text(badgeText, color = Color(0xFF82B1FF), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        Spacer(Modifier.height(6.dp))
        val soundLabel = if (a.ringtoneUri != null) {
            "custom sound"
        } else {
            val typeKey = SoundSettings.keyForType(a.alertType)
            val typeUri = SoundSettings.getSoundUri(ctx, typeKey)
            if (typeUri != null) SoundSettings.getSoundLabel(ctx, typeKey) else "universal"
        }
        val triggerDesc = if (hasCandle || isMulti) "$condShorts ($tfDisplay)" else null
        val vwapDesc = if (isVwap) "dynamic VWAP • " else ""
        val autoProvider = BybitTradeSync.providerTagForSyncId(a.syncId)
        val autoDesc = if (autoProvider.isNotEmpty()) "auto $autoProvider • " else ""
        Text(
            if (!a.active) "${autoDesc}off • tap to edit"
            else "$autoDesc$vwapDesc${if (a.oneShot) "once" else "every time"}${if (triggerDesc != null) " • $triggerDesc" else ""} • ♪ $soundLabel • tap to edit",
            color = Color(0xFF9E9E9E), fontSize = 12.sp
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AlertSheet(
    market: Market,
    current: Double,
    cachedVwap: Double,
    soundRefreshKey: Int,
    initialAlert: Alert? = null,
    onSave: (Double, String?, Boolean, String, String, String) -> Unit,
    onDelete: (() -> Unit)? = null
) {
    val ctx = LocalContext.current
    val isInitialVwap = initialAlert?.let { it.targetPrice <= 0.0 } ?: false
    var isVwap by remember { mutableStateOf(isInitialVwap) }
    var liveVwap by remember(market.id) { mutableStateOf(cachedVwap) }
    var priceError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(market.id) {
        val fetched = Feed.vwap(market)
        if (fetched > 0.0) liveVwap = fetched
    }

    var text by remember {
        mutableStateOf(
            if (isInitialVwap) ""
            else if (initialAlert != null) {
                if (initialAlert.targetPrice % 1.0 == 0.0) initialAlert.targetPrice.toLong().toString()
                else initialAlert.targetPrice.toString()
            } else if (current > 0) {
                if (current % 1.0 == 0.0) current.toLong().toString()
                else "%.${market.decimals}f".format(current)
            } else ""
        )
    }
    var once by remember { mutableStateOf(initialAlert?.oneShot ?: true) }

    val initialTriggers = remember(initialAlert) {
        initialAlert?.let { TriggerDetector.parseConditions(it.triggerCondition).toSet() }
            ?: setOf(TriggerDetector.COND_CROSS)
    }
    var selectedTriggers by remember { mutableStateOf(initialTriggers) }

    val initialTfs = remember(initialAlert) {
        initialAlert?.let { TriggerDetector.parseTimeframes(it.timeframe).toSet() }
            ?: setOf("15")
    }
    var selectedTfs by remember { mutableStateOf(initialTfs) }

    var selectedType by remember {
        mutableStateOf(
            if (initialAlert != null) {
                if (initialAlert.alertType in listOf("ENTRY", "SL", "TP", "LEVEL")) initialAlert.alertType
                else "CUSTOM"
            } else "LEVEL"
        )
    }
    var customTypeText by remember {
        mutableStateOf(
            if (initialAlert != null && initialAlert.alertType !in listOf("ENTRY", "SL", "TP", "LEVEL")) {
                initialAlert.alertType
            } else ""
        )
    }

    val effectiveType = if (selectedType == "CUSTOM") {
        customTypeText.trim().ifBlank { "CUSTOM" }
    } else {
        selectedType
    }

    var customToneUri by remember {
        mutableStateOf<Uri?>(
            initialAlert?.ringtoneUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
        )
    }
    var customToneName by remember {
        mutableStateOf<String?>(
            if (initialAlert?.ringtoneUri != null) "Custom sound" else null
        )
    }

    val pickCustomTone = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val tempKey = "alert_temp_${System.currentTimeMillis()}"
            val savedUri = SoundSettings.saveCustomAudio(ctx, uri, tempKey)
            if (savedUri != null) {
                customToneUri = savedUri
                customToneName = SoundSettings.getSoundLabel(ctx, tempKey)
            }
        }
    }

    val typeSoundLabel = remember(effectiveType, soundRefreshKey) {
        val typeKey = SoundSettings.keyForType(effectiveType)
        val typeUri = SoundSettings.getSoundUri(ctx, typeKey)
        if (typeUri != null) {
            "${SoundSettings.getSoundLabel(ctx, typeKey)} ($effectiveType default)"
        } else {
            "Universal (${SoundSettings.label(ctx)})"
        }
    }

    val displayToneName = customToneName?.let { "$it (override)" } ?: typeSoundLabel

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 12.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (initialAlert != null) "Edit ${market.id} Alert" else "New ${market.id} Alert",
                color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold
            )
            if (current > 0) {
                Text("Live: $${fmtPrice(market, current)}", color = Color(0xFFF7A600), fontSize = 13.sp)
            }
        }
        Spacer(Modifier.height(12.dp))

        // Target Mode Switcher: Fixed Price vs Opt-In Dynamic VWAP
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(false to "Fixed Price", true to "⚡ Dynamic VWAP").forEach { (vwapMode, label) ->
                val selected = isVwap == vwapMode
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .background(
                            if (selected) (if (vwapMode) Color(0xFF2962FF) else Color(0xFFF7A600)) else Color(0xFF2A3138),
                            RoundedCornerShape(12.dp)
                        )
                        .clickable {
                            isVwap = vwapMode
                            priceError = null
                            if (!vwapMode && text.isBlank() && current > 0) {
                                text = "%.${market.decimals}f".format(current)
                            }
                        }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        label,
                        color = if (selected && !vwapMode) Color.Black else Color.White,
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        if (isVwap) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF182333), RoundedCornerShape(12.dp))
                    .border(1.dp, Color(0xFF2962FF), RoundedCornerShape(12.dp))
                    .padding(14.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("⚡ Dynamic Session VWAP", color = Color(0xFF82B1FF), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Text(
                        if (liveVwap > 0.0) "$${fmtPrice(market, liveVwap)}" else "Loading…",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "Alert tracks today's UTC VWAP automatically as price & volume move. Only fires when price touches or confirms at VWAP.",
                    color = Color(0xFFB0C4DE),
                    fontSize = 12.sp
                )
            }
        } else {
            OutlinedTextField(
                value = text,
                onValueChange = {
                    priceError = null
                    text = it.filter { c -> c.isDigit() || c == '.' }
                },
                label = { Text("Target price (${market.id})") },
                isError = priceError != null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth()
            )
            if (priceError != null) {
                Spacer(Modifier.height(4.dp))
                Text(priceError!!, color = Color(0xFFF6465D), fontSize = 12.sp)
            }

            Spacer(Modifier.height(8.dp))

            val quickButtons = listOf(
                "-1%" to 0.99,
                "-0.5%" to 0.995,
                "Live" to 1.0,
                "+0.5%" to 1.005,
                "+1%" to 1.01
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                quickButtons.forEach { (label, mult) ->
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .background(Color(0xFF2A3138), RoundedCornerShape(10.dp))
                            .clickable {
                                if (current > 0.0) {
                                    priceError = null
                                    val v = current * mult
                                    text = "%.${market.decimals}f".format(v)
                                }
                            }
                            .padding(vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(label, color = Color(0xFFB0B0B0), fontSize = 11.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
            if (liveVwap > 0.0) {
                Spacer(Modifier.height(6.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1F262E), RoundedCornerShape(10.dp))
                        .clickable {
                            priceError = null
                            text = "%.${market.decimals}f".format(liveVwap)
                        }
                        .padding(vertical = 7.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "Fill Static Snapshot of VWAP ($${fmtPrice(market, liveVwap)})",
                        color = Color(0xFFF7A600),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // Trigger Condition Selector (Multi-Select toggle)
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Entry Confirmations", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text("Select as many as you want", color = Color(0xFF82B1FF), fontSize = 12.sp)
        }
        Spacer(Modifier.height(6.dp))

        val triggerOptions = listOf(
            TriggerDetector.COND_CROSS to "Cross / Touch",
            TriggerDetector.COND_PINBAR_BULL to "Bullish Pin Bar",
            TriggerDetector.COND_PINBAR_BEAR to "Bearish Pin Bar",
            TriggerDetector.COND_ENGULF_BULL to "Bullish Engulfing",
            TriggerDetector.COND_ENGULF_BEAR to "Bearish Engulfing",
            TriggerDetector.COND_RETEST_BOUNCE to "Retest Bounce",
            TriggerDetector.COND_RETEST_REJECT to "Retest Reject"
        )

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            triggerOptions.forEach { (cond, label) ->
                val isSelected = cond in selectedTriggers
                Box(
                    modifier = Modifier
                        .background(
                            if (isSelected) Color(0xFF2962FF) else Color(0xFF2A3138),
                            RoundedCornerShape(16.dp)
                        )
                        .clickable {
                            selectedTriggers = if (isSelected) {
                                if (selectedTriggers.size > 1) selectedTriggers - cond else selectedTriggers
                            } else {
                                selectedTriggers + cond
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (isSelected) "✓ $label" else label,
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .background(Color(0xFF1A2E25), RoundedCornerShape(10.dp))
                    .clickable {
                        selectedTriggers = setOf(
                            TriggerDetector.COND_PINBAR_BULL,
                            TriggerDetector.COND_ENGULF_BULL,
                            TriggerDetector.COND_RETEST_BOUNCE
                        )
                    }
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("+ All Bullish Set", color = Color(0xFF0ECB81), fontSize = 11.sp, fontWeight = FontWeight.Medium)
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .background(Color(0xFF2E1A1E), RoundedCornerShape(10.dp))
                    .clickable {
                        selectedTriggers = setOf(
                            TriggerDetector.COND_PINBAR_BEAR,
                            TriggerDetector.COND_ENGULF_BEAR,
                            TriggerDetector.COND_RETEST_REJECT
                        )
                    }
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("+ All Bearish Set", color = Color(0xFFF6465D), fontSize = 11.sp, fontWeight = FontWeight.Medium)
            }
        }

        // Timeframe selector (Multi-Select toggle for candle confirmations)
        val hasCandleTriggers = selectedTriggers.any { it != TriggerDetector.COND_CROSS }
        if (hasCandleTriggers) {
            Spacer(Modifier.height(12.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Candle Timeframes", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text("Select multiple timeframes", color = Color(0xFFF7A600), fontSize = 12.sp)
            }
            Spacer(Modifier.height(6.dp))
            val tfOptions = listOf("5" to "5m", "15" to "15m", "60" to "1h", "240" to "4h")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                tfOptions.forEach { (tfVal, tfLabel) ->
                    val isSelected = tfVal in selectedTfs
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .background(
                                if (isSelected) Color(0xFFF7A600) else Color(0xFF2A3138),
                                RoundedCornerShape(16.dp)
                            )
                            .clickable {
                                selectedTfs = if (isSelected) {
                                    if (selectedTfs.size > 1) selectedTfs - tfVal else selectedTfs
                                } else {
                                    selectedTfs + tfVal
                                }
                            }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (isSelected) "✓ $tfLabel" else tfLabel,
                            color = if (isSelected) Color.Black else Color.White,
                            fontSize = 12.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                        )
                    }
                }
            }
        }

        // Dynamic Multi-Trigger Status Badge
        Spacer(Modifier.height(10.dp))
        val candleConds = selectedTriggers.filter { it != TriggerDetector.COND_CROSS }
        val hasCross = TriggerDetector.COND_CROSS in selectedTriggers
        val totalCombos = (candleConds.size * (if (hasCandleTriggers) selectedTfs.size else 1)) + (if (hasCross) 1 else 0)
        val sortedTfs = selectedTfs.mapNotNull { it.toIntOrNull() }.sorted()
            .joinToString(", ") { TriggerDetector.formatTimeframe(it.toString()) }
        val condSummary = selectedTriggers.sorted().joinToString(" + ") {
            when (it) {
                TriggerDetector.COND_CROSS -> "Cross"
                TriggerDetector.COND_PINBAR_BULL -> "BullPin"
                TriggerDetector.COND_PINBAR_BEAR -> "BearPin"
                TriggerDetector.COND_ENGULF_BULL -> "BullEngulf"
                TriggerDetector.COND_ENGULF_BEAR -> "BearEngulf"
                TriggerDetector.COND_RETEST_BOUNCE -> "Bounce"
                TriggerDetector.COND_RETEST_REJECT -> "Reject"
                TriggerDetector.COND_PINBAR -> "PinBar"
                TriggerDetector.COND_ENGULFING -> "Engulf"
                TriggerDetector.COND_RETEST -> "Retest"
                TriggerDetector.COND_ANY_TRIGGER -> "AnyPattern"
                else -> it
            }
        }

        val targetLabel = if (isVwap) "Dynamic VWAP" else "Level"
        val summaryText = if (totalCombos > 1) {
            "⚡ $totalCombos-in-1 at $targetLabel: $condSummary" + if (candleConds.isNotEmpty()) " on [$sortedTfs]" else ""
        } else {
            "Alert at $targetLabel: $condSummary" + if (candleConds.isNotEmpty()) " on [$sortedTfs]" else ""
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(if (totalCombos > 1) Color(0xFF182333) else Color(0xFF1E2329), RoundedCornerShape(8.dp))
                .border(1.dp, if (totalCombos > 1) Color(0xFF2962FF) else Color.Transparent, RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Text(
                summaryText,
                color = if (totalCombos > 1) Color(0xFF82B1FF) else Color(0xFFB0B0B0),
                fontSize = 12.sp,
                fontWeight = if (totalCombos > 1) FontWeight.Bold else FontWeight.Normal
            )
            if (totalCombos > 1) {
                Text(
                    "Triggers immediately when ANY selected confirmation hits on ANY chosen timeframe.",
                    color = Color(0xFF90A4AE),
                    fontSize = 11.sp
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        // Alert Type Chips
        Text("Alert Type", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("ENTRY", "SL", "TP", "LEVEL", "CUSTOM").forEach { type ->
                val isSelected = selectedType == type
                val chipColor = when (type) {
                    "SL" -> Color(0xFFF6465D)
                    "TP" -> Color(0xFF0ECB81)
                    "ENTRY" -> Color(0xFF2962FF)
                    "LEVEL" -> Color(0xFFF7A600)
                    else -> Color(0xFFAB47BC)
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .background(
                            if (isSelected) chipColor else Color(0xFF2A3138),
                            RoundedCornerShape(16.dp)
                        )
                        .clickable { selectedType = type }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        type,
                        color = if (isSelected) (if (type == "SL" || type == "ENTRY") Color.White else Color.Black) else Color.White,
                        fontSize = 12.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
        }

        if (selectedType == "CUSTOM") {
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = customTypeText,
                onValueChange = { customTypeText = it.take(20) },
                label = { Text("Custom alert type name (e.g. BREAKOUT, RETEST)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(Modifier.height(14.dp))

        // Trigger Frequency
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Once" to true, "Every time" to false).forEach { (label, v) ->
                Button(
                    onClick = { once = v },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(20.dp),
                    colors = if (once == v) ButtonDefaults.buttonColors(containerColor = Color(0xFFF7A600), contentColor = Color.Black)
                    else ButtonDefaults.buttonColors(containerColor = Color(0xFF2A3138), contentColor = Color.White)
                ) { Text(label, fontSize = 13.sp) }
            }
        }
        Text(
            if (once) "Rings once, auto-deletes on dismiss." else "Rings on every trigger until you delete it.",
            color = Color(0xFF9E9E9E), fontSize = 12.sp
        )

        Spacer(Modifier.height(14.dp))

        // Ringtone Info & Override
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f)) {
                Text("Ringtone", color = Color(0xFF9E9E9E), fontSize = 12.sp)
                Text(displayToneName, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(
                    onClick = { pickCustomTone.launch("audio/*") },
                    shape = RoundedCornerShape(20.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A3138), contentColor = Color.White)
                ) { Text("Override", fontSize = 12.sp) }

                if (customToneUri != null) {
                    IconButton(onClick = { customToneUri = null; customToneName = null }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Reset to default", tint = Color(0xFFF7A600))
                    }
                }
            }
        }

        Spacer(Modifier.height(20.dp))

        Button(
            onClick = {
                val target = if (isVwap) -1.0 else text.toDoubleOrNull()
                if (target == null || (!isVwap && target <= 0.0)) {
                    priceError = "Enter a valid price greater than 0"
                    return@Button
                }
                val trigStr = selectedTriggers.sorted().joinToString(",")
                val tfStr = selectedTfs.mapNotNull { it.toIntOrNull() }.sorted().joinToString(",")
                onSave(target, customToneUri?.toString(), once, effectiveType, trigStr, tfStr)
            },
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(26.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF7A600), contentColor = Color.Black)
        ) {
            Text(
                if (initialAlert != null) "Update Alert" else "Save Alert",
                fontWeight = FontWeight.Bold, fontSize = 15.sp
            )
        }

        if (onDelete != null) {
            Spacer(Modifier.height(8.dp))
            TextButton(
                onClick = onDelete,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Delete Alert", color = Color(0xFFF6465D), fontSize = 14.sp)
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SoundSettingsSheet(
    refreshKey: Int,
    onPickAudioForKey: (String) -> Unit,
    onSoundChanged: () -> Unit,
    onClose: () -> Unit
) {
    val ctx = LocalContext.current
    val isAnyPlaying = RingtonePlayer.isPlaying

    Column(Modifier.fillMaxWidth().padding(20.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Alert Sound Settings", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(
                    "Configure tones per alert type. Saved permanently.",
                    color = Color(0xFF9E9E9E), fontSize = 12.sp
                )
            }
            if (isAnyPlaying) {
                Button(
                    onClick = { RingtonePlayer.stop(ctx) },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF6465D), contentColor = Color.White)
                ) {
                    Text("⏹ Stop Sound", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        LazyColumn(Modifier.weight(1f, fill = false)) {
            item {
                SoundItemRow(
                    tag = SoundSettings.KEY_UNIVERSAL,
                    title = "Universal Ringtone",
                    subtitle = "Used when no type-specific sound is configured",
                    currentLabel = SoundSettings.label(ctx),
                    badgeColor = Color(0xFFF7A600),
                    isCustom = SoundSettings.getSoundUri(ctx, SoundSettings.KEY_UNIVERSAL) != null,
                    isPlaying = RingtonePlayer.isPlaying && RingtonePlayer.activeTag == SoundSettings.KEY_UNIVERSAL,
                    onPick = { onPickAudioForKey(SoundSettings.KEY_UNIVERSAL) },
                    onReset = {
                        SoundSettings.clearSound(ctx, SoundSettings.KEY_UNIVERSAL)
                        RingtonePlayer.stop(ctx)
                        onSoundChanged()
                    },
                    onTogglePlay = {
                        val uri = SoundSettings.getSoundUri(ctx, SoundSettings.KEY_UNIVERSAL)
                        RingtonePlayer.testPlay(ctx, uri, SoundSettings.KEY_UNIVERSAL)
                    }
                )
                HorizontalDivider(color = Color.White.copy(alpha = 0.08f), thickness = 1.dp, modifier = Modifier.padding(vertical = 10.dp))
            }

            item {
                Text("Sounds by Alert Type", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(8.dp))
            }

            val typeConfigs = listOf(
                Triple("SL", "Stop Loss alert", Color(0xFFF6465D)),
                Triple("TP", "Take Profit alert", Color(0xFF0ECB81)),
                Triple("ENTRY", "Entry trigger", Color(0xFF2962FF)),
                Triple("LEVEL", "Key Level crossed", Color(0xFFF7A600))
            )

            items(typeConfigs, key = { it.first }) { (type, desc, color) ->
                val key = SoundSettings.keyForType(type)
                val uri = SoundSettings.getSoundUri(ctx, key)
                val label = SoundSettings.getSoundLabel(ctx, key)
                val isThisPlaying = RingtonePlayer.isPlaying && RingtonePlayer.activeTag == key

                SoundItemRow(
                    tag = key,
                    title = "$type Alert",
                    subtitle = desc,
                    currentLabel = label,
                    badgeColor = color,
                    isCustom = uri != null,
                    isPlaying = isThisPlaying,
                    onPick = { onPickAudioForKey(key) },
                    onReset = {
                        SoundSettings.clearSound(ctx, key)
                        RingtonePlayer.stop(ctx)
                        onSoundChanged()
                    },
                    onTogglePlay = {
                        val testUri = uri ?: SoundSettings.getSoundUri(ctx, SoundSettings.KEY_UNIVERSAL)
                        RingtonePlayer.testPlay(ctx, testUri, key)
                    }
                )
                Spacer(Modifier.height(10.dp))
            }
        }

        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { RingtonePlayer.stop(ctx) },
                modifier = Modifier.weight(1f).height(48.dp),
                shape = RoundedCornerShape(24.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isAnyPlaying) Color(0xFFF6465D) else Color(0xFF2A3138),
                    contentColor = Color.White
                )
            ) {
                Text(if (isAnyPlaying) "⏹ Stop Sound" else "Stop Audio", fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }

            Button(
                onClick = onClose,
                modifier = Modifier.weight(1f).height(48.dp),
                shape = RoundedCornerShape(24.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF7A600), contentColor = Color.Black)
            ) {
                Text("Done", fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SoundItemRow(
    tag: String,
    title: String,
    subtitle: String,
    currentLabel: String,
    badgeColor: Color,
    isCustom: Boolean,
    isPlaying: Boolean,
    onPick: () -> Unit,
    onReset: () -> Unit,
    onTogglePlay: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().background(Color(0xFF14181D), RoundedCornerShape(12.dp)).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    modifier = Modifier.size(8.dp).background(badgeColor, CircleShape)
                )
                Text(title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
            Text(currentLabel, color = if (isCustom) badgeColor else Color(0xFFB0B0B0), fontSize = 13.sp, maxLines = 1)
            Text(subtitle, color = Color(0xFF6E6E6E), fontSize = 11.sp, maxLines = 1)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = onTogglePlay,
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isPlaying) Color(0xFFF6465D) else Color(0xFF2A3138),
                    contentColor = Color.White
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(if (isPlaying) "⏹ Stop" else "▶ Test", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }

            Button(
                onClick = onPick,
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A3138), contentColor = Color.White),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
            ) { Text("Set", fontSize = 12.sp) }

            if (isCustom) {
                IconButton(onClick = onReset, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "Reset to default", tint = Color(0xFF9E9E9E))
                }
            }
        }
    }
}

@Composable
private fun TestRingSheet(
    quotes: Map<String, Feed.Quote>,
    onSelect: (Market) -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(20.dp)) {
        Text("Test Ring Alert", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(
            "Select an asset to test the emergency alert screen and TradingView chart links.",
            color = Color(0xFF9E9E9E), fontSize = 13.sp
        )
        Spacer(Modifier.height(16.dp))

        MARKETS.forEach { m ->
            val q = quotes[m.id]
            val priceStr = if (q != null && q.last > 0) "$${fmtPrice(m, q.last)}" else "—"

            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1E2329), RoundedCornerShape(14.dp))
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .background(Color(m.badgeBg), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(m.badge, color = Color(m.badgeFg), fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                    Column {
                        Text(m.label, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text(m.desc, color = Color(0xFF9E9E9E), fontSize = 12.sp)
                        Text(priceStr, color = Color(0xFF0ECB81), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                }

                Button(
                    onClick = { onSelect(m) },
                    shape = RoundedCornerShape(20.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF7A600), contentColor = Color.Black)
                ) {
                    Text("🔔 Test", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** Keys of permissions currently missing. Empty = all good. */
private fun missingPerms(ctx: Context): List<String> {
    val out = mutableListOf<String>()
    val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
    if (nm != null && !nm.areNotificationsEnabled()) out += "notifications"
    if (!android.provider.Settings.canDrawOverlays(ctx)) out += "overlay"
    val pm = ctx.getSystemService(android.os.PowerManager::class.java)
    if (pm != null && !pm.isIgnoringBatteryOptimizations(ctx.packageName)) out += "battery"
    if (Build.VERSION.SDK_INT >= 34 && nm != null && !nm.canUseFullScreenIntent()) out += "fullscreen"
    return out
}

@Composable
private fun PermSheet(
    missing: List<String>,
    canInstallUpdates: Boolean,
    onGrantNotifications: () -> Unit,
    onGrantOverlay: () -> Unit,
    onGrantBattery: () -> Unit,
    onGrantFullscreen: () -> Unit,
    onGrantUnknownApps: () -> Unit,
    onAutostart: () -> Unit,
    backupFeedback: String?,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit
) {
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(20.dp)
    ) {
        Text("Settings & Permissions", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(4.dp))
        Text(
            "Alerts can only wake you if Android lets the app run. Grant everything below.",
            color = Color(0xFF9E9E9E), fontSize = 13.sp
        )
        Spacer(Modifier.height(12.dp))
        PermRow("Notifications", "Show alert banners on lock screen.", missing.contains("notifications"), onGrantNotifications)
        PermRow("Display over other apps", "Pop the call-style alarm over anything.", missing.contains("overlay"), onGrantOverlay)
        PermRow("Ignore battery optimization", "Keep watching price with screen off.", missing.contains("battery"), onGrantBattery)
        if (Build.VERSION.SDK_INT >= 34) {
            PermRow("Full-screen alerts", "Android 14+ toggle for lock-screen alarms.", missing.contains("fullscreen"), onGrantFullscreen)
        }
        PermRow("Install unknown apps", "Allow in-app APK self-updates.", !canInstallUpdates, onGrantUnknownApps)
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = onAutostart,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A3138), contentColor = Color.White)
        ) { Text("Autostart help (vivo / Xiaomi / Samsung)", fontSize = 13.sp) }

        HorizontalDivider(color = Color.White.copy(alpha = 0.08f), thickness = 1.dp, modifier = Modifier.padding(vertical = 14.dp))

        Text("Local Alert Backup", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(4.dp))
        Text(
            "Alerts stay stored locally across updates. Export or restore a JSON backup file anytime.",
            color = Color(0xFF9E9E9E), fontSize = 12.sp
        )
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onExportBackup,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A3138), contentColor = Color.White)
            ) { Text("Export JSON", fontSize = 13.sp) }
            Button(
                onClick = onImportBackup,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF7A600), contentColor = Color.Black)
            ) { Text("Restore JSON", fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
        }
        if (backupFeedback != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                backupFeedback,
                color = if (backupFeedback.startsWith("✓")) Color(0xFF0ECB81) else Color(0xFFF6465D),
                fontSize = 12.sp
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun PermRow(title: String, desc: String, needed: Boolean, onGrant: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Text(
                    if (needed) "NEEDED" else "OK",
                    color = if (needed) Color(0xFFF7A600) else Color(0xFF0ECB81), fontSize = 12.sp
                )
            }
            Text(desc, color = Color(0xFF9E9E9E), fontSize = 13.sp)
        }
        if (needed) {
            Button(
                onClick = onGrant,
                shape = RoundedCornerShape(20.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF7A600), contentColor = Color.Black)
            ) { Text("Grant", fontSize = 13.sp) }
        }
    }
}

@Composable
private fun SyncSheet(
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    var code by remember { mutableStateOf(SyncManager.getSyncCode(ctx)) }
    var localUrl by remember { mutableStateOf(SyncManager.getLocalUrl(ctx)) }
    var statusText by remember { mutableStateOf(SyncManager.getLastStatus(ctx)) }
    var isSyncing by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .padding(horizontal = 20.dp, vertical = 16.dp)
            .navigationBarsPadding()
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("📱 ⮂ 💻  Device Sync", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A3138), contentColor = Color.White),
                shape = RoundedCornerShape(12.dp)
            ) { Text("Close", fontSize = 12.sp) }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Sync alerts bidirectionally between your phone and PC.",
            color = Color(0xFF9E9E9E), fontSize = 13.sp
        )
        Spacer(Modifier.height(14.dp))

        // Card 1: Cloud Sync (Works Anywhere)
        Column(
            Modifier
                .fillMaxWidth()
                .background(Color(0xFF1A2027), RoundedCornerShape(12.dp))
                .padding(14.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("☁️ Cloud Sync (Anywhere)", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Box(
                    Modifier
                        .background(Color(0xFF182333), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text("4G / 5G / Wi-Fi", color = Color(0xFF82B1FF), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Enter the same Sync Code as on your PC app:",
                color = Color(0xFFB0B0B0), fontSize = 12.sp
            )
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = code,
                onValueChange = { code = it },
                label = { Text("Sync Code") },
                placeholder = { Text("e.g. btcalert-xxxxxx") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = ClipData.newPlainText("SyncCode", code.trim())
                        cb.setPrimaryClip(clip)
                        feedback = "✓ Copied Sync Code!"
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A3138), contentColor = Color.White),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("📋 Copy", fontSize = 12.sp)
                }
                Button(
                    onClick = {
                        val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val paste = cb.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
                        if (paste.isNotEmpty()) {
                            code = paste.trim()
                            feedback = "✓ Pasted Sync Code!"
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A3138), contentColor = Color.White),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("📋 Paste", fontSize = 12.sp)
                }
            }
            if (feedback.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(feedback, color = Color(0xFF0ECB81), fontSize = 11.sp)
            }
        }

        Spacer(Modifier.height(12.dp))

        // Card 2: Local Wi-Fi (Direct LAN)
        Column(
            Modifier
                .fillMaxWidth()
                .background(Color(0xFF1A2027), RoundedCornerShape(12.dp))
                .padding(14.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("📡 Local Wi-Fi (Direct LAN)", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Box(
                    Modifier
                        .background(Color(0xFF1F2833), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text("Optional", color = Color(0xFF0ECB81), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "PC Local URL (e.g. http://192.168.0.101:8388):",
                color = Color(0xFFB0B0B0), fontSize = 12.sp
            )
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = localUrl,
                onValueChange = { localUrl = it },
                label = { Text("PC Local URL (optional)") },
                placeholder = { Text("http://192.168.x.x:8388") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(Modifier.height(10.dp))
        Text(
            "● Status: $statusText",
            color = Color(0xFF9E9E9E), fontSize = 12.sp
        )
        Spacer(Modifier.height(16.dp))

        // Actions
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = {
                    SyncManager.setSyncCode(ctx, code)
                    SyncManager.setLocalUrl(ctx, localUrl)
                    isSyncing = true
                    statusText = "Syncing..."
                    scope.launch(Dispatchers.IO) {
                        val db = AlertDb.get(ctx)
                        SyncManager.syncNow(ctx, db)
                        withContext(Dispatchers.Main) {
                            statusText = SyncManager.getLastStatus(ctx)
                            isSyncing = false
                            feedback = "✓ Synced with PC!"
                        }
                    }
                },
                enabled = !isSyncing,
                modifier = Modifier.weight(1f).height(44.dp),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0ECB81), contentColor = Color.Black)
            ) {
                Text(if (isSyncing) "Syncing…" else "🔄 Sync Now", fontWeight = FontWeight.Bold)
            }

            Button(
                onClick = {
                    SyncManager.setSyncCode(ctx, code)
                    SyncManager.setLocalUrl(ctx, localUrl)
                    scope.launch(Dispatchers.IO) {
                        val db = AlertDb.get(ctx)
                        SyncManager.syncNow(ctx, db)
                    }
                    onDismiss()
                },
                modifier = Modifier.weight(1f).height(44.dp),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A3138), contentColor = Color.White)
            ) {
                Text("Save & Close")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TradeApiSheet(
    onStatusUpdated: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(BybitTradeSync.isEnabled(ctx)) }
    var provider by remember { mutableStateOf(BybitTradeSync.getProvider(ctx)) }
    var apiKey by remember { mutableStateOf(BybitTradeSync.getApiKey(ctx)) }
    var apiSecret by remember { mutableStateOf(BybitTradeSync.getApiSecret(ctx)) }
    var passphrase by remember { mutableStateOf(BybitTradeSync.getPassphrase(ctx)) }
    var webhookTarget by remember { mutableStateOf(BybitTradeSync.getWebhookTarget(ctx)) }
    var showSecret by remember { mutableStateOf(false) }
    var useTestnet by remember { mutableStateOf(BybitTradeSync.isTestnet(ctx)) }
    var contractMode by remember { mutableStateOf(BybitTradeSync.getContractMode(ctx)) }
    var autoClean by remember { mutableStateOf(BybitTradeSync.isAutoClean(ctx)) }
    var statusText by remember { mutableStateOf(BybitTradeSync.getStatus(ctx)) }
    var isOk by remember { mutableStateOf(statusText.startsWith("Live") || statusText.startsWith("Connected")) }
    var testing by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 14.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("🔑 Auto Trade SL/TP Alerts", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Switch(checked = enabled, onCheckedChange = { enabled = it })
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Automatically places SL & TP alerts when you open a trade on your exchange or broker.",
            color = Color(0xFF9E9E9E),
            fontSize = 12.sp
        )

        Spacer(Modifier.height(10.dp))
        Text("Exchange / Source", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(6.dp))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            TradeProvider.entries.forEach { p ->
                val selected = provider == p
                Box(
                    modifier = Modifier
                        .background(if (selected) Color(0xFFF7A600) else Color(0xFF2A3138), RoundedCornerShape(12.dp))
                        .clickable { provider = p }
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                ) {
                    Text(
                        p.label,
                        color = if (selected) Color.Black else Color.White,
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF182333), RoundedCornerShape(10.dp))
                .border(1.dp, Color(0xFF2962FF), RoundedCornerShape(10.dp))
                .padding(10.dp)
        ) {
            Text(
                "${provider.keyHint}\nNo lock: tap any auto alert anytime to edit price, switch to VWAP, add triggers, or delete — your edits are never overwritten.",
                color = Color(0xFF9EC5FE),
                fontSize = 11.sp
            )
        }

        Spacer(Modifier.height(12.dp))
        if (provider.requiresKey) {
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                label = { Text("${provider.label} API Key (Read-Only)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = apiSecret,
                onValueChange = { apiSecret = it },
                label = { Text("${provider.label} API Secret") },
                singleLine = true,
                visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showSecret = !showSecret }) {
                        Text(if (showSecret) "Hide" else "Show", fontSize = 11.sp)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
            if (provider.requiresPassphrase) {
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text("OKX Passphrase") },
                    singleLine = true,
                    visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        } else {
            OutlinedTextField(
                value = webhookTarget,
                onValueChange = { webhookTarget = it },
                label = { Text("Secret ntfy Topic or Webhook JSON URL") },
                placeholder = { Text("e.g. my-trades-sltp-9482") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1A2027), RoundedCornerShape(8.dp))
                    .padding(10.dp)
            ) {
                Text(
                    "Works with MT4/MT5 Gold (XAUUSD), TradingView alerts, or any exchange script. POST JSON to https://ntfy.sh/<your-topic>:\n{\"symbol\":\"XAUUSD\",\"sl\":3620,\"tp\":3680,\"tradeId\":\"t1\"}",
                    color = Color(0xFFB0BEC5),
                    fontSize = 11.sp
                )
            }
        }

        if (provider == TradeProvider.BYBIT || provider == TradeProvider.BINANCE) {
            Spacer(Modifier.height(12.dp))
            Text("Contract Type", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val opts = if (provider == TradeProvider.BYBIT) {
                    listOf("INVERSE" to "BTCUSD Inverse", "LINEAR" to "BTCUSDT Linear", "BOTH" to "Both")
                } else {
                    listOf("LINEAR" to "USD-M Futures", "INVERSE" to "Coin-M Futures", "BOTH" to "Both")
                }
                opts.forEach { (mode, label) ->
                    val selected = contractMode == mode
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .background(if (selected) Color(0xFFF7A600) else Color(0xFF2A3138), RoundedCornerShape(12.dp))
                            .clickable { contractMode = mode }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            label,
                            color = if (selected) Color.Black else Color.White,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        if (provider.supportsTestnet) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Use ${provider.label} Testnet / Demo", color = Color(0xFFB0B0B0), fontSize = 13.sp)
                Switch(checked = useTestnet, onCheckedChange = { useTestnet = it })
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Auto-remove untouched alerts on trade close", color = Color(0xFFB0B0B0), fontSize = 13.sp)
            Switch(checked = autoClean, onCheckedChange = { autoClean = it })
        }

        Spacer(Modifier.height(8.dp))
        Text(
            "● Status: $statusText",
            color = if (isOk) Color(0xFF0ECB81) else Color(0xFF9E9E9E),
            fontSize = 12.sp
        )

        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = {
                    BybitTradeSync.saveConfig(
                        ctx = ctx,
                        enabled = enabled,
                        provider = provider,
                        apiKey = apiKey,
                        apiSecret = apiSecret,
                        passphrase = passphrase,
                        webhookTarget = webhookTarget,
                        testnet = useTestnet,
                        contractMode = contractMode,
                        autoClean = autoClean
                    )
                    testing = true
                    statusText = "Checking ${provider.label}…"
                    scope.launch {
                        val res = BybitTradeSync.syncNow(ctx, AlertDb.get(ctx), forceTest = true)
                        res.fold(
                            onSuccess = { msg ->
                                statusText = msg
                                isOk = true
                                onStatusUpdated(msg)
                            },
                            onFailure = { err ->
                                statusText = err.message ?: "Failed"
                                isOk = false
                                onStatusUpdated(statusText)
                            }
                        )
                        testing = false
                    }
                },
                enabled = !testing,
                modifier = Modifier.weight(1f).height(46.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0ECB81), contentColor = Color.Black)
            ) {
                Text(if (testing) "Checking…" else "Test & Sync", fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
            Button(
                onClick = {
                    BybitTradeSync.saveConfig(
                        ctx = ctx,
                        enabled = enabled,
                        provider = provider,
                        apiKey = apiKey,
                        apiSecret = apiSecret,
                        passphrase = passphrase,
                        webhookTarget = webhookTarget,
                        testnet = useTestnet,
                        contractMode = contractMode,
                        autoClean = autoClean
                    )
                    scope.launch {
                        if (enabled) {
                            BybitTradeSync.syncNow(ctx, AlertDb.get(ctx))
                        }
                        withContext(Dispatchers.Main) {
                            onStatusUpdated(BybitTradeSync.getStatus(ctx))
                            onDismiss()
                        }
                    }
                },
                modifier = Modifier.weight(1f).height(46.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF7A600), contentColor = Color.Black)
            ) {
                Text("Save & Close", fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun WebhookAlertsSheet(
    onStatusUpdated: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var enabled by remember { mutableStateOf(WebhookAlertClient.isEnabled(ctx)) }
    var target by remember { mutableStateOf(WebhookAlertClient.ensureDefaultTopic(ctx)) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    var recentAlerts by remember { mutableStateOf(WebhookAlertClient.getRecentAlerts(ctx)) }
    var liveStatus by remember { mutableStateOf(WebhookAlertClient.getLastStatus(ctx)) }

    LaunchedEffect(Unit) {
        while (true) {
            recentAlerts = WebhookAlertClient.getRecentAlerts(ctx)
            liveStatus = WebhookAlertClient.getLastStatus(ctx)
            delay(2_000)
        }
    }

    val fullWebhookUrl = WebhookAlertClient.displayWebhookPostUrl(target)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Chart Webhook Alerts", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(
                    "Chart alerts stay on Pravex/TradingView and ring here automatically as soon as they trigger.",
                    color = Color(0xFF9E9E9E),
                    fontSize = 12.sp
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = { next ->
                    enabled = next
                    WebhookAlertClient.saveSettings(ctx, enabled = next, target = target)
                    liveStatus = WebhookAlertClient.getLastStatus(ctx)
                    onStatusUpdated(liveStatus)
                    if (next) PriceMonitorService.triggerWebhookPoll(ctx)
                }
            )
        }

        Text(
            "Status: $liveStatus",
            color = when {
                liveStatus.startsWith("Last:") || liveStatus.startsWith("Listening") -> Color(0xFF0ECB81)
                liveStatus.startsWith("Net error") || liveStatus.startsWith("HTTP ") -> Color(0xFFF6465D)
                else -> Color(0xFF9E9E9E)
            },
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold
        )

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = target,
                onValueChange = {
                    target = it
                    copied = false
                },
                label = { Text("Secret ntfy Topic or Webhook URL") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = {
                    target = WebhookAlertClient.generateNewTopic()
                    copied = false
                    if (enabled) {
                        WebhookAlertClient.saveSettings(ctx, enabled = true, target = target)
                        liveStatus = WebhookAlertClient.getLastStatus(ctx)
                        onStatusUpdated(liveStatus)
                        PriceMonitorService.triggerWebhookPoll(ctx)
                    }
                },
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A3138), contentColor = Color.White),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 14.dp)
            ) {
                Text("New", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        if (fullWebhookUrl.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1E2329), RoundedCornerShape(10.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "Paste this URL into Pravex / TradingView Webhook:",
                    color = Color(0xFF9E9E9E),
                    fontSize = 11.sp
                )
                Text(
                    fullWebhookUrl,
                    color = Color(0xFF82B1FF),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Button(
                    onClick = {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Webhook URL", fullWebhookUrl))
                        copied = true
                    },
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (copied) Color(0xFF0ECB81) else Color(0xFF2962FF),
                        contentColor = if (copied) Color.Black else Color.White
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text(if (copied) "✓ Copied URL" else "Copy Webhook URL", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF181C22), RoundedCornerShape(10.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text("Message Type → Ringtone Mapping", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Text("• target, tp, tp1, tp2, take profit → TP Ringtone", color = Color(0xFF0ECB81), fontSize = 11.sp)
            Text("• sl, stop loss, stop → SL Ringtone", color = Color(0xFFF6465D), fontSize = 11.sp)
            Text("• entry, enter → ENTRY Ringtone", color = Color(0xFF82B1FF), fontSize = 11.sp)
            Text("• Anything else → LEVEL Ringtone", color = Color(0xFFF7A600), fontSize = 11.sp)
            Text(
                "If a type has no custom ringtone set, it automatically uses your Universal Ringtone.",
                color = Color(0xFF9E9E9E),
                fontSize = 11.sp
            )
        }

        if (recentAlerts.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF181C22), RoundedCornerShape(10.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Recent Triggered Webhooks", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "Clear",
                        color = Color(0xFF9E9E9E),
                        fontSize = 11.sp,
                        modifier = Modifier.clickable {
                            WebhookAlertClient.clearRecentAlerts(ctx)
                            recentAlerts = emptyList()
                        }
                    )
                }
                recentAlerts.take(5).forEach { item ->
                    val badgeColor = when (item.alertType) {
                        "TP" -> Color(0xFF0ECB81)
                        "SL" -> Color(0xFFF6465D)
                        "ENTRY" -> Color(0xFF82B1FF)
                        else -> Color(0xFFF7A600)
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "[${item.alertType}] ${item.symbol}: ${item.message}",
                            color = badgeColor,
                            fontSize = 11.sp,
                            maxLines = 1,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            WebhookAlertClient.formatTime(item.timeMs),
                            color = Color(0xFF9E9E9E),
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }

        testResult?.let { msg ->
            Text(
                msg,
                color = if (msg.startsWith("✓")) Color(0xFF0ECB81) else Color(0xFFF6465D),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = {
                    if (testing) return@Button
                    testing = true
                    testResult = null
                    WebhookAlertClient.saveSettings(ctx, enabled = true, target = target)
                    enabled = true
                    scope.launch {
                        val res = WebhookAlertClient.sendTestWebhook(ctx)
                        if (res.isSuccess) {
                            PriceMonitorService.triggerWebhookPoll(ctx)
                        }
                        testing = false
                        testResult = res.fold(
                            onSuccess = { "✓ Test webhook sent! Alarm should ring right now." },
                            onFailure = { err -> "Failed: ${err.message}" }
                        )
                        liveStatus = WebhookAlertClient.getLastStatus(ctx)
                        onStatusUpdated(liveStatus)
                    }
                },
                modifier = Modifier.weight(1f).height(46.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A3138), contentColor = Color.White)
            ) {
                Text(if (testing) "Sending…" else "Send Test (TP)", fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
            Button(
                onClick = {
                    WebhookAlertClient.saveSettings(ctx, enabled = enabled, target = target)
                    val st = WebhookAlertClient.getLastStatus(ctx)
                    onStatusUpdated(st)
                    if (enabled) PriceMonitorService.triggerWebhookPoll(ctx)
                    onDismiss()
                },
                modifier = Modifier.weight(1f).height(46.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF7A600), contentColor = Color.Black)
            ) {
                Text("Save & Close", fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}
