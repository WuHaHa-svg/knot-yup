package com.knotyup.android

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.knotyup.android.data.AppState
import com.knotyup.android.data.TouchpadSettings
import com.knotyup.android.ui.KnotYupTheme
import com.knotyup.android.ui.Strings
import com.knotyup.android.touchpad.Haptics

/**
 * 数字键宏录入页：全屏横屏（与触摸板页同框架，去掉旋转提示）。
 * 进入即录入：点下方全键盘累积按键；上部左栏显示录入内容，右侧「清空/确认」。
 * 录入期间不改宏，点「确认」才写入并返回；直接返回则本次修改无效。
 */
class MacroRecordActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 真全屏：内容延伸到状态栏/导航栏之后，隐藏 systemBars（与触摸板页同框架）
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        TouchpadSettings.init(applicationContext)
        Haptics.init(applicationContext)
        val digit = intent.getIntExtra(EXTRA_DIGIT, -1)
        if (digit !in 0..9) { finish(); return }
        val lang = AppState.loadLang(this) ?: "zh-Hans"
        val themeId = AppState.loadTheme(this)
        val t = { key: String -> Strings.t(lang, key) }

        setContent {
            KnotYupTheme(themeId) {
                MacroRecordScreen(
                    t = t,
                    digit = digit,
                    onConfirm = { keys ->
                        TouchpadSettings.setMacro(digit, keys)
                        Toast.makeText(
                            this@MacroRecordActivity,
                            t(if (keys.isBlank()) "macro_cleared" else "macro_saved"),
                            Toast.LENGTH_SHORT,
                        ).show()
                        finish()
                    },
                    onCancel = { finish() }, // 直接返回：不保存
                )
            }
        }
    }

    /** 从后台回到前台时系统可能重新显示 systemBars，再隐藏一次。 */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            WindowInsetsControllerCompat(window, window.decorView)
                .hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    companion object {
        const val EXTRA_DIGIT = "digit"
        fun start(context: Context, digit: Int) {
            context.startActivity(
                Intent(context, MacroRecordActivity::class.java).putExtra(EXTRA_DIGIT, digit)
            )
        }
    }
}

/**
 * 全键盘布局（模仿实体键盘），token 与 TouchpadSettings 归一化一致：
 * LCTRL/RCTRL、LALT/RALT、LSHIFT/RSHIFT、CAPS、TAB、LWIN/RWIN、方向键等。
 */
