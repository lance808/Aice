// 单实例与窗口唤起：同一模式只保留一个进程，后续启动只通知已有实例显示窗口后退出。
#[cfg(windows)]
mod imp {
    use std::ffi::OsStr; // 将固定事件名与互斥名转换为 UTF-16。
    use std::os::windows::ffi::OsStrExt; // 使用系统原生宽字符 API。

    type Handle = *mut core::ffi::c_void; // Win32 内核句柄。
    const ERROR_ALREADY_EXISTS: u32 = 183; // CreateMutexW 发现同名互斥时的错误码。
    const INFINITE: u32 = 0xFFFF_FFFF; // 监听线程常驻等待唤起事件。
    const EVENT_MODIFY_STATE: u32 = 0x0002; // 仅申请设置事件所需的最小权限。

    #[link(name = "kernel32")] // 只声明单实例与唤起所需的固定内核函数。
    extern "system" {
        fn CreateMutexW(attributes: *mut core::ffi::c_void, owner: i32, name: *const u16) -> Handle; // 创建或打开命名互斥。
        fn GetLastError() -> u32; // 紧接 CreateMutexW 判断是否已存在实例。
        fn CreateEventW(attributes: *mut core::ffi::c_void, manual_reset: i32, initial_state: i32, name: *const u16) -> Handle; // 创建自动复位唤起事件。
        fn OpenEventW(access: u32, inherit: i32, name: *const u16) -> Handle; // 后续实例打开已有唤起事件。
        fn SetEvent(handle: Handle) -> i32; // 通知已有实例显示窗口。
        fn WaitForSingleObject(handle: Handle, milliseconds: u32) -> u32; // 监听线程等待唤起事件。
        fn CloseHandle(handle: Handle) -> i32; // 释放不再持有的句柄。
    }

    pub struct InstanceGuard { // 首个实例持有的互斥与事件句柄，随进程或监听线程存活。
        _mutex: Handle,
        event: Handle,
    }
    unsafe impl Send for InstanceGuard {} // 监听线程接管句柄所有权。
    impl InstanceGuard {
        fn wait(&self) -> bool { // 等待一次唤起事件，通过方法调用避免闭包只捕获裸句柄字段。
            unsafe { WaitForSingleObject(self.event, INFINITE) == 0 }
        }
    }

    fn wide(text: &str) -> Vec<u16> { // 统一生成 NUL 结尾的 UTF-16 字符串。
        OsStr::new(text).encode_wide().chain(std::iter::once(0)).collect()
    }

    pub fn acquire(name: &str) -> Result<Option<InstanceGuard>, String> { // 首个实例返回守卫，已有实例返回 None。
        let mutex_name = wide(&format!("Local\\{name}-instance")); // 每个模式独立的单实例互斥名。
        let event_name = wide(&format!("Local\\{name}-show")); // 每个模式独立的窗口唤起事件名。
        let mutex = unsafe { CreateMutexW(std::ptr::null_mut(), 0, mutex_name.as_ptr()) }; // 不抢占所有权，仅占位。
        if mutex.is_null() { return Err("无法初始化单实例检查。".to_string()); } // 系统调用失败时明确中止启动。
        if unsafe { GetLastError() } == ERROR_ALREADY_EXISTS { // 同名互斥已存在说明已有实例。
            unsafe { CloseHandle(mutex); } // 关闭本次打开的重复句柄。
            return Ok(None); // 交由调用方通知已有实例显示窗口后退出。
        }
        let event = unsafe { CreateEventW(std::ptr::null_mut(), 0, 0, event_name.as_ptr()) }; // 自动复位事件，每次 SetEvent 唤醒一次。
        if event.is_null() { // 事件创建失败时释放互斥句柄。
            unsafe { CloseHandle(mutex); }
            return Err("无法初始化窗口唤起事件。".to_string());
        }
        Ok(Some(InstanceGuard { _mutex: mutex, event })) // 返回守卫，须由监听线程长期持有。
    }

    pub fn signal(name: &str) -> bool { // 通知已有实例显示窗口，失败不阻断本次退出。
        let event_name = wide(&format!("Local\\{name}-show"));
        let mut event = unsafe { OpenEventW(EVENT_MODIFY_STATE, 0, event_name.as_ptr()) }; // 优先打开首个实例创建的事件。
        if event.is_null() { event = unsafe { CreateEventW(std::ptr::null_mut(), 0, 0, event_name.as_ptr()) }; } // 首个实例尚未创建时补建，不阻塞退出。
        if event.is_null() { return false; }
        let signaled = unsafe { SetEvent(event) } != 0; // 触发一次唤起。
        unsafe { CloseHandle(event); }
        signaled
    }

    pub fn listen(guard: InstanceGuard, on_show: impl Fn() + Send + 'static) { // 监听线程持有句柄并响应后续启动的唤起。
        std::thread::spawn(move || {
            while guard.wait() { // 等待失败时结束监听，不忙循环。
                on_show(); // 在主线程外唤醒窗口，由回调内部投递到 Tauri。
            }
        });
    }
}

#[cfg(windows)]
pub use imp::{acquire, listen, signal, InstanceGuard}; // Windows 使用命名互斥与事件实现。

#[cfg(not(windows))] // 非 Windows 构建保留可编译的占位实现。
pub struct InstanceGuard; // 无系统句柄。
#[cfg(not(windows))]
pub fn acquire(_name: &str) -> Result<Option<InstanceGuard>, String> { Ok(Some(InstanceGuard)) } // 不限制实例数量。
#[cfg(not(windows))]
pub fn signal(_name: &str) -> bool { false } // 无唤起机制。
#[cfg(not(windows))]
pub fn listen(_guard: InstanceGuard, _on_show: impl Fn() + Send + 'static) {} // 无监听线程。
