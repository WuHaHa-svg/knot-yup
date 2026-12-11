package com.knotyup.android

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.knotyup.android.clipboard.ClipboardCapability
import com.knotyup.android.data.AppState
import com.knotyup.android.net.Discovery
import com.knotyup.android.net.GroupAd
import com.knotyup.android.net.textHash
import com.knotyup.android.ui.KnotYupTheme
import com.knotyup.android.ui.Motion
import com.knotyup.android.ui.Strings
import com.knotyup.android.ui.components.Header
import com.knotyup.android.ui.screens.AppDialogs
import com.knotyup.android.ui.screens.GroupBody
import com.knotyup.android.ui.screens.HomeBody
import com.knotyup.android.ui.screens.OnboardingScreen
import com.knotyup.android.ui.screens.ScannerScreen
import com.knotyup.android.ui.screens.SplashScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 组合根：Activity 壳 + App 级组合。
 * 消息面（ws 会话/心跳/事件/剪贴板监听/发现扫描）全部在进程级 AppState，
 * 本文件只负责 UI 组装、导航、弹窗与副作用编排（见 ui/screens、ui/components）。
 */

/** 导航路由。 */
private object Routes {
    const val HOME = "home"
    const val GROUP = "group"
    const val SCANNER = "scanner"
}

@OptIn(androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi::class)
class MainActivity : ComponentActivity() {
    // 焦点变化时重新隐藏状态栏：Android 10 及国产 OEM（MIUI/EMUI/Funtouch/ColorOS）
    // 会在弹窗/键盘/切后台回来后擅自把状态栏显示回来，必须每次补 hide
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) com.knotyup.android.ui.FullScreen.keepFullScreen(window)
    }

    override fun onStart() {
        super.onStart()
        AppState.setInForeground(true)
        // 后台切回前台：正在群页面（成员身份）时立即 ping 一次，尽快拿回成员表快照刷新状态
        val s = AppState.session.value
        if (s.joined && s.role == "member") AppState.client.pingNow()
    }

    override fun onStop() {
        super.onStop()
        AppState.setInForeground(false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 全屏（沉浸式）：onCreate 尽早配置，避免启动瞬间状态栏闪现
        com.knotyup.android.ui.FullScreen.applyFullScreen(window)
        // 注入 appContext 后立刻在进程级后台协程启动数据初始化（非阻塞）——
        // 与开屏动画并行，不占主线程；比 LaunchedEffect 更早开始。
        AppState.appContext = applicationContext
        AppState.initAsync(applicationContext)
        val sharedText = intent?.takeIf { it.action == android.content.Intent.ACTION_SEND }
            ?.getStringExtra(android.content.Intent.EXTRA_TEXT)

        setContent {
            val context = LocalContext.current
            // 开屏阶段：第一帧只渲染 SplashScreen（零依赖，不加载主题/语言/窗口分级/状态收集），
            // 应用一打开立即播放动画。动画结束后才进入完整 App，此时才做那些读取。
            var showSplash by androidx.compose.runtime.saveable.rememberSaveable {
                mutableStateOf(true)
            }
            if (showSplash) {
                com.knotyup.android.ui.screens.SplashScreen { showSplash = false }
                return@setContent
            }
            MainContent(context, sharedText)
        }
    }
}

/** 开屏动画结束后的完整界面：主题 / 语言 / 窗口分级 / 状态收集都在这里开始。 */
@OptIn(androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi::class)
@Composable
private fun MainContent(context: android.content.Context, sharedText: String?) {
    val windowSizeClass = androidx.compose.material3.windowsizeclass.calculateWindowSizeClass(LocalContext.current as android.app.Activity)
    val wide = windowSizeClass.widthSizeClass !=
        androidx.compose.material3.windowsizeclass.WindowWidthSizeClass.Compact
    var themeId by remember { mutableStateOf(AppState.loadTheme(context) ?: "indigo") }
    var lang by remember {
        mutableStateOf(AppState.loadLang(context) ?: run {
            val locale = (context as android.app.Activity).resources.configuration.locales[0]
            when {
                locale.language != "zh" -> "en"
                locale.country in listOf("TW", "HK", "MO") -> "zh-Hant"
                else -> "zh-Hans"
            }
        })
    }
    val t = { key: String -> Strings.t(lang, key) }

    KnotYupTheme(themeId) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            App(t, lang = lang, wide = wide, themeId = themeId,
                onTheme = { themeId = it; AppState.saveTheme(context, it) },
                onLang = { lang = it; AppState.saveLang(context, it) }, sharedText)
        }
    }
}

