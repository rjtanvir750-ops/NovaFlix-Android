package com.novaflix.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.app.PictureInPictureParams
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.audiofx.Equalizer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.ViewGroup
import android.webkit.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

private const val PREFS = "novaflix_prefs"

// ---------- Local database (SQLite; mirrors the analysed app's entities) ----------
data class DbRow(val title: String, val url: String, val time: Long = 0)

class AppDb(context: Context) : SQLiteOpenHelper(context, "novaflix.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE bookmarks(url TEXT PRIMARY KEY, title TEXT, time INTEGER)")
        db.execSQL("CREATE TABLE history(url TEXT, title TEXT, time INTEGER)")
        db.execSQL("CREATE TABLE play_history(url TEXT, title TEXT, time INTEGER)")
        db.execSQL("CREATE TABLE searches(query TEXT PRIMARY KEY, time INTEGER)")
        db.execSQL("CREATE TABLE downloads(url TEXT, title TEXT, time INTEGER)")
        db.execSQL("CREATE TABLE vault(url TEXT PRIMARY KEY, title TEXT, time INTEGER)")
        db.execSQL("CREATE TABLE deleted_history(url TEXT, title TEXT, time INTEGER)")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 2) db.execSQL("CREATE TABLE IF NOT EXISTS deleted_history(url TEXT, title TEXT, time INTEGER)")
    }

    private fun put(table: String, url: String, title: String) {
        val db = writableDatabase
        val cv = ContentValues().apply { put("url", url); put("title", title); put("time", System.currentTimeMillis()) }
        db.insertWithOnConflict(table, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        if (table == "history" || table == "play_history" || table == "downloads") {
            // append-only tables: also keep newest-first ordering by time
        }
    }
    private fun addRow(table: String, url: String, title: String) {
        val db = writableDatabase
        val cv = ContentValues().apply { put("url", url); put("title", title); put("time", System.currentTimeMillis()) }
        db.insert(table, null, cv)
    }
    private fun rows(table: String, col: String = "url"): List<DbRow> {
        val db = readableDatabase
        val list = mutableListOf<DbRow>()
        db.query(table, null, null, null, null, null, "time DESC").use { c ->
            while (c.moveToNext()) {
                val u = c.getString(c.getColumnIndexOrThrow(col))
                val tIdx = c.getColumnIndex("title")
                val t = if (tIdx >= 0) c.getString(tIdx) ?: u else u
                val time = c.getLong(c.getColumnIndexOrThrow("time"))
                list.add(DbRow(t, u, time))
            }
        }
        return list
    }
    fun putBookmark(url: String, title: String) = put("bookmarks", url, title)
    fun bookmarks() = rows("bookmarks")
    fun deleteBookmark(url: String) { writableDatabase.delete("bookmarks", "url=?", arrayOf(url)) }
    fun addHistory(url: String, title: String) { if (url.startsWith("http")) addRow("history", url, title) }
    fun history() = rows("history")
    fun clearHistory() { writableDatabase.delete("history", null, null) }
    fun historyToRecycleBin() {
        val db = writableDatabase
        db.execSQL("INSERT INTO deleted_history(url,title,time) SELECT url,title,time FROM history")
        db.delete("history", null, null)
    }
    fun recycledHistory() = rows("deleted_history")
    fun restoreRecycled(r: DbRow) {
        addHistory(r.url, r.title)
        writableDatabase.delete("deleted_history", "url=? AND time=?", arrayOf(r.url, r.time.toString()))
    }
    fun purgeRecycled(r: DbRow) {
        writableDatabase.delete("deleted_history", "url=? AND time=?", arrayOf(r.url, r.time.toString()))
    }
    fun emptyRecycleBin() { writableDatabase.delete("deleted_history", null, null) }
    fun addPlayHistory(url: String, title: String) { if (url.startsWith("http")) addRow("play_history", url, title) }
    fun playHistory() = rows("play_history")
    fun addDownload(url: String, title: String) = addRow("downloads", url, title)
    fun downloads() = rows("downloads")
    fun clearDownloads() { writableDatabase.delete("downloads", null, null) }
    fun addSearch(q: String) {
        if (q.isBlank()) return
        val db = writableDatabase
        db.delete("searches", "query=?", arrayOf(q))
        val cv = ContentValues().apply { put("query", q); put("time", System.currentTimeMillis()) }
        db.insert("searches", null, cv)
    }
    fun searches(): List<String> {
        val list = mutableListOf<String>()
        readableDatabase.query("searches", null, null, null, null, null, "time DESC").use { c ->
            while (c.moveToNext()) list.add(c.getString(0))
        }
        return list
    }
    fun clearSearches() { writableDatabase.delete("searches", null, null) }
    fun putVault(url: String, title: String) = put("vault", url, title)
    fun vaultItems() = rows("vault")
    fun deleteVault(url: String) { writableDatabase.delete("vault", "url=?", arrayOf(url)) }
}

fun fmtTime(ms: Long): String =
    if (ms <= 0) "" else SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()).format(Date(ms))

fun sha256(s: String): String {
    val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
    return d.joinToString("") { "%02x".format(it) }
}

data class BrowserTab(val id: Int, val title: String, val url: String)

// QtSniffer-style JS -> Android bridge (stream sniffing)
class QtSniffer(private val onStream: (String) -> Unit) {
    @JavascriptInterface
    fun onStreamUrl(url: String?) {
        if (!url.isNullOrBlank() && (url.startsWith("http://") || url.startsWith("https://"))) {
            android.os.Handler(android.os.Looper.getMainLooper()).post { onStream(url) }
        }
    }
    @JavascriptInterface
    fun onStreamCandidates(json: String?) { onStreamUrl(json?.trim('"')) }
    @JavascriptInterface
    fun onHlsText(url: String?) { onStreamUrl(url) }
    @JavascriptInterface
    fun onApi(url: String?) { onStreamUrl(url) }
    @JavascriptInterface
    fun onFrameHtml(html: String?) {
        // reserved: frame HTML is scanned on page finish for media URLs
    }
}

const val SNIFFER_JS = """
try{
 if(!window._qtSnifferInstalled){
  window._qtSnifferInstalled=true;
  var seen={};
  function send(u){ if(!u||seen[u])return; seen[u]=1; try{ window.QtSniffer && window.QtSniffer.onStreamUrl(u); }catch(e){} }
  function scan(){
    document.querySelectorAll('video,audio,source').forEach(function(el){ send(el.currentSrc||el.src); });
    try{ performance.getEntriesByType('resource').forEach(function(r){ if(/\.(mp4|m3u8|mpd|webm|mov|mp3|m4a|aac|ogg)($|\?)/i.test(r.name)) send(r.name); }); }catch(e){}
  }
  var _fetch=window.fetch;
  window.fetch=function(){ try{ var u=(arguments[0]&&arguments[0].url)||arguments[0]; if(typeof u==='string'&&/\.(m3u8|mpd|mp4)($|\?)/i.test(u)) send(u); }catch(e){} return _fetch.apply(this,arguments); };
  var _open=XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open=function(m,u){ try{ if(typeof u==='string'&&/\.(m3u8|mpd)($|\?)/i.test(u)) send(u); }catch(e){} return _open.apply(this,arguments); };
  try{ new MutationObserver(scan).observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['src','href']}); }catch(e){}
  setInterval(scan,2500); scan();
 }
}catch(e){}
"""