private val KEYBOARD_ROWS: List<List<String>> = listOf(
    listOf("ESC", "F1", "F2", "F3", "F4", "F5", "F6", "F7", "F8", "F9", "F10", "F11", "F12"),
    listOf("GRAVE", "1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "MINUS", "EQUAL", "BACKSPACE"),
    listOf("TAB", "Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P", "LBRACKET", "RBRACKET", "BACKSLASH"),
    listOf("CAPS", "A", "S", "D", "F", "G", "H", "J", "K", "L", "SEMICOLON", "QUOTE", "ENTER"),
    listOf("LSHIFT", "Z", "X", "C", "V", "B", "N", "M", "COMMA", "PERIOD", "SLASH", "RSHIFT"),
    listOf("LCTRL", "LWIN", "LALT", "SPACE", "RALT", "RCTRL",
           "UP", "DOWN", "LEFT", "RIGHT"),
)

@Composable
private fun MacroRecordScreen(
    t: (String) -> String,
    digit: Int,
    onConfirm: (String) -> Unit,
    onCancel: () -> Unit,
) {
    // 进入即录入模式。keys 存 token（带 ^ 后缀=长按锁存，触发时保持按下）；
    // heldKeys 记录当前锁存的键（用于键帽高亮 + 再点取消锁存）。
    val keys = remember { mutableStateListOf<String>() }
    val heldKeys = remember { mutableStateListOf<String>() }

    // 短按：若该键已锁存 → 取消锁存（KEY^ 改回 KEY）；否则追加普通 KEY
    fun tapKey(key: String) {
        val held = "$key^"
        if (heldKeys.contains(key)) {
            val idx = keys.indexOf(held)
            if (idx >= 0) keys[idx] = key
            heldKeys.remove(key)
        } else {
            keys.add(key)
        }
        Haptics.tick()
    }

    // 长按：锁存该键（KEY 改 KEY^，键帽保持按压样式）；已锁存则忽略
    fun longPressKey(key: String) {
        if (heldKeys.contains(key)) return
        val idx = keys.indexOf(key)
        if (idx >= 0) keys[idx] = "$key^" else keys.add("$key^")
        heldKeys.add(key)
        Haptics.doubleTick()
    }

    // 直接返回（系统返回键）：本次修改无效
    BackHandler { onCancel() }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        // ── 上部：左大栏显示录入内容 + 右侧两个按钮 ──
        Row(
            Modifier.fillMaxWidth().height(88.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 左大栏：录入内容
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (keys.isEmpty()) t("macro_empty")
                           else keys.joinToString("+") { displayName(it) },
                    fontSize = 24.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (keys.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant
                            else MaterialTheme.colorScheme.primary,
                )
            }

            Spacer(Modifier.width(12.dp))

            // 右侧两按钮：清空 / 确认（纵向排列）
            Column(
                Modifier.width(120.dp).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionButton(
                    label = t("macro_clear"),
                    modifier = Modifier.weight(1f),
                    primary = false,
                    onClick = { keys.clear(); heldKeys.clear() },
                )
                ActionButton(
                    label = t("macro_confirm"),
                    modifier = Modifier.weight(1f),
                    primary = true,
                    onClick = { onConfirm(keys.joinToString(",")) },
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // ── 下部：全键盘（模仿实体键盘布局） ──
        Column(
            Modifier.fillMaxWidth().weight(1f),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            KEYBOARD_ROWS.forEach { row ->
                KeyRow(row, keys, heldKeys, ::tapKey, ::longPressKey)
            }
        }
    }
}

@Composable
private fun ActionButton(
    label: String,
    modifier: Modifier = Modifier,
    primary: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (primary) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (primary) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ColumnScope.KeyRow(
    items: List<String>,
    keys: MutableList<String>,
    heldKeys: MutableList<String>,
    onTap: (String) -> Unit,
    onLongPress: (String) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().weight(1f),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        items.forEach { key ->
            KeyCap(
                text = displayName(key),
                modifier = Modifier.weight(if (key == "SPACE") 3f else 1f),
                pressed = heldKeys.contains(key),
                onTap = { onTap(key) },
                onLongPress = { onLongPress(key) },
            )
        }
    }
}

@Composable
private fun KeyCap(
    text: String,
    modifier: Modifier = Modifier,
    pressed: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    Box(
        modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(6.dp))
            .background(if (pressed) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surface)
            .pointerInput(text) {
                detectTapGestures(
                    onTap = { onTap() },
                    onLongPress = { onLongPress() },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text, fontSize = 11.sp,
            color = if (pressed) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** 按键 token → 显示名。 */
private fun displayName(token: String): String = when (token.trimEnd('^')) {
    "LCTRL" -> "Ctrl"; "RCTRL" -> "Ctrl"
    "LALT" -> "Alt"; "RALT" -> "Alt"
    "LSHIFT" -> "Shift"; "RSHIFT" -> "Shift"
    "LWIN" -> "Win"; "CMD" -> "Cmd"
    "CAPS" -> "Caps"; "TAB" -> "Tab"
    "SPACE" -> "Space"; "ESC" -> "Esc"; "BACKSPACE" -> "⌫"
    "ENTER" -> "Enter"; "GRAVE" -> "`"; "MINUS" -> "-"; "EQUAL" -> "="
    "LBRACKET" -> "["; "RBRACKET" -> "]"; "BACKSLASH" -> "\\"
    "SEMICOLON" -> ";"; "QUOTE" -> "'"; "COMMA" -> ","; "PERIOD" -> "."; "SLASH" -> "/"
    "LEFT" -> "←"; "RIGHT" -> "→"; "UP" -> "↑"; "DOWN" -> "↓"
    else -> token
}
