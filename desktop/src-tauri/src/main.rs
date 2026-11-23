#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")] // 发布版在Windows隐藏额外控制台窗口。
fn main() { // 只创建承载静态前端的最小桌面进程。
    tauri::Builder::default() // 使用官方运行时且不注册任何原生业务命令。
        .setup(|app| { // 手动创建主窗口以安装导航白名单。
            let config = &app.config().app.windows[0]; // 读取唯一主窗口的尺寸与初始地址。
            let dev_origin = app.config().build.dev_url.as_ref().map(|url| url.origin().ascii_serialization()); // CLI静态开发服务仅允许其精确来源。
            let builder = tauri::WebviewWindowBuilder::from_config(app, config)?; // 复用配置而不自动创建第二个窗口。
            let builder = if let Some(directory) = std::env::var_os("AICE_DESKTOP_DATA_DIR") { // 受限宿主或便携验收可显式选择 WebView2 数据目录。
                let directory = std::path::PathBuf::from(directory); // 不把配置路径暴露给网页或原生命令。
                if !directory.is_absolute() { return Err(std::io::Error::new(std::io::ErrorKind::InvalidInput, "桌面数据目录必须为绝对路径").into()); } // 避免工作目录影响浏览器数据位置。
                std::fs::create_dir_all(&directory)?; // 只创建使用者明确指定的应用数据目录。
                builder.data_directory(directory) // 覆盖当前窗口的浏览器缓存位置，不修改系统默认目录。
            } else { builder }; // 普通运行继续使用 Tauri 默认的当前用户应用数据目录。
            builder // 为唯一窗口继续安装最小导航规则。
                .on_navigation(move |url| { // 拒绝离开应用页面或加载任意远程站点。
                    let local_app = (url.scheme() == "tauri" && url.host_str() == Some("localhost")) || (url.scheme() == "http" && url.host_str() == Some("tauri.localhost") && url.port_or_known_default() == Some(80)); // 允许Tauri在Windows和其他桌面的固定资源来源。
                    let local_dev = cfg!(debug_assertions) && dev_origin.as_ref().is_some_and(|origin| *origin == url.origin().ascii_serialization()) && matches!(url.host_str(), Some("localhost") | Some("127.0.0.1")); // 开发期也仅允许CLI注入的精确本机来源。
                    (local_app || local_dev) && matches!(url.path(), "/" | "/index.html") && url.query().is_none() // 只允许入口页面刷新与同页锚点，不允许浏览网关地址。
                }) // 导航限制安装结束。
                .on_new_window(|_, _| tauri::webview::NewWindowResponse::Deny) // 拒绝脚本或链接创建其他浏览窗口。
                .build()?; // 创建带白名单和最小权限的唯一窗口。
            Ok(()) // 将窗口创建结果交回运行时。
        }) // 初始化逻辑结束。
        .run(tauri::generate_context!()) // 从标准JSON配置装载打包后的静态资源。
        .expect("桌面工作台启动失败"); // 启动失败时保留明确诊断。
} // 最小桌面入口结束。
