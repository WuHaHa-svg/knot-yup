//! 系统输入注入：macOS 用 CGEvent FFI，Windows 用 SendInput FFI。
//! 把触摸板事件注入为系统级光标移动/点击/滚动，作用于当前焦点窗口。
//! 其它平台提供 no-op 实现保证编译通过。

#[cfg(target_os = "macos")]
mod macos {
    use std::ffi::c_void;
    use std::sync::atomic::{AtomicBool, Ordering};
    #[repr(C)]
    #[derive(Copy, Clone)]
    pub struct CGPoint { pub x: f64, pub y: f64 }

    #[link(name = "ApplicationServices", kind = "framework")]
    extern "C" {
        fn CGEventCreate(source: *const c_void) -> *mut c_void;
        fn CGEventCreateMouseEvent(source: *const c_void, mouse_type: u32, location: CGPoint, mouse_button: u32) -> *mut c_void;
        fn CGEventCreateScrollWheelEvent(source: *const c_void, units: u32, wheel_count: u32, w1: i32, w2: i32, w3: i32) -> *mut c_void;
        fn CGEventCreateKeyboardEvent(source: *const c_void, virtual_key: u16, key_down: bool) -> *mut c_void;
        fn CGEventSetIntegerValueField(event: *mut c_void, field: u32, value: i64);
        fn CGEventSetFlags(event: *mut c_void, flags: u64);
        fn CGEventPost(tap: u32, event: *mut c_void);
        fn CGEventGetLocation(event: *const c_void) -> CGPoint;
        fn CFRelease(cf: *const c_void);
    }

    // CGEventType 真实 rawValue（经 Swift CGEventType.rawValue 核实）：
    // mouseMoved=5 而非 0（0 是 kCGEventNull，会被丢弃——曾导致光标不动、只有点击生效）
    const EVENT_MOUSE_MOVED: u32 = 5;
    const EVENT_LEFT_DOWN: u32 = 1;
    const EVENT_LEFT_UP: u32 = 2;
    const EVENT_LEFT_DRAGGED: u32 = 6; // 左键按住时的移动：WindowServer 据此实时驱动窗口拖动
    const EVENT_RIGHT_DOWN: u32 = 3;
    const EVENT_RIGHT_UP: u32 = 4;
    const EVENT_OTHER_DOWN: u32 = 25;
    const EVENT_OTHER_UP: u32 = 26;
    // NSEventModifierFlag：修饰键状态位（嵌入事件，而非单独 post 修饰键）
    const FLAG_SHIFT: u64 = 1 << 17;
    const FLAG_CTRL: u64 = 1 << 18;
    const FLAG_ALT: u64 = 1 << 19;   // Option
    const FLAG_CMD: u64 = 1 << 20;
    const HID_TAP: u32 = 0;          // kCGHIDEventTap
    const SCROLL_UNIT_PIXEL: u32 = 0;
    const BTN_LEFT: u32 = 0;
    const BTN_RIGHT: u32 = 1;
    const BTN_CENTER: u32 = 2;
    const K_CG_MOUSE_EVENT_CLICK_STATE: u32 = 1; // CGEventField：鼠标点击次数（2=双击语义）

    /// 左键是否处于按下状态（拖拽移动要用 leftMouseDragged 而非 mouseMoved，
    /// 否则系统不驱动窗口拖动，只在 up 时瞬移到最终位置）。
    static LEFT_HELD: AtomicBool = AtomicBool::new(false);

    /// 当前光标位置：CGEventCreate(NULL) 取当前事件快照，再读 location。
    fn cursor_pos() -> CGPoint {
        unsafe {
            let ev = CGEventCreate(std::ptr::null());
            if ev.is_null() { return CGPoint { x: 0.0, y: 0.0 }; }
            let p = CGEventGetLocation(ev);
            CFRelease(ev);
            p
        }
    }

    fn post(ev: *mut c_void) {
        if !ev.is_null() {
            unsafe { CGEventPost(HID_TAP, ev); CFRelease(ev); }
        }
    }

