use serde::{Deserialize, Serialize}; // 只序列化固定桌面契约并隐藏所有内部路径。
use std::io::{Read, Write}; // 使用标准输入传递密码并限制标准输出读取大小。
use std::path::PathBuf; // 分离不可变代码根和应用数据根。
use std::process::{Child, Command, Stdio}; // 只调用固定项目 Python helper。
use std::sync::{Arc, Mutex}; // 跨命令保护唯一变更操作的子进程句柄。
use std::time::{Duration, Instant}; // 对 helper 操作设置有限等待期限。
use tauri::State; // 只允许原生命令使用受管理的固定路径。
#[cfg(windows)] // Windows 后台子进程不弹控制台窗口。
use std::os::windows::process::CommandExt; // 设置创建窗口标志而不调用 shell。

pub(crate) const BUSY_MESSAGE: &str = "另一个本地配置或启停操作正在进行，请稍后重试。"; // 网页与托盘共用同一互斥提示。

#[cfg(windows)] // 由系统外壳打开目录，使用资源管理器自身的默认窗口尺寸。
#[link(name = "shell32")] // ShellExecuteW 属于 Windows 外壳库。
extern "system" { // 只声明一个固定系统函数，不引入额外依赖 crate。
    fn ShellExecuteW(hwnd: *mut core::ffi::c_void, operation: *const u16, file: *const u16, parameters: *const u16, directory: *const u16, show: i32) -> *mut core::ffi::c_void; // 标准 Win32 外壳执行入口。
}

#[cfg(windows)] // 只接受已核验的应用目录，不打开任意路径。
fn shell_open_directory(path: &std::path::Path) -> Result<(), String> { // 使用 SW_SHOWNORMAL 让资源管理器按自身记忆尺寸显示。
    use std::os::windows::ffi::OsStrExt; // 将路径安全转换为 UTF-16。
    let target: Vec<u16> = path.as_os_str().encode_wide().chain(std::iter::once(0)).collect(); // 保证结尾 NUL 终止。
    let operation: Vec<u16> = "open".encode_utf16().chain(std::iter::once(0)).collect(); // 固定使用默认打开动作。
    let result = unsafe { ShellExecuteW(std::ptr::null_mut(), operation.as_ptr(), target.as_ptr(), std::ptr::null(), std::ptr::null(), 1) }; // 返回值大于 32 表示成功。
    if result as isize > 32 { Ok(()) } else { Err("无法打开目录。".to_string()) } // 不向页面暴露系统错误码。
}

#[derive(Clone)] // 后台阻塞线程共享同一变更操作句柄。
pub struct ServiceManager { // 路径只在桌面宿主初始化时确定。
    home: PathBuf, // 便携数据根不能由前端输入替换。
    code_root: PathBuf, // helper 和解释器只从完整项目根定位。
    child: Arc<Mutex<Option<Child>>>, // 保存正在执行启停或配置的 helper 句柄。
} // 固定路径状态定义结束。
impl ServiceManager { // 供主程序在启动阶段注册状态。
    pub fn new(home: PathBuf, code_root: PathBuf) -> Self { // 接收已由宿主确定的两个根目录。
        Self { home, code_root, child: Arc::new(Mutex::new(None)) } // 不启动服务、不创建配置也不下载依赖。
    } // 状态构造结束。
    pub(crate) fn is_busy(&self) -> bool { // 托盘退出前只等待原生宿主自己发起的变更 helper 完成。
        self.child.lock().map(|guard| guard.is_some()).unwrap_or(true) // 锁不可用时按仍在执行处理。
    }
    pub(crate) fn launcher_settings(&self) -> Result<LauncherSettingsView, String> { // 桌面设置页与启动器共用同一份设置。
        Ok(LauncherSettingsView { autostart: launcher_autostart_enabled()?, silent_start: silent_start_enabled(&self.home) })
    }
    pub(crate) fn silent_start(&self) -> bool { silent_start_enabled(&self.home) } // 只读静默启动开关。
    pub(crate) fn set_silent_start(&self, enabled: bool) -> Result<(), String> { write_silent_start(&self.home, enabled) } // 写入便携配置文件。
} // 状态实现结束。

