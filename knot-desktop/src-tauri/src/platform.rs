//! 平台标识（Linux 发行版识别）。
//!
//! device.platform 取值：
//! - windows / macos / android（其它端）
//! - linux/ubuntu、linux/debian、linux/arch、linux/fedora、linux/<id>、linux/unknown
//!
//! 安卓端据此选择各发行版图标；前缀 `linux/` 表示 Linux 家族。
//! Linux 不支持触控板（Wayland 不允许程序注入输入），injector 保持 no-op。

/// 本机 platform 字符串（写入 DeviceInfo.platform）。
pub fn platform_id() -> String {
    #[cfg(target_os = "linux")]
    {
        format!("linux/{}", linux_distro_id().as_str())
    }
    #[cfg(not(target_os = "linux"))]
    {
        std::env::consts::OS.to_string()
    }
}

/// 读 /etc/os-release，规范化发行版家族。
#[cfg(target_os = "linux")]
fn linux_distro_id() -> String {
    let raw = std::fs::read_to_string("/etc/os-release").unwrap_or_default();
    let mut id = String::new();
    let mut id_like = String::new();
    for line in raw.lines() {
        if let Some(v) = line.strip_prefix("ID=") {
            id = v.trim().trim_matches('"').to_lowercase();
        } else if let Some(v) = line.strip_prefix("ID_LIKE=") {
            id_like = v.trim().trim_matches('"').to_lowercase();
        }
    }
    match id.as_str() {
        "ubuntu" => "ubuntu".into(),
        // Linux Mint / Pop!_OS / Zorin 等基于 Ubuntu/Debian
        _ if id.contains("ubuntu") => "ubuntu".into(),
        "debian" => "debian".into(),
        // Arch / Manjaro / Endeavour 等
        "arch" | "manjaro" => "arch".into(),
        _ if id_like.split_whitespace().any(|x| x == "arch") => "arch".into(),
        "fedora" | "rhel" | "centos" | "rocky" | "almalinux" => "fedora".into(),
        _ if id_like.split_whitespace().any(|x| x == "debian") => "debian".into(),
        _ if id.is_empty() => "unknown".into(),
        _ => id,
    }
}
