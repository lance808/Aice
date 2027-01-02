#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")] // 发布版隐藏额外控制台，失败仍有启动日志。
mod portable; // 桌面数据与临时文件全部使用便携根目录。
mod service; // 原生命令仅管理当前应用的首次配置和固定后端服务。
mod session; // 监听系统关机/重启通知，关机阶段停止拉起 helper 进程。
mod single_instance; // 同一模式只保留一个进程，后续启动只唤起已有窗口。
mod tray; // 启动器常驻托盘、关闭隐藏与退出前停服均由原生宿主负责。
fn record_startup_error(paths: Option<&portable::PortablePaths>, error: &dyn std::error::Error) { // 失败记录只写应用目录，绝不回退用户目录或系统临时目录。
    let message = format!("{error}\n\n{error:?}\n"); // 保存可读错误与诊断分类。
    let mut candidates = Vec::new(); // 只收集应用已经选择的日志位置。
    if let Some(paths) = paths { candidates.push(paths.logs.clone()); candidates.push(paths.home.clone()); } // 首选统一日志目录，根目录作为记录失败时的最后位置。
    if paths.is_none() { // 路径解析失败时仍允许程序所在目录保留错误证据。
        if let Some(parent) = std::env::current_exe().ok().and_then(|exe| exe.parent().map(std::path::Path::to_path_buf)) { candidates.push(parent); } // 不查询LOCALAPPDATA或系统TEMP。
    } // 结束未解析路径处理。
    for directory in candidates { // 只尝试应用范围中的诊断目录。
        if let Some(paths) = paths { // 错误日志也不能通过目录链接越出便携根。
            let inside = paths.home.canonicalize().ok().zip(directory.ancestors().find(|ancestor| ancestor.exists()).and_then(|ancestor| ancestor.canonicalize().ok())).is_some_and(|(home, ancestor)| ancestor.starts_with(home)); // 验证已有祖先真实路径。
            if !inside { continue; } // 越界候选只跳过，不能因记录错误再次写到C盘。
        } // 结束日志边界检查。
        if std::fs::create_dir_all(&directory).is_ok() && std::fs::write(directory.join("startup-error.log"), &message).is_ok() { return; } // 成功记录一次后停止，不移动用户数据。
    } // 结束错误记录尝试。
    eprintln!("桌面工作台启动失败：{error}"); // 全部应用目录不可写时保留控制台诊断而非偷偷写C盘。
} // 结束便携启动错误记录。
fn create_main_window(app: &tauri::App, directory: &std::path::Path) -> Result<(), Box<dyn std::error::Error>> { // 路径与临时环境在进入Tauri之前已经完成验证。
    let config = &app.config().app.windows[0]; // 读取唯一主窗口的尺寸与初始地址。
    let dev_origin = app.config().build.dev_url.as_ref().map(|url| url.origin().ascii_serialization()); // 只允许当前开发服务的精确来源。
    tauri::WebviewWindowBuilder::from_config(app, config)? // 复用已有最小窗口配置。
        .data_directory(directory.to_path_buf()) // 显式固定WebView2缓存到便携目录。
        .on_navigation(move |url| { // 继续拒绝外部站点和任意页面导航。
            let local_app = (url.scheme() == "tauri" && url.host_str() == Some("localhost")) || (url.scheme() == "http" && url.host_str() == Some("tauri.localhost") && url.port_or_known_default() == Some(80)); // 只允许内嵌资源来源。
            let local_dev = cfg!(debug_assertions) && dev_origin.as_ref().is_some_and(|origin| *origin == url.origin().ascii_serialization()) && matches!(url.host_str(), Some("localhost") | Some("127.0.0.1")); // 开发期仍限制本机精确来源。
            (local_app || local_dev) && matches!(url.path(), "/" | "/index.html") && url.query().is_none() // 只放行入口刷新与同页锚点。
        }) // 结束导航白名单。
        .on_new_window(|_, _| tauri::webview::NewWindowResponse::Deny) // 不给页面创建其他浏览窗口的能力。
        .build()?; // 真正创建唯一主窗口。
    Ok(()) // 创建成功后保持正常应用事件循环。
} // 结束主窗口创建。
fn center_in_work_area(window: &tauri::WebviewWindow) { // 按系统工作区物理像素居中，避免高DPI下按物理尺寸当逻辑尺寸偏移。
    #[cfg(windows)]
    {
        #[repr(C)]
        struct Rect { left: i32, top: i32, right: i32, bottom: i32 }
        #[link(name = "user32")]
        extern "system" {
            fn SystemParametersInfoW(action: u32, param: u32, data: *mut core::ffi::c_void, win_ini: u32) -> i32;
        }
        let mut rect = Rect { left: 0, top: 0, right: 0, bottom: 0 };
        let ok = unsafe { SystemParametersInfoW(0x0030, 0, &mut rect as *mut Rect as *mut core::ffi::c_void, 0) } != 0; // SPI_GETWORKAREA 排除任务栏。
        if !ok { return; }
        if let Ok(size) = window.outer_size() {
            let x = rect.left + ((rect.right - rect.left - size.width as i32) / 2).max(0);
            let y = rect.top + ((rect.bottom - rect.top - size.height as i32) / 2).max(0);
            let _ = window.set_position(tauri::PhysicalPosition::new(x, y));
        }
    }
    #[cfg(not(windows))]
    {
        let _ = window.center();
    }
}
fn create_launcher_window(app: &tauri::App, directory: &std::path::Path, visible: bool) -> Result<(), Box<dyn std::error::Error>> { // 启动器独立窗口只承载启动页与启动器设置。
    let dev_origin = app.config().build.dev_url.as_ref().map(|url| url.origin().ascii_serialization()); // 只允许当前开发服务的精确来源。
    let window = tauri::WebviewWindowBuilder::new(app, "launcher", tauri::WebviewUrl::App("launcher.html".into())) // 启动器页面与主程序页面分离。
        .title("Aice 启动器") // 独立标题便于任务栏与进程识别。
        .inner_size(424.0, 488.0) // 内部卡片即窗口边界，尺寸与卡片内容一致。
        .resizable(false) // 启动器不做缩放，避免卡片布局错位。
        .maximizable(false) // 启动器不提供最大化。
        .decorations(false) // 去掉系统标题栏与边框，由卡片自身充当外边框。
        .shadow(true) // 无边框窗口仍保留系统阴影与圆角。
        .visible(visible) // 静默启动时仅创建隐藏窗口，由托盘唤起。
        .data_directory(directory.to_path_buf()) // 启动器使用独立WebView2数据目录。
        .on_navigation(move |url| { // 与主窗口相同的来源白名单，仅放行启动器入口。
            let local_app = (url.scheme() == "tauri" && url.host_str() == Some("localhost")) || (url.scheme() == "http" && url.host_str() == Some("tauri.localhost") && url.port_or_known_default() == Some(80));
            let local_dev = cfg!(debug_assertions) && dev_origin.as_ref().is_some_and(|origin| *origin == url.origin().ascii_serialization()) && matches!(url.host_str(), Some("localhost") | Some("127.0.0.1"));
            (local_app || local_dev) && matches!(url.path(), "/" | "/launcher.html") && url.query().is_none()
        })
        .on_new_window(|_, _| tauri::webview::NewWindowResponse::Deny) // 不给页面创建其他浏览窗口的能力。
        .build()?; // 真正创建启动器窗口。
    center_in_work_area(&window); // 创建后按真实工作区居中。
    Ok(())
} // 结束启动器窗口创建。
pub(crate) fn show_window(app: &tauri::AppHandle, label: &str) { // 托盘与单实例事件共用同一窗口唤起逻辑。
    use tauri::Manager; // 通过窗口标签取得已创建窗口。
    if let Some(window) = app.get_webview_window(label) {
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
    }
}
#[tauri::command]
fn window_minimize(window: tauri::Window) -> Result<(), String> { window.minimize().map_err(|_| "无法最小化窗口。".to_string()) }