#[derive(Debug, Clone, Serialize, Deserialize)] // 启动器设置：开机自启来自注册表，静默启动来自便携配置文件。
#[serde(rename_all = "camelCase")]
pub struct LauncherSettingsView {
    pub autostart: bool, // 注册表 Run 键是否存在启动器自启项。
    pub silent_start: bool, // 开机自启后是否自动缩小到托盘。
}

#[derive(Debug, Serialize, Deserialize)] // 标准输出只接受明确无秘密的状态字段。
#[serde(rename_all = "camelCase", deny_unknown_fields)] // 拒绝 helper 意外返回额外敏感字段。
pub struct ServiceStatus { // 原生向导及轮询的唯一返回契约。
    pub native: bool, // 标识此状态来自原生服务管理器。
    pub configured: bool, // 表示数据根存在可检测的配置。
    pub username: String, // 只返回当前配置用户名。
    pub port: u16, // 网关端口不含内部服务参数。
    pub phase: String, // 使用 unconfigured、stopped、starting、stopping、ready 或 error。
    pub message: String, // helper 只提供预定义脱敏说明。
} // 对外状态结构结束。

#[derive(Deserialize, Serialize)] // 输入仅通过子进程标准输入暂存传递。
#[serde(rename_all = "camelCase", deny_unknown_fields)] // 前端以 input 对象提交确认密码。
pub struct SetupInput { // 不实现 Debug 以防意外格式化密码。
    pub username: String, // 由 helper 严格校验用户名。
    pub password: String, // 密码不进入 argv、环境变量或日志。
    pub confirm_password: String, // 只在内存中验证两次输入一致。
    pub port: u16, // helper 继续拒绝零端口和内部八千端口。
} // 初始化输入定义结束。

fn wait_for_child(child: &mut Child, deadline: Instant) -> Result<bool, String> { // 对只读状态进程执行有限轮询。
    loop { // 仅等待本次持有的具体句柄。
        if let Some(status) = child.try_wait().map_err(|_| "无法读取本地操作状态。".to_string())? { // 不返回操作系统原始异常。
            return Ok(status.success()); // 退出码只决定协议是否完整。
        } // 已完成子进程分支结束。
        if Instant::now() >= deadline { // 不允许损坏 helper 无限占用命令。
            let _ = child.kill(); // 只回收本次创建的 helper。
            let _ = child.wait(); // 释放系统进程句柄。
            return Err("本地操作超时，请检查运行记录和日志。".into()); // 不携带子进程输出或参数。
        } // 超时分支结束。
        std::thread::sleep(Duration::from_millis(50)); // 仅阻塞 Tauri 的后台工作线程。
    } // 有限等待循环结束。
} // 只读进程等待函数结束。

fn resolve_python(code_root: &PathBuf) -> Option<PathBuf> {
    let config = code_root.join(".venv").join("pyvenv.cfg"); // 只读取标准虚拟环境元数据。
    let text = std::fs::read_to_string(config).ok()?; // 没有该文件时退回虚拟环境解释器。
    for line in text.lines() { // 逐行识别标准解释器字段。
        let trimmed = line.trim(); // 容忍字段行首尾空白。
        if let Some(rest) = trimmed.strip_prefix("executable") { // 基础解释器通常位于普通目录。
            let value = rest.trim_start_matches([' ', '\t', ':', '=']).trim(); // 兼容 executable = path 与 executable: path 两种写法。
            let path = PathBuf::from(value); // 不执行配置文件内容。
            if path.is_file() { return Some(path); } // 只接受实际存在的解释器。
        }
    }
    None // 无法解析时交由调用方使用虚拟环境解释器。
}

