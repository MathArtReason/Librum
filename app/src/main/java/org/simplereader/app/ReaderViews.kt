package org.simplereader.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.SpannableString
import android.text.TextUtils
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

internal class Fonts(private val context: Context) {
    val serif: Typeface by lazy { Typeface.createFromAsset(context.assets, "NotoSerif-Regular.ttf") }
    val serifBold: Typeface by lazy { Typeface.createFromAsset(context.assets, "NotoSerif-Bold.ttf") }
}

internal fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

internal fun Context.border(foreground: Int = Color.BLACK, fill: Int = Color.WHITE) = GradientDrawable().apply {
    setColor(fill)
    setStroke(dp(1).coerceAtLeast(1), foreground)
}

internal fun Context.label(value: CharSequence, size: Float, bold: Boolean = false) = TextView(this).apply {
    text = value
    textSize = size
    setTextColor(Color.BLACK)
    if (bold) setTypeface(null, Typeface.BOLD)
}

internal fun Button.ink(selected: Boolean = false, framed: Boolean = true) {
    val light = if (isEnabled) Color.BLACK else 0xff777777.toInt()
    val fill = if (selected) Color.BLACK else Color.WHITE
    setTextColor(if (selected) Color.WHITE else light)
    background = if (framed) context.border(if (isEnabled) Color.BLACK else 0xffb0b0b0.toInt(), fill)
        else android.graphics.drawable.ColorDrawable(fill)
}

internal fun Context.action(value: String, onClick: () -> Unit) = Button(this).apply {
    text = value
    textSize = 15f
    isAllCaps = false
    minHeight = dp(40); minimumHeight = 0; minWidth = 0; minimumWidth = 0
    stateListAnimator = null
    setPadding(dp(6), dp(3), dp(6), dp(3))
    ink()
    setOnClickListener { onClick() }
}

internal fun Context.column() = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setBackgroundColor(Color.WHITE)
}

internal fun LinearLayout.addLine(view: View, gap: Int = 0, height: Int = -2) {
    addView(view, LinearLayout.LayoutParams(-1, height).apply { topMargin = context.dp(gap) })
}

internal fun Context.actionRow(vararg controls: View) = LinearLayout(this).apply {
    isBaselineAligned = false
    for ((i, control) in controls.withIndex()) {
        addView(control, LinearLayout.LayoutParams(0, -1, 1f).apply {
            if (i > 0) marginStart = dp(4)
        })
    }
}

internal fun Context.rule() = View(this).apply { setBackgroundColor(Color.BLACK) }

internal fun Context.tabs(browser: Boolean, change: () -> Unit) = column().apply {
    val books = action("Мои книги") { if (browser) change() }
    val search = action("Скачать книгу") { if (!browser) change() }
    books.ink(!browser, false); search.ink(browser, false)
    books.isSelected = !browser; search.isSelected = browser
    books.setTypeface(null, Typeface.BOLD); search.setTypeface(null, Typeface.BOLD)
    val row = LinearLayout(context).apply {
        isBaselineAligned = false
        addView(books, LinearLayout.LayoutParams(0, -1, 1f))
        addView(search, LinearLayout.LayoutParams(0, -1, 1f))
    }
    addLine(row, height = dp(46))
    addLine(rule(), height = dp(1))
}