const val ADBLOCK_JS = """
try{
 var sels=['[id*="ad-banner"]','[class*="ad-banner"]','[id*="google_ads"]','.adsbygoogle','iframe[src*="doubleclick"]','iframe[src*="googlesyndication"]'];
 sels.forEach(function(s){ document.querySelectorAll(s).forEach(function(el){ el.remove(); }); });
}catch(e){}
"""

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { NovaFlixApp() }
    }
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // PiP is entered from inside the player screen button
    }
}

@Composable
private fun NovaFlixApp() {
    val context = LocalContext.current
    val db = remember { AppDb(context) }
    val prefs = remember { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    var page by remember { mutableStateOf("Home") }
    var dark by remember { mutableStateOf(prefs.getBoolean("dark", true)) }
    var pendingPlayerUrl by remember { mutableStateOf<String?>(null) }
    var pendingBrowserUrl by remember { mutableStateOf<String?>(null) }
    var pendingMusicUrl by remember { mutableStateOf<String?>(null) }

    fun goPlayer(url: String) { pendingPlayerUrl = url; page = "Player" }
    fun goBrowser(url: String) { pendingBrowserUrl = url; page = "Browser" }
    fun goMusic(url: String) { pendingMusicUrl = url; page = "Music" }

    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    val tabs = listOf(
                        Triple("Home", "🏠", "Home"),
                        Triple("Browser", "🌐", "Browser"),
                        Triple("Player", "🎬", "Player"),
                        Triple("Music", "🎵", "Music"),
                        Triple("Downloads", "⬇", "Downloads")
                    )
                    tabs.forEach { (p, icon, label) ->
                        NavigationBarItem(
                            selected = page == p,
                            onClick = { page = p },
                            icon = { Text(icon, style = MaterialTheme.typography.titleMedium) },
                            label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
            }
        ) { insets ->
            Column(Modifier.fillMaxSize().padding(insets).padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("NovaFlix", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                    Text("PREMIUM • STREAM • BROWSE", style = MaterialTheme.typography.labelSmall)
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("Home", "Browser", "Player", "Music", "Shorts", "Downloads", "Library", "Tools", "Vault", "Settings").forEach { item ->
                        FilterChip(selected = page == item, onClick = { page = item }, label = { Text(item) })
                    }
                }
                Spacer(Modifier.height(8.dp))
                when (page) {
                    "Browser" -> BrowserScreen(db, prefs, pendingBrowserUrl, { pendingBrowserUrl = it }, ::goPlayer)
                    "Player" -> VideoPlayerScreen(pendingPlayerUrl, { pendingPlayerUrl = it }, db)
                    "Music" -> MusicScreen(pendingMusicUrl, { pendingMusicUrl = it }, db)
                    "Shorts" -> ShortsScreen(::goPlayer)
                    "Downloads" -> DownloadsScreen(db)
                    "Library" -> LibraryScreen(db, ::goBrowser, ::goPlayer)
                    "Tools" -> ToolsScreen(db, { page = "Player" })
                    "Vault" -> VaultScreen(db, prefs)
                    "Settings" -> SettingsScreen(prefs, dark, { dark = it; prefs.edit().putBoolean("dark", it).apply() })
                    else -> HomeScreen(db, { page = it })
                }
            }
        }
    }
}

