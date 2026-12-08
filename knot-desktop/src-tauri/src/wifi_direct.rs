//! Wi-Fi Direct 临时直连链路（平台抽象）。
//!
//! 桌面端平台差异：
//! - Windows: Windows.Devices.WiFiDirect（WinRT），可建组/连接。
//! - macOS: 无公开 Wi-Fi Direct API（Apple 用私有 AWDL），恒不可用 → P2P 兜底。
//! - Linux: 无标准支持，恒不可用 → P2P 兜底。
//!
//! 建链流程（传输前临时建立、传完即断）：
//! - 供种端：ensure_group() 建组当 GO，direct_addr 填本机 P2P 地址（心跳上报）。
//! - 下载端：connect(对端 direct_addr) 加入组，拿 GO IP，拼供种端 seeder 端口直连下载。
//! - 失败一律返回 Err，上层自动降级局域网 P2P。

/// 本机 Wi-Fi Direct 地址（P2P MAC / GO IP）；空字符串 = 不支持。
pub fn local_direct_addr() -> String {
    #[cfg(target_os = "windows")]
    {
        windows_impl::local_addr()
    }
    #[cfg(not(target_os = "windows"))]
    {
        String::new()
    }
}

/// 供种端：建组并确保本机是 GO（幂等）。返回本机在 P2P 网段的 IP。
pub async fn ensure_group() -> Result<String, String> {
    #[cfg(target_os = "windows")]
    {
        windows_impl::ensure_group().await
    }
    #[cfg(not(target_os = "windows"))]
    {
        Err("当前平台不支持 Wi-Fi Direct".into())
    }
}

/// 下载端：连接指定 P2P 地址的 GO，返回 GO 在 P2P 网段的 IP。
pub async fn connect(peer_addr: &str) -> Result<String, String> {
    #[cfg(target_os = "windows")]
    {
        windows_impl::connect(peer_addr).await
    }
    #[cfg(not(target_os = "windows"))]
    {
        let _ = peer_addr;
        Err("当前平台不支持 Wi-Fi Direct".into())
    }
}

/// 断开并移除组（传完即断）。
pub fn disconnect() {
    #[cfg(target_os = "windows")]
    {
        windows_impl::disconnect();
    }
}

#[cfg(target_os = "windows")]
mod windows_impl {
    use super::*;
    use std::sync::Mutex;
    use windows::Devices::Enumeration::DeviceInformation;
    use windows::Devices::WiFiDirect::{
        WiFiDirectAdvertisementListenStateDiscoverability, WiFiDirectAdvertisementPublisher,
        WiFiDirectDevice,
    };
    use windows::Networking::EndpointPair;

    static PUBLISHER: Mutex<Option<WiFiDirectAdvertisementPublisher>> = Mutex::new(None);
    static DEVICE: Mutex<Option<WiFiDirectDevice>> = Mutex::new(None);
    static LOCAL_ADDR: Mutex<Option<String>> = Mutex::new(None);

    /// Windows 端本机 P2P 标识：需要先启动广播，再从系统设备枚举里找到本机的
    /// WiFiDirectDevice DeviceId。这里同步返回缓存值（ensure_group 异步填充）。
    pub(super) fn local_addr() -> String {
        LOCAL_ADDR.lock().ok().and_then(|g| g.clone()).unwrap_or_default()
    }

    /// 发现附近 Wi-Fi Direct 设备，返回 DeviceId 列表（Windows↔Windows 用）。
    pub async fn discover_ids() -> Result<Vec<String>, String> {
        let selector = WiFiDirectDevice::GetDeviceSelector().map_err(|e| e.to_string())?;
        let op = DeviceInformation::FindAllAsyncAqsFilter(&selector).map_err(|e| e.to_string())?;
        let found = op.await.map_err(|e| e.to_string())?;
        let mut ids = Vec::new();
        for d in found { ids.push(d.Id().map_err(|e| e.to_string())?.to_string()); }
        Ok(ids)
    }

    pub(super) async fn ensure_group() -> Result<String, String> {
        // 供种端：启动 Wi-Fi Direct 广播（相当于 GO），让下载端能发现并连入。
        let mut guard = PUBLISHER.lock().map_err(|e| e.to_string())?;
        if guard.is_some() {
            return Err("已在广播".into());
        }
        let publisher = WiFiDirectAdvertisementPublisher::new()
            .map_err(|e| format!("创建广播器: {e}"))?;
        let ad = publisher.Advertisement().map_err(|e| format!("获取广播配置: {e}"))?;
        ad.SetListenStateDiscoverability(
            WiFiDirectAdvertisementListenStateDiscoverability::Intensive,
        ).map_err(|e| format!("设置发现模式: {e}"))?;
        publisher.Start().map_err(|e| format!("启动广播: {e}"))?;
        *guard = Some(publisher);
        drop(guard);
        // 广播启动后枚举系统发现的 P2P 设备，第一个即本机（Windows 语义）。
        let ids = discover_ids().await.unwrap_or_default();
        if let Some(id) = ids.first() {
            *LOCAL_ADDR.lock().map_err(|e| e.to_string())? = Some(id.clone());
            return Ok(id.clone());
        }
        Err("未发现本机 Wi-Fi Direct 设备".into())
    }

    pub(super) async fn connect(peer_addr: &str) -> Result<String, String> {
        if peer_addr.is_empty() {
            return Err("对端 Wi-Fi Direct 地址为空".into());
        }
        let op = WiFiDirectDevice::FromIdAsync(&windows::core::HSTRING::from(peer_addr))
            .map_err(|e| format!("FromIdAsync: {e}"))?;
        let device = op.await.map_err(|e| format!("连接失败: {e}"))?;
        let pairs = device.GetConnectionEndpointPairs().map_err(|e| format!("端点: {e}"))?;
        let pairs: Vec<EndpointPair> = pairs.into_iter().collect();
        let ip = pairs.first()
            .ok_or("无连接端点")?
            .RemoteHostName()
            .map_err(|e| format!("远端地址: {e}"))?
            .DisplayName()
            .map_err(|e| format!("地址文本: {e}"))?
            .to_string();
        *DEVICE.lock().map_err(|e| e.to_string())? = Some(device);
        Ok(ip)
    }

    pub(super) fn disconnect() {
        if let Ok(mut g) = DEVICE.lock() {
            if let Some(d) = g.take() { let _ = d.Close(); }
        }
        if let Ok(mut g) = PUBLISHER.lock() {
            if let Some(p) = g.take() { let _ = p.Stop(); }
        }
    }
}
