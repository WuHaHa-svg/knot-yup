package com.knotyup.android.net

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.WpsInfo
import android.os.Build
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Wi-Fi Direct 临时直连链路（传输前建立、传完即断）。
 *
 * 设计：供种端 createGroup() 强制当 GO，下载端 discoverPeers→connect() 加入。
 * 建链后下载端拿 groupOwnerAddress（=供种端在 P2P 网段的 IP），拼上群成员表里
 * 供种端 file_addr 的端口，直连供种端 seeder。群逻辑（WS）仍走原局域网 WiFi
 * （Android 10+ 支持 Wi-Fi Direct 与 STA 并发），不受影响。
 *
 * 注意：Mac 桌面端无 Wi-Fi Direct API，isDirect 恒 false，不会走到这里；
 * 本链路主要在 安卓↔安卓、安卓↔Windows 场景生效。
 */
class WifiDirectLink(private val appContext: Context) {
    private val manager: WifiP2pManager? =
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: DirectReceiver? = null
    @Volatile private var disabled = false // 权限/系统异常时禁用，全部走 P2P 兜底
    private var connected: CompletableDeferred<String>? = null // 建链结果：GO 的 IP
    private var discoverJob: kotlinx.coroutines.Job? = null // 持续发现（供种端要可被发现）

    val isAvailable: Boolean get() = manager != null && !disabled

    /**
     * 挂起式准备：init + 异步取本机 P2P MAC（不阻塞线程，供进群 loading 调用）。
     * 超时 500ms 走 WifiManager 兜底；失败返回空串（P2P 兜底）。
     */
    suspend fun prepare(): String {
        if (disabled) return ""
        val m = manager ?: return ""
        init()
        val ch = channel ?: return ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val addr = withTimeoutOrNull(500L) {
                suspendCancellableCoroutine<String> { cont ->
                    try {
                        m.requestDeviceInfo(ch) { dev -> cont.resume(dev?.deviceAddress ?: "") }
                    } catch (e: Exception) {
                        cont.resume("")
                    }
                }
            }
            if (!addr.isNullOrEmpty()) return addr
        }
        return runCatching {
            val wm = appContext.getSystemService(android.content.Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wm?.connectionInfo?.macAddress ?: ""
        }.getOrDefault("")
    }

