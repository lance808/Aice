#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")] // 发布版隐藏额外控制台，失败仍有启动日志。
mod portable; // 桌面数据与临时文件全部使用便携根目录。
mod service; // 原生命令仅管理当前应用的首次配置和固定后端服务。
mod tray; // 托盘常驻、关闭隐藏与退出前停服均由原生宿主负责。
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
fn window_start_drag(window: tauri::Window) -> Result<(), String> { window.start_dragging().map_err(|_| "无法拖动窗口。".to_string()) }

fn main() { // 先完成便携环境，之后才启动Tauri和WebView2。
    let paths = std::env::current_exe().and_then(|exe| portable::resolve(&exe, std::env::var_os("AICE_HOME"), std::env::var_os("AICE_DESKTOP_DATA_DIR"))); // 不依赖终端或快捷方式工作目录。
    let paths = match paths { // 路径配置错误必须可见而非自动降级到C盘。
        Ok(paths) => paths, // 保存明确解析出的应用路径。
        Err(error) => { record_startup_error(None, &error); return; } // 配置无效时停止，不创建半初始化窗口。
    }; // 结束根目录解析分支。
    if let Err(error) = paths.prepare() { record_startup_error(Some(&paths), &error); return; } // 根目录不可写时记录错误，不静默换目录。
    paths.configure_environment(); // 无条件将TEMP、TMP、TMPDIR和WebView2数据指向应用目录。
    let setup_paths = paths.clone(); // 初始化失败时即使Tauri提前终止也能先保存启动日志。
    let executable = std::env::current_exe().unwrap_or_else(|_| paths.home.join("Aice.exe")); // 固定当前程序来源，不能由网页传入脚本路径。
    let code_root = executable.parent().into_iter().flat_map(|directory| directory.ancestors()).find(|directory| directory.join("start.ps1").is_file() && directory.join("scripts/desktop_setup.py").is_file()).unwrap_or(&paths.home).to_path_buf(); // 开发构建和根目录发布都定位完整后端资源。
    let result = tauri::Builder::default() // 只开放本应用明确声明的有限管理命令。
        .manage(service::ServiceManager::new(paths.home.clone(), code_root)) // 原生状态固定数据根和代码根，网页无权选择其他位置。
        .invoke_handler(tauri::generate_handler![service::local_status, service::initialize_local, service::start_local, service::stop_local, service::set_local_port, service::restart_local, service::reset_local_password, service::open_path, service::set_autostart, service::get_autostart, window_minimize, window_toggle_maximize, window_close, window_start_drag]) // 不授予任意shell或文件访问能力。
        .on_window_event(|window, event| { // 关闭按钮只收起到托盘，服务保持运行；最小化仍走系统任务栏。
            if window.label() == "main" {
                if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                    api.prevent_close(); // 真正退出只能由托盘「退出 Aice（停止服务）」完成。
                    let _ = window.hide();
                }
            }
        })
        .setup(move |app| { // 继续使用原导航与窗口安全规则并在错误传播前记录。
            if let Err(error) = create_main_window(app, &setup_paths.desktop) { record_startup_error(Some(&setup_paths), error.as_ref()); return Err(error); } // 不依赖框架panic之后才尝试写日志。
            tray::setup(app.handle())?; // 主窗口创建后安装托盘图标与菜单；失败时由Tauri终止启动。
            Ok(()) // 窗口正常就绪后继续事件循环。
        }) // 结束受保护初始化。
        .run(tauri::generate_context!()); // 从内嵌资源运行桌面页面。
    if let Err(error) = result { record_startup_error(Some(&paths), &error); } // 发布版运行错误也保留在统一日志位置。
} // 结束便携桌面入口。