@Composable
private fun App(
    t: (String) -> String,
    lang: String,
    wide: Boolean,
    themeId: String,
    onTheme: (String) -> Unit,
    onLang: (String) -> Unit,
    sharedText: String?,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val session by AppState.session.collectAsState()
    val history by AppState.history.collectAsState()
    val toastMsg by AppState.toast.collectAsState()
    val joining by AppState.joining.collectAsState()
    val transferring by AppState.transferring.collectAsState()
    val connLost by AppState.connLost.collectAsState()
    val discovered = AppState.discovered.collectAsState().value
    var addr by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var sendText by remember { mutableStateOf(sharedText ?: "") }
    var confirmLeave by remember { mutableStateOf(false) }
    var pendingKick by remember { mutableStateOf<Pair<String, String>?>(null) }
    var pinDialogFor by remember { mutableStateOf<GroupAd?>(null) }
    var showQr by remember { mutableStateOf(false) }
    // 开屏动画已在 setContent 顶层播放完毕，此处恒 false，直接进引导页/主界面。
    val showSplash = false
    // 首次启动引导：完成/开始使用后置位，永不再现（旋转不重播，saveable）
    var showOnboarding by androidx.compose.runtime.saveable.rememberSaveable {
        mutableStateOf(!AppState.isOnboarded(context))
    }

    // 启动页 → （首次：引导页）→ 主界面（Crossfade 优雅过渡）
    Crossfade(targetState = showSplash, animationSpec = tween(500)) { splash ->
        if (splash) {
            return@Crossfade
        }
        if (showOnboarding) {
            OnboardingScreen(
                t = t,
                lang = lang,
                onLang = onLang,
                onStart = {
                    AppState.saveOnboarded(context)
                    showOnboarding = false
                },
            )
            return@Crossfade
        }

    // 手动/弹窗/扫码共用的入群流程：点击瞬间 Loading → 收起键盘 → 0.5s 后启动进程级成员会话
    // （连接/心跳/事件处理全在 AppState，横竖屏切换不中断；入群 5s 超时亦在会话内处理）
    val appView = LocalView.current
    fun startJoin(addrValue: String, pinValue: String) {
        AppState.startRuntime()
        AppState.setJoining(true) // Loading 立即出现（不等 0.5s）
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(appView.windowToken, 0)
        scope.launch {
            delay(500)
            AppState.startMemberSession(addrValue, pinValue)
        }
    }

    // 群组前台服务：入群期间保进程存活（ws 连接保活），退出/被踢停止。
    // 通知权限统一在首次启动引导页申请（见 OnboardingScreen），此处不再重复弹系统权限框。
    LaunchedEffect(session.joined) {
        if (session.joined) {
            com.knotyup.android.service.KnotForegroundService.start(context, t("sync_notif"))
            // 每 10s 更新通知内容（在线人数 + 时间）：让 FGS 保持活动状态，
            // 对抗 Flyme「FGS not-working → freeze UID」冻结 ws。
            while (isActive) {
                kotlinx.coroutines.delay(10_000)
                if (!AppState.session.value.joined) break
                val n = AppState.session.value.members.size
                val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
                com.knotyup.android.service.KnotForegroundService.update(
                    context, "${t("sync_notif")} · $n 台设备 · $time"
                )
            }
        } else {
            com.knotyup.android.service.KnotForegroundService.stop(context)
        }
    }

    // Sonner 轻提示：toast 请求 → 顶部弹出（key 型请求按当前语言解析 i18n 文案并替换 {name} 等）
    val toaster = com.dokar.sonner.rememberToasterState()
    LaunchedEffect(toastMsg) {
        toastMsg?.let { req ->
            val raw = req.key?.let { t(it) } ?: req.msg ?: return@let
            val text = req.subs.entries.fold(raw) { acc, (k, v) -> acc.replace("{$k}", v) }
            // sonner 0.3.2 无独立 description 参数：副标题以换行附在 message 里
            val full = if (req.subtitle.isNullOrBlank()) text else "$text\n${req.subtitle}"
            toaster.show(
                message = full,
                type = when (req.kind) {
                    1 -> com.dokar.sonner.ToastType.Success
                    2 -> com.dokar.sonner.ToastType.Error
                    else -> com.dokar.sonner.ToastType.Normal
                },
            )
            AppState.clearToast()
        }
    }

    // ── 导航（会话驱动）：入群 → 群页面；离群/被踢 → 回首页重新挂载（重播入场动画）──
    val navController = rememberNavController()
    LaunchedEffect(session.joined) {
        if (session.joined) {
            if (navController.currentDestination?.route != Routes.GROUP) {
                navController.navigate(Routes.GROUP) { launchSingleTop = true }
            }
        } else if (navController.currentDestination?.route == Routes.GROUP) {
            navController.popBackStack(Routes.HOME, inclusive = false)
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                // 全屏后避开刘海/挖孔
                .windowInsetsPadding(WindowInsets.displayCutout),
        ) {
            Header(
                onTheme, onLang, lang, themeId,
                onScan = { navController.navigate(Routes.SCANNER) }, showScan = !session.joined,
                showShare = session.joined, onShare = { showQr = true },
            )
            NavHost(
                navController = navController,
                startDestination = Routes.HOME,
                modifier = Modifier.weight(1f),
                enterTransition = { Motion.pageEnter() },
                exitTransition = { Motion.pageExit() },
                popEnterTransition = { Motion.pagePopEnter() },
                popExitTransition = { Motion.pagePopExit() },
            ) {
                composable(Routes.HOME) {
                    HomeBody(
                        t = t, wide = wide, discovered = discovered,
                        addr = addr, pin = pin, joining = joining,
                        onAddr = { addr = it }, onPin = { pin = it },
                        onPickGroup = { pinDialogFor = it },
                        onCreate = {
                            // 功能全量依赖局域网：无局域网 IPv4 时提示并阻止建群
                            if (Discovery.localIpAddress() == null) {
                                AppState.toast(t("no_lan"), 2)
                                return@HomeBody
                            }
                            val port = AppState.reservePort()
                            val pin2 = java.security.SecureRandom().nextInt(900_000) + 100_000
                            // 建群 loading：direct 能力准备在此协程内完成（不阻塞开屏/主线程），
                            // 就绪后才提交 device 数据建群。
                            AppState.setJoining(true)
                            scope.launch {
                                delay(500)
                                AppState.becomeOwner(pin2.toString(), port)
                                AppState.setJoining(false)
                                AppState.toast(t("group_created").replace("{pin}", pin2.toString()), 1)
                            }
                        },
                        onJoin = {
                            if (addr.isBlank() || pin.isBlank()) {
                                AppState.toast(t("fill_addr_pin"), 2)
                            } else {
                                startJoin(addr, pin)
                            }
                        },
                    )
                }
                composable(Routes.GROUP) {
                    GroupBody(t, session.members, history, sendText,
                        role = session.role,
                        groupAddr = session.addr, groupPin = session.pin,
                        onKick = { id, name -> pendingKick = id to name },
                        onCopy = { text ->
                            // 点击历史复制：先同步指纹/文本闸门，避免被监听器当作本机复制再发回群
                            AppState.clipGuard = textHash(text)
                            AppState.lastSyncText = text
                            scope.launch { ClipboardCapability.setText(context, text) }
                            AppState.toast(t("copied"), 1)
                        },
                        onSendText = { sendText = it },
                        onSend = {
                            if (sendText.isNotBlank()) {
                                val sent = if (AppState.isOwner()) {
                                    AppState.server?.broadcastClipboard(sendText)
                                    AppState.server != null
                                } else {
                                    AppState.client.sendClipboard(sendText)
                                }
                                if (sent) {
                                    AppState.addLocalHistory(sendText)
                                    sendText = ""
                                }
                            }
                        },
                        onLeave = { confirmLeave = true })
                }
                // 扫码：全屏目的地，底部滑入/滑出
                composable(
                    Routes.SCANNER,
                    enterTransition = {
                        slideInVertically(tween(Motion.SLOW, easing = Motion.Easing)) { it } +
                            fadeIn(tween(Motion.NORMAL, easing = Motion.Easing))
                    },
                    popExitTransition = {
                        slideOutVertically(tween(Motion.NORMAL, easing = Motion.Easing)) { it } +
                            fadeOut(tween(Motion.FAST))
                    },
                ) {
                    ScannerScreen(
                        t = t,
                        onResult = { addrValue, pinValue ->
                            navController.popBackStack()
                            if (addrValue.isNotBlank()) {
                                startJoin(addrValue, pinValue)
                            }
                        },
                        onClose = { navController.popBackStack() },
                    )
                }
            }
        }

        // 返回键拦截：群页面 back = 弹退出群确认（成员：退出；群主：转让/解散）。
        // 必须组合在 NavHost 之后——后注册的回调优先生效，否则导航栈 pop 回首页。
        androidx.activity.compose.BackHandler(enabled = session.joined) {
            confirmLeave = true
        }

        // Sonner 顶部轻提示（独立于内容层的弹出队列）：显式 TopCenter + 顶部留出刘海安全距离
        com.dokar.sonner.Toaster(
            state = toaster,
            // 库默认恒深色样式；跟随系统深浅色
            darkTheme = androidx.compose.foundation.isSystemInDarkTheme(),
            alignment = Alignment.TopCenter,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.displayCutout)
                .padding(top = 10.dp),
        )

        // ── App 级弹窗集合（平台 Dialog：原生窗口层 + 系统遮罩）──
        AppDialogs(
            t = t, session = session, joining = joining, transferring = transferring,
            connLost = connLost,
            confirmLeave = confirmLeave, pendingKick = pendingKick,
            pinDialogFor = pinDialogFor, showQr = showQr,
            onDismissConfirmLeave = { confirmLeave = false },
            onConfirmLeaveOk = { selected ->
                confirmLeave = false
                val ownerLeave = AppState.isOwner()
                if (ownerLeave && selected != null) {
                    // 转让：Loading 遮罩全程静默，终态（TransferCompleted/Failed）统一提示
                    AppState.transferOwner(selected)
                } else {
                    if (ownerLeave) AppState.dissolveOwner() else AppState.reset()
                    AppState.toast(t("left"))
                }
            },
            onPendingKick = { pendingKick = it },
            onPinDialogFor = { pinDialogFor = it },
            onShowQr = { showQr = it },
            startJoin = { a, p -> startJoin(a, p) },
        )
    }
    } // Crossfade
}