    pub fn move_relative(dx: i32, dy: i32) {
        let p = cursor_pos();
        let np = CGPoint { x: p.x + dx as f64, y: p.y + dy as f64 };
        // 左键按住期间必须用 leftMouseDragged，系统才会实时驱动窗口拖动
        let event_type = if LEFT_HELD.load(Ordering::Relaxed) {
            EVENT_LEFT_DRAGGED
        } else {
            EVENT_MOUSE_MOVED
        };
        unsafe { post(CGEventCreateMouseEvent(std::ptr::null(), event_type, np, BTN_LEFT)); }
    }

    fn btn_codes(button: &str) -> (u32, u32, u32) {
        match button {
            "right" => (EVENT_RIGHT_DOWN, EVENT_RIGHT_UP, BTN_RIGHT),
            "middle" => (EVENT_OTHER_DOWN, EVENT_OTHER_UP, BTN_CENTER),
            _ => (EVENT_LEFT_DOWN, EVENT_LEFT_UP, BTN_LEFT),
        }
    }

    pub fn click(button: &str) {
        let (dt, ut, btn) = btn_codes(button);
        let p = cursor_pos();
        unsafe {
            post(CGEventCreateMouseEvent(std::ptr::null(), dt, p, btn));
            post(CGEventCreateMouseEvent(std::ptr::null(), ut, p, btn));
        }
    }

    /// 系统级左键双击：用 kCGMouseEventClickState=2 标记两次点击，系统识别为双击（选中词/打开文件）。
    pub fn double_click() {
        let p = cursor_pos();
        unsafe {
            for down in [true, false] {
                let t = if down { EVENT_LEFT_DOWN } else { EVENT_LEFT_UP };
                let ev = CGEventCreateMouseEvent(std::ptr::null(), t, p, BTN_LEFT);
                CGEventSetIntegerValueField(ev, K_CG_MOUSE_EVENT_CLICK_STATE, 2);
                post(ev);
            }
        }
    }

    pub fn button_down(button: &str) {
        let (dt, _, btn) = btn_codes(button);
        let p = cursor_pos();
        if button == "left" { LEFT_HELD.store(true, Ordering::Relaxed); }
        unsafe { post(CGEventCreateMouseEvent(std::ptr::null(), dt, p, btn)); }
    }

    pub fn button_up(button: &str) {
        let (_, ut, btn) = btn_codes(button);
        let p = cursor_pos();
        if button == "left" { LEFT_HELD.store(false, Ordering::Relaxed); }
        unsafe { post(CGEventCreateMouseEvent(std::ptr::null(), ut, p, btn)); }
    }

    pub fn scroll(dx: i32, dy: i32) {
        unsafe { post(CGEventCreateScrollWheelEvent(std::ptr::null(), SCROLL_UNIT_PIXEL, 2, -dy, dx, 0)); }
    }

    /// macOS 虚拟键码映射（token 来自 Android 录入页，已归一为大写）。
    /// 数字/字母用主键盘键位；L/R 修饰键统一映射到左侧键位。
    /// 去掉修饰键的 L/R 前缀（只对这些键去，避免误伤字母 L/R、方向键 LEFT/RIGHT）
    fn strip_mod_prefix(token: &str) -> &str {
        for base in ["CTRL", "SHIFT", "ALT", "CMD", "WIN"] {
            if let Some(rest) = token.strip_prefix('L') { if rest == base { return rest; } }
            if let Some(rest) = token.strip_prefix('R') { if rest == base { return rest; } }
        }
        token
    }

    fn mac_keycode(token: &str) -> Option<u16> {
        let t = strip_mod_prefix(token);
        Some(match t {
            "CTRL" => 59, "SHIFT" => 56, "ALT" => 58, "CMD" => 55, "WIN" => 55,
            "A" => 0, "S" => 1, "D" => 2, "F" => 3, "H" => 4, "G" => 5, "Z" => 6,
            "X" => 7, "C" => 8, "V" => 9, "B" => 11, "Q" => 12, "W" => 13, "E" => 14,
            "R" => 15, "Y" => 16, "T" => 17, "U" => 32, "I" => 34, "O" => 31, "P" => 35,
            "J" => 38, "K" => 40, "L" => 37, "M" => 46, "N" => 45,
            "0" => 29, "1" => 18, "2" => 19, "3" => 20, "4" => 21,
            "5" => 23, "6" => 22, "7" => 26, "8" => 28, "9" => 25,
            "TAB" => 48, "SPACE" => 49, "ENTER" => 36, "ESC" => 53, "BACKSPACE" => 51,
            "CAPS" => 57, "LEFT" => 123, "RIGHT" => 124, "DOWN" => 125, "UP" => 126,
            "GRAVE" => 10, "MINUS" => 27, "EQUAL" => 24, "LBRACKET" => 33,
            "RBRACKET" => 30, "BACKSLASH" => 42, "SEMICOLON" => 41, "QUOTE" => 39,
            "COMMA" => 43, "PERIOD" => 47, "SLASH" => 44,
            "F1" => 122, "F2" => 120, "F3" => 99, "F4" => 118, "F5" => 96, "F6" => 97,
            "F7" => 98, "F8" => 100, "F9" => 101, "F10" => 109, "F11" => 103, "F12" => 111,
            _ => return None,
        })
    }

