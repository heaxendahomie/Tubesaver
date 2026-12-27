package app.tubesaver

import android.app.Activity
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

private enum class Choice(val label: String, val res: Int?) {
    HD("MP4 1080p", 1080), SMALL("MP4 720p", 720), AUDIO("MP3 audio", null)
}

private val LINK = Regex("""https?://(?:(?:[a-z0-9-]+\.)*youtube\.com|youtu\.be)/\S+""", RegexOption.IGNORE_CASE)
private const val JOB = "download"

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val text = Color.parseColor("#EEF1F5")
    private val muted = Color.parseColor("#A3ADBA")
    private val field = Color.parseColor("#282E37")
    private val accent = Color.parseColor("#FFB020")
    private val onAccent = Color.parseColor("#1B1300")
    private val good = Color.parseColor("#5FD08A")
    private val bad = Color.parseColor("#FF8276")

    private lateinit var link: EditText
    private lateinit var go: Button
    private lateinit var open: Button
    private lateinit var bar: ProgressBar
    private lateinit var status: TextView
    private val choices = mutableMapOf<Choice, Button>()
    private var choice = Choice.HD
    private var ready = false
    private var busy = false
    @Volatile private var cancelled = false
    private var saved: Pair<Uri, String>? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        buildScreen()
        if (state == null) takeShared(intent)
        prepare()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeShared(intent)
    }

    override fun onDestroy() {
        cancelled = true
        if (busy) YoutubeDL.destroyProcessById(JOB)
        worker.shutdown()
        super.onDestroy()
    }

    private fun takeShared(from: Intent?) {
        if (from?.action != Intent.ACTION_SEND) return
        val shared = from.getStringExtra(Intent.EXTRA_TEXT) ?: return
        link.setText(LINK.find(shared)?.value ?: shared)
    }

    // --- Work, off the main thread ---

    private fun prepare() {
        go.isEnabled = false
        say("Getting ready. The first time takes a minute.")
        bar.isIndeterminate = true
        worker.execute {
            val problem = try {
                YoutubeDL.init(applicationContext)
                FFmpeg.init(applicationContext)
                null
            } catch (e: Exception) {
                e.message ?: "unknown problem"
            }
            // YouTube changes often, so get the newest engine. Offline, keep the one we have.
            if (problem == null) try {
                YoutubeDL.updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.STABLE)
            } catch (_: Exception) {
            }
            runOnUiThread {
                bar.isIndeterminate = false
                ready = problem == null
                go.isEnabled = ready
                if (ready) say("Paste a link, or share one from YouTube.")
                else say("TubeSaver couldn't start: $problem", bad)
            }
        }
    }

    private fun startOrCancel() {
        if (busy) {
            cancelled = true
            go.isEnabled = false
            say("Cancelling...")
            YoutubeDL.destroyProcessById(JOB)
            return
        }
        val url = LINK.find(link.text.toString())?.value
        if (url == null) {
            say("That doesn't look like a YouTube link.", bad)
            return
        }
        cancelled = false
        open.visibility = View.GONE
        setBusy(true)
        bar.isIndeterminate = true
        say("Finding the video...")
        val picked = choice
        worker.execute {
            val work = File(externalCacheDir ?: cacheDir, "work")
            try {
                val result = download(url, picked, work)
                runOnUiThread {
                    saved = result
                    open.visibility = View.VISIBLE
                    finish("Saved in Downloads, in the TubeSaver folder.", good, 100)
                }
            } catch (e: Exception) {
                val message = if (cancelled) "Cancelled." else explain(e.message.orEmpty())
                val color = if (cancelled) muted else bad
                runOnUiThread { finish(message, color, 0) }
            } finally {
                work.deleteRecursively()
            }
        }
    }

    private fun download(url: String, picked: Choice, work: File): Pair<Uri, String> {
        work.deleteRecursively()
        work.mkdirs()
        val request = YoutubeDLRequest(url)
        request.addOption("--no-playlist")
        request.addOption("--playlist-items", "1")
        request.addOption("--windows-filenames")
        request.addOption("--no-mtime")
        request.addOption("-o", "${work.absolutePath}/%(title).60s [%(id)s] ${picked.res ?: "audio"}.%(ext)s")
        if (picked.res == null) {
            request.addOption("-f", "ba/b")
            request.addOption("-x")
            request.addOption("--audio-format", "mp3")
            request.addOption("--audio-quality", "192K")
        } else {
            request.addOption("-f", "bv*+ba/b")
            request.addOption("-S", "res:${picked.res},vcodec:h264,acodec:aac")
            request.addOption("--merge-output-format", "mp4")
            request.addOption("--remux-video", "mp4")
        }
        if (cancelled) throw IOException("Cancelled")
        YoutubeDL.execute(request, JOB) { percent, _, _ ->
            runOnUiThread {
                if (busy && !cancelled && percent > 0) {
                    bar.isIndeterminate = percent >= 100
                    bar.progress = percent.toInt()
                    say(if (percent >= 100) "Finishing up..." else "Downloading  ${percent.toInt()}%")
                }
            }
        }
        if (cancelled) throw IOException("Cancelled")
        val ext = if (picked.res == null) "mp3" else "mp4"
        val file = work.listFiles()?.firstOrNull { it.extension == ext } ?: throw IOException("No file was made.")
        return publish(file, if (picked.res == null) "audio/mpeg" else "video/mp4")
    }

    private fun publish(file: File, type: String): Pair<Uri, String> {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, type)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/TubeSaver")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Couldn't write to Downloads.")
        try {
            val out = contentResolver.openOutputStream(uri) ?: throw IOException("Couldn't write to Downloads.")
            out.use { target -> file.inputStream().use { it.copyTo(target) } }
            val finished = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            contentResolver.update(uri, finished, null, null)
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
        return uri to type
    }

    private fun explain(message: String): String {
        val low = message.lowercase()
        return when {
            "private video" in low -> "That video is private."
            "sign in" in low -> "YouTube wants a sign-in for this one, so it can't be saved here."
            "unavailable" in low -> "YouTube says that video isn't available."
            "resolve" in low || "timed out" in low || "unreachable" in low ->
                "Couldn't reach YouTube. Check your internet and try again."
            "no space" in low -> "Your phone is out of space."
            else -> message.lines().lastOrNull { it.startsWith("ERROR") }?.take(250)
                ?: message.trim().takeLast(250).ifEmpty { "Something went wrong. Try again." }
        }
    }

    // --- Screen ---

    private fun setBusy(on: Boolean) {
        busy = on
        go.text = if (on) "Cancel" else "Download"
        go.isEnabled = ready
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun finish(message: String, color: Int, progress: Int) {
        setBusy(false)
        bar.isIndeterminate = false
        bar.progress = progress
        say(message, color)
    }

    private fun say(message: String, color: Int = muted) {
        status.text = message
        status.setTextColor(color)
    }

    private fun pick(next: Choice) {
        choice = next
        choices.forEach { (c, button) -> paint(button, c == next) }
    }

    private fun paste() {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val copied = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(this).toString() else ""
        if (copied.isBlank()) say("There's no link on your clipboard yet.", bad)
        else link.setText(LINK.find(copied)?.value ?: copied)
    }

    private fun openSaved() {
        val (uri, type) = saved ?: return
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(view)
        } catch (_: android.content.ActivityNotFoundException) {
            say("No app here can play it. It's in Downloads, in the TubeSaver folder.")
        }
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        setCornerRadius(dp(8).toFloat())
    }

    private fun paint(button: Button, on: Boolean) {
        button.background = rounded(if (on) accent else field)
        button.setTextColor(if (on) onAccent else text)
        button.isSelected = on
    }

    private fun button(label: String, strong: Boolean, action: () -> Unit) = Button(this).apply {
        text = label
        setAllCaps(false)
        textSize = 15f
        stateListAnimator = null
        minHeight = dp(48)
        setPadding(dp(10), 0, dp(10), 0)
        paint(this, strong)
        setOnClickListener { action() }
    }

    private fun space(top: Int, width: Int = MATCH_PARENT, height: Int = WRAP_CONTENT) =
        LinearLayout.LayoutParams(width, height).apply { topMargin = dp(top) }

    private fun buildScreen() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(20))
        }
        page.addView(TextView(this).apply {
            text = "TubeSaver"
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(this@MainActivity.text)
        })

        link = EditText(this).apply {
            hint = "YouTube link"
            setHintTextColor(muted)
            setTextColor(this@MainActivity.text)
            background = rounded(field)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        page.addView(link, space(24))
        page.addView(button("Paste link", false) { paste() }, space(8))

        val row = LinearLayout(this)
        Choice.entries.forEachIndexed { i, c ->
            val b = button(c.label, false) { pick(c) }
            choices[c] = b
            row.addView(b, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply {
                if (i > 0) marginStart = dp(8)
            })
        }
        page.addView(row, space(24))
        pick(choice)

        go = button("Download", true) { startOrCancel() }.apply {
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
        }
        page.addView(go, space(24, height = dp(56)))

        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(accent)
            indeterminateTintList = ColorStateList.valueOf(accent)
        }
        page.addView(bar, space(16))
        status = TextView(this).apply { textSize = 15f }
        page.addView(status, space(8))
        open = button("Play it", false) { openSaved() }.apply { visibility = View.GONE }
        page.addView(open, space(16))
        page.addView(TextView(this).apply {
            text = "Keep TubeSaver open while it downloads. Only save your own videos and ones you have permission to use."
            textSize = 13f
            setTextColor(muted)
        }, space(28))

        setContentView(ScrollView(this).apply { addView(page) })
    }
}