fn invoke(manager: ServiceManager, action: &'static str, mut payload: Vec<u8>) -> Result<ServiceStatus, String> { // 动作只能由下方固定命令选择。
    if crate::session::ending() { // 系统正在关机/重启/注销：不再拉起 helper，避免子进程 0xc0000142 错误弹窗。
        payload.fill(0); // 错误返回前清除敏感缓冲。
        return Err("系统正在关机或重启，已暂停本地服务操作。".to_string()); // 前端轮询会静默忽略该错误。
    }
    let venv_python = manager.code_root.join(".venv").join("Scripts").join("python.exe"); // 根虚拟环境是默认解释器。
    let python = resolve_python(&manager.code_root).unwrap_or(venv_python); // 优先使用不受目录完整性限制的基础解释器。
    let site_packages = manager.code_root.join(".venv").join("Lib").join("site-packages"); // 基础解释器仍从项目虚拟环境加载依赖。
    let helper = manager.code_root.join("scripts").join("desktop_setup.py"); // 不允许前端指定脚本路径。
    if !manager.code_root.is_absolute() || !manager.home.is_absolute() || !python.is_file() || !helper.is_file() { // 不完整复制必须明确不可用。
        payload.fill(0); // 错误返回前清除序列化密码缓冲。
        return Err("本地服务不可用：请使用包含 scripts、start.ps1 和 .venv 的完整项目，单独复制 exe 无法运行后端。".into()); // 不下载任意依赖。
    } // 固定项目路径校验结束。
    let mut command = Command::new(&python); // 使用程序加参数，不通过 shell。
    command.arg("-B").arg(helper).arg(action).current_dir(&manager.code_root).env("AICE_HOME", &manager.home).env("PYTHONPATH", &site_packages).env("PYTHONDONTWRITEBYTECODE", "1").stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::null()); // 仅标准输入接收密码且错误流不写入日志。
    for (key, _) in std::env::vars_os() { // 去除调用进程中可能遗留的生产凭证覆盖。
        if key.to_string_lossy().starts_with("AICE_") && key != "AICE_HOME" { // 数据根由宿主重新固定，其他配置交 helper 读取文件。
            command.env_remove(key); // 密码和密钥不会通过子进程环境继承。
        } // 当前环境键处理结束。
    } // 受限环境构造结束。
    #[cfg(windows)] // 创建标志仅适用于 Windows。
    command.creation_flags(0x08000000); // 后台 helper 不弹出控制台窗口。
    let changing = action != "status"; // 状态查询不与耗时启动操作共用写锁。
    let mut slot = if changing { // 提前预留唯一变更操作的位置。
        let guard = manager.child.lock().map_err(|_| "本地服务管理状态不可用。".to_string())?; // 锁异常不暴露内部数据。
        if guard.is_some() { // 避免前端重复提交多个启停动作。
            payload.fill(0); // 拒绝路径也清除敏感序列化数据。
            return Err(BUSY_MESSAGE.into()); // helper 另有跨进程锁保护多 exe。
        } // 变更操作并发检测结束。
        Some(guard) // 保持占位锁到完成子进程创建。
    } else { None }; // 只读状态可在启动期间独立运行。
    let spawn_result = command.spawn(); // 仅创建已验证固定 helper。
    let mut child = match spawn_result { // 不把 Command 的错误调试文本返回前端。
        Ok(child) => child, // 保存本次真实进程句柄。
        Err(_) => { payload.fill(0); return Err("无法启动项目 Python helper，请检查完整项目环境。".into()); } // 不打印参数和密码。
    }; // 子进程创建结果处理结束。
    let input_result = child.stdin.take().ok_or_else(|| "本地操作输入通道不可用。".to_string()).and_then(|mut input| input.write_all(&payload).map_err(|_| "无法提交本地操作输入。".to_string())); // 关闭管道后 helper 才读取完完整 JSON。
    payload.fill(0); // 标准输入提交后立即清空序列化缓冲。
    if let Err(message) = input_result { // 输入失败不得遗留等待标准输入的子进程。
        let _ = child.kill(); let _ = child.wait(); // 只清理本次持有 helper。
        return Err(message); // 返回固定无秘密错误。
    } // 子进程标准输入处理结束。
    let output = child.stdout.take().ok_or_else(|| "本地操作输出通道不可用。".to_string())?; // 只读取约定 JSON 输出。
    let reader = std::thread::spawn(move || { // 与等待并行排空输出，避免管道阻塞。
        let mut buffer = Vec::new(); // 分配有上限的结果缓冲。
        let result = output.take(32769).read_to_end(&mut buffer); // 最多读取三十二 KiB 加一字节检测超限。
        (result.is_ok(), buffer) // 不记录子进程原始输出。
    }); // 输出读取工作线程建立结束。
    let deadline = Instant::now() + Duration::from_secs(if changing { 140 } else { 25 }); // 比 helper 一百二十秒期限留出权限及收尾时间。
    let completed = if let Some(mut guard) = slot.take() { // 变更 helper 由服务状态长期持有句柄。
        *guard = Some(child); // 主线程不持有密码或命令参数日志。
        drop(guard); // 启动等待期间释放 Mutex 以便检测并发请求。
        let result = loop { // 后台工作线程等待持有的 helper 结束。
            let mut guard = manager.child.lock().map_err(|_| "本地服务管理状态不可用。".to_string())?; // 每次仅短暂锁定句柄。
            let current = guard.as_mut().ok_or_else(|| "本地操作句柄丢失。".to_string())?; // 不猜测其他进程 PID。
            match current.try_wait() { // 仅查询本次创建进程的退出结果。
                Ok(Some(status)) => { guard.take(); break Ok(status.success()); } // 完成后释放唯一变更操作占位。
                Err(_) => { let _ = current.kill(); let _ = current.wait(); guard.take(); break Err("无法读取本地操作状态。".to_string()); } // 失败只清理 helper。
                Ok(None) => {} // 正在执行时继续有限等待。
            } // 退出状态分派结束。
            if Instant::now() >= deadline { // 不无限保留已挂住的变更操作。
                let _ = current.kill(); let _ = current.wait(); guard.take(); // 只终止本次 helper，不扫描服务端口。
                break Err("本地操作超时，请检查运行记录和日志。".to_string()); // 控制文件期限也会让轮询显示 error。
            } // 变更操作超时处理结束。
            drop(guard); // 等待间隔内不阻塞其他变更操作检测。
            std::thread::sleep(Duration::from_millis(50)); // 阻塞发生在专用后台线程。
        }; // 后台等待循环结束。
        result // 把有限退出结果用于协议判断。
    } else { wait_for_child(&mut child, deadline) }; // 只读状态进程无需占用共享句柄。
    let (read_ok, buffer) = reader.join().map_err(|_| "本地状态读取失败。".to_string())?; // 等待输出线程完成且不格式化内部错误。
    if !completed? || !read_ok || buffer.len() > 32768 { // helper 异常或输出超限一律拒绝显示原文。
        return Err("本地 helper 未返回有效状态，请检查项目运行环境。".into()); // 不把 stdout 或异常泄漏给前端。
    } // 输出边界验证结束。
    serde_json::from_slice(&buffer).map_err(|_| "本地 helper 返回格式无效，请检查完整项目版本。".into()) // 严格反序列化唯一无秘密结构。
} // 固定 helper 调用实现结束。