    /// 用 AppleScript(System Events)触发组合键——辅助功能通道能穿透 WindowServer，
    /// 触发 CGEvent 到不了的系统级快捷键（如 Ctrl+Up 调度中心）。已验证可用（mission_control）。
    fn applescript_combo(keycode: u16, flags: u64) {
        use std::process::Command;
        let mut mods = Vec::new();
        if flags & FLAG_CTRL != 0 { mods.push("control down"); }
        if flags & FLAG_SHIFT != 0 { mods.push("shift down"); }
        if flags & FLAG_ALT != 0 { mods.push("option down"); }
        if flags & FLAG_CMD != 0 { mods.push("command down"); }
        let script = if mods.is_empty() {
            format!("tell application \"System Events\" to key code {}", keycode)
        } else {
            format!("tell application \"System Events\" to key code {} using {{{}}}",
                    keycode, mods.join(", "))
        };
        if let Err(e) = Command::new("/usr/bin/osascript").args(["-e", &script]).output() {
            tracing::warn!(target: "injector", "AppleScript组合键失败: {e}");
        }
    }

    /// 注入组合键序列：带 ^ 后缀的键=长按锁存（全程按住），其余=点一下。
    ///
    /// 修饰键（Ctrl/Shift/Alt/Cmd）的锁存**不单独 post down/up**——那样系统未必把它
    /// 计入后续事件的修饰状态，且 up 易丢失导致卡键。改为把修饰状态用 CGEventSetFlags
    /// 嵌入到每个按键事件里，事件自带修饰位，系统天然正确处理、无需担心弹起。
    /// 非修饰键的锁存（如长按锁住某字母）仍用单独 down/up。
    pub fn key_combo(keys: &[String]) {
        if keys.is_empty() { return; }
        let mut flags: u64 = 0;
        let mut extra_holds: Vec<u16> = Vec::new(); // 非修饰键的锁存
        let mut taps: Vec<u16> = Vec::new();
        for k in keys {
            let held = k.ends_with('^');
            let token = k.trim_end_matches('^');
            let normal = strip_mod_prefix(token);
            if held {
                // 修饰键锁存 → 累积 flags
                let f = match normal {
                    "CTRL" => FLAG_CTRL, "SHIFT" => FLAG_SHIFT,
                    "ALT" => FLAG_ALT, "CMD" | "WIN" => FLAG_CMD,
                    _ => 0,
                };
                if f != 0 { flags |= f; }
                else if let Some(code) = mac_keycode(token) { extra_holds.push(code); }
            } else if let Some(code) = mac_keycode(token) {
                taps.push(code);
            }
        }
        if flags == 0 && extra_holds.is_empty() && taps.is_empty() { return; }

        // 非修饰锁存键先按住
        for &c in &extra_holds {
            unsafe { post(CGEventCreateKeyboardEvent(std::ptr::null(), c, true)); }
        }
        // 有修饰键锁存 → AppleScript 穿透系统层（CGEvent 到不了 WindowServer）
        if flags != 0 {
            for &c in &taps {
                applescript_combo(c, flags);
            }
        } else {
            // 纯按键序列 → CGEvent，down/up 带 flags(0)
            for &c in &taps {
                unsafe {
                    let down = CGEventCreateKeyboardEvent(std::ptr::null(), c, true);
                    CGEventSetFlags(down, flags);
                    post(down);
                    let up = CGEventCreateKeyboardEvent(std::ptr::null(), c, false);
                    CGEventSetFlags(up, flags);
                    post(up);
                }
            }
        }
        // 逆序释放非修饰锁存键
        for &c in extra_holds.iter().rev() {
            unsafe { post(CGEventCreateKeyboardEvent(std::ptr::null(), c, false)); }
        }
    }

