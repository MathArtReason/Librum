package org.simplereader.app

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.text.InputFilter
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout

internal class SearchChrome(private val host: Activity,
    previous: () -> Unit, home: () -> Unit, next: () -> Unit, library: () -> Unit, exit: () -> Unit,
    submit: () -> Unit, retry: () -> Unit, editVpn: (() -> Unit)? = null) {
    val root = host.column()
    val body = FrameLayout(host)
    val search = EditText(host).apply {
        hint = "Название книги или автор"
        textSize = 14f
        setTextColor(Color.BLACK); setHintTextColor(0xff555555.toInt())
        inputType = InputType.TYPE_CLASS_TEXT
        setSingleLine(true); imeOptions = EditorInfo.IME_ACTION_SEARCH
        background = null
        setPadding(host.dp(8), 0, host.dp(4), 0)
        filters = arrayOf(InputFilter.LengthFilter(200))
        setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) { submit(); true } else false
        }
    }
    private val go = host.action("Найти", submit)
    private val clear = ImageButton(host).apply {
        background = null
        setPadding(0, 0, 0, 0)
        scaleType = ImageView.ScaleType.CENTER
        setImageResource(R.drawable.ic_search_clear)
        imageTintList = ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(0xff777777.toInt(), Color.BLACK)
        )
        contentDescription = "Очистить поиск"
        setOnClickListener {
            search.text.clear()
            search.requestFocus()
        }
    }
    private val back = host.action("Назад", previous)
    private val forward = host.action("Вперёд", next)
    private val homeButton = host.action("Главная", home)
    private val retryButton = host.action("Повторить", retry).apply { visibility = View.GONE }
    private val profileButton = editVpn?.let { host.action("Сменить VPN-профиль", it).apply { visibility = View.GONE } }
    private val status = host.label("", 14f).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(0, host.dp(3), 0, host.dp(3))
        visibility = View.GONE
    }
    private val inputArea = FrameLayout(host)
    private val searchRow = LinearLayout(host).apply {
        isBaselineAligned = false
        gravity = Gravity.CENTER_VERTICAL
        background = host.border()
        setPadding(host.dp(1), host.dp(1), host.dp(1), host.dp(1))
        addView(search, LinearLayout.LayoutParams(0, -1, 1f))
        addView(clear, LinearLayout.LayoutParams(host.dp(40), -1))
        addView(host.rule(), LinearLayout.LayoutParams(host.dp(1), -1))
        addView(go, LinearLayout.LayoutParams(-2, -1))
    }

    init {
        root.addLine(host.tabs(true, library))
        val chrome = host.column().apply {
            isFocusableInTouchMode = true
            setPadding(host.dp(8), host.dp(8), host.dp(8), host.dp(4))
            addLine(inputArea)
            addLine(host.actionRow(back, forward), gap = 4, height = host.dp(40))
            addLine(host.actionRow(homeButton, host.action("Выход", exit)), gap = 4, height = host.dp(40))
            addLine(status)
            addLine(retryButton, height = host.dp(40))
            profileButton?.let { addLine(it, gap = 4, height = host.dp(40)) }
        }
        root.addLine(chrome)
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        showSearch()
        controls(false)
        chrome.requestFocus()
    }

    fun showSearch() {
        if (inputArea.getChildAt(0) === searchRow) return
        inputArea.removeAllViews()
        inputArea.addView(searchRow, FrameLayout.LayoutParams(-1, host.dp(44)))
    }

    fun showVpn(saveProfile: (String) -> Boolean, forget: (() -> Unit)? = null) {
        inputArea.removeAllViews()
        controls(false)
        val title = host.label("Ссылка на VPN-подписку", 14f, true)
        val field = EditText(host).apply {
            hint = if (forget == null) "HTTPS или профиль VLESS" else "VPN-профиль сохранён"
            contentDescription = "Ссылка на VPN-подписку"
            textSize = 14f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            transformationMethod = PasswordTransformationMethod.getInstance()
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            if (Build.VERSION.SDK_INT >= 30) importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO
            setSaveEnabled(false)
            filters = arrayOf(InputFilter.LengthFilter(4096))
            background = host.border()
            setPadding(host.dp(7), 0, host.dp(7), 0)
        }
        val save = host.action("Сохранить") {
            val input = subscriptionInput(field.text.toString())
            if (input != null) {
                hideKeyboard(field)
                if (saveProfile(input.toASCIIString())) field.text.clear()
            }
        }
        save.isEnabled = false; save.ink()
        field.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val valid = subscriptionInput(s.toString()) != null
                if (save.isEnabled != valid) { save.isEnabled = valid; save.ink(valid) }
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        field.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE && save.isEnabled) { save.performClick(); true } else false
        }
        val pair = LinearLayout(host).apply {
            isBaselineAligned = false
            addView(field, LinearLayout.LayoutParams(0, -1, 1f))
            addView(save, LinearLayout.LayoutParams(-2, -1).apply { marginStart = host.dp(4) })
        }
        val panel = host.column().apply {
            background = host.border()
            setPadding(host.dp(8), host.dp(8), host.dp(8), host.dp(8))
            addLine(title)
            addLine(host.label("HTTPS: регистрация устройства у VPN-провайдера (HWID)", 12f), gap = 4)
            addLine(pair, gap = 8, height = host.dp(44))
            forget?.let { addLine(host.action("Забыть профиль", it), gap = 4, height = host.dp(40)) }
        }
        inputArea.addView(panel, FrameLayout.LayoutParams(-1, -2))
    }

    fun profileControl(visible: Boolean) {
        profileButton?.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun status(text: String = "", retry: Boolean = false) {
        status.text = text
        status.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        retryButton.visibility = if (retry) View.VISIBLE else View.GONE
    }

    fun controls(enabled: Boolean, canBack: Boolean = false, canForward: Boolean = false) {
        search.isEnabled = enabled
        clear.isEnabled = enabled
        for (button in listOf(go, homeButton)) {
            button.isEnabled = enabled
            button.ink(framed = button === homeButton)
        }
        back.isEnabled = enabled && canBack; back.ink()
        forward.isEnabled = enabled && canForward; forward.ink()
    }

    fun hideKeyboard() = hideKeyboard(search)

    private fun hideKeyboard(field: View) {
        host.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(field.windowToken, 0)
        field.clearFocus()
    }
}