internal class CatalogView(context: Context, private val onVisible: (List<LocalBook>, Int, Int) -> Unit,
    private val open: (LocalBook) -> Unit, private val delete: (LocalBook) -> Unit,
    browser: () -> Unit, private val permission: () -> Unit,
    exit: () -> Unit) : LinearLayout(context) {
    private val labels = listOf("Начатые", "Новые", "Прочитанные")
    private var pages: List<List<LocalBook>> = listOf(emptyList())
    private var denied = false
    private val previous = context.action("Назад") { move(-1) }
    private val next = context.action("Вперёд") { move(1) }
    private val rows = context.column()
    private val scroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER
        addView(rows, FrameLayout.LayoutParams(-1, -2))
    }
    private val cards = HashMap<String, CatalogCard>()
    private val previews = HashMap<String, Preview>()
    var number = 0

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.WHITE)
        addLine(context.tabs(false, browser))
        val commands = context.column().apply { setPadding(context.dp(8), context.dp(8), context.dp(8), context.dp(8)) }
        val home = context.action("Домой") {}.apply { isEnabled = false; ink() }
        commands.addLine(context.actionRow(previous, next), height = context.dp(40))
        commands.addLine(context.actionRow(home, context.action("Выход", exit)), gap = 4, height = context.dp(40))
        addLine(commands)
        addView(scroll, LayoutParams(-1, 0, 1f))
        render()
    }

    fun library(books: List<LocalBook>, denied: Boolean, requested: Int? = null) {
        this.denied = denied
        pages = catalogPages(books)
        render(requested ?: number)
    }

    fun preview(book: LocalBook, item: Preview) {
        val card = cards[book.identity] ?: return
        previews[book.identity] = item
        card.bind(item)
    }

    private fun move(delta: Int) = render(number + delta)

    private fun render(requested: Int = number) {
        number = requested.coerceIn(0, pages.lastIndex)
        previous.isEnabled = number > 0
        next.isEnabled = number < pages.lastIndex
        previous.ink(); next.ink()
        rows.contentDescription = if (pages.size > 1) "Страница каталога ${number + 1} из ${pages.size}" else null
        rows.removeAllViews()
        cards.clear()
        val books = pages[number]
        previews.keys.retainAll(books.map(LocalBook::identity).toSet())
        if (books.isEmpty()) {
            if (denied) rows.addLine(context.action("Разрешить доступ к папке Download", permission), height = context.dp(48))
            else rows.addLine(context.label("Здесь появятся книги из папки Download.", 15f).apply {
                setPadding(context.dp(12), context.dp(12), context.dp(12), context.dp(12))
            })
        }
        var category = -1
        for (book in books) {
            if (book.state.category != category) {
                val section = context.label(labels[book.state.category], 16f, true).apply {
                    gravity = Gravity.CENTER
                    setAccessibilityHeading(true)
                }
                rows.addLine(section, height = context.dp(38))
                rows.addLine(context.rule(), height = context.dp(1))
                category = book.state.category
            }
            val card = CatalogCard(context, book, { open(book) }, { delete(book) })
            cards[book.identity] = card
            rows.addLine(card)
            rows.addLine(context.rule(), height = context.dp(1))
            card.bind(previews[book.identity])
        }
        scroll.scrollTo(0, 0)
        onVisible(books.filterNot { it.identity in previews }, context.dp(68), context.dp(98))
    }
}

