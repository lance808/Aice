#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")] // 发布版在Windows隐藏额外控制台窗口。
use tauri::Manager; // 通过官方路径解析器取得当前用户的应用数据目录。

fn ensure_writable(directory: &std::path::Path) -> std::io::Result<()> { // 确认目录真实可写，而不只是能够被创建。
    std::fs::create_dir_all(directory)?; // 目录已存在时保持原样，不覆盖使用者内容。
    let probe = directory.join(".aice-write-probe"); // 使用固定名字的临时探测文件，便于失败后人工识别。
    std::fs::write(&probe, b"probe")?; // 真正写入一次，暴露只读挂载或权限缺失。
    std::fs::remove_file(&probe)?; // 探测成功后立即删除，不在数据目录留下痕迹。
    Ok(()) // 创建与写入都成功才视为可用。
}

fn resolve_data_directory(app: &tauri::App) -> Result<std::path::PathBuf, Box<dyn std::error::Error>> { // 让WebView2总能拿到一个可写数据目录，避免受限宿主直接崩溃。
    if let Some(directory) = std::env::var_os("AICE_DESKTOP_DATA_DIR") { // 显式配置优先，保留便携验收与受限宿主的既有能力。
        let directory = std::path::PathBuf::from(directory); // 不把配置路径暴露给网页或原生命令。
        if !directory.is_absolute() { return Err(std::io::Error::new(std::io::ErrorKind::InvalidInput, "桌面数据目录必须为绝对路径").into()); } // 避免工作目录影响浏览器数据位置。
        ensure_writable(&directory)?; // 显式配置失败时直接报错，让使用者看到真实原因。
        return Ok(directory); // 使用使用者指定的位置。
    }
    let mut candidates: Vec<std::path::PathBuf> = Vec::new(); // 按优先级收集候选目录，逐个验证可写性。
    if let Ok(directory) = app.path().app_local_data_dir() { candidates.push(directory); } // 默认位置仍是当前用户的本地应用数据目录。
    candidates.push(std::env::temp_dir().join("aice-desktop")); // 用户目录受限时退回系统临时目录。
    if let Some(directory) = std::env::current_exe().ok().and_then(|exe| exe.parent().map(std::path::Path::to_path_buf)) { candidates.push(directory.join("desktop-data")); } // 用户目录与临时目录都不可写时退回程序旁边的便携目录。
    let mut last_error = None; // 保留最后一次失败原因，便于诊断。
    for directory in candidates { // 依次尝试每个候选位置。
        match ensure_writable(&directory) { // 真实探测该目录是否可写。
            Ok(()) => return Ok(directory), // 第一个可写目录即为结果。
            Err(error) => last_error = Some(error), // 记下失败原因继续尝试下一个。
        }
    }
    Err(last_error.map(|error| Box::new(error) as Box<dyn std::error::Error>).unwrap_or_else(|| std::io::Error::new(std::io::ErrorKind::PermissionDenied, "没有可用的桌面数据目录").into())) // 全部不可写时返回最后一个真实错误。
}

fn ensure_process_temp(directory: &std::path::Path) { // WebView2 还会使用 TEMP 存放临时文件，受限宿主必须一并修正。
    if ensure_writable(&std::env::temp_dir()).is_ok() { return; } // 现有临时目录可用时保持调用者环境不变。
    let temp = directory.join("temp"); // 在已选定的可写目录下建立专用临时目录。
    if ensure_writable(&temp).is_ok() { // 只有真实可写才切换，避免把错误路径传给子进程。
        std::env::set_var("TEMP", &temp); // 让 WebView2 子进程继承新的临时目录。
        std::env::set_var("TMP", &temp); // TMP 与 TEMP 保持一致，避免不同组件取到不同位置。
    }
}

fn create_main_window(app: &tauri::App) -> Result<(), Box<dyn std::error::Error>> { // 创建唯一主窗口，并把可能失败的步骤集中在这里。
    let config = &app.config().app.windows[0]; // 读取唯一主窗口的尺寸与初始地址。
    let dev_origin = app.config().build.dev_url.as_ref().map(|url| url.origin().ascii_serialization()); // CLI静态开发服务仅允许其精确来源。
    let directory = resolve_data_directory(app)?; // 先确定可写目录，让后续窗口构建不因路径问题失败。
    ensure_process_temp(&directory); // 再修正临时目录，WebView2 的缓存与崩溃转储也依赖它。
    let builder = tauri::WebviewWindowBuilder::from_config(app, config)?; // 复用配置而不自动创建第二个窗口。
    builder // 为唯一窗口安装数据目录和最小导航规则。
        .data_directory(directory) // 始终显式指定已探测的目录，不再依赖平台默认行为。
        .on_navigation(move |url| { // 拒绝离开应用页面或加载任意远程站点。
            let local_app = (url.scheme() == "tauri" && url.host_str() == Some("localhost")) || (url.scheme() == "http" && url.host_str() == Some("tauri.localhost") && url.port_or_known_default() == Some(80)); // 允许Tauri在Windows和其他桌面的固定资源来源。
            let local_dev = cfg!(debug_assertions) && dev_origin.as_ref().is_some_and(|origin| *origin == url.origin().ascii_serialization()) && matches!(url.host_str(), Some("localhost") | Some("127.0.0.1")); // 开发期也仅允许CLI注入的精确本机来源。
            (local_app || local_dev) && matches!(url.path(), "/" | "/index.html") && url.query().is_none() // 只允许入口页面刷新与同页锚点，不允许浏览网关地址。
        }) // 导航限制安装结束。
        .on_new_window(|_, _| tauri::webview::NewWindowResponse::Deny) // 拒绝脚本或链接创建其他浏览窗口。
        .build()?; // 创建带白名单和最小权限的唯一窗口。
    Ok(()) // 窗口创建成功。
}

fn record_startup_error(app: &tauri::App, error: &Box<dyn std::error::Error>) { // 发布版没有控制台，把失败原因写进可写目录便于排查。
    let message = format!("{error}\n\n{error:?}\n"); // 保留可读原因和完整调试信息。
    let mut candidates = vec![resolve_data_directory(app).unwrap_or_else(|_| std::env::temp_dir().join("aice-desktop"))]; // 首选已解析目录，失败时退回临时目录。
    candidates.push(std::env::temp_dir().join("aice-desktop")); // 解析失败时临时目录本身仍可能可写。
    if let Some(parent) = std::env::current_exe().ok().and_then(|exe| exe.parent().map(std::path::Path::to_path_buf)) { candidates.push(parent); } // 最后退回程序所在目录，避免受限宿主上完全无迹可查。
    for directory in candidates { // 按优先级逐个尝试，先成功者胜出。
        if std::fs::create_dir_all(&directory).is_ok() && std::fs::write(directory.join("startup-error.log"), &message).is_ok() { return; } // 目录与写入都成功才算记录完成。
    }
}

fn main() { // 只创建承载静态前端的最小桌面进程。
    tauri::Builder::default() // 使用官方运行时且不注册任何原生业务命令。
        .setup(|app| { // 手动创建主窗口以安装导航白名单。
            if let Err(error) = create_main_window(app) { // 把窗口失败转换成可记录的错误。
                record_startup_error(app, &error); // 先落盘诊断信息，再返回错误。
                return Err(error); // 保持失败即退出，不留半初始化窗口。
            }
            Ok(()) // 窗口创建成功后交回运行时。
        }) // 初始化逻辑结束。
        .run(tauri::generate_context!()) // 从标准JSON配置装载打包后的静态资源。
        .expect("桌面工作台启动失败"); // 启动失败时保留明确诊断。
} // 最小桌面入口结束。