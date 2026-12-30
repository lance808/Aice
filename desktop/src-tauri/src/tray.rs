use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use tauri::{
    menu::{CheckMenuItem, Menu, MenuItem, PredefinedMenuItem},
    tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent},
    AppHandle, Emitter, Manager, Wry,
};

use crate::service::{self, LauncherSettingsView, ServiceManager, ServiceStatus, BUSY_MESSAGE};

const TRAY_ID: &str = "aice-launcher-tray";
const SERVICE_CHANGED_EVENT: &str = "aice-service-changed";
const SETTINGS_CHANGED_EVENT: &str = "aice-launcher-settings-changed";
const SYNC_INTERVAL: Duration = Duration::from_millis(3000);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Phase {
    Unknown,
    Unconfigured,
    Stopped,
    Starting,
    Ready,
    Stopping,
    Error,
}

impl Phase {
    fn from_status(status: &ServiceStatus) -> Self {
        if !status.configured {
            return Self::Unconfigured;
        }
        match status.phase.as_str() {
            "stopped" => Self::Stopped,
            "starting" => Self::Starting,
            "ready" => Self::Ready,
            "stopping" => Self::Stopping,
            "error" => Self::Error,
            _ => Self::Unknown,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Activity {
    None,
    Start,
    Stop,
    Restart,
    Quit,
}

/// 启动器托盘菜单的纯展示状态：由服务阶段、当前活动与启动器设置推导，便于单元测试与界面保持一致。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct TrayView {
    toggle_text: &'static str,
    toggle_enabled: bool,
    restart_enabled: bool,
    settings_enabled: bool,
    autostart_checked: bool,
    silent_checked: bool,
    quit_text: &'static str,
    quit_enabled: bool,
    tooltip: &'static str,
}

impl TrayView {
    fn compute(phase: Phase, activity: Activity, autostart: bool, silent: bool) -> Self {
        let idle = activity == Activity::None;
        let toggle_text = match activity {
            Activity::Start => "正在启动服务…",
            Activity::Stop => "正在停止服务…",
            Activity::Restart => "正在重启服务…",
            Activity::Quit => "服务停止中…",
            Activity::None => match phase {
                Phase::Ready => "停止服务",
                Phase::Starting => "正在启动服务…",
                Phase::Stopping => "正在停止服务…",
                _ => "启动服务",
            },
        };
        let tooltip = match activity {
            Activity::Start => "Aice · 正在启动本地服务…",
            Activity::Stop => "Aice · 正在停止本地服务…",
            Activity::Restart => "Aice · 正在重启本地服务…",
            Activity::Quit => "Aice · 正在退出并停止服务…",
            Activity::None => match phase {
                Phase::Ready => "Aice · 本地服务运行中",
                Phase::Stopped => "Aice · 本地服务已停止",
                Phase::Starting => "Aice · 正在启动本地服务…",
                Phase::Stopping => "Aice · 正在停止本地服务…",
                Phase::Error => "Aice · 本地服务异常",
                Phase::Unconfigured => "Aice · 尚未配置",
                Phase::Unknown => "Aice 启动器",
            },
        };
        Self {
            toggle_text,
            toggle_enabled: idle && matches!(phase, Phase::Ready | Phase::Stopped | Phase::Error),
            restart_enabled: idle && phase == Phase::Ready,
            settings_enabled: idle,
            autostart_checked: autostart,
            silent_checked: silent,
            quit_text: if activity == Activity::Quit { "正在退出…" } else { "退出启动器（停止服务）" },
            quit_enabled: idle,
            tooltip,
        }
    }
}

struct TrayInner {
    phase: Phase,
    activity: Activity,
    exiting: bool,
    revision: u64,
    autostart: bool,
    silent: bool,
}

/// 只有启动器进程持有托盘菜单句柄；主程序与网页只能通过已有命令间接刷新状态，不能指定任意操作。
#[derive(Clone)]
pub(crate) struct TrayState {
    app: AppHandle,
    toggle_item: MenuItem<Wry>,
    restart_item: MenuItem<Wry>,
    autostart_item: CheckMenuItem<Wry>,
    silent_item: CheckMenuItem<Wry>,
    quit_item: MenuItem<Wry>,
    inner: Arc<Mutex<TrayInner>>,
}

impl TrayState {
    fn lock_inner(&self) -> std::sync::MutexGuard<'_, TrayInner> {
        self.inner.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    fn view(&self) -> TrayView {
        let inner = self.lock_inner();
        TrayView::compute(
            inner.phase,
            if inner.exiting { Activity::Quit } else { inner.activity },
            inner.autostart,
            inner.silent,
        )
    }

    pub(crate) fn revision(&self) -> u64 {
        self.lock_inner().revision
    }

    fn observe_status(&self, revision: u64, status: &ServiceStatus) {
        {
            let mut inner = self.lock_inner();
            if inner.revision != revision || inner.activity != Activity::None || inner.exiting {
                return;
            }
            inner.phase = Phase::from_status(status);
        }
        self.render();
    }

    fn try_begin(&self, activity: Activity) -> bool {
        {
            let mut inner = self.lock_inner();
            if inner.activity != Activity::None || inner.exiting {
                return false;
            }
            inner.activity = activity;
            inner.revision = inner.revision.wrapping_add(1);
        }
        self.render();
        true
    }

    fn finish(&self, activity: Activity, status: Option<&ServiceStatus>) {
        {
            let mut inner = self.lock_inner();
            if inner.activity == activity {
                inner.activity = Activity::None;
            }
            if let Some(status) = status {
                inner.phase = Phase::from_status(status);
            }
            inner.revision = inner.revision.wrapping_add(1);
        }
        self.render();
    }

    fn begin_exit(&self) -> bool {
        {
            let mut inner = self.lock_inner();
            if inner.exiting {
                return false;
            }
            inner.exiting = true;
            inner.revision = inner.revision.wrapping_add(1);
        }
        self.render();
        true
    }

    fn cancel_exit(&self) {
        {
            let mut inner = self.lock_inner();
            inner.exiting = false;
            inner.revision = inner.revision.wrapping_add(1);
        }
        self.render();
    }

    fn sync_settings(&self, autostart: Option<bool>, silent: Option<bool>) {
        let changed = {
            let mut inner = self.lock_inner();
            let mut changed = false;
            if let Some(value) = autostart {
                if inner.autostart != value {
                    inner.autostart = value;
                    changed = true;
                }
            }
            if let Some(value) = silent {
                if inner.silent != value {
                    inner.silent = value;
                    changed = true;
                }
            }
            changed
        };
        if changed {
            self.render();
        }
    }

    fn set_settings(&self, autostart: bool, silent: bool) {
        {
            let mut inner = self.lock_inner();
            inner.autostart = autostart;
            inner.silent = silent;
        }
        self.render();
    }

    fn render(&self) {
        let view = self.view();
        let _ = self.toggle_item.set_text(view.toggle_text);
        let _ = self.toggle_item.set_enabled(view.toggle_enabled);
        let _ = self.restart_item.set_enabled(view.restart_enabled);
        let _ = self.autostart_item.set_enabled(view.settings_enabled);
        let _ = self.autostart_item.set_checked(view.autostart_checked);
        let _ = self.silent_item.set_enabled(view.settings_enabled);
        let _ = self.silent_item.set_checked(view.silent_checked);
        let _ = self.quit_item.set_text(view.quit_text);
        let _ = self.quit_item.set_enabled(view.quit_enabled);
        if let Some(tray) = self.app.tray_by_id(TRAY_ID) {
            let _ = tray.set_tooltip(Some(view.tooltip));
        }
    }
}

pub(crate) fn setup(app: &AppHandle) -> tauri::Result<()> {
    let autostart = service::launcher_autostart_enabled().unwrap_or(false); // 未写入注册表即默认关闭。
    let silent = app.try_state::<ServiceManager>().map(|manager| manager.silent_start()).unwrap_or(false); // 静默启动来自便携配置。
    let open_main_item = MenuItem::with_id(app, "open-main", "打开主程序", true, None::<&str>)?;
    let show_launcher_item = MenuItem::with_id(app, "show-launcher", "打开启动器", true, None::<&str>)?;
    let toggle_item = MenuItem::with_id(app, "toggle-service", "启动服务", false, None::<&str>)?;
    let restart_item = MenuItem::with_id(app, "restart-service", "重启本地服务", false, None::<&str>)?;
    let autostart_item = CheckMenuItem::with_id(app, "toggle-autostart", "开机自启", true, autostart, None::<&str>)?;
    let silent_item = CheckMenuItem::with_id(app, "toggle-silent", "静默启动", true, silent, None::<&str>)?;
    let quit_item = MenuItem::with_id(app, "quit-aice", "退出启动器（停止服务）", true, None::<&str>)?;
    let after_window = PredefinedMenuItem::separator(app)?;
    let after_service = PredefinedMenuItem::separator(app)?;
    let before_quit = PredefinedMenuItem::separator(app)?;
    let menu = Menu::with_items(app, &[&open_main_item, &show_launcher_item, &after_window, &toggle_item, &restart_item, &after_service, &autostart_item, &silent_item, &before_quit, &quit_item])?;
    let state = TrayState {
        app: app.clone(),
        toggle_item,
        restart_item,
        autostart_item,
        silent_item,
        quit_item,
        inner: Arc::new(Mutex::new(TrayInner { phase: Phase::Unknown, activity: Activity::None, exiting: false, revision: 0, autostart, silent })),
    };
    app.manage(state.clone());
    let mut builder = TrayIconBuilder::with_id(TRAY_ID)
        .menu(&menu)
        .show_menu_on_left_click(false) // 左键直接显示启动器窗口，右键打开托盘菜单。
        .tooltip(state.view().tooltip)
        .on_menu_event(on_menu_event)
        .on_tray_icon_event(on_tray_icon_event);
    if let Some(icon) = app.default_window_icon() {
        builder = builder.icon(icon.clone());
    }
    builder.build(app)?;
    state.render();
    refresh_status_async(app.clone());
    start_sync_loop(app.clone());
    Ok(())
}

fn on_menu_event(app: &AppHandle, event: tauri::menu::MenuEvent) {
    match event.id.as_ref() {
        "open-main" => {
            if let Err(error) = service::open_main_program() {
                notify_error("无法打开主程序", &format!("{error}\n\n请确认 Aice 程序文件完整后重试。"));
            }
        }
        "show-launcher" => crate::show_window(app, "launcher"),
        "toggle-service" => {
            let app = app.clone();
            tauri::async_runtime::spawn(async move { toggle_service(app).await });
        }
        "restart-service" => {
            let app = app.clone();
            tauri::async_runtime::spawn(async move { restart_service(app).await });
        }
        "toggle-autostart" => toggle_autostart(app),
        "toggle-silent" => toggle_silent(app),
        "quit-aice" => {
            let app = app.clone();
            tauri::async_runtime::spawn(async move { quit_application(app).await });
        }
        _ => {}
    }
}

fn on_tray_icon_event(tray: &tauri::tray::TrayIcon, event: TrayIconEvent) {
    if let TrayIconEvent::Click { button: MouseButton::Left, button_state: MouseButtonState::Up, .. } = event {
        crate::show_window(tray.app_handle(), "launcher");
    }
}

fn refresh_status_async(app: AppHandle) {
    tauri::async_runtime::spawn(async move {
        let Some(tray) = app.try_state::<TrayState>().map(|state| state.inner().clone()) else {
            return;
        };
        let revision = tray.revision();
        let manager = app.state::<ServiceManager>().inner().clone();
        if let Ok(status) = service::status_now(manager).await {
            tray.observe_status(revision, &status);
        }
    });
}

/// 定时同步托盘状态：主程序或外部脚本启停服务、修改启动器设置后，托盘在数秒内跟随刷新。
fn start_sync_loop(app: AppHandle) {
    tauri::async_runtime::spawn(async move {
        loop {
            let _ = tauri::async_runtime::spawn_blocking(|| std::thread::sleep(SYNC_INTERVAL)).await;
            let Some(tray) = app.try_state::<TrayState>().map(|state| state.inner().clone()) else {
                return;
            };
            let Some(manager) = app.try_state::<ServiceManager>().map(|state| state.inner().clone()) else {
                return;
            };
            let autostart = service::launcher_autostart_enabled().ok();
            tray.sync_settings(autostart, Some(manager.silent_start()));
            let revision = tray.revision();
            if let Ok(status) = service::status_now(manager).await {
                tray.observe_status(revision, &status);
            }
        }
    });
}

/// 前端已有的启动/停止/重启命令共享同一托盘状态机和互斥占位。
pub(crate) async fn run_frontend_action<F>(app: &AppHandle, activity: Activity, operation: F) -> Result<ServiceStatus, String>
where
    F: std::future::Future<Output = Result<ServiceStatus, String>>,
{
    let tray = app.try_state::<TrayState>().map(|state| state.inner().clone());
    if let Some(tray) = &tray {
        if !tray.try_begin(activity) {
            return Err(BUSY_MESSAGE.to_string());
        }
    }
    let result = operation.await;
    if let Some(tray) = &tray {
        tray.finish(activity, result.as_ref().ok());
        if result.is_ok() {
            let _ = app.emit(SERVICE_CHANGED_EVENT, ());
        }
    }
    result
}

pub(crate) async fn status_for_frontend(app: &AppHandle, manager: ServiceManager) -> Result<ServiceStatus, String> {
    let tray = app.try_state::<TrayState>().map(|state| state.inner().clone());
    let revision = tray.as_ref().map(TrayState::revision);
    let result = service::status_now(manager).await;
    if let (Some(tray), Some(revision), Ok(status)) = (tray.as_ref(), revision, &result) {
        tray.observe_status(revision, status);
    }
    result
}

/// 启动器启动后自动拉起本地服务：静默启动时窗口不可见也照常执行，已就绪或启动中不重复启动。
pub(crate) async fn auto_start(app: AppHandle) {
    let Some(tray) = app.try_state::<TrayState>().map(|state| state.inner().clone()) else {
        return;
    };
    let manager = app.state::<ServiceManager>().inner().clone();
    let Ok(status) = service::status_now(manager.clone()).await else {
        return;
    };
    if !status.configured || !matches!(status.phase.as_str(), "stopped" | "error") {
        return;
    }
    if !tray.try_begin(Activity::Start) {
        return;
    }
    match service::start_now(manager).await {
        Ok(status) => {
            tray.finish(Activity::Start, Some(&status));
            let _ = app.emit(SERVICE_CHANGED_EVENT, ());
        }
        Err(_) => {
            tray.finish(Activity::Start, None);
            refresh_status_async(app.clone());
        }
    }
}

async fn toggle_service(app: AppHandle) {
    let Some(tray) = app.try_state::<TrayState>().map(|state| state.inner().clone()) else {
        return;
    };
    let activity = {
        let inner = tray.lock_inner();
        if inner.exiting || inner.activity != Activity::None {
            return;
        }
        match inner.phase {
            Phase::Ready => Activity::Stop,
            Phase::Stopped | Phase::Error => Activity::Start,
            _ => return,
        }
    };
    if !tray.try_begin(activity) {
        return;
    }
    let manager = app.state::<ServiceManager>().inner().clone();
    let result = match activity {
        Activity::Stop => service::stop_now(manager).await,
        Activity::Start => service::start_now(manager).await,
        _ => return,
    };
    match result {
        Ok(status) => {
            tray.finish(activity, Some(&status));
            let _ = app.emit(SERVICE_CHANGED_EVENT, ());
        }
        Err(error) => {
            tray.finish(activity, None);
            refresh_status_async(app.clone());
            notify_error("无法切换本地服务", &format!("{error}\n\nAice 启动器仍在托盘运行，可从启动器窗口查看服务状态后重试。"));
        }
    }
}

async fn restart_service(app: AppHandle) {
    let Some(tray) = app.try_state::<TrayState>().map(|state| state.inner().clone()) else {
        return;
    };
    {
        let inner = tray.lock_inner();
        if inner.exiting || inner.activity != Activity::None || inner.phase != Phase::Ready {
            return;
        }
    }
    if !tray.try_begin(Activity::Restart) {
        return;
    }
    let manager = app.state::<ServiceManager>().inner().clone();
    match service::restart_now(manager).await {
        Ok(status) => {
            tray.finish(Activity::Restart, Some(&status));
            let _ = app.emit(SERVICE_CHANGED_EVENT, ());
        }
        Err(error) => {
            tray.finish(Activity::Restart, None);
            refresh_status_async(app.clone());
            notify_error("重启本地服务失败", &format!("{error}\n\nAice 启动器仍在托盘运行，请稍后重试。"));
        }
    }
}

/// 退出前先等待其他启停操作结束，再通过启动脚本核验归属并停止全部已登记服务；失败则不退出。
async fn quit_application(app: AppHandle) {
    let Some(tray) = app.try_state::<TrayState>().map(|state| state.inner().clone()) else {
        app.exit(0);
        return;
    };
    if !tray.begin_exit() {
        return;
    }
    let manager = app.state::<ServiceManager>().inner().clone();
    let deadline = Instant::now() + Duration::from_secs(145);
    let stopped = loop {
        if !manager.is_busy() {
            match service::stop_now(manager.clone()).await {
                Ok(status) => break Ok(status),
                Err(error) if error == BUSY_MESSAGE && Instant::now() < deadline => {}
                Err(error) => break Err(error),
            }
        }
        if Instant::now() >= deadline {
            break Err("等待其他服务操作结束超时".to_string());
        }
        let _ = tauri::async_runtime::spawn_blocking(|| std::thread::sleep(Duration::from_millis(250))).await;
    };
    match stopped {
        Ok(_) => {
            let _ = app.emit(SERVICE_CHANGED_EVENT, ());
            app.exit(0);
        }
        Err(error) => {
            tray.cancel_exit();
            refresh_status_async(app.clone());
            notify_error("无法退出 Aice 启动器", &format!("退出前停止本地服务失败：\n{error}\n\n启动器未退出，仍在托盘运行。请稍后重试，或打开启动器窗口手动停止服务后再退出。"));
        }
    }
}

fn toggle_autostart(app: &AppHandle) {
    let tray = app.try_state::<TrayState>().map(|state| state.inner().clone());
    let fallback = tray.as_ref().map(|state| state.lock_inner().autostart).unwrap_or(false);
    let current = service::launcher_autostart_enabled().unwrap_or(fallback);
    if let Err(error) = apply_autostart(app, !current) {
        let actual = service::launcher_autostart_enabled().unwrap_or(current);
        let silent = app.try_state::<ServiceManager>().map(|manager| manager.silent_start()).unwrap_or(false);
        if let Some(tray) = &tray {
            tray.set_settings(actual, silent);
        }
        notify_error("无法修改开机自启", &format!("{error}\n\n当前设置未改变，请稍后重试。"));
    }
}

fn toggle_silent(app: &AppHandle) {
    let Some(manager) = app.try_state::<ServiceManager>().map(|state| state.inner().clone()) else {
        return;
    };
    let current = manager.silent_start();
    if let Err(error) = apply_silent_start(app, manager.clone(), !current) {
        let autostart = service::launcher_autostart_enabled().unwrap_or(false);
        if let Some(tray) = app.try_state::<TrayState>() {
            tray.set_settings(autostart, manager.silent_start());
        }
        notify_error("无法修改静默启动", &format!("{error}\n\n当前设置未改变，请稍后重试。"));
    }
}

pub(crate) fn apply_autostart(app: &AppHandle, enabled: bool) -> Result<LauncherSettingsView, String> {
    let actual = service::write_launcher_autostart(enabled)?;
    let silent = app.try_state::<ServiceManager>().map(|manager| manager.silent_start()).unwrap_or(false);
    let view = LauncherSettingsView { autostart: actual, silent_start: silent };
    if let Some(tray) = app.try_state::<TrayState>() {
        tray.set_settings(view.autostart, view.silent_start);
    }
    let _ = app.emit(SETTINGS_CHANGED_EVENT, view.clone());
    Ok(view)
}

pub(crate) fn apply_silent_start(app: &AppHandle, manager: ServiceManager, enabled: bool) -> Result<LauncherSettingsView, String> {
    manager.set_silent_start(enabled)?;
    let autostart = service::launcher_autostart_enabled().unwrap_or(false);
    let view = LauncherSettingsView { autostart, silent_start: enabled };
    if let Some(tray) = app.try_state::<TrayState>() {
        tray.set_settings(view.autostart, view.silent_start);
    }
    let _ = app.emit(SETTINGS_CHANGED_EVENT, view.clone());
    Ok(view)
}

#[cfg(windows)]
fn notify_error(title: &str, message: &str) {
    use std::os::windows::ffi::OsStrExt;
    #[link(name = "user32")]
    extern "system" {
        fn MessageBoxW(hwnd: *mut core::ffi::c_void, text: *const u16, caption: *const u16, flags: u32) -> i32;
    }
    const MB_OK: u32 = 0x0000_0000;
    const MB_ICONWARNING: u32 = 0x0000_0030;
    const MB_SETFOREGROUND: u32 = 0x0001_0000;
    const MB_TOPMOST: u32 = 0x0004_0000;
    let title: Vec<u16> = std::ffi::OsStr::new(title).encode_wide().chain(std::iter::once(0)).collect();
    let message: Vec<u16> = std::ffi::OsStr::new(message).encode_wide().chain(std::iter::once(0)).collect();
    unsafe {
        MessageBoxW(std::ptr::null_mut(), message.as_ptr(), title.as_ptr(), MB_OK | MB_ICONWARNING | MB_SETFOREGROUND | MB_TOPMOST);
    }
}

#[cfg(not(windows))]
fn notify_error(title: &str, message: &str) {
    eprintln!("{title}: {message}");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ready_menu_offers_stop_restart_autostart_and_quit() {
        let view = TrayView::compute(Phase::Ready, Activity::None, true, false);
        assert_eq!(view.toggle_text, "停止服务");
        assert!(view.toggle_enabled);
        assert!(view.restart_enabled);
        assert!(view.settings_enabled);
        assert!(view.autostart_checked);
        assert!(!view.silent_checked);
        assert!(view.quit_enabled);
        assert_eq!(view.quit_text, "退出启动器（停止服务）");
        assert!(view.tooltip.contains("运行中"));
    }

    #[test]
    fn stopped_menu_offers_start_but_not_restart() {
        let view = TrayView::compute(Phase::Stopped, Activity::None, false, true);
        assert_eq!(view.toggle_text, "启动服务");
        assert!(view.toggle_enabled);
        assert!(!view.restart_enabled);
        assert!(view.silent_checked);
        assert!(view.quit_enabled);
        assert!(view.tooltip.contains("已停止"));

        let error = TrayView::compute(Phase::Error, Activity::None, false, false);
        assert_eq!(error.toggle_text, "启动服务");
        assert!(error.toggle_enabled);
        assert!(!error.restart_enabled);
    }

    #[test]
    fn transitional_or_unconfigured_phases_disable_service_actions() {
        for phase in [Phase::Unknown, Phase::Unconfigured, Phase::Starting, Phase::Stopping] {
            let view = TrayView::compute(phase, Activity::None, true, true);
            assert!(!view.toggle_enabled, "{phase:?}");
            assert!(!view.restart_enabled, "{phase:?}");
            assert!(view.quit_enabled, "{phase:?}");
        }
    }

    #[test]
    fn busy_activity_disables_all_menu_actions_and_explains_state() {
        for (activity, label) in [
            (Activity::Start, "正在启动服务…"),
            (Activity::Stop, "正在停止服务…"),
            (Activity::Restart, "正在重启服务…"),
            (Activity::Quit, "服务停止中…"),
        ] {
            let view = TrayView::compute(Phase::Ready, activity, false, false);
            assert_eq!(view.toggle_text, label);
            assert!(!view.toggle_enabled);
            assert!(!view.restart_enabled);
            assert!(!view.settings_enabled);
            assert!(!view.quit_enabled);
            assert!(view.tooltip.starts_with("Aice · 正在"));
        }
        assert_eq!(TrayView::compute(Phase::Ready, Activity::Quit, false, false).quit_text, "正在退出…");
    }

    #[test]
    fn status_phase_requires_configuration_and_known_value() {
        let status = |configured, phase: &str| ServiceStatus { native: true, configured, username: "admin".into(), port: 1008, phase: phase.into(), message: String::new() };
        assert_eq!(Phase::from_status(&status(false, "stopped")), Phase::Unconfigured);
        assert_eq!(Phase::from_status(&status(true, "ready")), Phase::Ready);
        assert_eq!(Phase::from_status(&status(true, "starting")), Phase::Starting);
        assert_eq!(Phase::from_status(&status(true, "stopping")), Phase::Stopping);
        assert_eq!(Phase::from_status(&status(true, "stopped")), Phase::Stopped);
        assert_eq!(Phase::from_status(&status(true, "error")), Phase::Error);
        assert_eq!(Phase::from_status(&status(true, "future-state")), Phase::Unknown);
    }
}