@Composable
private fun HomeScreen(db: AppDb, go: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var updateMsg by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Hero banner
        Box(
            Modifier.fillMaxWidth().height(190.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(
                    androidx.compose.ui.graphics.Brush.linearGradient(
                        listOf(
                            androidx.compose.ui.graphics.Color(0xFF6D28D9),
                            androidx.compose.ui.graphics.Color(0xFF2563EB),
                            androidx.compose.ui.graphics.Color(0xFF0F172A)
                        )
                    )
                )
                .padding(22.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("NovaFlix Premium", color = androidx.compose.ui.graphics.Color.White, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                Text("সিনেমা • ভিডিও • মিউজিক — এক অ্যাপেই সব", color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodyMedium)
                Text(
                    "বুকমার্ক ${db.bookmarks().size}  •  ইতিহাস ${db.history().size}  •  ডাউনলোড ${db.downloads().size}",
                    color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.75f),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        // Quick grid
        val grid = listOf(
            Triple("🌐", "Browser", "Browser"),
            Triple("🎬", "Player", "Player"),
            Triple("🎵", "Music", "Music"),
            Triple("📱", "Shorts", "Shorts"),
            Triple("⬇", "Downloads", "Downloads"),
            Triple("📚", "Library", "Library"),
            Triple("🧰", "Tools", "Tools"),
            Triple("🔐", "Vault", "Vault")
        )
        grid.chunked(2).forEach { rowItems ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                rowItems.forEach { (icon, label, target) ->
                    Card(
                        onClick = { go(target) },
                        modifier = Modifier.weight(1f).height(104.dp),
                        shape = RoundedCornerShape(22.dp)
                    ) {
                        Column(
                            Modifier.fillMaxSize().padding(14.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(icon, style = MaterialTheme.typography.headlineMedium)
                            Spacer(Modifier.height(6.dp))
                            Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (rowItems.size == 1) Spacer(Modifier.weight(1f))
            }
        }
        FeatureCard("Built-in Browser", "মাল্টি-ট্যাব, ডেস্কটপ মোড, ইনকগনিটো, বুকমার্ক, হিস্ট্রি আর পেজের ভিডিও/স্ট্রিম অটো-শনাক্তকরণ (mp4, m3u8, mpd, mp3)।", "Open Browser") { go("Browser") }
        FeatureCard("Video Player", "সরাসরি MP4/HLS লিংক চালান, SRT/VTT সাবটাইটেল, গতি নিয়ন্ত্রণ, Picture-in-Picture।", "Open Player") { go("Player") }
        FeatureCard("Tools Hub", "থাম্বনেইল সেভার, স্ট্যাটাস সেভার, ভিডিও ট্রিমার, অডিও এক্সট্রাক্টর, আপডেট চেক।", "Open Tools") { go("Tools") }
        Button(onClick = {
            scope.launch {
                updateMsg = "আপডেট চেক হচ্ছে…"
                updateMsg = withContext(Dispatchers.IO) { checkForUpdate() }
            }
        }) { Text("Check for Update") }
        if (updateMsg.isNotBlank()) Text(updateMsg, style = MaterialTheme.typography.bodySmall)
        Text("শুধু নিজের অধিকার আছে এমন মিডিয়া ও ওয়েবসাইট ব্যবহার করুন। DRM/paywall বাইপাস করা হয় না।", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun FeatureCard(title: String, detail: String, action: String, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(detail)
            Button(onClick = onClick) { Text(action) }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun BrowserScreen(
    db: AppDb,
    prefs: android.content.SharedPreferences,
    initialUrl: String?,
    onConsumeInitial: (String?) -> Unit,
    onPlayStream: (String) -> Unit
) {
    val context = LocalContext.current
    val tabs = remember { mutableStateListOf(BrowserTab(1, "New tab", "https://www.google.com")) }
    val webViews = remember { mutableStateMapOf<Int, WebView>() }
    val detected = remember { mutableStateListOf<String>() }
    var nextId by remember { mutableIntStateOf(2) }
    var activeId by remember { mutableIntStateOf(1) }
    var address by remember { mutableStateOf("https://www.google.com") }
    var desktop by remember { mutableStateOf(prefs.getBoolean("desktop", false)) }
    var incognito by remember { mutableStateOf(prefs.getBoolean("incognito", false)) }
    var adBlock by remember { mutableStateOf(prefs.getBoolean("adblock", true)) }
    var showStreams by remember { mutableStateOf(false) }
    val activeTab = tabs.firstOrNull { it.id == activeId }

    fun updateActive(url: String, title: String? = null) {
        val index = tabs.indexOfFirst { it.id == activeId }
        if (index >= 0) tabs[index] = tabs[index].copy(url = url, title = title?.take(24)?.ifBlank { "Tab" } ?: (Uri.parse(url).host ?: "Tab"))
    }
    fun openAddress() {
        val raw = address.trim()
        val target = normalizeAddress(raw)
        if (raw.contains(" ") || !raw.contains(".")) db.addSearch(raw)
        address = target
        updateActive(target)
        detected.clear()
        webViews[activeId]?.loadUrl(target)
    }

    LaunchedEffect(initialUrl) {
        if (!initialUrl.isNullOrBlank()) {
            address = initialUrl
            updateActive(initialUrl)
            webViews[activeId]?.loadUrl(initialUrl)
            onConsumeInitial(null)
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            tabs.forEach { tab ->
                FilterChip(
                    selected = tab.id == activeId,
                    onClick = { activeId = tab.id; address = tab.url; detected.clear() },
                    label = { Text(tab.title.take(13)) }
                )
            }
            Button(onClick = {
                val id = nextId++
                tabs.add(BrowserTab(id, "New tab", "https://www.google.com"))
                activeId = id
                address = "https://www.google.com"
                detected.clear()
            }) { Text("+ Tab") }
            TextButton(enabled = tabs.size > 1, onClick = {
                webViews.remove(activeId)?.let { old -> (old.parent as? ViewGroup)?.removeView(old); old.destroy() }
                tabs.removeAll { it.id == activeId }
                val fallback = tabs.last()
                activeId = fallback.id
                address = fallback.url
                detected.clear()
            }) { Text("Close") }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(
                value = address, onValueChange = { address = it },
                modifier = Modifier.weight(1f), singleLine = true,
                label = { Text("Website, search or paste media URL") }
            )
            Button(onClick = { openAddress() }) { Text("Go") }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Desktop")
                Switch(checked = desktop, onCheckedChange = {
                    desktop = it; prefs.edit().putBoolean("desktop", it).apply()
                    webViews.values.forEach { wv -> setBrowserMode(wv, it); wv.reload() }
                })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Incognito")
                Switch(checked = incognito, onCheckedChange = {
                    incognito = it; prefs.edit().putBoolean("incognito", it).apply()
                })
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Ad-Block")
                Switch(checked = adBlock, onCheckedChange = {
                    adBlock = it; prefs.edit().putBoolean("adblock", it).apply()
                    webViews[activeId]?.evaluateJavascript(ADBLOCK_JS) {}
                })
            }
            TextButton(onClick = {
                if (address.isNotBlank()) { db.putBookmark(address, activeTab?.title ?: address) }
            }) { Text("☆ Bookmark") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TextButton(onClick = { webViews[activeId]?.let { if (it.canGoBack()) it.goBack() } }) { Text("Back") }
            TextButton(onClick = { webViews[activeId]?.reload() }) { Text("Reload") }
            TextButton(onClick = { webViews[activeId]?.let { if (it.canGoForward()) it.goForward() } }) { Text("Forward") }
            if (detected.isNotEmpty()) {
                Button(onClick = { showStreams = true }) { Text("🎬 ${detected.size} stream(s)") }
            }
        }
        key(activeId) {
            AndroidView(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                factory = { ctx ->
                    val wv = webViews[activeId] ?: WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.loadsImagesAutomatically = true
                        settings.useWideViewPort = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        if (Build.VERSION.SDK_INT >= 26) {
                            try { settings.safeBrowsingEnabled = prefs.getBoolean("safebrowsing", true) } catch (e: Exception) {}
                        }
                        addJavascriptInterface(QtSniffer { url ->
                            if (url !in detected && url != address) detected.add(url)
                        }, "QtSniffer")
                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                                view.evaluateJavascript(SNIFFER_JS) {}
                            }
                            override fun onPageFinished(view: WebView, url: String) {
                                view.evaluateJavascript(SNIFFER_JS) {}
                                if (prefs.getBoolean("adblock", true)) view.evaluateJavascript(ADBLOCK_JS) {}
                                address = url
                                updateActive(url, view.title)
                                if (!incognito && url.startsWith("http")) db.addHistory(url, view.title ?: url)
                            }
                        }
                        webChromeClient = WebChromeClient()
                        setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                            enqueueDownload(ctx, db, url, userAgent, contentDisposition, mimeType)
                        }
                        setBrowserMode(this, desktop)
                        loadUrl(activeTab?.url ?: "https://www.google.com")
                    }
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    webViews[activeId] = wv
                    wv
                },
                update = { view ->
                    setBrowserMode(view, desktop)
                    if (view.url.isNullOrBlank()) view.loadUrl(activeTab?.url ?: "https://www.google.com")
                }
            )
        }
        Text("পেজে ভিডিও/অডিও স্ট্রিম পেলে উপরে 🎬 বাটন আসবে — Play বা Download করুন। ডাউনলোড Downloads ফোল্ডারে সেভ হয়।", style = MaterialTheme.typography.labelSmall)
    }

    if (showStreams) {
        AlertDialog(
            onDismissRequest = { showStreams = false },
            title = { Text("Detected streams (${detected.size})") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    detected.toList().forEach { url ->
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(10.dp)) {
                                Text(url, style = MaterialTheme.typography.bodySmall)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    val isAudio = url.substringBefore("?").lowercase().let { it.endsWith(".mp3") || it.endsWith(".m4a") || it.endsWith(".aac") || it.endsWith(".ogg") }
                                    Button(onClick = { showStreams = false; onPlayStream(url) }) { Text(if (isAudio) "Play Music" else "Play") }
                                    OutlinedButton(onClick = {
                                        enqueueDownload(context, db, url, webViews[activeId]?.settings?.userAgentString ?: "", "", "")
                                    }) { Text("Download") }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showStreams = false }) { Text("Close") } }
        )
    }
}

private fun normalizeAddress(input: String): String {
    val value = input.trim()
    if (value.isEmpty()) return "https://www.google.com"
    return if (value.contains(" ") || (!value.contains(".") && !value.startsWith("http"))) {
        "https://www.google.com/search?q=" + URLEncoder.encode(value, "UTF-8")
    } else if (value.startsWith("http://") || value.startsWith("https://")) value else "https://$value"
}

private fun setBrowserMode(view: WebView, desktop: Boolean) {
    view.settings.useWideViewPort = true
    view.settings.loadWithOverviewMode = desktop
    view.settings.userAgentString = if (desktop) {
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    } else null
}

private fun enqueueDownload(context: Context, db: AppDb?, url: String, userAgent: String, disposition: String, mimeType: String) {
    val filename = URLUtil.guessFileName(url, disposition, mimeType)
    val request = DownloadManager.Request(Uri.parse(url))
        .setTitle(filename)
        .setDescription("NovaFlix download")
        .setMimeType(mimeType)
        .addRequestHeader("User-Agent", userAgent)
        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
    (context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
    db?.addDownload(url, filename)
}

@Composable
private fun DownloadsScreen(db: AppDb) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    var records by remember { mutableStateOf(db.downloads()) }
    val rows = remember(refresh) {
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val list = mutableListOf<Pair<String, String>>()
        val cursor = manager.query(DownloadManager.Query())
        cursor?.use {
            val titleCol = it.getColumnIndex(DownloadManager.COLUMN_TITLE)
            val statusCol = it.getColumnIndex(DownloadManager.COLUMN_STATUS)
            while (it.moveToNext()) {
                val title = if (titleCol >= 0) it.getString(titleCol) ?: "Download" else "Download"
                val status = if (statusCol >= 0) when (it.getInt(statusCol)) {
                    DownloadManager.STATUS_SUCCESSFUL -> "Completed"
                    DownloadManager.STATUS_FAILED -> "Failed"
                    DownloadManager.STATUS_RUNNING -> "Downloading"
                    DownloadManager.STATUS_PAUSED -> "Paused"
                    else -> "Pending"
                } else "Unknown"
                list.add(title to status)
            }
        }
        list
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Downloads", style = MaterialTheme.typography.headlineSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(onClick = { refresh++; records = db.downloads() }) { Text("Refresh") }
                TextButton(onClick = { db.clearDownloads(); records = emptyList() }) { Text("Clear records") }
            }
        }
        if (rows.isEmpty() && records.isEmpty()) Text("এখনো কোনো ডাউনলোড নেই। Browser থেকে ফাইল ডাউনলোড শুরু করুন।")
        rows.forEach { (title, status) ->
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(title, Modifier.weight(1f))
                    Text(status, color = if (status == "Failed") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
            }
        }
        if (records.isNotEmpty()) {
            Text("ডাউনলোড হিস্ট্রি", style = MaterialTheme.typography.titleMedium)
            records.forEach { r ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(10.dp)) {
                        Text(r.title)
                        Text(r.url, style = MaterialTheme.typography.bodySmall)
                        Text(fmtTime(r.time), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun VideoPlayerScreen(initialUrl: String?, onConsume: (String?) -> Unit, db: AppDb) {
    val context = LocalContext.current
    var videoUrl by remember { mutableStateOf(initialUrl ?: "") }
    var subtitleUrl by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("সরাসরি MP4/HLS লিংক দিন, অথবা Browser থেকে শনাক্ত স্ট্রিম Play করুন।") }
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    var speed by remember { mutableFloatStateOf(1f) }
    DisposableEffect(Unit) { onDispose { player?.release(); player = null } }

    fun load(urlRaw: String) {
        val u = urlRaw.trim()
        if (!u.startsWith("http")) { message = "সঠিক http(s) media URL দিন।"; return }
        try {
            val item = MediaItem.Builder().setUri(Uri.parse(u)).apply {
                if (subtitleUrl.isNotBlank()) {
                    val mime = if (subtitleUrl.lowercase().substringBefore("?").endsWith(".srt")) MimeTypes.APPLICATION_SUBRIP else MimeTypes.TEXT_VTT
                    val subtitle = MediaItem.SubtitleConfiguration.Builder(Uri.parse(subtitleUrl.trim()))
                        .setMimeType(mime).setLanguage("en").setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
                    setSubtitleConfigurations(listOf(subtitle))
                }
            }.build()
            player?.release()
            player = ExoPlayer.Builder(context).build().apply {
                setMediaItem(item)
                prepare()
                playbackParameters = androidx.media3.common.PlaybackParameters(speed)
                playWhenReady = true
            }
            db.addPlayHistory(u, u.substringAfterLast("/").substringBefore("?").ifBlank { u })
            message = "চলছে — CC/subtitle controls থেকে সাবটাইটেল বেছে নিন।"
        } catch (e: Exception) {
            message = "লোড করা যায়নি: ${e.localizedMessage ?: "unknown error"}"
        }
    }

    LaunchedEffect(initialUrl) {
        if (!initialUrl.isNullOrBlank()) {
            videoUrl = initialUrl
            load(initialUrl)
            onConsume(null)
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Video Player", style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(videoUrl, { videoUrl = it }, Modifier.fillMaxWidth(), label = { Text("Direct MP4 / HLS (.m3u8) URL") }, singleLine = true)
        OutlinedTextField(subtitleUrl, { subtitleUrl = it }, Modifier.fillMaxWidth(), label = { Text("Subtitle URL (.srt / .vtt), optional") }, singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(onClick = { load(videoUrl) }, enabled = videoUrl.startsWith("https://") || videoUrl.startsWith("http://")) { Text("Load & Play") }
            OutlinedButton(onClick = {
                val act = context as? Activity
                if (Build.VERSION.SDK_INT >= 26 && act != null) {
                    try { act.enterPictureInPictureMode(PictureInPictureParams.Builder().build()) } catch (e: Exception) { message = "PiP এই ডিভাইসে সাপোর্টেড নয়।" }
                } else message = "Picture-in-Picture এই Android ভার্সনে নেই।"
            }) { Text("PiP") }
            OutlinedButton(onClick = { if (videoUrl.isNotBlank()) enqueueDownload(context, db, videoUrl.trim(), "", "", "") }) { Text("Download") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Speed:", style = MaterialTheme.typography.bodySmall)
            listOf(0.5f, 1f, 1.5f, 2f).forEach { s ->
                FilterChip(selected = speed == s, onClick = {
                    speed = s
                    player?.playbackParameters = androidx.media3.common.PlaybackParameters(s)
                }, label = { Text(if (s == 1f) "1x" else "${s}x") })
            }
        }
        player?.let { active ->
            val isPlaying = active.isPlaying
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(onClick = { if (isPlaying) active.pause() else active.play() }) { Text(if (isPlaying) "Pause" else "Play") }
                OutlinedButton(onClick = { active.seekTo(0) }) { Text("Restart") }
            }
        }
        Text(message, style = MaterialTheme.typography.bodySmall)
        player?.let { active ->
            AndroidView(
                modifier = Modifier.fillMaxWidth().height(260.dp),
                factory = { ctx -> PlayerView(ctx) },
                update = { view -> view.player = active }
            )
        }
        Text("টিপ: Browser পেজ খুললে ভিডিও স্ট্রিম অটো-শনাক্ত হলে 🎬 বাটন থেকে সরাসরি এখানে Play করুন।", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun MusicScreen(initialUrl: String?, onConsume: (String?) -> Unit, db: AppDb) {
    val context = LocalContext.current
    var url by remember { mutableStateOf(initialUrl ?: "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3") }
    var title by remember { mutableStateOf("Sample Song 1") }
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var showEq by remember { mutableStateOf(false) }
    val playlist = remember { mutableStateListOf(
        "Sample Song 1" to "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3",
        "Sample Song 2" to "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-2.mp3",
        "Sample Song 3" to "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-3.mp3"
    ) }
    DisposableEffect(Unit) { onDispose { player?.release(); player = null } }

    fun play(u: String, t: String) {
        try {
            player?.release()
            player = ExoPlayer.Builder(context).build().apply {
                setMediaItem(MediaItem.fromUri(Uri.parse(u.trim())))
                prepare(); playWhenReady = true
            }
            title = t; url = u
            db.addPlayHistory(u.trim(), t)
        } catch (e: Exception) { title = "চালানো যায়নি: ${e.localizedMessage}" }
    }
    LaunchedEffect(initialUrl) {
        if (!initialUrl.isNullOrBlank()) { play(initialUrl, initialUrl.substringAfterLast("/")); onConsume(null) }
    }
    LaunchedEffect(player) {
        while (true) {
            val p = player
            if (p != null) { position = p.currentPosition; duration = p.duration.coerceAtLeast(0) }
            delay(500)
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Music Player", style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), label = { Text("Audio URL (mp3/m4a/aac)") }, singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(onClick = { play(url, url.substringAfterLast("/").substringBefore("?").ifBlank { "Audio" }) }) { Text("Play") }
            OutlinedButton(onClick = { player?.let { if (it.isPlaying) it.pause() else it.play() } }) { Text("Play/Pause") }
            OutlinedButton(onClick = { showEq = !showEq }) { Text("Equalizer") }
            OutlinedButton(onClick = { if (url.isNotBlank()) enqueueDownload(context, db, url.trim(), "", "", "") }) { Text("Download") }
        }
        Text(if (title.isBlank()) "ট্র্যাক বেছে নিন" else title, style = MaterialTheme.typography.titleMedium)
        val dur = if (duration > 0) duration else 1L
        Slider(value = position.toFloat(), onValueChange = { player?.seekTo(it.toLong()) }, valueRange = 0f..dur.toFloat())
        Text("${position / 1000}s / ${dur / 1000}s", style = MaterialTheme.typography.bodySmall)
        if (showEq) {
            player?.let { p ->
                val eq = remember(p) {
                    try { Equalizer(0, p.audioSessionId).apply { enabled = true } } catch (e: Exception) { null }
                }
                if (eq != null) {
                    Text("Equalizer", style = MaterialTheme.typography.titleSmall)
                    val bands = remember(eq) { (0 until eq.numberOfBands).toList() }
                    bands.forEach { band ->
                        var level by remember(band) { mutableFloatStateOf(eq.getBandLevel(band.toShort()).toFloat()) }
                        Text("Band ${band + 1}", style = MaterialTheme.typography.bodySmall)
                        Slider(value = level, onValueChange = {
                            level = it
                            try { eq.setBandLevel(band.toShort(), it.toInt().toShort()) } catch (e: Exception) {}
                        }, valueRange = eq.bandLevelRange[0].toFloat()..eq.bandLevelRange[1].toFloat())
                    }
                } else Text("Equalizer এই ডিভাইসে পাওয়া যায়নি।", style = MaterialTheme.typography.bodySmall)
            }
        }
        Text("Playlist", style = MaterialTheme.typography.titleMedium)
        playlist.forEach { (t, u) ->
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(t, Modifier.weight(1f))
                    Button(onClick = { play(u, t) }) { Text("Play") }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = {
                if (url.isNotBlank()) playlist.add(url.substringAfterLast("/").substringBefore("?").ifBlank { "Track ${playlist.size + 1}" } to url.trim())
            }) { Text("+ Add current URL") }
        }
    }
}

@Composable
private fun ShortsScreen(onPlay: (String) -> Unit) {
    var custom by remember { mutableStateOf("") }
    val samples = listOf(
        "ForBiggerBlazes" to "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/ForBiggerBlazes.mp4",
        "ForBiggerEscapes" to "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/ForBiggerEscapes.mp4",
        "ForBiggerFun" to "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/ForBiggerFun.mp4",
        "ForBiggerJoyrides" to "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/ForBiggerJoyrides.mp4",
        "ForBiggerMeltdowns" to "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/ForBiggerMeltdowns.mp4"
    )
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Shorts", style = MaterialTheme.typography.headlineSmall)
        Text("নিচের স্যাম্পল ক্লিপগুলো ট্যাপ করলে ফুল প্লেয়ারে চলবে। নিজের শর্ট ভিডিও লিংকও যোগ করতে পারেন।", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(custom, { custom = it }, Modifier.fillMaxWidth(), label = { Text("Custom short video URL") }, singleLine = true)
        if (custom.startsWith("http")) {
            Button(onClick = { onPlay(custom.trim()) }) { Text("Play custom") }
        }
        samples.forEach { (t, u) ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(t, style = MaterialTheme.typography.titleMedium)
                    Text(u, style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { onPlay(u) }) { Text("▶ Play") }
                }
            }
        }
    }
}

@Composable
private fun LibraryScreen(db: AppDb, onBrowser: (String) -> Unit, onPlayer: (String) -> Unit) {
    var tab by remember { mutableStateOf("Bookmarks") }
    var bump by remember { mutableIntStateOf(0) }
    val bookmarks = remember(bump) { db.bookmarks() }
    val history = remember(bump) { db.history() }
    val playHist = remember(bump) { db.playHistory() }
    val searches = remember(bump) { db.searches() }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Library", style = MaterialTheme.typography.headlineSmall)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("Bookmarks", "History", "Played", "Searches", "Recycle").forEach { t ->
                FilterChip(selected = tab == t, onClick = { tab = t }, label = { Text(t) })
            }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (tab) {
                "History" -> {
                    if (history.isEmpty()) Text("ব্রাউজিং ইতিহাস খালি।")
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(onClick = { db.historyToRecycleBin(); bump++ }) { Text("Clear → Recycle Bin") }
                    }
                    history.forEach { r ->
                        RowCard(r.title.ifBlank { r.url }, r.url) {
                            TextButton(onClick = { onBrowser(r.url) }) { Text("Open") }
                        }
                        Text(fmtTime(r.time), style = MaterialTheme.typography.labelSmall)
                    }
                }
                "Played" -> {
                    if (playHist.isEmpty()) Text("এখনো কিছু চালানো হয়নি।")
                    playHist.forEach { r ->
                        RowCard(r.title, r.url) {
                            TextButton(onClick = { onPlayer(r.url) }) { Text("Play") }
                        }
                        Text(fmtTime(r.time), style = MaterialTheme.typography.labelSmall)
                    }
                }
                "Searches" -> {
                    if (searches.isEmpty()) Text("সার্চ ইতিহাস খালি।")
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(onClick = { db.clearSearches(); bump++ }) { Text("Clear searches") }
                    }
                    searches.forEach { q ->
                        Card(Modifier.fillMaxWidth()) {
                            Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(q, Modifier.weight(1f))
                                TextButton(onClick = { onBrowser("https://www.google.com/search?q=" + URLEncoder.encode(q, "UTF-8")) }) { Text("Search") }
                            }
                        }
                    }
                }
                "Recycle" -> {
                    val recycled = remember(bump) { db.recycledHistory() }
                    if (recycled.isEmpty()) Text("Recycle Bin খালি। History clear করলে এখানে আসবে।")
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(onClick = { db.emptyRecycleBin(); bump++ }) { Text("Empty bin") }
                    }
                    recycled.forEach { r ->
                        RowCard(r.title.ifBlank { r.url }, r.url) {
                            TextButton(onClick = { db.restoreRecycled(r); bump++ }) { Text("Restore") }
                            TextButton(onClick = { db.purgeRecycled(r); bump++ }) { Text("Delete forever") }
                        }
                        Text(fmtTime(r.time), style = MaterialTheme.typography.labelSmall)
                    }
                }
                else -> {
                    if (bookmarks.isEmpty()) Text("কোনো বুকমার্ক নেই। Browser থেকে ☆ Bookmark চাপুন।")
                    bookmarks.forEach { r ->
                        RowCard(r.title.ifBlank { r.url }, r.url) {
                            TextButton(onClick = { onBrowser(r.url) }) { Text("Open") }
                            TextButton(onClick = { db.deleteBookmark(r.url); bump++ }) { Text("Delete") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RowCard(title: String, url: String, actions: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(10.dp)) {
            Text(title)
            Text(url, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { actions() }
        }
    }
}

@Composable
private fun ToolsScreen(db: AppDb, goPlayer: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var thumbUrl by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    var statusFiles by remember { mutableStateOf<List<File>>(emptyList()) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Tools Hub", style = MaterialTheme.typography.headlineSmall)
        if (msg.isNotBlank()) Text(msg, style = MaterialTheme.typography.bodyMedium)

        Text("Thumbnail Saver", style = MaterialTheme.typography.titleMedium)
        Text("ভিডিও লিংক থেকে প্রথম ফ্রেমের থাম্বনেইল Downloads/NovaFlix ফোল্ডারে সেভ করে।", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(thumbUrl, { thumbUrl = it }, Modifier.fillMaxWidth(), label = { Text("Video URL") }, singleLine = true)
        Button(onClick = {
            scope.launch {
                msg = "থাম্বনেইল তৈরি হচ্ছে…"
                msg = withContext(Dispatchers.IO) { saveThumbnail(context, thumbUrl.trim()) }
            }
        }, enabled = thumbUrl.startsWith("http")) { Text("Save Thumbnail") }

        Text("Status Saver", style = MaterialTheme.typography.titleMedium)
        Text("WhatsApp/WhatsApp Business .Statuses ফোল্ডারের মিডিয়া খুঁজে Downloads/NovaFlix-এ কপি করে (ফাইলের অনুমতি থাকলে)।", style = MaterialTheme.typography.bodySmall)
        Button(onClick = {
            scope.launch {
                msg = withContext(Dispatchers.IO) {
                    val found = findStatusFiles()
                    withContext(Dispatchers.Main) { statusFiles = found.take(30) }
                    if (found.isEmpty()) "কোনো স্ট্যাটাস ফাইল পাওয়া যায়নি (WhatsApp ডেটা/অনুমতি চেক করুন)।"
                    else "পাওয়া গেছে: ${found.size}টি ফাইল। নিচের তালিকা থেকে Copy চাপুন।"
                }
            }
        }) { Text("Find Statuses") }
        statusFiles.forEach { f ->
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(f.name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = {
                        scope.launch {
                            msg = withContext(Dispatchers.IO) { copyStatusToDownloads(context, f) }
                        }
                    }) { Text("Copy") }
                }
            }
        }

        Text("Floating / PiP Player", style = MaterialTheme.typography.titleMedium)
        Text("Video Player স্ক্রিনে PiP বাটন চাপলে ভিডিও ছোট ফ্লোটিং উইন্ডোতে অন্য অ্যাপের ওপর চলবে।", style = MaterialTheme.typography.bodySmall)
        Button(onClick = goPlayer) { Text("Open Player") }

        Text("Video Trimmer", style = MaterialTheme.typography.titleMedium)
        Text("ভিডিও URL দিন, শুরু/শেষ সেকেন্ড বসান — কাটা অংশ Downloads/NovaFlix-এ সেভ হবে (MP4 কপি-ট্রিম; কীফ্রেম অনুযায়ী শুরু-সময় কিছুটা নড়তে পারে)।", style = MaterialTheme.typography.bodySmall)
        var trimUrl by remember { mutableStateOf("") }
        var startSec by remember { mutableStateOf("0") }
        var endSec by remember { mutableStateOf("10") }
        OutlinedTextField(trimUrl, { trimUrl = it }, Modifier.fillMaxWidth(), label = { Text("Video URL to trim") }, singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(startSec, { startSec = it }, Modifier.weight(1f), label = { Text("Start (sec)") }, singleLine = true)
            OutlinedTextField(endSec, { endSec = it }, Modifier.weight(1f), label = { Text("End (sec)") }, singleLine = true)
        }
        Button(onClick = {
            scope.launch {
                msg = "ট্রিম চলছে… (বড় ফাইলে সময় লাগতে পারে)"
                msg = withContext(Dispatchers.IO) {
                    try {
                        val src = downloadToCache(context, trimUrl.trim())
                        val out = remuxMedia(context, src, startSec.toFloatOrNull() ?: 0f, endSec.toFloatOrNull() ?: 10f, audioOnly = false)
                        copyMediaToDownloads(context, out, "video/mp4", false)
                    } catch (e: Exception) { "ট্রিম ব্যর্থ: ${e.localizedMessage ?: "unknown error"}" }
                }
            }
        }, enabled = trimUrl.startsWith("http")) { Text("Trim & Save") }

        Text("Audio Converter / Extractor", style = MaterialTheme.typography.titleMedium)
        Text("ভিডিও/অডিও URL থেকে অডিও ট্র্যাক আলাদা করে .m4a হিসেবে Downloads/NovaFlix-এ সেভ করে (AAC ট্র্যাক থাকলে সবচেয়ে ভালো কাজ করে)।", style = MaterialTheme.typography.bodySmall)
        var audioUrl by remember { mutableStateOf("") }
        OutlinedTextField(audioUrl, { audioUrl = it }, Modifier.fillMaxWidth(), label = { Text("Media URL") }, singleLine = true)
        Button(onClick = {
            scope.launch {
                msg = "অডিও এক্সট্রাক্ট চলছে…"
                msg = withContext(Dispatchers.IO) {
                    try {
                        val src = downloadToCache(context, audioUrl.trim())
                        val out = remuxMedia(context, src, 0f, Float.MAX_VALUE, audioOnly = true)
                        copyMediaToDownloads(context, out, "audio/mp4", true)
                    } catch (e: Exception) { "রূপান্তর ব্যর্থ: ${e.localizedMessage ?: "unknown error"}" }
                }
            }
        }, enabled = audioUrl.startsWith("http")) { Text("Extract Audio (.m4a)") }

        Text("App Update", style = MaterialTheme.typography.titleMedium)
        Button(onClick = {
            scope.launch {
                msg = "আপডেট চেক হচ্ছে…"
                msg = withContext(Dispatchers.IO) { checkForUpdate() }
            }
        }) { Text("Check for Update") }
        Text("আপডেট তথ্য GitHub update.json থেকে পড়া হয় (VidFlix/NovaFilx repo)।", style = MaterialTheme.typography.bodySmall)
    }
}

private fun downloadToCache(context: Context, url: String): File {
    val ext = url.substringBefore("?").substringAfterLast(".", "mp4").lowercase().take(4)
    val file = File(context.cacheDir, "nf_src_${System.currentTimeMillis()}.$ext")
    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15000; readTimeout = 60000
        setRequestProperty("User-Agent", "Mozilla/5.0 (Android) NovaFlix")
    }
    if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
    conn.inputStream.use { input -> file.outputStream().use { input.copyTo(it) } }
    return file
}

// Stream-copy remux: trim (seconds) and/or audio-only extraction, no re-encode.
private fun remuxMedia(context: Context, src: File, startSec: Float, endSec: Float, audioOnly: Boolean): File {
    val startUs = (startSec * 1_000_000).toLong()
    val endUs = if (endSec >= Float.MAX_VALUE / 2) Long.MAX_VALUE else (endSec * 1_000_000).toLong()
    val ext = if (audioOnly) "m4a" else "mp4"
    val out = File(context.cacheDir, "nf_out_${System.currentTimeMillis()}.$ext")
    val probe = MediaExtractor()
    probe.setDataSource(src.path)
    val selected = mutableListOf<Pair<Int, MediaFormat>>()
    for (i in 0 until probe.trackCount) {
        val fmt = probe.getTrackFormat(i)
        val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
        if (audioOnly && !mime.startsWith("audio/")) continue
        selected.add(i to fmt)
    }
    probe.release()
    if (selected.isEmpty()) throw IllegalStateException("উপযুক্ত ট্র্যাক পাওয়া যায়নি")
    val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    val trackMap = mutableMapOf<Int, Int>()
    selected.forEach { (idx, fmt) -> trackMap[idx] = muxer.addTrack(fmt) }
    muxer.start()
    val info = MediaCodec.BufferInfo()
    val buf = java.nio.ByteBuffer.allocate(5 * 1024 * 1024)
    try {
        selected.forEach { (idx, _) ->
            val ex = MediaExtractor()
            ex.setDataSource(src.path)
            ex.selectTrack(idx)
            if (startUs > 0) ex.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            while (true) {
                buf.clear()
                val size = ex.readSampleData(buf, 0)
                if (size < 0) break
                val t = ex.sampleTime
                if (t < startUs) { ex.advance(); continue }
                if (t > endUs) break
                val ti = trackMap[idx]
                if (ti != null) {
                    buf.position(0); buf.limit(size)
                    info.set(0, size, t - startUs, ex.sampleFlags)
                    muxer.writeSampleData(ti, buf, info)
                }
                ex.advance()
            }
            ex.release()
        }
    } finally {
        try { muxer.stop() } catch (e: Exception) {}
        muxer.release()
    }
    if (!out.exists() || out.length() == 0L) throw IllegalStateException("আউটপুট তৈরি হয়নি")
    return out
}

private fun copyMediaToDownloads(context: Context, f: File, mime: String, isAudio: Boolean): String {
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
        put(MediaStore.MediaColumns.MIME_TYPE, mime)
        if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/NovaFlix")
    }
    val base = if (isAudio) MediaStore.Audio.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    val uri = context.contentResolver.insert(base, values) ?: return "সেভ করা যায়নি (URI null) — স্টোরেজ অনুমতি দিন।"
    context.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
    return "সেভ হয়েছে: Downloads/NovaFlix/${f.name}"
}

private fun findStatusFiles(): List<File> {
    val roots = listOf(
        "/storage/emulated/0/Android/media/com.whatsapp/WhatsApp/Media/.Statuses",
        "/storage/emulated/0/Android/media/com.whatsapp.w4b/WhatsApp Business/Media/.Statuses",
        "/storage/emulated/0/WhatsApp/Media/.Statuses"
    )
    val out = mutableListOf<File>()
    roots.forEach { path ->
        val dir = File(path)
        if (dir.exists()) dir.listFiles()?.forEach { if (it.isFile) out.add(it) }
    }
    return out
}

private fun copyStatusToDownloads(context: Context, f: File): String {
    return try {
        val mime = when (f.extension.lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"
            "mp4" -> "video/mp4"; "3gp" -> "video/3gpp"
            else -> "application/octet-stream"
        }
        val isVideo = mime.startsWith("video")
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/NovaFlix")
        }
        val uri = if (isVideo) {
            context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        } else {
            context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } ?: return "কপি করা যায়নি (URI null) — স্টোরেজ অনুমতি দিন।"
        context.contentResolver.openOutputStream(uri)?.use { out ->
            f.inputStream().use { it.copyTo(out) }
        }
        "কপি হয়েছে: ${f.name} → Downloads/NovaFlix"
    } catch (e: Exception) {
        "কপি করা যায়নি: ${e.localizedMessage ?: "permission denied"}"
    }
}

private fun saveThumbnail(context: Context, url: String): String {
    if (!url.startsWith("http")) return "সঠিক video URL দিন।"
    return try {
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(url, HashMap())
        val bmp: Bitmap? = retriever.getFrameAtTime(1000000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?: retriever.getFrameAtTime()
        retriever.release()
        if (bmp == null) return "থাম্বনেইল তৈরি করা যায়নি (ফরম্যাট সাপোর্টেড নাও হতে পারে)।"
        val name = "novaflix_thumb_${System.currentTimeMillis()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/NovaFlix")
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return "সেভ করা যায়নি (URI null)।"
        context.contentResolver.openOutputStream(uri)?.use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
        }
        "থাম্বনেইল সেভ হয়েছে: Downloads/NovaFlix/$name"
    } catch (e: Exception) {
        "থাম্বনেইল ব্যর্থ: ${e.localizedMessage ?: "unknown error"}"
    }
}

private fun checkForUpdate(): String {
    val candidates = listOf(
        "https://raw.githubusercontent.com/sanjidur-8267/VidFlix/main/update.json",
        "https://raw.githubusercontent.com/rjtanvir750-ops/NovaFilx/main/update.json"
    )
    for (u in candidates) {
        try {
            val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 8000; requestMethod = "GET"
            }
            if (conn.responseCode in 200..299) {
                val text = conn.inputStream.readBytes().toString(Charsets.UTF_8)
                val obj = JSONObject(text)
                val latest = obj.optString("versionName", "?")
                val code = obj.optInt("versionCode", 0)
                val notes = obj.optString("releaseNotes", "")
                return "সর্বশেষ ভার্সন: $latest (code $code)। বর্তমান: 1.2.0 (code 3)। ${if (notes.isNotBlank()) "নোট: $notes" else ""}"
            }
        } catch (e: Exception) {
            // try next candidate
        }
    }
    return "আপডেট সার্ভার থেকে তথ্য পাওয়া যায়নি (ইন্টারনেট/repo চেক করুন)। বর্তমান ভার্সন 1.2.0।"
}

@Composable
private fun VaultScreen(db: AppDb, prefs: android.content.SharedPreferences) {
    var pinInput by remember { mutableStateOf("") }
    var unlocked by remember { mutableStateOf(false) }
    var newPin by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var bump by remember { mutableIntStateOf(0) }
    val savedHash = prefs.getString("vault_pin_hash", null)
    val items = remember(bump) { db.vaultItems() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Private Vault", style = MaterialTheme.typography.headlineSmall)
        if (msg.isNotBlank()) Text(msg, style = MaterialTheme.typography.bodySmall)
        if (savedHash == null) {
            Text("প্রথমবার ৪+ ডিজিটের PIN সেট করুন।", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(newPin, { newPin = it }, Modifier.fillMaxWidth(), label = { Text("New PIN") }, singleLine = true)
            Button(onClick = {
                if (newPin.length >= 4) {
                    prefs.edit().putString("vault_pin_hash", sha256(newPin)).apply()
                    unlocked = true; msg = "PIN সেট হয়েছে। Vault আনলক।"
                } else msg = "কমপক্ষে ৪ ডিজিটের PIN দিন।"
            }) { Text("Set PIN & Unlock") }
        } else if (!unlocked) {
            OutlinedTextField(pinInput, { pinInput = it }, Modifier.fillMaxWidth(), label = { Text("Enter PIN") }, singleLine = true)
            Button(onClick = {
                if (sha256(pinInput) == savedHash) { unlocked = true; msg = "" }
                else msg = "ভুল PIN।"
            }) { Text("Unlock") }
        } else {
            OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), label = { Text("Private URL / note link") }, singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(onClick = {
                    if (url.isNotBlank()) { db.putVault(url.trim(), url.trim()); url = ""; bump++ }
                }) { Text("Add to Vault") }
                OutlinedButton(onClick = { unlocked = false; pinInput = "" }) { Text("Lock") }
            }
            if (items.isEmpty()) Text("Vault খালি।")
            items.forEach { r ->
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(r.url, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { db.deleteVault(r.url); bump++ }) { Text("Delete") }
                    }
                }
            }
            TextButton(onClick = {
                prefs.edit().remove("vault_pin_hash").apply(); unlocked = false; msg = "PIN রিমুভ করা হয়েছে।"
            }) { Text("Remove PIN") }
        }
        Text("দ্রষ্টব্য: PIN সাধারণ SHA-256 দিয়ে হ্যাশ করা — অ্যাপ-লেভেল লক, এনক্রিপ্টেড ব্যাকআপ নয়।", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SettingsScreen(
    prefs: android.content.SharedPreferences,
    dark: Boolean,
    onDarkChange: (Boolean) -> Unit
) {
    var dns by remember { mutableStateOf(prefs.getString("dns_provider", "AdGuard") ?: "AdGuard") }
    var safeBrowsing by remember { mutableStateOf(prefs.getBoolean("safebrowsing", true)) }
    var wgConfig by remember { mutableStateOf(prefs.getString("wg_config", "") ?: "") }
    var msg by remember { mutableStateOf("") }

    val dnsOptions = listOf(
        "AdGuard" to "dns.adguard-dns.com",
        "Cloudflare Family" to "family.cloudflare-dns.com",
        "Quad9" to "dns.quad9.net",
        "Mullvad" to "adblock.dns.mullvad.net",
        "CleanBrowsing Family" to "doh.cleanbrowsing.org"
    )

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall)
        if (msg.isNotBlank()) Text(msg, style = MaterialTheme.typography.bodySmall)

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Dark theme")
            Switch(checked = dark, onCheckedChange = onDarkChange)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Safe Browsing (WebView)")
            Switch(checked = safeBrowsing, onCheckedChange = {
                safeBrowsing = it; prefs.edit().putBoolean("safebrowsing", it).apply()
                msg = "পরিবর্তন পরবর্তী পেজ লোড থেকে কার্যকর হবে।"
            })
        }

        Text("DNS Provider", style = MaterialTheme.typography.titleMedium)
        Text("পছন্দ সংরক্ষণ করা হয়। সিস্টেম DNS বদলাতে VPN/Private DNS দরকার — এই অ্যাপ সিস্টেম সেটিংস বদলায় না।", style = MaterialTheme.typography.bodySmall)
        dnsOptions.forEach { (name, host) ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(name)
                    Text(host, style = MaterialTheme.typography.bodySmall)
                }
                RadioButton(selected = dns == name, onClick = {
                    dns = name; prefs.edit().putString("dns_provider", name).apply()
                })
            }
        }

        Text("WireGuard VPN", style = MaterialTheme.typography.titleMedium)
        Text("এই বিল্ডে native libwg বান্ডল করা হয়নি (APK সাইজ)। আপনি কনফিগ পেস্ট করে সংরক্ষণ করতে পারেন; VPN চালাতে অফিসিয়াল WireGuard অ্যাপ ব্যবহার করুন।", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(wgConfig, { wgConfig = it }, Modifier.fillMaxWidth(), label = { Text("[Interface] ... WireGuard config") }, minLines = 3)
        Button(onClick = {
            prefs.edit().putString("wg_config", wgConfig).apply()
            msg = "WireGuard কনফিগ সংরক্ষণ করা হয়েছে।"
        }) { Text("Save WG Config") }

        Text("About", style = MaterialTheme.typography.titleMedium)
        Text("NovaFlix 1.2.0 — Kotlin + Jetpack Compose, Media3 ExoPlayer, WebView স্মার্ট ব্রাউজার।\nBuild: Gradle · targetSdk 35 · minSdk 24", style = MaterialTheme.typography.bodySmall)
    }
}