async fn dispatch(manager: ServiceManager, action: &'static str, payload: Vec<u8>) -> Result<ServiceStatus, String> { // 所有文件与进程操作离开 WebView 线程。
    tauri::async_runtime::spawn_blocking(move || invoke(manager, action, payload)).await.map_err(|_| "本地后台任务未能完成。".to_string())? // 不输出阻塞线程异常对象。
} // 异步分派结束。

pub(crate) async fn status_now(manager: ServiceManager) -> Result<ServiceStatus, String> { // 托盘与网页只读查询共用。
    dispatch(manager, "status", b"{}".to_vec()).await
}
pub(crate) async fn start_now(manager: ServiceManager) -> Result<ServiceStatus, String> { // 固定启动动作。
    dispatch(manager, "start", b"{}".to_vec()).await
}
pub(crate) async fn stop_now(manager: ServiceManager) -> Result<ServiceStatus, String> { // 固定停止动作，仍由脚本核验归属。
    dispatch(manager, "stop", b"{}".to_vec()).await
}
pub(crate) async fn restart_now(manager: ServiceManager) -> Result<ServiceStatus, String> { // 先停止再启动，两个步骤都走同一互斥与归属核验。
    stop_now(manager.clone()).await.map_err(|error| format!("停止服务失败：{error}"))?;
    start_now(manager).await.map_err(|error| format!("启动服务失败：{error}"))
}

