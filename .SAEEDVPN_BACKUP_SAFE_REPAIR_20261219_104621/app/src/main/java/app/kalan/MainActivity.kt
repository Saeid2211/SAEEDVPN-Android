package app.kalan

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.pullrefresh.PullRefreshIndicator
import androidx.compose.material.pullrefresh.pullRefresh
import androidx.compose.material.pullrefresh.rememberPullRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private val vm by viewModels<VpnViewModel>()
    private val perm = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) vm.connect() else vm.fail("مجوز VPN داده نشد")
    }
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { vm.refreshPool() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        handleLink(intent)
        setContent {
            KalanTheme {
                Home(vm) { val i = VpnService.prepare(this); if (i == null) vm.connect() else perm.launch(i) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLink(intent)
    }

    /** vless:// vmess:// trojan:// ss:// hysteria2:// links opened from a browser or messenger open the "add server" dialog. */
    private fun handleLink(i: Intent?) {
        val d = i?.data ?: return
        if (d.scheme?.let { it in setOf("vless", "vmess", "trojan", "ss", "hysteria2", "hy2") } == true) vm.pendingLink.value = d.toString()
    }
}

private fun safeServerLabel(server: Server, exitCountry: String?): String {
    val code = (exitCountry?.takeIf { it.matches(Regex("^[A-Za-z]{2}$")) } ?: server.country)
        .uppercase()
    val countryName = when (code) {
        "IR" -> "ایران"; "US" -> "آمریکا"; "DE" -> "آلمان"; "NL" -> "هلند"
        "GB" -> "بریتانیا"; "FR" -> "فرانسه"; "TR" -> "ترکیه"; "RU" -> "روسیه"
        "JP" -> "ژاپن"; "SG" -> "سنگاپور"; "CA" -> "کانادا"; "FI" -> "فنلاند"
        "SE" -> "سوئد"; "CH" -> "سوئیس"; "PL" -> "لهستان"; "RO" -> "رومانی"
        "POOL" -> "استخر"; else -> "سرور"
    }
    val flag = when (code) {
        "IR" -> "🇮🇷"; "US" -> "🇺🇸"; "DE" -> "🇩🇪"; "NL" -> "🇳🇱"
        "GB" -> "🇬🇧"; "FR" -> "🇫🇷"; "TR" -> "🇹🇷"; "RU" -> "🇷🇺"
        "JP" -> "🇯🇵"; "SG" -> "🇸🇬"; "CA" -> "🇨🇦"; "FI" -> "🇫🇮"
        "SE" -> "🇸🇪"; "CH" -> "🇨🇭"; "PL" -> "🇵🇱"; "RO" -> "🇷🇴"
        else -> "🌐"
    }
    return "$flag $countryName · سرور ${server.id.take(6).uppercase()}"
}

private fun fmtSpeed(b: Long): String = when {
    b < 1024 -> "$b B/s"
    b < 1024 * 1024 -> "%.1f KB/s".format(b / 1024.0)
    else -> "%.2f MB/s".format(b / 1048576.0)
}

@OptIn(ExperimentalMaterialApi::class)
@Composable
fun Home(vm: VpnViewModel, requestConnect: () -> Unit) {
    val servers by vm.servers.collectAsStateWithLifecycle()
    val pings by vm.pings.collectAsStateWithLifecycle()
    val pinging by vm.pinging.collectAsStateWithLifecycle()
    val sel by vm.selectedId.collectAsStateWithLifecycle()
    val country by vm.country.collectAsStateWithLifecycle()
    val poolL by vm.pool.collectAsStateWithLifecycle()
    val backupL by vm.backup.collectAsStateWithLifecycle()
    val poolBusy by vm.poolBusy.collectAsStateWithLifecycle()
    val poolSource by vm.poolSource.collectAsStateWithLifecycle()
    val status by vm.status.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val since by vm.since.collectAsStateWithLifecycle()
    val upBps by Engine.up.collectAsStateWithLifecycle()
    val downBps by Engine.down.collectAsStateWithLifecycle()
    val activeId by Engine.active.collectAsStateWithLifecycle()
    val localMsMap by vm.localMs.collectAsStateWithLifecycle()
    val event by Engine.event.collectAsStateWithLifecycle()
    val tunnelResults by Engine.delays.collectAsStateWithLifecycle()
    val scoreMap by vm.scores.collectAsStateWithLifecycle()
    val speedResult by vm.speedResult.collectAsStateWithLifecycle()
    val speedBusy by vm.speedBusy.collectAsStateWithLifecycle()
    // SAEEDVPN_OPERATOR_RELATIVE_REAL_SPEED_V2
    val measuredSpeeds by Engine.speedByServer.collectAsStateWithLifecycle()
    val operatorMbps by Engine.operatorSpeedMbps.collectAsStateWithLifecycle()
    val speedCompareBusy by Engine.speedCompareBusy.collectAsStateWithLifecycle()
    val speedCompareDone by Engine.speedCompareDone.collectAsStateWithLifecycle()
    val speedCompareMessage by Engine.speedCompareMessage.collectAsStateWithLifecycle()
    val profile by vm.profile.collectAsStateWithLifecycle()
    val announce by vm.announce.collectAsStateWithLifecycle()
    val exitCountries by vm.exitCountries.collectAsStateWithLifecycle()
    val candL by vm.candFlow.collectAsStateWithLifecycle()
    val pendingLink by vm.pendingLink.collectAsStateWithLifecycle()
    val diag by vm.diag.collectAsStateWithLifecycle()
    val diagTitle by vm.diagTitle.collectAsStateWithLifecycle()
    val diagBusy by vm.diagBusy.collectAsStateWithLifecycle()
    val upTotal by Engine.upTotal.collectAsStateWithLifecycle()
    val downTotal by Engine.downTotal.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    var showAdd by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var showDiag by remember { mutableStateOf(false) }
    var diagLeak by remember { mutableStateOf(false) }
    var showSplit by remember { mutableStateOf(false) }
    var showStats by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    var showAllSpeedCandidates by remember { mutableStateOf(false) }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = try { ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } } catch (_: Exception) { null }
            if (text == null) vm.fail("خواندن فایل ممکن نشد") else vm.importPool(text)
        }
    }
    var elapsed by remember { mutableLongStateOf(0L) }

    LaunchedEffect(status, since) {
        while (status == Status.Connected) { elapsed = (System.currentTimeMillis() - since) / 1000; delay(1000) }
        if (status == Status.Disconnected) elapsed = 0
    }

    val accent = when (status) { Status.Connected -> K.Mint; Status.Connecting -> K.Amber; else -> K.Violet }
    // A server that completed a real in-tunnel test with <=0 is not shown as an active candidate.
    // Signed-backend approval and TCP reachability are not a live tunnel test.
    // Only a completed sing-box URL test may mark a node dead or active in this screen.
    val rejectedIds = tunnelResults.filterValues { it <= 0 }.keys
    val visibleServers = servers.filterNot { it.id in rejectedIds }
    val visiblePool = poolL.filterNot { it.id in rejectedIds }
    val visibleBackup = backupL.filterNot { it.id in rejectedIds }
    val visibleCandidates = candL.filterNot { it.id in rejectedIds }
    val current = (visibleServers + visiblePool + visibleBackup).firstOrNull { it.id == sel }
    fun fasterThanOperator(mbps: Double?): Boolean = mbps != null && operatorMbps > 0.0 &&
        mbps >= operatorMbps * 1.05 && mbps - operatorMbps >= 0.25
    val measuredPrimary = if (speedCompareDone) visiblePool.sortedByDescending { measuredSpeeds[it.id] ?: -1.0 } else visiblePool
    val measuredBackup = if (speedCompareDone) visibleBackup.sortedByDescending { measuredSpeeds[it.id] ?: -1.0 } else visibleBackup
    val fasterPrimary = measuredPrimary.filter { fasterThanOperator(measuredSpeeds[it.id]) }
    val fasterBackup = measuredBackup.filter { fasterThanOperator(measuredSpeeds[it.id]) }
    val hasFasterThanOperator = fasterPrimary.isNotEmpty() || fasterBackup.isNotEmpty()
    val primaryList = if (country == "POOL") {
        if (speedCompareDone && !showAllSpeedCandidates && hasFasterThanOperator) fasterPrimary else measuredPrimary
    } else emptyList()
    val backupList = if (country == "POOL") {
        if (speedCompareDone && !showAllSpeedCandidates && hasFasterThanOperator) fasterBackup else measuredBackup
    } else emptyList()
    val poolDisplayList = primaryList + backupList
    val list = if (country == "POOL") poolDisplayList
    else (visibleServers.filter { it.country == country } + (visiblePool + visibleBackup + visibleCandidates).filter { exitCountries[it.id] == country })
        .distinctBy { it.id }.sortedByDescending { measuredSpeeds[it.id] ?: -1.0 }
    val backupIds = visibleBackup.map { it.id }.toSet()
    val countryPrimaryList = if (country == "POOL") primaryList else list.filter { it.id !in backupIds }
    val countryBackupList = if (country == "POOL") backupList else list.filter { it.id in backupIds }
    val busy = pinging || poolBusy
    val refreshNow = {
        if (!speedCompareBusy) {
            showAllSpeedCandidates = false
            vm.clearOperatorSpeedResults()
            vm.refreshPool(reportEmpty = true)
            if (country != "POOL") vm.refreshPings()
        }
    }
    val pullRefreshState = rememberPullRefreshState(refreshing = busy, onRefresh = refreshNow)

    AuroraBackground(accent) {
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("SAEED", style = TextStyle(brush = K.Brand, fontSize = 26.sp, fontWeight = FontWeight.Black, letterSpacing = 4.sp))
                Text(" VPN", color = K.TextHi, fontSize = 26.sp, fontWeight = FontWeight.Light, letterSpacing = 4.sp)
                Spacer(Modifier.weight(1f))
                StatusPill(status, accent)
                Box {
                    TextButton(onClick = { menu = true }, colors = ButtonDefaults.textButtonColors(contentColor = K.Cyan)) { Text("منو") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("عیب‌یابی اتصال", color = K.TextHi) }, onClick = { menu = false; diagLeak = false; showDiag = true; vm.runDiagnostics(false) })
                        DropdownMenuItem(text = { Text("تست نشت (IP / DNS / IPv6)", color = K.TextHi) }, onClick = { menu = false; diagLeak = true; showDiag = true; vm.runDiagnostics(true) })
                        DropdownMenuItem(text = { Text("تقسیم ترافیک برنامه‌ها", color = K.TextHi) }, onClick = { menu = false; showSplit = true })
                        DropdownMenuItem(text = { Text("آمار مصرف", color = K.TextHi) }, onClick = { menu = false; showStats = true })
                        DropdownMenuItem(text = { Text("اشتراک استخر امضاشده", color = K.TextHi) }, onClick = {
                            menu = false
                            val f = vm.exportPool()
                            if (f == null) vm.fail("هنوز استخر تأییدشده‌ای برای اشتراک وجود ندارد") else {
                                val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
                                ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/octet-stream")
                                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "اشتراک استخر"))
                            }
                        })
                        DropdownMenuItem(text = { Text("وارد کردن استخر از فایل", color = K.TextHi) }, onClick = { menu = false; importLauncher.launch(arrayOf("*/*")) })
                        DropdownMenuItem(text = { Text("درباره و مجوزها", color = K.TextHi) }, onClick = { menu = false; showAbout = true })
                    }
                }
            }
            announce?.let { ann ->
                val cur = remember { try { PackageInfoCompat.getLongVersionCode(ctx.packageManager.getPackageInfo(ctx.packageName, 0)).toInt() } catch (_: Exception) { 0 } }
                ann.messages.take(2).forEach { Banner(it) }
                if (ann.latest > cur) Banner("نسخه جدید موجود است" + (if (ann.notes.isNotBlank()) ": " + ann.notes else ""),
                    if (ann.url.startsWith("https://")) "دریافت" else null) { openUrl(ctx, ann.url) }
            }

            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                ConnectButton(status, accent) { if (status != Status.Disconnected) vm.disconnect() else requestConnect() }
                AnimatedVisibility(status == Status.Connected) {
                    Text("%02d:%02d:%02d".format(elapsed / 3600, elapsed % 3600 / 60, elapsed % 60),
                        color = K.TextHi, fontSize = 30.sp, fontWeight = FontWeight.Light, letterSpacing = 2.sp)
                }
                AnimatedVisibility(status == Status.Connected) {
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("↓ " + fmtSpeed(downBps), color = K.Mint, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text("↑ " + fmtSpeed(upBps), color = K.Cyan, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        val live = activeId?.let { pings[it] } ?: -1
                        if (live > 0) Text("$live ms", color = K.Amber, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                val shown = if (status == Status.Connected) (servers + poolL + backupL).firstOrNull { it.id == activeId } ?: current else current
                val label = when {
                    shown != null -> "${safeServerLabel(shown, exitCountries[shown.id])} · ${shown.protocol}"
                    sel == null || sel == AUTO_ID -> "خودکار · سریع‌ترین سرور استخر"
                    else -> "سروری انتخاب نشده"
                }
                Text(label, color = K.TextLo, fontSize = 13.sp)
                event?.let { Text(it, color = K.Amber, fontSize = 12.sp) }
                if (status == Status.Connected) {
                    TextButton(
                        onClick = { vm.speedTest() }, enabled = !speedBusy,
                        colors = ButtonDefaults.textButtonColors(contentColor = K.Cyan)
                    ) {
                        Text(if (speedBusy) "در حال تست سرعت…" else speedResult?.let { "سرعت واقعی: $it  ·  تست دوباره" } ?: "تست سرعت واقعی")
                    }
                }
            }
            Spacer(Modifier.height(16.dp))

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                COUNTRIES.forEach { c -> CountryPill(c.flag, c.name, country == c.code, Modifier.weight(1f)) { vm.setCountry(c.code) } }
                CountryPill("⚡", "استخر", country == "POOL", Modifier.weight(1f), K.Cyan) { vm.setCountry("POOL") }
            }

            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("سرورها", color = K.TextHi, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                val tc = ButtonDefaults.textButtonColors(contentColor = K.Cyan)
                TextButton(onClick = { vm.select(AUTO_ID); vm.setCountry("POOL") }, colors = tc) { Text("خودکار") }
                TextButton(onClick = refreshNow, enabled = !busy && !speedCompareBusy && status != Status.Connecting, colors = tc) {
                    Text(if (busy) "در حال دریافت…" else "تازه‌سازی")
                }
                TextButton(onClick = { showAdd = true }, colors = tc) { Text("+ افزودن") }
            }
            if (country == "POOL") {
                Column(Modifier.fillMaxWidth().padding(top = 2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            if (operatorMbps > 0.0) Text("اینترنت مستقیم اپراتور: %.1f Mbps".format(operatorMbps), color = K.Amber, fontSize = 11.sp)
                            Text(speedCompareMessage ?: "پس از اتصال خودکار، سرعت هر سرور با همین اینترنت و دانلود واقعی سنجیده می‌شود.",
                                color = K.TextLo, fontSize = 10.sp, maxLines = 7)
                        }
                        TextButton(onClick = { showAllSpeedCandidates = !showAllSpeedCandidates },
                            enabled = speedCompareDone, colors = ButtonDefaults.textButtonColors(contentColor = K.Cyan)) {
                            Text(if (showAllSpeedCandidates) "فقط سریع‌ترها" else "نمایش همه")
                        }
                        TextButton(onClick = { showAllSpeedCandidates = false; vm.compareSpeedWithOperator() },
                            enabled = status == Status.Connected && !speedCompareBusy && !busy,
                            colors = ButtonDefaults.textButtonColors(contentColor = K.Mint)) {
                            Text(if (speedCompareBusy) "در حال تست…" else "مقایسه سرعت")
                        }
                    }
                    if (speedCompareBusy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = K.Mint)
                }
            }

            Box(
                Modifier.weight(1f).fillMaxWidth().pullRefresh(pullRefreshState)
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 20.dp, top = 8.dp)
                ) {
                    if (country == "POOL") item(key = "profiles") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Profile.values().forEach { p ->
                                FilterChip(selected = profile == p, onClick = { vm.setProfile(p) }, enabled = status == Status.Disconnected,
                                    label = { Text(p.label, fontSize = 11.sp) })
                            }
                        }
                    }
                    if (country == "POOL") item(key = "auto-row") { AutoRow(sel == null || sel == AUTO_ID) { vm.select(AUTO_ID) } }
                    if (country == "POOL" && poolSource == "untested") item(key = "untested-note") {
                        Glass(Modifier.fillMaxWidth()) {
                            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("حالت آزمایشی: سرورها از فهرست‌های عمومی و تست‌نشده‌اند و ممکن است ناامن یا خراب باشند.",
                                    color = K.Amber, fontSize = 12.sp, modifier = Modifier.weight(1f))
                                TextButton(onClick = { vm.setUntested(false) }) { Text("خاموش", color = K.Cyan) }
                            }
                        }
                    }
                    if (list.isEmpty()) {
                        item(key = "empty-server-list") {
                            Glass(Modifier.fillMaxWidth()) {
                                Text(
                                    if (country == "POOL") {
                                        when {
                                            speedCompareDone && !showAllSpeedCandidates && fasterPrimary.isEmpty() && fasterBackup.isEmpty() -> "هیچ سروری در آزمون دانلود واقعی حداقل ۵٪ و ۰٫۲۵ Mbps سریع‌تر از اینترنت مستقیم اپراتور نبود. برای دیدن بقیه، «نمایش همه» را بزنید."
                                            poolBusy -> "در حال دریافت استخر سرور…"
                                            poolSource == "not_configured" -> "بک‌اند امضاشده هنوز پیکربندی نشده است (assets/backend.json)."
                                            poolSource == "unreachable" -> "استخر امضاشده در دسترس نیست و نسخهٔ ذخیره‌شده‌ای هم وجود ندارد."
                                            else -> "سرور قابل‌نمایشی پیدا نشد. «تازه‌سازی» را بزنید یا حالت آزمایشی را آگاهانه فعال کنید."
                                        }
                                    } else "برای این کشور سروری پیدا نشد. استخر را تازه‌سازی کنید یا با «+ افزودن» سرور وارد کنید.",
                                    color = K.TextLo, fontSize = 13.sp, textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth().padding(20.dp)
                                )
                                if (country == "POOL" && !poolBusy && BackendClient.flag("allow_untested", true) &&
                                    (poolSource == "not_configured" || poolSource == "unreachable")) {
                                    TextButton(onClick = { vm.setUntested(true) }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                                        Text("استفاده از فهرست‌های عمومی تست‌نشده (پرخطرتر)", color = K.Amber, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    } else {
                        if (countryPrimaryList.isNotEmpty()) {
                            item(key = "primary-section-header") {
                                ServerGroupHeader("سرورهای اصلی", countryPrimaryList.size, K.Cyan)
                            }
                            items(countryPrimaryList, key = { "primary-${it.id}" }) { s ->
                                ServerRow(
                                    s, pings[s.id] ?: -1, s.id == sel, false, (tunnelResults[s.id] ?: -1) > 0,
                                    scoreMap[s.id], (localMsMap[s.id] ?: 0) > 0,
                                    safeServerLabel(s, exitCountries[s.id]), measuredSpeeds[s.id], fasterThanOperator(measuredSpeeds[s.id])
                                ) { vm.select(s.id) }
                            }
                        }
                        if (countryBackupList.isNotEmpty()) {
                            item(key = "backup-section-header") {
                                ServerGroupHeader("سرورهای پشتیبان", countryBackupList.size, K.Amber)
                            }
                            items(countryBackupList, key = { "backup-${it.id}" }) { s ->
                                ServerRow(
                                    s, pings[s.id] ?: -1, s.id == sel, true, (tunnelResults[s.id] ?: -1) > 0,
                                    scoreMap[s.id], (localMsMap[s.id] ?: 0) > 0,
                                    safeServerLabel(s, exitCountries[s.id]), measuredSpeeds[s.id], fasterThanOperator(measuredSpeeds[s.id])
                                ) { vm.select(s.id) }
                            }
                        }
                    }
                }
                PullRefreshIndicator(
                    refreshing = busy,
                    state = pullRefreshState,
                    modifier = Modifier.align(Alignment.TopCenter),
                    backgroundColor = K.Bg1,
                    contentColor = K.Cyan
                )
            }
        }
    }

    if (showAdd || pendingLink != null) AddDialog(if (country == "POOL") "US" else country, pendingLink.orEmpty(),
        { showAdd = false; vm.pendingLink.value = null }) { c, l -> vm.addServer(c, l); showAdd = false; vm.pendingLink.value = null }
    if (showDiag) DiagDialog(diagTitle, diag, diagBusy, { vm.runDiagnostics(diagLeak) }) { showDiag = false }
    if (showSplit) SplitDialog { showSplit = false }
    if (showStats) StatsDialog(upTotal, downTotal, status == Status.Connected) { showStats = false }
    if (showAbout) AboutDialog { showAbout = false }
    error?.let {
        AlertDialog(
            onDismissRequest = vm::dismissError, containerColor = K.Bg1, shape = RoundedCornerShape(24.dp),
            textContentColor = K.TextHi,
            confirmButton = { TextButton(onClick = vm::dismissError) { Text("باشه", color = K.Cyan) } },
            text = { Text(it) }
        )
    }
}

@Composable
fun AddDialog(defaultCountry: String, initialLink: String, onDismiss: () -> Unit, onAdd: (String, String) -> Unit) {
    var c by remember { mutableStateOf(defaultCountry) }
    var link by remember(initialLink) { mutableStateOf(initialLink) }
    val clip = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = K.Bg1, shape = RoundedCornerShape(24.dp),
        title = { Text("افزودن سرور", color = K.TextHi) },
        text = {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    COUNTRIES.forEach { k -> FilterChip(selected = c == k.code, onClick = { c = k.code }, label = { Text(k.flag) }) }
                }
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(link, { link = it }, label = { Text("لینک vless / vmess / trojan / ss / hy2 یا کانفیگ WireGuard") },
                    modifier = Modifier.fillMaxWidth().height(170.dp))
                TextButton(onClick = { clip.getText()?.text?.let { link = it } }) { Text("چسباندن از کلیپ‌بورد", color = K.Cyan, fontSize = 12.sp) }
            }
        },
        confirmButton = { TextButton(onClick = { onAdd(c, link) }) { Text("ذخیره", color = K.Cyan) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("لغو", color = K.TextLo) } }
    )
}
