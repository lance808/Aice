//! 检测 Windows 会话结束（关机/重启/注销），在系统关机阶段停止拉起 helper Python 进程。
use std::sync::atomic::{AtomicBool, Ordering};

static ENDING: AtomicBool = AtomicBool::new(false); // 收到会话结束消息后保持为真。

/// 系统是否正在结束会话；关机阶段新进程可能因 DLL 初始化失败弹出 0xc0000142 错误框。
pub fn ending() -> bool {
    ENDING.load(Ordering::Relaxed) || shutting_down()
}

#[cfg(windows)]
fn shutting_down() -> bool {
    #[link(name = "user32")]
    extern "system" {
        fn GetSystemMetrics(index: i32) -> i32;
    }
    const SM_SHUTTINGDOWN: i32 = 0x2000; // 会话进入关机流程后系统置位。
    unsafe { GetSystemMetrics(SM_SHUTTINGDOWN) != 0 }
}

#[cfg(not(windows))]
fn shutting_down() -> bool { false }

/// 创建不可见的顶层窗口接收 WM_QUERYENDSESSION/WM_ENDSESSION 广播；失败时仍由 SM_SHUTTINGDOWN 兜底。
#[cfg(windows)]
pub fn watch() {
    use std::ffi::c_void;
    type WndProc = unsafe extern "system" fn(isize, u32, usize, isize) -> isize;
    #[repr(C)]
    struct WndClassExW {
        cb_size: u32,
        style: u32,
        wnd_proc: Option<WndProc>,
        cls_extra: i32,
        wnd_extra: i32,
        instance: isize,
        icon: isize,
        cursor: isize,
        background: isize,
        menu_name: *const u16,
        class_name: *const u16,
        icon_sm: isize,
    }
    #[repr(C)]
    struct Msg {
        hwnd: isize,
        message: u32,
        wparam: usize,
        lparam: isize,
        time: u32,
        pt_x: i32,
        pt_y: i32,
    }
    #[link(name = "user32")]
    extern "system" {
        fn RegisterClassExW(class: *const WndClassExW) -> u16;
        fn CreateWindowExW(ex_style: u32, class_name: *const u16, window_name: *const u16, style: u32, x: i32, y: i32, width: i32, height: i32, parent: isize, menu: isize, instance: isize, param: *mut c_void) -> isize;
        fn DefWindowProcW(hwnd: isize, msg: u32, wparam: usize, lparam: isize) -> isize;
        fn GetMessageW(msg: *mut Msg, hwnd: isize, min: u32, max: u32) -> i32;
        fn TranslateMessage(msg: *const Msg) -> i32;
        fn DispatchMessageW(msg: *const Msg) -> isize;
    }
    #[link(name = "kernel32")]
    extern "system" {
        fn GetModuleHandleW(name: *const u16) -> isize;
    }
    const WM_QUERYENDSESSION: u32 = 0x0011;
    const WM_ENDSESSION: u32 = 0x0016;
    unsafe extern "system" fn window_proc(hwnd: isize, msg: u32, wparam: usize, lparam: isize) -> isize {
        if msg == WM_QUERYENDSESSION || msg == WM_ENDSESSION { // 系统开始关机、重启或注销。
            ENDING.store(true, Ordering::Relaxed); // 立即禁止后续再拉起子进程。
            return 1; // 允许系统继续结束会话。
        }
        unsafe { DefWindowProcW(hwnd, msg, wparam, lparam) }
    }
    std::thread::spawn(|| unsafe {
        let class_name: Vec<u16> = "AiceSessionWatcher\0".encode_utf16().collect(); // 固定窗口类名。
        let instance = GetModuleHandleW(std::ptr::null()); // 当前进程模块句柄。
        let class = WndClassExW {
            cb_size: std::mem::size_of::<WndClassExW>() as u32,
            style: 0,
            wnd_proc: Some(window_proc),
            cls_extra: 0,
            wnd_extra: 0,
            instance,
            icon: 0,
            cursor: 0,
            background: 0,
            menu_name: std::ptr::null(),
            class_name: class_name.as_ptr(),
            icon_sm: 0,
        };
        if RegisterClassExW(&class) == 0 { return; } // 注册失败时依赖 SM_SHUTTINGDOWN 检查。
        let hwnd = CreateWindowExW(0, class_name.as_ptr(), class_name.as_ptr(), 0, 0, 0, 0, 0, 0, 0, instance, std::ptr::null_mut()); // 不可见顶层窗口才能收到广播消息。
        if hwnd == 0 { return; }
        let mut msg: Msg = std::mem::zeroed();
        while GetMessageW(&mut msg, 0, 0, 0) > 0 { // 持续处理广播消息直到进程退出。
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
    });
}

#[cfg(not(windows))]
pub fn watch() {}

#[cfg(all(test, windows))]
mod tests {
    use super::*;

    #[test]
    fn watcher_marks_session_ending_on_query_end_session() { // 验证隐藏窗口能收到关机询问并置位。
        watch();
        std::thread::sleep(std::time::Duration::from_millis(300));
        #[link(name = "user32")]
        extern "system" {
            fn FindWindowW(class_name: *const u16, window_name: *const u16) -> isize;
            fn SendMessageTimeoutW(hwnd: isize, msg: u32, wparam: usize, lparam: isize, flags: u32, timeout: u32, result: *mut usize) -> isize;
        }
        let class: Vec<u16> = "AiceSessionWatcher\0".encode_utf16().collect();
        let hwnd = unsafe { FindWindowW(class.as_ptr(), std::ptr::null()) };
        assert_ne!(hwnd, 0, "会话监听窗口应已创建");
        let mut result: usize = 0;
        unsafe { SendMessageTimeoutW(hwnd, 0x0011, 0, 0, 0x0002, 2000, &mut result) }; // WM_QUERYENDSESSION
        assert!(ENDING.load(Ordering::Relaxed), "收到关机询问后应置位");
        assert!(ending());
    }
}