#[tauri::command] // 仅原生宿主暴露状态查询。
pub async fn local_status(app: tauri::AppHandle, state: State<'_, ServiceManager>) -> Result<ServiceStatus, String> { // 启动过程中可并行调用。
    crate::tray::status_for_frontend(&app, state.inner().clone()).await // 不访问任意用户指定路径，并顺带同步托盘菜单状态。
} // 状态命令结束。

#[tauri::command] // 前端必须以 input 对象提交首次配置。
pub async fn initialize_local(mut input: SetupInput, state: State<'_, ServiceManager>) -> Result<ServiceStatus, String> { // 密码从不写入命令行或环境。
    let payload = serde_json::to_vec(&input).map_err(|_| "初始化输入格式无效。".to_string())?; // 序列化到待写标准输入的内存缓冲。
    input.password.clear(); input.confirm_password.clear(); // 不在后续异步任务保留输入字段。
    dispatch(state.inner().clone(), "setup", payload).await // helper 用事务及跨进程锁处理唯一首次写入。
} // 首次配置命令结束。

#[tauri::command] // 启动参数不由前端决定。
pub async fn start_local(app: tauri::AppHandle, state: State<'_, ServiceManager>) -> Result<ServiceStatus, String> { // 等待启动时前端独立轮询状态。
    crate::tray::run_frontend_action(&app, crate::tray::Activity::Start, start_now(state.inner().clone())).await // 固定 DesktopMode 和 SkipBuild 由 helper 构造。
} // 启动命令结束。

#[tauri::command] // 停止只复用启动脚本的归属核验。
pub async fn stop_local(app: tauri::AppHandle, state: State<'_, ServiceManager>) -> Result<ServiceStatus, String> { // 不接受 PID 或任意脚本名。
    crate::tray::run_frontend_action(&app, crate::tray::Activity::Stop, stop_now(state.inner().clone())).await // 所有记录核验由固定项目脚本执行。
} // 停止命令结束。

#[tauri::command] // 端口变更入口只接受整数。
pub async fn set_local_port(port: u16, state: State<'_, ServiceManager>) -> Result<ServiceStatus, String> { // helper 继续验证禁用内部端口。
    let payload = serde_json::to_vec(&serde_json::json!({ "port": port })).map_err(|_| "端口输入格式无效。".to_string())?; // 不包含其他可注入参数。
    dispatch(state.inner().clone(), "set-port", payload).await // 原子替换环境文件且不改密码散列。
} // 端口变更命令结束。

#[tauri::command] // 重启复用固定停止与启动顺序。
pub async fn restart_local(app: tauri::AppHandle, state: State<'_, ServiceManager>) -> Result<ServiceStatus, String> { // 不接受脚本、PID 或任意参数。
    crate::tray::run_frontend_action(&app, crate::tray::Activity::Restart, restart_now(state.inner().clone())).await
} // 结束重启命令。

#[tauri::command] // 本地管理员忘记密码时的受控重置入口。
pub async fn reset_local_password(mut input: SetupInput, state: State<'_, ServiceManager>) -> Result<ServiceStatus, String> { // 密码同样只经标准输入。
    let payload = serde_json::to_vec(&input).map_err(|_| "重置输入格式无效。".to_string())?; // 序列化到待写标准输入的内存缓冲。
    input.password.clear(); input.confirm_password.clear(); // 不在异步任务保留输入字段。
    dispatch(state.inner().clone(), "reset-password", payload).await // helper 验证账号后只替换散列。
} // 重置密码命令结束。