    /**
     * 同步拿本机 P2P device address（MAC）。init() 后调用。
     * 用 CountDownLatch 把异步回调转同步——仅在建群/入群时调用（非启动路径），
     * 超时压到 500ms 避免主线程明显卡顿；超时则走 WifiManager 兜底。
     */
    fun localAddress(): String {
        if (disabled) return ""
        val m = manager ?: return ""
        val ch = channel ?: return ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val latch = java.util.concurrent.CountDownLatch(1)
            var addr = ""
            try {
                m.requestDeviceInfo(ch) { dev -> addr = dev?.deviceAddress ?: ""; latch.countDown() }
                latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: Exception) {}
            if (addr.isNotEmpty()) return addr
        }
        // 兜底：从系统 Wi-Fi P2P 设备表读本机地址
        return runCatching {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wm?.connectionInfo?.macAddress ?: ""
        }.getOrDefault("")
    }

    /** 初始化 P2P 通道 + 注册广播（幂等）。 */
    fun init() {
        if (channel != null || manager == null || disabled) return
        // 权限缺失/系统拒绝时不能让 App 崩溃：禁用直连，走 P2P 兜底。
        try {
            channel = manager.initialize(appContext, Looper.getMainLooper(), null)
            receiver = DirectReceiver().also {
                val filter = IntentFilter().apply {
                    addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                    addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appContext.registerReceiver(it, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    appContext.registerReceiver(it, filter)
                }
            }
            // 持续 discoverPeers：供种端必须处于发现状态，下载端才能看到它。
            // 已连接时暂停（组已建立无需发现），断开后恢复。
            if (discoverJob == null) {
                discoverJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    while (isActive) {
                        val chNow = channel
                        if (chNow != null && connected == null) {
                            manager?.discoverPeers(chNow, object : WifiP2pManager.ActionListener {
                                override fun onSuccess() {}
                                override fun onFailure(reason: Int) {}
                            })
                        }
                        delay(2000) // 每 2s 刷新一次
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("WifiDirect", "初始化失败，降级 P2P: ${e.message}")
            disabled = true
            channel = null
        }
    }

    /** 供种端：创建组并成为 GO，等待下载端连入。返回本机在 P2P 网段的 IP。 */
    suspend fun createGroup(): Result<String> {
        init()
        val m = manager ?: return Result.failure(IllegalStateException("Wi-Fi Direct 不可用"))
        val ch = channel ?: return Result.failure(IllegalStateException("P2P 通道未初始化"))
        connected = CompletableDeferred()
        suspendCancellableCoroutine<Unit> { cont ->
            m.createGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { cont.resume(Unit) }
                override fun onFailure(reason: Int) {
                    cont.resume(Unit) // 已存在组也算成功，继续查连接信息
                }
            })
        }
        // 查本机 IP：GO 的 groupOwnerAddress 就是自己
        return suspendCancellableCoroutine { cont ->
            m.requestConnectionInfo(ch, WifiP2pManager.ConnectionInfoListener { info ->
                val ip = info.groupOwnerAddress?.hostAddress
                if (info.groupFormed && ip != null) cont.resume(Result.success(ip))
                else cont.resume(Result.failure(IllegalStateException("建组失败")))
            })
        }
    }

    /**
     * 下载端：发现并连接供种端，返回供种端在 P2P 网段的 IP。
     *
     * 关键：
     * 1. 先 discoverPeers 刷新设备列表——P2P MAC 会随机化，群里上报的 MAC 可能已变，
     *    必须拿发现到的真实 MAC 才能 connect。
     * 2. groupOwnerIntent=0：本机倾向当 client，让供种端成为 GO，这样
     *    groupOwnerAddress 就是供种端 IP（下载端要连的目标）。
     * 3. 连接成功后用 requestConnectionInfo 拿 IP（比等广播更可靠）。
     */
    suspend fun connect(peerAddress: String): Result<String> {
        init()
        val m = manager ?: return Result.failure(IllegalStateException("Wi-Fi Direct 不可用"))
        val ch = channel ?: return Result.failure(IllegalStateException("P2P 通道未初始化"))

        // 1. 发现附近设备
        suspendCancellableCoroutine<Unit> { cont ->
            m.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { cont.resume(Unit) }
                override fun onFailure(reason: Int) { cont.resume(Unit) }
            })
        }
        delay(1500) // 等发现结果

        // 2. 拿发现到的设备列表，优先用上报 MAC 匹配，否则取第一个
        val discovered = suspendCancellableCoroutine<List<String>> { cont ->
            m.requestPeers(ch) { list -> cont.resume(list.deviceList.map { it.deviceAddress }) }
        }
        android.util.Log.d("WifiDirect", "发现设备: $discovered, 目标: $peerAddress")
        val target = discovered.firstOrNull { it == peerAddress } ?: discovered.firstOrNull()
            ?: return Result.failure(IllegalStateException("未发现 P2P 设备"))

        // 3. 连接：本机倾向当 client，让对方当 GO
        val config = WifiP2pConfig().apply {
            deviceAddress = target
            wps.setup = WpsInfo.PBC
            groupOwnerIntent = 0
        }
        val connectDeferred = CompletableDeferred<Boolean>()
        suspendCancellableCoroutine<Unit> { cont ->
            m.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { connectDeferred.complete(true); cont.resume(Unit) }
                override fun onFailure(reason: Int) {
                    connectDeferred.complete(false)
                    cont.resume(Unit)
                }
            })
        }
        if (!connectDeferred.await()) {
            return Result.failure(IllegalStateException("P2P 连接失败"))
        }

        // 4. 等建组完成，从 connectionInfo 拿 GO IP（供种端）
        return try {
            kotlinx.coroutines.withTimeout(30_000) {
                repeat(60) { attempt ->
                    val ip = suspendCancellableCoroutine<String?> { cont ->
                        try {
                            m.requestConnectionInfo(ch, WifiP2pManager.ConnectionInfoListener { info ->
                                if (info.groupFormed) {
                                    cont.resume(info.groupOwnerAddress?.hostAddress)
                                } else cont.resume(null)
                            })
                        } catch (_: Exception) { cont.resume(null) }
                    }
                    if (ip != null) {
                        android.util.Log.d("WifiDirect", "建链成功 GO IP=$ip")
                        return@withTimeout Result.success(ip)
                    }
                    delay(500)
                }
                Result.failure(IllegalStateException("建组超时"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 发现附近 P2P 设备（返回 deviceAddress 列表），供下载端找供种端。 */
    suspend fun discover(): Result<List<String>> {
        init()
        val m = manager ?: return Result.failure(IllegalStateException("Wi-Fi Direct 不可用"))
        val ch = channel ?: return Result.failure(IllegalStateException("P2P 通道未初始化"))
        suspendCancellableCoroutine<Unit> { cont ->
            m.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { cont.resume(Unit) }
                override fun onFailure(reason: Int) { cont.resume(Unit) }
            })
        }
        return suspendCancellableCoroutine { cont ->
            m.requestPeers(ch) { list ->
                cont.resume(Result.success(list.deviceList.map { it.deviceAddress }))
            }
        }
    }

    /** 断开并移除组（传完即断）。 */
    fun disconnect() {
        connected = null
        val m = manager ?: return
        val ch = channel ?: return
        m.cancelConnect(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {}
            override fun onFailure(reason: Int) {}
        })
        m.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {}
            override fun onFailure(reason: Int) {}
        })
    }

    fun close() {
        discoverJob?.cancel()
        discoverJob = null
        disconnect()
        receiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        receiver = null
        channel = null
    }

    private inner class DirectReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val info: WifiP2pInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
                    }
                    val networkInfo: NetworkInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO, NetworkInfo::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO)
                    }
                    if (networkInfo?.isConnected == true && info?.groupFormed == true) {
                        info.groupOwnerAddress?.hostAddress?.let { ip ->
                            connected?.complete(ip)
                        }
                    }
                }
            }
        }
    }
}
