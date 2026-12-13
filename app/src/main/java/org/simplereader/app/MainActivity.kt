package org.simplereader.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future

private const val SITE_REQUEST = 41
private const val VPN_REQUEST = 42
private const val FILES_REQUEST = 51
private const val DELETE_PERMISSION_REQUEST = 52

internal fun Activity.immersive() {
    window.setWindowAnimations(0)
    if (Build.VERSION.SDK_INT >= 30) {
        window.insetsController?.apply {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsets.Type.systemBars())
        }
    } else {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }
}

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var cache: BookCache
    private lateinit var library: Library
    private lateinit var fonts: Fonts
    private lateinit var frame: FrameLayout
    private val settings by lazy { getSharedPreferences("reader-settings", Context.MODE_PRIVATE) }
    private var catalog: CatalogView? = null
    private var reader: ReaderView? = null
    private var browser: BrowserPanel? = null
    private val siteSession by lazy(::SiteClient)
    private val browserState = BrowserState()
    private var downloadedName: String? = null
    private var books: List<LocalBook> = emptyList()
    private val deletingBooks = hashSetOf<File>()
    private var pendingDelete: LocalBook? = null
    private var catalogNumber = 0
    private var listJob: Future<*>? = null
    private var coverJob: Future<*>? = null
    private var openJob: Future<*>? = null
    private var readJob: Future<*>? = null
    private var countJob: Future<*>? = null
    private var current: LocalBook? = null
    private var opened: ReadyBook? = null
    private var source: PageSource? = null
    private var spec: ReaderSpec? = null
    private var selected = Anchor()
    private var pendingLegacy: Double? = null
    private var resumeName: String? = null
    private var resumeBrowser = false
    private var loading: TextView? = null
    private var generation = 0
    private var countToken = 0
    private var catalogEpoch = 0
    private var foreground = false
    private var dead = false
    private var permissionAsked = false
    private var visibleSince = 0L
    private var savePending = false
    private var fontSize = 28
    private var fontWeight = 0
    private var dpiOverride = 0
    private var legacyPreferencesLoaded = false
    private var pruned = false
    private val delayedSave = Runnable { saveProgress() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        fonts = Fonts(this)
        library = Library(this)
        cache = BookCache(File(cacheDir, "book-cache"))
        frame = FrameLayout(this).apply { setBackgroundColor(Color.WHITE) }
        setContentView(frame)
        immersive()
        fontSize = settings.getInt("size", 28).coerceIn(16, 64)
        fontWeight = settings.getInt("weight", 0).coerceIn(0, 3)
        catalogNumber = state?.getInt("catalog", 0) ?: 0
        resumeName = state?.getString("book") ?: settings.getString("openBook", null)
        resumeBrowser = state?.getBoolean("browser") == true
        showCatalog()
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        immersive()
        visibleSince = SystemClock.elapsedRealtime()
        if (reader == null && current == null && browser == null) {
            loadLibrary()
            if (!storageAllowed() && !permissionAsked && !settings.getBoolean("askedFiles", false)) {
                permissionAsked = true
                frame.post { if (foreground && !storageAllowed()) askFiles() }
            }
        } else if (reader != null) {
            scheduleCount()
        }
    }

    override fun onPause() {
        foreground = false
        coverJob?.cancel(true)
        stopCounting()
        saveProgress()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("book", current?.name)
        outState.putInt("catalog", catalog?.number ?: catalogNumber)
        outState.putBoolean("browser", browser != null)
        saveProgress()
        super.onSaveInstanceState(outState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        immersive()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW && !dead) {
            worker.submit { source?.clearImages() }
        }
    }

    override fun onDestroy() {
        dead = true
        saveProgress()
        listJob?.cancel(true); coverJob?.cancel(true); openJob?.cancel(true); readJob?.cancel(true)
        stopCounting()
        browser?.close()
        worker.submit { source?.close(); source = null; library.close() }
        worker.shutdown()
        super.onDestroy()
    }

    @Deprecated("API 29 compatibility")
    override fun onBackPressed() {
        when {
            browser != null -> closeBrowser()
            reader?.jumpVisible == true -> reader?.closeJump()
            current != null -> closeBook()
            else -> exitApp()
        }
    }

    private fun storageAllowed() = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun askFiles() {
        settings.edit().putBoolean("askedFiles", true).apply()
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
                .onFailure { message("Откройте настройки Android и разрешите Librum доступ к файлам.") }
        } else requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
            FILES_REQUEST)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        when (code) {
            FILES_REQUEST -> loadLibrary()
            DELETE_PERMISSION_REQUEST -> {
                val book = pendingDelete ?: return
                pendingDelete = null
                if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) deleteBook(book)
                else Toast.makeText(this, R.string.delete_book_permission, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun message(text: String) {
        if (dead || isFinishing) return
        val dialog = AlertDialog.Builder(this).setMessage(text).setPositiveButton("ОК", null).create()
        dialog.setOnDismissListener { immersive(); visibleSince = SystemClock.elapsedRealtime() }
        dialog.show()
    }

    private fun showCatalog() {
        frame.removeAllViews()
        loading = null
        val view = CatalogView(this, ::covers, ::openBook, ::deleteBook, ::showBrowser, ::askFiles, ::exitApp)
        catalog = view
        view.number = catalogNumber
        frame.addView(view)
        view.library(books, !storageAllowed())
    }

    private fun loadLibrary() {
        listJob?.cancel(true)
        val view = catalog ?: return
        if (!storageAllowed()) { view.library(emptyList(), true); return }
        val readOldSettings = !legacyPreferencesLoaded
        val initialPage = if (books.isEmpty()) catalogNumber else view.number
        listJob = worker.submit {
            try {
                val legacy = if (readOldSettings) library.legacySettings() else ""
                val root = downloadRoot()
                if (!root.exists()) root.mkdirs()
                val found = library.scan(root)
                runOnUiThread {
                    if (dead || catalog !== view || browser != null || current != null) return@runOnUiThread
                    if (readOldSettings) {
                        legacyPreferencesLoaded = true
                        fontSize = settings.getInt("size", legacyField(legacy, "sr_font_size")?.toIntOrNull() ?: 28).coerceIn(16, 64)
                        fontWeight = settings.getInt("weight", legacyField(legacy, "sr_font_weight")?.toIntOrNull() ?: 0).coerceIn(0, 3)
                        val dpi = (legacyField(legacy, "screen_dpi")?.toIntOrNull() ?: 0).coerceIn(0, 640)
                        if (dpi != dpiOverride) {
                            dpiOverride = dpi
                            showCatalog()
                        }
                    }
                    books = found
                    val downloadedIndex = downloadedName?.let { name -> found.indexOfFirst { it.name == name } }
                    downloadedName = null
                    catalog?.library(found, false, downloadedIndex?.takeIf { it >= 0 }?.div(BOOKS_PER_PAGE) ?: initialPage)
                    val target = resumeName?.let { name -> found.firstOrNull { it.name == name } }
                    resumeName = null
                    if (target != null) openBook(target)
                    else if (resumeBrowser) { resumeBrowser = false; showBrowser() }
                }
            } catch (_: CancellationException) {
            } catch (_: Exception) {
                runOnUiThread { if (!dead && catalog === view) view.library(emptyList(), true) }
            }
        }
    }

    private fun covers(visible: List<LocalBook>, w: Int, h: Int) {
        coverJob?.cancel(true)
        val view = catalog ?: return
        val epoch = ++catalogEpoch
        if (!foreground || visible.isEmpty() || browser != null || current != null) return
        coverJob = worker.submit {
            if (!pruned) { cache.prune(); pruned = true }
            for (book in visible) {
                active()
                val preview = try { cache.preview(book, w, h) }
                catch (_: CancellationException) { return@submit }
                catch (_: Exception) { Preview(book.name, "Автор неизвестен", null, true) }
                runOnUiThread { if (!dead && catalog === view && epoch == catalogEpoch && current == null) view.preview(book, preview) }
            }
        }
    }

    private fun deleteBook(book: LocalBook) {
        if (dead || catalog == null || current != null || pendingDelete != null) return
        if (Build.VERSION.SDK_INT == 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingDelete = book
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), DELETE_PERMISSION_REQUEST)
            return
        }
        if (!deletingBooks.add(book.file)) return
        coverJob?.cancel(true)
        worker.submit {
            val deleted = runCatching { library.delete(book) }.getOrDefault(false)
            if (deleted) runCatching { cache.remove(book) }
            runOnUiThread {
                deletingBooks.remove(book.file)
                if (dead || isFinishing) return@runOnUiThread
                if (deleted) {
                    books = books.filterNot { it.identity == book.identity }
                    catalog?.library(books, false)
                } else {
                    Toast.makeText(this, getString(R.string.delete_book_failed, book.title), Toast.LENGTH_SHORT).show()
                    loadLibrary()
                }
            }
        }
    }

    private fun openBook(book: LocalBook) {
        if (current != null || book.file in deletingBooks || pendingDelete?.file == book.file) return
        if (book.kind == "djvu") {
            val uri = Uri.Builder().scheme("content").authority("$packageName.books").appendPath(book.name).build()
            try { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/vnd.djvu").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
            catch (_: android.content.ActivityNotFoundException) { message("Для DjVu требуется установленная читалка DjVu.") }
            return
        }
        catalogNumber = catalog?.number ?: catalogNumber
        coverJob?.cancel(true); listJob?.cancel(true)
        val token = ++generation
        current = book
        selected = book.state.anchor
        pendingLegacy = book.state.fraction.takeIf { book.state.legacyPending }
        loading = TextView(this).apply {
            text = "Открытие книги…"; textSize = 18f; setPadding(16, 12, 16, 12); setTextColor(Color.BLACK)
            setBackgroundColor(Color.WHITE)
        }.also { frame.addView(it, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)) }
        openJob = worker.submit {
            try {
                val ready = cache.prepare(book)
                runOnUiThread {
                    if (dead || token != generation) return@runOnUiThread
                    catalog = null
                    opened = ready
                    val view = ReaderView(this, ready.title, ::resizeReader, ::scaleText, ::toggleWeight,
                        { visibleSince = SystemClock.elapsedRealtime(); requestPage(it, false) }, ::closeBook, ::exitApp, ::turn)
                    view.setHeavy(fontWeight > 0)
                    reader = view
                    frame.removeAllViews(); frame.addView(view)
                    loading = null
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                runOnUiThread {
                    if (!dead && token == generation) {
                        closeBook()
                        message((e as? BookError)?.message ?: "Не удалось открыть книгу. Проверьте файл.")
                    }
                }
            }
        }
    }

    private fun resizeReader(w: Int, h: Int) {
        val ready = opened ?: return
        if (reader == null || dead || w <= 0 || h <= 0) return
        val newSpec = ReaderSpec(w, h, fontSize, fontWeight, dpiOverride)
        if (newSpec == spec) return
        stopCounting()
        readJob?.cancel(true)
        val before = selected
        val oldFraction = pendingLegacy
        val xpointer = current?.state?.layout?.removePrefix("legacy:").orEmpty().takeIf { oldFraction != null }
        spec = newSpec
        reader?.resetPagination()
        val token = ++generation
        readJob = worker.submit {
            try {
                source?.close(); source = null
                active()
                val created = if (ready.book.kind == "pdf") PdfPages(ready.book.file, newSpec)
                    else TextPages(ready, newSpec, fonts.serif, fonts.serifBold)
                source = created
                val migrated = xpointer?.let { ready.legacyAnchor(it) }
                val page = created.page(created.locate(migrated ?: before, oldFraction.takeIf { migrated == null }))
                active()
                runOnUiThread {
                    if (dead || generation != token) return@runOnUiThread
                    readJob = null
                    pendingLegacy = null
                    displayPage(page, migrated ?: before.takeIf { oldFraction == null })
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) { readerFailed(e, token) }
        }
    }

    private fun readerFailed(e: Exception, token: Int) = runOnUiThread {
        if (!dead && generation == token) {
            closeBook()
            message((e as? BookError)?.message ?: "Не удалось отобразить книгу. Проверьте файл.")
        }
    }

    private fun displayPage(page: ReaderPage, persistentAnchor: Anchor? = null) {
        val book = current ?: return
        val view = reader ?: return
        view.page = page
        if (page.total > 0) view.totalKnown = page.total
        selected = persistentAnchor?.takeIf { it >= page.anchor } ?: page.anchor
        book.state.anchor = selected
        book.state.last = System.currentTimeMillis() / 1000
        book.state.fraction = page.fraction
        book.state.legacyPending = false
        visibleSince = SystemClock.elapsedRealtime()
        savePending = true
        frame.removeCallbacks(delayedSave); frame.postDelayed(delayedSave, 750)
        settings.edit().putString("openBook", book.name).apply()
        scheduleCount()
    }

    private fun stopCounting() { countToken++; countJob?.cancel(true); countJob = null }

    private fun scheduleCount() {
        val view = reader ?: return
        if (!foreground || view.page == null || view.totalKnown > 0 || countJob != null || readJob != null) return
        val token = generation
        val countEpoch = countToken
        countJob = worker.submit {
            try {
                val paging = source ?: return@submit
                val n = paging.countChunk()
                runOnUiThread {
                    if (dead || token != generation || countEpoch != countToken) return@runOnUiThread
                    countJob = null
                    if (n > 0) reader?.totalKnown = n else scheduleCount()
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                runOnUiThread {
                    if (!dead && token == generation && countEpoch == countToken) readerFailed(e, token)
                }
            }
        }
    }

    private fun saveProgress() {
        frame.removeCallbacks(delayedSave)
        val book = current ?: return
        if (!savePending) return
        savePending = false
        val state = book.state.copy()
        worker.submit {
            try { library.save(book, state) }
            catch (_: Exception) {
                runOnUiThread {
                    if (!dead) {
                        if (current === book) savePending = true
                        message("Не удалось сохранить позицию. Проверьте свободное место.")
                    }
                }
            }
        }
    }

    private fun turn(delta: Int) {
        val view = reader ?: return
        val before = view.page ?: return
        if (delta < 0 && before.number == 1) return
        requestPage(before.number + delta, delta > 0)
    }

    private fun requestPage(number: Int, forward: Boolean) {
        if (readJob != null) return
        val view = reader ?: return
        val before = view.page ?: return
        val dwell = SystemClock.elapsedRealtime() - visibleSince
        val book = current ?: return
        val token = generation
        val layout = if (before.fixed) "pdf" else spec?.token.orEmpty()
        stopCounting()
        readJob = worker.submit {
            try {
                val page = source?.page(number) ?: return@submit
                runOnUiThread {
                    if (dead || generation != token) return@runOnUiThread
                    readJob = null
                    val done = forward && book.state.turn(before.number, page.number,
                        page.total.takeIf { it > 0 } ?: maxOf(page.number + 1, view.totalKnown), dwell, layout)
                    if (before.number != page.number || !forward) displayPage(page)
                    else {
                        if (page.total > 0) view.totalKnown = page.total
                        savePending = true; saveProgress()
                    }
                    if (done) message("Книга прочитана. Она останется в каталоге.")
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) { readerFailed(e, token) }
        }
    }

    private fun scaleText(delta: Int) = changeFont((fontSize + delta).coerceIn(16, 64), fontWeight)

    private fun toggleWeight() = changeFont(fontSize, if (fontWeight == 0) 3 else 0)

    private fun changeFont(size: Int, weight: Int) {
        val view = reader ?: return
        if (view.page?.fixed != false || (size == fontSize && weight == fontWeight)) return
        view.closeJump()
        saveProgress()
        fontSize = size; fontWeight = weight
        view.setHeavy(weight > 0)
        settings.edit().putInt("size", size).putInt("weight", weight).apply()
        view.post { if (reader === view) resizeReader(view.readingWidth, view.readingHeight) }
    }

    private fun exitApp() {
        browser?.close()
        browser = null
        saveProgress()
        settings.edit().remove("openBook").apply()
        finishAndRemoveTask()
    }

    private fun closeBook() {
        saveProgress()
        settings.edit().remove("openBook").apply()
        generation++
        stopCounting()
        readJob?.cancel(true); openJob?.cancel(true)
        readJob = null; openJob = null
        worker.submit { source?.close(); source = null }
        current = null; opened = null; reader = null; spec = null
        showCatalog()
        loadLibrary()
    }

    private fun showBrowser() {
        if (browser != null || current != null || dead) return
        catalogNumber = catalog?.number ?: catalogNumber
        catalog = null
        coverJob?.cancel(true); listJob?.cancel(true)
        frame.removeAllViews()
        val panel = BrowserPanel(this, browserState, siteSession, ::requestVpn, ::closeBrowser, ::exitApp, ::openSite) { filename ->
            downloadedName = filename
            closeBrowser()
            Toast.makeText(this, "Книга сохранена", Toast.LENGTH_SHORT).show()
        }
        browser = panel
        frame.addView(panel.view)
        panel.start()
    }

    private fun closeBrowser() {
        val panel = browser ?: return
        browser = null
        panel.close()
        showCatalog()
        loadLibrary()
    }

    private fun requestVpn(request: Intent) {
        @Suppress("DEPRECATION")
        startActivityForResult(request, VPN_REQUEST)
    }

    private fun openSite(request: Intent) {
        @Suppress("DEPRECATION")
        startActivityForResult(request, SITE_REQUEST)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    @Deprecated("API 29 compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            SITE_REQUEST -> browser?.fallbackResult(resultCode, data)
            VPN_REQUEST -> browser?.vpnPermission(resultCode == RESULT_OK)
        }
    }
}