#[tauri::command] // 打开固定应用目录，不接受任意路径。
pub async fn open_path(target: String, state: State<'_, ServiceManager>) -> Result<(), String> { // 目标只能是 logs、data、db、index。
    let relative = match target.as_str() { // 白名单映射到便携根目录下的固定位置。
        "logs" => Some("runtime/logs"),
        "db" => Some("runtime/gateway"),
        "index" => Some("runtime/index"),
        "data" => Some(""),
        _ => None,
    };
    let relative = relative.ok_or_else(|| "不支持打开的目录。".to_string())?;
    let path = if relative.is_empty() { state.home.clone() } else { state.home.join(relative) };
    if !path.exists() { return Err("目录不存在，请先启动服务。".to_string()); } // 不创建用户未预期的目录。
    #[cfg(windows)] // Windows 使用系统外壳打开固定目录。
    {
        shell_open_directory(&path) // 由资源管理器决定窗口位置与尺寸，避免继承调用方窗口出现异常压缩。
    }
    #[cfg(not(windows))] // 非 Windows 构建明确不支持。
    {
        let _ = path;
        Err("当前平台不支持打开目录。".to_string())
    }
} // 结束打开目录命令。

fn launcher_settings_path(home: &std::path::Path) -> PathBuf { // 启动器设置固定保存在便携桌面数据目录。
    home.join("runtime").join("desktop").join("launcher.json")
}

pub(crate) fn silent_start_enabled(home: &std::path::Path) -> bool { // 未配置或内容无效时默认关闭，不阻断启动器启动。
    let Ok(text) = std::fs::read_to_string(launcher_settings_path(home)) else { return false; };
    let text = text.trim_start_matches('\u{feff}'); // 容忍外部工具写入的 UTF-8 BOM。
    serde_json::from_str::<serde_json::Value>(text).ok().and_then(|value| value.get("silentStart").and_then(|item| item.as_bool())).unwrap_or(false)
}

fn write_silent_start(home: &std::path::Path, enabled: bool) -> Result<(), String> { // 先写临时文件再原子替换，避免半截配置。
    let path = launcher_settings_path(home);
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).map_err(|_| "无法保存启动器设置。".to_string())?;
    }
    let payload = serde_json::to_vec_pretty(&serde_json::json!({ "silentStart": enabled })).map_err(|_| "无法保存启动器设置。".to_string())?;
    let temp = path.with_extension("json.tmp");
    std::fs::write(&temp, payload).map_err(|_| "无法保存启动器设置。".to_string())?;
    std::fs::rename(&temp, &path).map_err(|_| { let _ = std::fs::remove_file(&temp); "无法保存启动器设置。".to_string() })
}

#[cfg(windows)] // 直接读写当前用户注册表 Run 键，避免每次同步状态都启动外部进程。
mod autostart_registry {
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;

    type HKey = isize;
    const HKEY_CURRENT_USER: HKey = 0x8000_0001u32 as i32 as HKey; // 当前用户根键，免管理员权限。
    const RUN_SUBKEY: &str = r"Software\Microsoft\Windows\CurrentVersion\Run"; // 只写当前用户登录启动项。
    const VALUE_NAME: &str = "Aice"; // 沿用应用名作为值名，与旧版自启项保持一致。
    const KEY_QUERY_VALUE: u32 = 0x0001;
    const KEY_SET_VALUE: u32 = 0x0002;
    const REG_SZ: u32 = 1;
    const ERROR_SUCCESS: i32 = 0;
    const ERROR_FILE_NOT_FOUND: i32 = 2;