    /// 注入单个数字键盘字符（0-9 / 小数点）。用主键盘键位的虚拟键码，作用于当前焦点窗口。
    /// macOS 虚拟键码：1=18 2=19 3=20 4=21 5=23 6=22 7=26 8=28 9=25 0=29 句点=47。
    pub fn key_char(ch: &str) {
        let keycode: u16 = match ch {
            "1" => 18, "2" => 19, "3" => 20, "4" => 21, "5" => 23,
            "6" => 22, "7" => 26, "8" => 28, "9" => 25, "0" => 29,
            "." => 47,
            "backspace" => 51, // kVK_Delete（主键盘退格键）
            _ => return,
        };
        unsafe {
            post(CGEventCreateKeyboardEvent(std::ptr::null(), keycode, true));
            post(CGEventCreateKeyboardEvent(std::ptr::null(), keycode, false));
        }
    }

    /// 触发调度中心（Control+Up）——双指长按的固定动作。
    ///
    /// 系统级全局快捷键由 WindowServer 拦截，CGEventPost 注入的事件到不了这层
    /// （改 source / 改按键序列都无效，实测确认）。改走 System Events 的 AppleScript
    /// 按键——它经由系统的辅助功能通道，能触发 Spotlight / Mission Control 这类系统快捷键。
    pub fn mission_control() {
        use std::process::Command;
        let script = "tell application \"System Events\" to key code 126 using control down";
        if let Err(e) = Command::new("/usr/bin/osascript").args(["-e", script]).output() {
            tracing::warn!(target: "injector", "触发调度中心失败: {e}");
        }
    }

    /// 全局抬起（松开兜底：连接断开时避免按键卡住）。
    pub fn release_all() {
        button_up("left");
        button_up("right");
        button_up("middle");
    }

}

#[cfg(target_os = "macos")]
pub use macos::*;

#[cfg(target_os = "windows")]
mod windows_impl {
    // ── Win32 SendInput 结构（按 MSDN 定义，repr(C) 保证布局）──
    #[repr(C)] #[derive(Copy, Clone)]
    struct MouseInput { dx: i32, dy: i32, mouse_data: u32, dw_flags: u32, time: u32, extra: usize }
    #[repr(C)] #[derive(Copy, Clone)]
    struct KeybdInput { w_vk: u16, w_scan: u16, dw_flags: u32, time: u32, extra: usize }
    #[repr(C)] #[derive(Copy, Clone)]
    struct HardwareInput { u_msg: u32, w_param_l: u16, w_param_h: u16 }
    #[repr(C)]
    union InputUnion { mi: MouseInput, ki: KeybdInput, hi: HardwareInput }
    #[repr(C)]
    struct Input { r#type: u32, u: InputUnion }

    #[link(name = "user32")]
    extern "system" {
        fn SendInput(n_inputs: u32, p_inputs: *const Input, cb_size: i32) -> u32;
        fn GetSystemMetrics(index: i32) -> i32;
    }

    const INPUT_MOUSE: u32 = 0;
    const INPUT_KEYBOARD: u32 = 1;
    const MOUSEEVENTF_MOVE: u32 = 0x0001;
    const MOUSEEVENTF_LEFTDOWN: u32 = 0x0002;
    const MOUSEEVENTF_LEFTUP: u32 = 0x0004;
    const MOUSEEVENTF_RIGHTDOWN: u32 = 0x0008;
    const MOUSEEVENTF_RIGHTUP: u32 = 0x0010;
    const MOUSEEVENTF_MIDDLEDOWN: u32 = 0x0020;
    const MOUSEEVENTF_MIDDLEUP: u32 = 0x0040;
    const MOUSEEVENTF_WHEEL: u32 = 0x0800;
    const KEYEVENTF_KEYUP: u32 = 0x0002;
    const VK_LWIN: u16 = 0x5B;
    const VK_TAB: u16 = 0x09;
    const VK_BACK: u16 = 0x08;
    const VK_OEM_PERIOD: u16 = 0xBE; // 小数点 '.'
    const SM_SWAPBUTTON: i32 = 23;