#[tauri::command]
fn window_toggle_maximize(window: tauri::Window) -> Result<(), String> {
    let maximized = window.is_maximized().map_err(|_| "无法读取窗口状态。".to_string())?;
    if maximized { window.unmaximize().map_err(|_| "无法还原窗口。".to_string()) } else { window.maximize().map_err(|_| "无法最大化窗口。".to_string()) }
}

#[tauri::command]
fn window_close(window: tauri::Window) -> Result<(), String> { window.close().map_err(|_| "无法关闭窗口。".to_string()) }

#[tauri::command]
fn window_hide(window: tauri::Window) -> Result<(), String> { window.hide().map_err(|_| "无法隐藏窗口。".to_string()) }

#[tauri::command]
fn window_start_drag(window: tauri::Window) -> Result<(), String> { window.start_dragging().map_err(|_| "无法拖动窗口。".to_string()) }

fn main() { // 先完成便携环境，之后才启动Tauri和WebView2。
    session::watch(); // 先注册会话结束监听，确保关机阶段不再拉起 helper 子进程。
    let arguments: Vec<String> = std::env::args().skip(1).collect(); // 只识别固定的启动器与自启参数。
    let launcher_mode = arguments.iter().any(|item| item == "--launcher"); // --launcher 进入启动器模式，默认进入主程序模式。
    let autostart_launch = arguments.iter().any(|item| item == "--autostart"); // 由注册表自启项携带，用于判断是否静默启动。
    let paths = std::env::current_exe().and_then(|exe| portable::resolve(&exe, std::env::var_os("AICE_HOME"), std::env::var_os("AICE_DESKTOP_DATA_DIR"))); // 不依赖终端或快捷方式工作目录。
    let paths = match paths { // 路径配置错误必须可见而非自动降级到C盘。
        Ok(paths) => paths, // 保存明确解析出的应用路径。
        Err(error) => { record_startup_error(None, &error); return; } // 配置无效时停止，不创建半初始化窗口。
    }; // 结束根目录解析分支。
    if let Err(error) = paths.prepare() { record_startup_error(Some(&paths), &error); return; } // 根目录不可写时记录错误，不静默换目录。
    paths.configure_environment(launcher_mode); // 无条件将TEMP、TMP、TMPDIR和WebView2数据指向应用目录。
    let instance_name = if launcher_mode { "AiceLauncher" } else { "AiceMain" }; // 启动器与主程序各自单实例。
    let instance: single_instance::InstanceGuard = match single_instance::acquire(instance_name) { // 重复启动只唤起已有窗口，不再创建第二个进程。
        Ok(Some(guard)) => guard, // 首个实例持有互斥与唤起事件。
        Ok(None) => { single_instance::signal(instance_name); return; } // 通知已有实例显示窗口后立即退出。
        Err(error) => { record_startup_error(Some(&paths), &std::io::Error::new(std::io::ErrorKind::Other, error)); return; } // 系统调用失败时明确中止启动。
    };
    let silent_start = launcher_mode && autostart_launch && service::silent_start_enabled(&paths.home); // 仅开机自启且开启静默启动时隐藏到托盘。
    let setup_paths = paths.clone(); // 初始化失败时即使Tauri提前终止也能先保存启动日志。
    let executable = std::env::current_exe().unwrap_or_else(|_| paths.home.join("Aice.exe")); // 固定当前程序来源，不能由网页传入脚本路径。
    let code_root = executable.parent().into_iter().flat_map(|directory| directory.ancestors()).find(|directory| directory.join("start.ps1").is_file() && directory.join("scripts/desktop_setup.py").is_file()).unwrap_or(&paths.home).to_path_buf(); // 开发构建和根目录发布都定位完整后端资源。
    let result = tauri::Builder::default() // 只开放本应用明确声明的有限管理命令。
        .manage(service::ServiceManager::new(paths.home.clone(), code_root)) // 原生状态固定数据根和代码根，网页无权选择其他位置。
        .invoke_handler(tauri::generate_handler![service::local_status, service::initialize_local, service::start_local, service::stop_local, service::set_local_port, service::restart_local, service::reset_local_password, service::open_path, service::get_launcher_settings, service::set_launcher_autostart, service::set_launcher_silent_start, service::startup_timing, service::open_main_program, service::open_launcher, window_minimize, window_toggle_maximize, window_close, window_hide, window_start_drag]) // 不授予任意shell或文件访问能力。
        .on_window_event(|window, event| { // 启动器关闭按钮只收起到托盘；主程序关闭即退出窗口，服务由启动器管理。
            if window.label() == "launcher" {
                if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                    api.prevent_close(); // 真正退出只能由托盘「退出启动器（停止服务）」完成。
                    let _ = window.hide();
                }
            }
        })
        .setup(move |app| { // 继续使用原导航与窗口安全规则并在错误传播前记录。
            if launcher_mode {
                service::repair_launcher_autostart(); // 旧自启项指向旧路径或缺少启动器参数时自动修正。
                if let Err(error) = create_launcher_window(app, &setup_paths.launcher, !silent_start) { record_startup_error(Some(&setup_paths), error.as_ref()); return Err(error); } // 静默启动时窗口仅隐藏创建。
                tray::setup(app.handle())?; // 启动器安装托盘图标与菜单；失败时由Tauri终止启动。
                let listener = app.handle().clone();
                single_instance::listen(instance, move || show_window(&listener, "launcher")); // 后续启动启动器时唤起此窗口。
                let auto = app.handle().clone();
                tauri::async_runtime::spawn(async move { tray::auto_start(auto).await; }); // 启动器负责拉起本地服务，静默模式下照常执行。
            } else {
                if let Err(error) = create_main_window(app, &setup_paths.desktop) { record_startup_error(Some(&setup_paths), error.as_ref()); return Err(error); } // 主程序只创建工作台窗口，不安装托盘。
                let listener = app.handle().clone();
                single_instance::listen(instance, move || show_window(&listener, "main")); // 后续打开主程序时唤起已有窗口。
            }
            Ok(()) // 窗口正常就绪后继续事件循环。
        }) // 结束受保护初始化。
        .run(tauri::generate_context!()); // 从内嵌资源运行桌面页面。
    if let Err(error) = result { record_startup_error(Some(&paths), &error); } // 发布版运行错误也保留在统一日志位置。
} // 结束便携桌面入口。