    #[link(name = "advapi32")]
    extern "system" {
        fn RegOpenKeyExW(key: HKey, subkey: *const u16, options: u32, access: u32, result: *mut HKey) -> i32;
        fn RegQueryValueExW(key: HKey, name: *const u16, reserved: *mut u32, kind: *mut u32, data: *mut u8, size: *mut u32) -> i32;
        fn RegSetValueExW(key: HKey, name: *const u16, reserved: u32, kind: u32, data: *const u8, size: u32) -> i32;
        fn RegDeleteValueW(key: HKey, name: *const u16) -> i32;
        fn RegCloseKey(key: HKey) -> i32;
    }

    fn wide(text: &str) -> Vec<u16> {
        OsStr::new(text).encode_wide().chain(std::iter::once(0)).collect()
    }

    pub fn read() -> Result<Option<String>, String> { // 返回 Run 键中 Aice 值的完整命令，不存在时为 None。
        let subkey = wide(RUN_SUBKEY);
        let mut key: HKey = 0;
        let status = unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, subkey.as_ptr(), 0, KEY_QUERY_VALUE, &mut key) };
        if status == ERROR_FILE_NOT_FOUND { return Ok(None); }
        if status != ERROR_SUCCESS { return Err("无法读取开机自启设置。".to_string()); }
        let name = wide(VALUE_NAME);
        let mut kind: u32 = 0;
        let mut size: u32 = 0;
        let status = unsafe { RegQueryValueExW(key, name.as_ptr(), std::ptr::null_mut(), &mut kind, std::ptr::null_mut(), &mut size) };
        if status == ERROR_FILE_NOT_FOUND {
            unsafe { RegCloseKey(key); }
            return Ok(None);
        }
        if status != ERROR_SUCCESS || kind != REG_SZ || size == 0 || size > 8192 { // 只接受正常长度的字符串值。
            unsafe { RegCloseKey(key); }
            return Err("无法读取开机自启设置。".to_string());
        }
        let mut buffer = vec![0u8; size as usize];
        let status = unsafe { RegQueryValueExW(key, name.as_ptr(), std::ptr::null_mut(), &mut kind, buffer.as_mut_ptr(), &mut size) };
        unsafe { RegCloseKey(key); }
        if status != ERROR_SUCCESS { return Err("无法读取开机自启设置。".to_string()); }
        let units: Vec<u16> = buffer.chunks_exact(2).map(|pair| u16::from_le_bytes([pair[0], pair[1]])).collect();
        Ok(Some(String::from_utf16_lossy(&units).trim_end_matches('\0').to_string()))
    }

    pub fn write(value: Option<&str>) -> Result<(), String> { // 写入或删除启动项，删除不存在的值视为成功。
        let subkey = wide(RUN_SUBKEY);
        let mut key: HKey = 0;
        let status = unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, subkey.as_ptr(), 0, KEY_SET_VALUE, &mut key) };
        if status != ERROR_SUCCESS { return Err("无法修改开机自启设置。".to_string()); }
        let name = wide(VALUE_NAME);
        let status = match value {
            Some(text) => {
                let data: Vec<u16> = OsStr::new(text).encode_wide().chain(std::iter::once(0)).collect();
                unsafe { RegSetValueExW(key, name.as_ptr(), 0, REG_SZ, data.as_ptr() as *const u8, (data.len() * 2) as u32) }
            }
            None => unsafe { RegDeleteValueW(key, name.as_ptr()) },
        };
        unsafe { RegCloseKey(key); }
        if status == ERROR_SUCCESS || (value.is_none() && status == ERROR_FILE_NOT_FOUND) { Ok(()) } else { Err("无法修改开机自启设置。".to_string()) }
    }
}

fn launcher_command() -> Result<String, String> { // 自启命令固定指向当前程序并带启动器与自启标记。
    let exe = std::env::current_exe().map_err(|_| "无法定位程序路径。".to_string())?;
    Ok(format!("\"{}\" --launcher --autostart", exe.display()))
}

#[cfg(windows)]
pub(crate) fn launcher_autostart_enabled() -> Result<bool, String> { // 值存在即视为开启，不因路径暂旧而显示关闭。
    Ok(autostart_registry::read()?.is_some())
}

