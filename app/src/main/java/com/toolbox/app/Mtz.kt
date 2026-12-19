@file:OptIn(ExperimentalMaterial3Api::class)
package com.toolbox.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.toolbox.app.ui.components.*
import com.toolbox.app.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipFile

/** ثيمات MIUI بصيغة mtz: قراءة المعلومات + نسخ لمسار تطبيق الثيمات + فتحه (مع Shizuku عند توفره). */
object Mtz {
    const val TM = "com.android.thememanager"

    class Info(val file: File, val title: String, val author: String, val parts: List<String>, val preview: Bitmap?)

    fun read(f: File): Info {
        var title = f.nameWithoutExtension
        var author = ""
        val parts = linkedSetOf<String>()
        var prev: Bitmap? = null
        try {
            ZipFile(f).use { z ->
                val es = z.entries().toList()
                es.forEach { e ->
                    val top = e.name.substringBefore('/')
                    if (top.isNotEmpty() && top != "preview" && top != "description.xml" && top != "META-INF") parts += top
                }
                z.getEntry("description.xml")?.let { e ->
                    val x = z.getInputStream(e).bufferedReader().readText()
                    fun tag(t: String) = Regex("<$t[^>]*>\\s*(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?\\s*</$t>", RegexOption.DOT_MATCHES_ALL)
                        .find(x)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
                    tag("title")?.let { title = it }
                    (tag("author") ?: tag("designer"))?.let { author = it }
                }
                val pe = es.filter {
                    val n = it.name.lowercase()
                    !it.isDirectory && n.startsWith("preview/") && (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp"))
                }.minByOrNull { it.name }
                if (pe != null) {
                    val bytes = z.getInputStream(pe).readBytes()
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                    var s = 1
                    while (o.outWidth / (s * 2) >= 500) s *= 2
                    prev = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s })
                }
            }
        } catch (_: Throwable) {}
        return Info(f, title, author, parts.toList(), prev)
    }

    fun scan(): List<File> {
        val roots = listOf("Download", "MIUI/theme", "Documents", "Telegram", "").map { if (it.isEmpty()) ROOT else File(ROOT, it) }
        return roots.filter { it.isDirectory }.flatMap { r ->
            try { r.walkTopDown().maxDepth(if (r == ROOT) 1 else 3).filter { it.isFile && it.extension.equals("mtz", true) }.toList() } catch (_: Throwable) { emptyList() }
        }.distinctBy { it.path }.sortedByDescending { it.lastModified() }
    }


    /** يقرأ dumpsys package ويرجع (مكوّن، نوع) لكل فلتر VIEW، الأقرب لـ mtz/theme أولًا. */
    fun filters(dump: String): List<Pair<String, String>> {
        val head = Regex("^\\s+[0-9a-f]+ ([\\w.]+/[\\w.$]+) filter [0-9a-f]+")
        val blocks = mutableListOf<Pair<String, MutableList<String>>>()
        for (ln in dump.lines()) {
            val m = head.find(ln)
            if (m != null) blocks += m.groupValues[1] to mutableListOf()
            else if (blocks.isNotEmpty() && ln.startsWith("   ")) blocks.last().second += ln.trim()
        }
        return blocks.filter { (_, ls) -> ls.any { it.contains("android.intent.action.VIEW") } }
            .map { (comp, ls) ->
                val t = Regex("Type: \"([^\"]+)\"").find(ls.joinToString("\n"))?.groupValues?.get(1) ?: ""
                val score = (if (ls.any { it.contains("mtz", true) }) 2 else 0) + (if (comp.contains("theme", true)) 1 else 0)
                Triple(comp, if (t.contains('*')) (if (t.startsWith("application/")) "application/octet-stream" else "") else t, score)
            }.sortedByDescending { it.third }.map { it.first to it.second }.distinct().take(12)
    }

    /** يشغّل نشاطًا محددًا من تطبيق الثيمات على الملف (Shizuku). */
    fun launch(f: File, comp: String, type: String): String {
        val d = File(ROOT, "MIUI/theme/${f.name}")
        val src = if (d.exists()) d else f
        val (code, out) = Sh.run("am start -a android.intent.action.VIEW -n $comp -d ${Sh.q("file://" + src.path)}" + (if (type.isNotEmpty()) " -t $type" else ""))
        val bad = code != 0 || out.contains("Error", true) || out.contains("Exception", true)
        return (if (bad) "✘ " else "▶ ") + comp.substringAfterLast('/') + (if (bad) ": " + out.trim().lines().lastOrNull().orEmpty().take(70) else tr(" — شغّلته، شوف الشاشة", " — launched"))
    }

    /** ينسخ الثيم لمسارات تطبيق الثيمات، ثم (اختياريًا) يفتحه. يرجع سجلًا نصيًا بما جرى. */
    fun install(c: Context, f: File, open: Boolean): String {
        val log = StringBuilder()
        fun l(s: String) { log.appendLine(s) }
        val shell = Sh.shizukuOk() || Sh.root()
        val dst = File(ROOT, "MIUI/theme/${f.name}")
        try {
            dst.parentFile?.mkdirs()
            if (f.path != dst.path) f.copyTo(dst, overwrite = true)
            l("✔ MIUI/theme/${f.name}")
        } catch (t: Throwable) { l("✘ MIUI/theme: ${t.message}") }
        val src = if (dst.exists()) dst else f
        if (shell) {
            val d2 = "${ROOT.path}/Android/data/$TM/files/MIUI/theme"
            val (code, out) = Sh.run("mkdir -p ${Sh.q(d2)} && cp -f ${Sh.q(src.path)} ${Sh.q("$d2/${f.name}")}")
            l(if (code == 0) "✔ Android/data/$TM (Shizuku)" else "✘ Android/data: ${out.trim().take(120)}")
        } else l(tr("• بدون Shizuku: تخطّيت نسخ Android/data", "• No Shizuku: skipped Android/data copy"))
        if (!open) return log.toString()

        if (shell) Sh.run("am force-stop $TM")
        try { l("• Themes " + c.packageManager.getPackageInfo(TM, 0).versionName) }
        catch (_: Throwable) { l(tr("✘ تطبيق الثيمات غير موجود", "✘ Themes app not found")); return log.toString() }
        var opened = false
        val uri = try { uriFor(c, src).also { c.grantUriPermission(TM, it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } } catch (_: Throwable) { null }
        // 1) نسأل النظام أي نشاط في تطبيق الثيمات يقبل فتح هذا الملف
        if (uri != null) for (t in listOf("application/octet-stream", "application/zip", "application/x-zip-compressed", "application/vnd.miui.theme", "application/x-miui-theme", "application/miui-theme", "*/*")) {
            val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, t).setPackage(TM)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            val ri = c.packageManager.resolveActivity(i, 0) ?: continue
            try { c.startActivity(i); opened = true; l("✔ ${ri.activityInfo.name.substringAfterLast('.')} ($t)"); break }
            catch (e: Throwable) { l("✘ ${ri.activityInfo.name.substringAfterLast('.')}: " + (e.message ?: "").take(60)) }
        }
        if (uri != null && !opened) l(tr("• لا نشاط في الثيمات يقبل VIEW من تطبيق عادي", "• No Themes activity accepts VIEW from a normal app"))
        // 2) عبر Shizuku: نقرأ فلاتر تطبيق الثيمات ونجرّب كل نشاط يقبل VIEW
        if (!opened && shell) {
            val cands = filters(Sh.run("dumpsys package $TM").second)
            l(tr("• أنشطة VIEW في الثيمات: ", "• Themes VIEW activities: ") + cands.size)
            for ((comp, type) in cands) {
                val cmd = "am start -a android.intent.action.VIEW -n $comp -d ${Sh.q("file://" + src.path)}" + (if (type.isNotEmpty()) " -t $type" else "")
                val (code, out) = Sh.run(cmd)
                val bad = code != 0 || out.contains("Error", true) || out.contains("Exception", true)
                if (!bad) { opened = true; l("✔ ${comp.substringAfterLast('/')}"); break } else l("✘ ${comp.substringAfterLast('/')}: " + out.trim().lines().lastOrNull().orEmpty().take(60))
            }
        }
        // 3) آخر حل: فتح تطبيق الثيمات نفسه
        if (!opened) {
            try {
                val i = c.packageManager.getLaunchIntentForPackage(TM)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (i != null) { c.startActivity(i); l(tr("• فتحت تطبيق الثيمات فقط (لم أجد طريقة استيراد مباشرة): افتح «ثيماتي ← محلي»", "• Opened Themes app only: go to My themes → Local")) }
            } catch (t: Throwable) { l("✘ " + (t.message ?: "").take(80)) }
        }
        return log.toString()
    }
}