    fn mouse_input(dx: i32, dy: i32, mouse_data: u32, flags: u32) -> Input {
        Input { r#type: INPUT_MOUSE, u: InputUnion { mi: MouseInput {
            dx, dy, mouse_data, dw_flags: flags, time: 0, extra: 0,
        } } }
    }

    fn key_input(vk: u16, up: bool) -> Input {
        Input { r#type: INPUT_KEYBOARD, u: InputUnion { ki: KeybdInput {
            w_vk: vk, w_scan: 0,
            dw_flags: if up { KEYEVENTF_KEYUP } else { 0 },
            time: 0, extra: 0,
        } } }
    }

    fn send(inputs: &[Input]) {
        let size = std::mem::size_of::<Input>() as i32;
        unsafe { SendInput(inputs.len() as u32, inputs.as_ptr(), size); }
    }

    /// 左右键因系统"交换鼠标按钮"设置可能对调，这里按设置映射物理按键。
    fn swap(btn: &str) -> &str {
        let swapped = unsafe { GetSystemMetrics(SM_SWAPBUTTON) != 0 };
        if !swapped { return btn; }
        match btn { "left" => "right", "right" => "left", other => other }
    }

    fn btn_flags(button: &str) -> (u32, u32) {
        match swap(button) {
            "right" => (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP),
            "middle" => (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP),
            _ => (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP),
        }
    }

    pub fn move_relative(dx: i32, dy: i32) {
        // 相对移动；左键按住时 Windows 自动按拖拽处理，无需特殊标志
        send(&[mouse_input(dx, dy, 0, MOUSEEVENTF_MOVE)]);
    }

    pub fn click(button: &str) {
        let (down, up) = btn_flags(button);
        send(&[mouse_input(0, 0, 0, down), mouse_input(0, 0, 0, up)]);
    }

    pub fn double_click() {
        let (down, up) = btn_flags("left");
        // 两次快速 down/up：系统按时间间隔识别为双击
        send(&[
            mouse_input(0, 0, 0, down), mouse_input(0, 0, 0, up),
            mouse_input(0, 0, 0, down), mouse_input(0, 0, 0, up),
        ]);
    }

    pub fn button_down(button: &str) {
        let (down, _) = btn_flags(button);
        send(&[mouse_input(0, 0, 0, down)]);
    }

    pub fn button_up(button: &str) {
        let (_, up) = btn_flags(button);
        send(&[mouse_input(0, 0, 0, up)]);
    }

    pub fn scroll(dx: i32, dy: i32) {
        // dy 取反：触摸板向上滑 dy<0 → 向上滚动 mouse_data>0
        let mut inputs = Vec::with_capacity(2);
        if dy != 0 {
            inputs.push(mouse_input(0, 0, (-dy) as u32, MOUSEEVENTF_WHEEL));
        }
        if dx != 0 {
            // 水平滚动：MOUSEEVENTF_HWHEEL = 0x1000
            const MOUSEEVENTF_HWHEEL: u32 = 0x1000;
            inputs.push(mouse_input(0, 0, dx as u32, MOUSEEVENTF_HWHEEL));
        }
        if !inputs.is_empty() { send(&inputs); }
    }

    /// 去掉修饰键的 L/R 前缀（只对这些键去，避免误伤字母 L/R、方向键 LEFT/RIGHT）
    fn strip_mod_prefix(token: &str) -> &str {
        for base in ["CTRL", "SHIFT", "ALT", "CMD", "WIN"] {
            if let Some(rest) = token.strip_prefix('L') { if rest == base { return rest; } }
            if let Some(rest) = token.strip_prefix('R') { if rest == base { return rest; } }
        }
        token
    }

    /// Windows 虚拟键码映射（token 来自 Android 录入页，已归一为大写）。
    fn win_keycode(token: &str) -> Option<u16> {
        let t = strip_mod_prefix(token);
        Some(match t {
            "CTRL" => 0x11, "SHIFT" => 0x10, "ALT" => 0x12, "CMD" | "WIN" => 0x5B,
            "TAB" => 0x09, "SPACE" => 0x20, "ENTER" => 0x0D, "ESC" => 0x1B,
            "BACKSPACE" => 0x08, "CAPS" => 0x14,
            "LEFT" => 0x25, "UP" => 0x26, "RIGHT" => 0x27, "DOWN" => 0x28,
            "GRAVE" => 0xC0, "MINUS" => 0xBD, "EQUAL" => 0xBB,
            "LBRACKET" => 0xDB, "RBRACKET" => 0xDD, "BACKSLASH" => 0xDC,
            "SEMICOLON" => 0xBA, "QUOTE" => 0xDE, "COMMA" => 0xBC,
            "PERIOD" => 0xBE, "SLASH" => 0xBF,
            "F1" => 0x70, "F2" => 0x71, "F3" => 0x72, "F4" => 0x73,
            "F5" => 0x74, "F6" => 0x75, "F7" => 0x76, "F8" => 0x77,
            "F9" => 0x78, "F10" => 0x79, "F11" => 0x7A, "F12" => 0x7B,
            _ => {
                let b = t.as_bytes();
                if b.len() == 1 {
                    if b[0].is_ascii_uppercase() { b[0] as u16 }
                    else if b[0].is_ascii_digit() { b[0] as u16 }
                    else { return None }
                } else { return None }
            }
        })
    }

    /// 注入组合键序列：带 ^ 后缀的键=长按锁存（全程按住），其余=点一下。
    pub fn key_combo(keys: &[String]) {
        if keys.is_empty() { return; }
        let mut holds = Vec::new();
        let mut taps = Vec::new();
        for k in keys {
            let held = k.ends_with('^');
            let token = k.trim_end_matches('^');
            let code = match win_keycode(token) { Some(c) => c, None => continue };
            if held { holds.push(code); } else { taps.push(code); }
        }
        if holds.is_empty() && taps.is_empty() { return; }
        let mut inputs = Vec::new();
        for &c in &holds { inputs.push(key_input(c, false)); }
        for &c in &taps {
            inputs.push(key_input(c, false));
            inputs.push(key_input(c, true));
        }
        for &c in holds.iter().rev() { inputs.push(key_input(c, true)); }
        send(&inputs);
    }

    pub fn key_char(ch: &str) {
        let vk: u16 = if ch.len() == 1 {
            let b = ch.as_bytes()[0];
            if b >= b'0' && b <= b'9' { (b - b'0') as u16 + 0x30 } // VK_0..VK_9
            else if b == b'.' { VK_OEM_PERIOD }
            else { return }
        } else if ch == "backspace" { VK_BACK }
        else { return };
        send(&[key_input(vk, false), key_input(vk, true)]);
    }

    /// 任务视图（Win+Tab）——Windows 上对应 macOS 调度中心。
    pub fn mission_control() {
        send(&[
            key_input(VK_LWIN, false), key_input(VK_TAB, false),
            key_input(VK_TAB, true), key_input(VK_LWIN, true),
        ]);
    }

    pub fn release_all() {
        send(&[
            mouse_input(0, 0, 0, MOUSEEVENTF_LEFTUP),
            mouse_input(0, 0, 0, MOUSEEVENTF_RIGHTUP),
            mouse_input(0, 0, 0, MOUSEEVENTF_MIDDLEUP),
        ]);
    }
}

#[cfg(target_os = "windows")]
pub use windows_impl::*;

// 其它平台：no-op 保证编译通过
#[cfg(not(any(target_os = "macos", target_os = "windows")))]
pub fn move_relative(_dx: i32, _dy: i32) {}
#[cfg(not(any(target_os = "macos", target_os = "windows")))]
pub fn click(_button: &str) {}
#[cfg(not(any(target_os = "macos", target_os = "windows")))]
pub fn button_down(_button: &str) {}
#[cfg(not(any(target_os = "macos", target_os = "windows")))]
pub fn button_up(_button: &str) {}
#[cfg(not(any(target_os = "macos", target_os = "windows")))]
pub fn scroll(_dx: i32, _dy: i32) {}
#[cfg(not(any(target_os = "macos", target_os = "windows")))]
pub fn release_all() {}
#[cfg(not(any(target_os = "macos", target_os = "windows")))]
pub fn mission_control() {}
#[cfg(not(any(target_os = "macos", target_os = "windows")))]
pub fn key_char(_ch: &str) {}
#[cfg(not(any(target_os = "macos", target_os = "windows")))]
pub fn key_combo(_keys: &[String]) {}
#[cfg(not(any(target_os = "macos", target_os = "windows")))]
pub fn double_click() {}