#[cfg(not(windows))]
pub(crate) fn launcher_autostart_enabled() -> Result<bool, String> {
    Err("当前平台不支持开机自启。".to_string())
}

#[cfg(windows)]
pub(crate) fn write_launcher_autostart(enabled: bool) -> Result<bool, String> { // 写入后立即回读，确认未被系统或安全软件移走。
    let expected = launcher_command()?;
    if enabled {
        autostart_registry::write(Some(&expected))?;
        match autostart_registry::read()? {
            Some(actual) if actual == expected => Ok(true),
            _ => Err("开机自启写入后未能读回，请稍后重试。".to_string()),
        }
    } else {
        autostart_registry::write(None)?;
        if autostart_registry::read()?.is_some() { Err("开机自启未能关闭，请稍后重试。".to_string()) } else { Ok(false) }
    }
}

#[cfg(not(windows))]
pub(crate) fn write_launcher_autostart(_enabled: bool) -> Result<bool, String> {
    Err("当前平台不支持开机自启。".to_string())
}

pub(crate) fn repair_launcher_autostart() { // 启动时发现旧值指向旧路径或缺少启动器参数时自动改写为当前命令。
    #[cfg(windows)]
    {
        if let Ok(expected) = launcher_command() {
            if let Ok(Some(actual)) = autostart_registry::read() {
                if actual != expected { let _ = autostart_registry::write(Some(&expected)); }
            }
        }
    }
}

fn spawn_self(arguments: &[&str]) -> Result<(), String> { // 只启动当前程序自身，不接受网页传入路径或命令。
    let exe = std::env::current_exe().map_err(|_| "无法定位程序路径。".to_string())?;
    let mut command = Command::new(exe);
    command.args(arguments);
    #[cfg(windows)]
    command.creation_flags(0x08000000); // 后台创建不弹出控制台窗口。
    command.spawn().map(|_| ()).map_err(|_| "无法启动程序。".to_string())
}

#[tauri::command] // 启动器与主程序设置页共用同一份启动器设置。
pub fn get_launcher_settings(state: State<'_, ServiceManager>) -> Result<LauncherSettingsView, String> {
    state.inner().launcher_settings()
}

#[tauri::command] // 读取最近一次启动耗时记录供启动页显示真实阶段耗时，只读固定日志文件。
pub fn startup_timing(state: State<'_, ServiceManager>) -> Result<serde_json::Value, String> {
    let path = state.home.join("runtime").join("logs").join("startup-timing.json"); // 固定路径不接受前端输入。
    let Ok(meta) = std::fs::metadata(&path) else { return Ok(serde_json::Value::Null); }; // 尚未生成时返回空值。
    if !meta.is_file() || meta.len() > 65536 { return Ok(serde_json::Value::Null); } // 拒绝异常大文件。
    let Ok(text) = std::fs::read_to_string(&path) else { return Ok(serde_json::Value::Null); };
    Ok(serde_json::from_str(text.trim_start_matches('\u{feff}')).unwrap_or(serde_json::Value::Null)) // 无效内容按无记录处理。
}

#[tauri::command] // 修改启动器开机自启，写入注册表后回读并同步托盘勾选。
pub async fn set_launcher_autostart(app: tauri::AppHandle, enabled: bool) -> Result<LauncherSettingsView, String> {
    crate::tray::apply_autostart(&app, enabled)
}

#[tauri::command] // 修改静默启动，写入便携配置并同步托盘勾选。
pub async fn set_launcher_silent_start(app: tauri::AppHandle, state: State<'_, ServiceManager>, enabled: bool) -> Result<LauncherSettingsView, String> {
    crate::tray::apply_silent_start(&app, state.inner().clone(), enabled)
}

#[tauri::command] // 打开主程序：已有实例时由单实例事件唤起其窗口。
pub fn open_main_program() -> Result<(), String> {
    spawn_self(&[])
}

#[tauri::command] // 打开启动器：已有实例时由单实例事件唤起其窗口。
pub fn open_launcher() -> Result<(), String> {
    spawn_self(&["--launcher"])
}