@Composable
fun MtzScreen(arg: String) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var files by remember { mutableStateOf<List<File>>(emptyList()) }
    var sel by remember { mutableStateOf(if (arg.isNotEmpty()) File(arg) else null) }
    var info by remember { mutableStateOf<Mtz.Info?>(null) }
    var log by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var cands by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    val shz = remember(Tick.n) { Sh.shizukuOk() }
    val up = remember(Tick.n) { Sh.shizukuUp() }

    LaunchedEffect(Unit) { files = withContext(Dispatchers.IO) { Mtz.scan() } }
    LaunchedEffect(sel) { info = sel?.let { f -> withContext(Dispatchers.IO) { Mtz.read(f) } }; log = "" }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) scope.launch { sel = withContext(Dispatchers.IO) { copyToCache(c, u) } }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            SectionCard(title = "Shizuku") {
                Text(when {
                    shz -> tr("مفعّل ✔ — سأنسخ الثيم لمسارات محمية وأفتحه بصلاحية shell", "Active ✔ — themes are copied to protected paths via shell")
                    up -> tr("يعمل لكن لم تُمنح الصلاحية", "Running, permission not granted")
                    else -> tr("غير مشغّل — شغّله من تطبيق Shizuku (يعمل بدونه لكن بطرق أقل)", "Not running — start it from the Shizuku app (works without, with fewer methods)")
                }, style = MaterialTheme.typography.bodyMedium, color = TextMid)
                if (up && !shz) { Spacer(Modifier.height(8.dp)); GhostPill(tr("طلب الصلاحية", "Request"), { Sh.ask() }) }
            }
        }
        item { PrimaryPill(tr("اختيار ملف mtz…", "Pick .mtz file…"), { picker.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth()) }

        val inf = info
        if (inf != null) item {
            SectionCard(title = inf.title) {
                inf.preview?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxWidth().height(240.dp), contentScale = ContentScale.Fit) }
                if (inf.author.isNotBlank()) Text(tr("المصمم: ", "Author: ") + inf.author, style = MaterialTheme.typography.bodyMedium, color = TextMid)
                Text(fmt(inf.file.length()) + " • " + inf.file.name, style = MaterialTheme.typography.bodySmall, color = TextMid)
                if (inf.parts.isNotEmpty()) Text(tr("المحتوى: ", "Contains: ") + inf.parts.take(12).joinToString("، "), style = MaterialTheme.typography.bodySmall, color = TextMid)
                Spacer(Modifier.height(10.dp))
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPill(tr("تثبيت وفتح", "Install & open"), {
                        scope.launch { busy = true; log = withContext(Dispatchers.IO) { Mtz.install(c, inf.file, true) }; busy = false }
                    })
                    GhostPill(tr("نسخ فقط", "Copy only"), {
                        scope.launch { busy = true; log = withContext(Dispatchers.IO) { Mtz.install(c, inf.file, false) }; busy = false }
                    })
                }
                if (shz && !busy) {
                    Spacer(Modifier.height(8.dp))
                    GhostPill(tr("جرّب أنشطة الفتح يدويًا", "Try open activities manually"), {
                        scope.launch { cands = withContext(Dispatchers.IO) { Mtz.filters(Sh.run("dumpsys package ${Mtz.TM}").second) } }
                    })
                    cands.forEach { (comp, type) ->
                        Spacer(Modifier.height(6.dp))
                        GhostPill(comp.substringAfterLast('/').substringAfterLast('.') + (if (type.isNotEmpty()) " · $type" else ""), {
                            scope.launch { log = withContext(Dispatchers.IO) { Mtz.launch(inf.file, comp, type) } }
                        })
                    }
                }
                if (log.isNotBlank()) { Spacer(Modifier.height(8.dp)); Text(log.trim(), style = MaterialTheme.typography.bodySmall, color = TextHi) }
            }
        }

        if (files.isNotEmpty()) item { Text(tr("ثيمات وُجدت في جوالك", "Found on your phone"), style = MaterialTheme.typography.labelLarge, color = TextMid) }
        items(files, key = { it.path }) { f ->
            ItemRow(f.nameWithoutExtension, fmt(f.length()) + " • " + (f.parent ?: "").removePrefix(ROOT.path), Icons.Rounded.Palette, AccEditor, null) { sel = f }
        }
    }
}