private class CatalogCard(context: Context, private val book: LocalBook, open: () -> Unit,
    delete: () -> Unit) : LinearLayout(context) {
    private val cover = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val placeholder = context.label("Книга", 11f).apply {
        gravity = Gravity.CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val title = context.label("", 16f, true)
    private val author = context.label("", 13f).apply { setTextColor(0xff444444.toInt()) }

    init {
        isBaselineAligned = false
        setPadding(context.dp(12), context.dp(12), context.dp(12), context.dp(12))
        isFocusable = true
        setOnClickListener { open() }
        val picture = FrameLayout(context).apply {
            background = context.border(fill = 0xffeeeeee.toInt())
            setPadding(context.dp(1), context.dp(1), context.dp(1), context.dp(1))
            addView(placeholder, FrameLayout.LayoutParams(-1, -1))
            addView(cover, FrameLayout.LayoutParams(-1, -1))
        }
        addView(picture, LayoutParams(context.dp(68), context.dp(98)))
        val info = context.column().apply {
            setPadding(0, context.dp(2), 0, 0)
            title.maxLines = 3; title.ellipsize = TextUtils.TruncateAt.END
            author.maxLines = 2; author.ellipsize = TextUtils.TruncateAt.END
            addLine(title); addLine(author, gap = 5)
        }
        addView(info, LayoutParams(0, -2, 1f).apply { marginStart = context.dp(12) })
        val trash = ImageButton(context).apply {
            background = context.border()
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(R.drawable.ic_delete_book)
            contentDescription = context.getString(R.string.delete_book, book.title)
            setOnClickListener { delete() }
        }
        addView(trash, LayoutParams(context.dp(48), context.dp(48)).apply {
            gravity = Gravity.CENTER_VERTICAL
            marginStart = context.dp(8)
        })
    }

    fun bind(preview: Preview?) {
        title.text = preview?.title ?: book.title
        author.text = if (preview?.error == true) "Не удалось прочитать файл" else preview?.author ?: "Автор неизвестен"
        cover.setImageBitmap(preview?.cover)
        placeholder.visibility = if (preview?.cover == null) View.VISIBLE else View.INVISIBLE
    }
}

internal class ReaderView(context: Context, title: String, private val resize: (Int, Int) -> Unit,
    private val changeSize: (Int) -> Unit, private val changeWeight: () -> Unit,
    private val jumpTo: (Int) -> Unit, home: () -> Unit, exit: () -> Unit,
    private val turn: (Int) -> Unit) : LinearLayout(context) {
    private val pageSurface = PageSurface(context)
    private val smaller = tool("А−", "Меньше") { changeSize(-1) }
    private val larger = tool("А+", "Больше") { changeSize(1) }
    private val weight = tool("А", "Жирность", changeWeight)
    private val counter = tool("–/–", "Страница") { if (jumpVisible) closeJump() else openJump() }
    private val jumpLabel = context.label("", 14f).apply { gravity = Gravity.CENTER; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val jumpRange = SeekBar(context).apply {
        max = 0
        min = 0
        contentDescription = "Номер страницы"
        progressTintList = ColorStateList.valueOf(Color.BLACK)
        thumbTintList = ColorStateList.valueOf(Color.BLACK)
    }
    private val jumpAction = context.action("Перейти") {
        val target = jumpRange.progress + 1
        closeJump()
        jumpTo(target)
    }.apply { ink(selected = true) }
    private val jumpPanel = context.column().apply {
        visibility = View.GONE
        background = context.border()
        setPadding(context.dp(8), context.dp(5), context.dp(8), context.dp(8))
        addLine(jumpLabel)
        addLine(jumpRange, height = context.dp(38))
        addLine(jumpAction, gap = 3, height = context.dp(40))
    }
    val jumpVisible get() = jumpPanel.visibility == View.VISIBLE
    val readingWidth get() = pageSurface.width
    val readingHeight get() = pageSurface.height
    var page: ReaderPage? = null
        set(value) {
            field = value
            pageSurface.invalidate()
            updateTools()
        }
    var totalKnown = 0
        set(value) { field = value; updateTools() }
    private val total get() = page?.total?.takeIf { it > 0 } ?: totalKnown

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.WHITE)
        val chrome = context.column().apply {
            setPadding(context.dp(8), context.dp(8), context.dp(8), context.dp(4))
            addLine(context.actionRow(smaller, larger, weight, counter))
            addLine(context.actionRow(context.action("Домой", home), context.action("Выход", exit)),
                gap = 4, height = context.dp(40))
        }
        addLine(chrome)
        addLine(context.label(title, 14f).apply {
            gravity = Gravity.CENTER
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            setPadding(context.dp(14), context.dp(8), context.dp(14), context.dp(12))
        })
        val reading = FrameLayout(context).apply {
            setPadding(context.dp(14), 0, context.dp(14), context.dp(12))
            addView(pageSurface, FrameLayout.LayoutParams(-1, -1))
            addView(jumpPanel, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        }
        addView(reading, LayoutParams(-1, 0, 1f))
        jumpRange.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, position: Int, fromUser: Boolean) {
                jumpLabel.text = context.getString(R.string.page_progress, (position + 1).toString(), total.toString())
            }
            override fun onStartTrackingTouch(view: SeekBar) = Unit
            override fun onStopTrackingTouch(view: SeekBar) = Unit
        })
        updateTools()
    }

    private var heavy = false
    fun setHeavy(value: Boolean) {
        heavy = value
        weight.isSelected = value
        weight.ink(value && weight.isEnabled)
    }

    private fun tool(symbol: String, name: String, click: () -> Unit) = context.action("", click).apply {
        includeFontPadding = false
        minHeight = context.dp(56)
        maxLines = 2
        setPadding(context.dp(4), context.dp(3), context.dp(4), context.dp(3))
        toolLabel(symbol, name)
    }

    private fun Button.toolLabel(symbol: String, name: String) {
        text = SpannableString("$symbol\n$name").apply {
            setSpan(StyleSpan(Typeface.BOLD), 0, symbol.length, 0)
            setSpan(RelativeSizeSpan(.73f), symbol.length + 1, length, 0)
        }
        contentDescription = if (name == "Страница") "$name $symbol" else name
    }

    private fun updateTools() {
        val item = page
        val fontsAvailable = item != null && !item.fixed
        for (button in listOf(smaller, larger, weight)) {
            if (button.isEnabled != fontsAvailable) {
                button.isEnabled = fontsAvailable
                button.ink(button === weight && heavy && fontsAvailable)
            }
        }
        val current = item?.number?.toString() ?: "–"
        val counting = item != null && total == 0
        val count = when {
            item == null -> "–"
            counting -> "…"
            else -> total.toString()
        }
        val display = context.getString(R.string.page_counter, current, count)
        val enabled = item != null && total > 0
        val counterDescription = if (counting) "Страница $current. Идёт подсчёт страниц." else "Страница $display"
        if (counter.contentDescription != counterDescription) {
            counter.toolLabel(display, "Страница")
            counter.contentDescription = counterDescription
        }
        if (counter.isEnabled != enabled) {
            counter.isEnabled = enabled
            counter.ink()
        }
        pageSurface.contentDescription = item?.let { context.getString(R.string.page_progress, current, count) }
    }

    private fun openJump() {
        val item = page ?: return
        if (total < 1) return
        jumpRange.max = total - 1
        jumpRange.progress = (item.number - 1).coerceIn(0, jumpRange.max)
        jumpLabel.text = context.getString(R.string.page_progress, (jumpRange.progress + 1).toString(), total.toString())
        jumpPanel.visibility = View.VISIBLE
    }

    fun closeJump() { jumpPanel.visibility = View.GONE }

    fun resetPagination() {
        closeJump()
        page = null
        totalKnown = 0
    }

    private inner class PageSurface(context: Context) : View(context) {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        private val rect = Rect()
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var x0 = 0f
        private var y0 = 0f
        private var lastInput = 0L
        private var armed = false
        init { isClickable = true }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            if (w > 0 && h > 0) post { resize(width, height) }
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.WHITE)
            for (part in page?.parts.orEmpty()) when (part) {
                is PagePart.Text -> {
                    canvas.save()
                    canvas.clipRect(0, part.offset, width, part.offset + part.height)
                    canvas.translate(0f, (part.offset - part.crop).toFloat())
                    part.layout.draw(canvas)
                    canvas.restore()
                }
                is PagePart.Image -> {
                    val x = (width - part.width) / 2
                    val bitmap = part.bitmap
                    if (bitmap == null) {
                        paint.color = Color.BLACK
                        paint.textSize = context.dp(14).toFloat()
                        paint.textAlign = Paint.Align.CENTER
                        canvas.drawText("Изображение недоступно", width / 2f, part.top + paint.textSize, paint)
                    } else {
                        rect.set(x, part.top, x + part.width, part.top + part.height)
                        canvas.drawBitmap(bitmap, null, rect, paint)
                    }
                }
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { x0 = event.x; y0 = event.y; armed = !jumpVisible; return true }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> armed = false
                MotionEvent.ACTION_UP -> {
                    if (!armed || SystemClock.uptimeMillis() - lastInput < 200) return true
                    armed = false
                    val dx = event.x - x0
                    val dy = event.y - y0
                    if (abs(dx) <= slop && abs(dy) <= slop) {
                        lastInput = SystemClock.uptimeMillis()
                        performClick()
                        turn(if (event.x < width / 2f) -1 else 1)
                    } else if (abs(dx) > slop * 2 && abs(dx) > abs(dy)) {
                        lastInput = SystemClock.uptimeMillis()
                        turn(if (dx < 0) 1 else -1)
                    }
                }
            }
            return true
        }

        override fun performClick(): Boolean { super.performClick(); return true }
    }
}


