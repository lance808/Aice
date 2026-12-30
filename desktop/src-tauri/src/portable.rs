use std::path::{Path, PathBuf}; // 以明确路径对象管理便携根目录和全部桌面写入位置。
use std::ffi::OsString; // 保留 Windows 中文及非 UTF 八环境路径。
use std::io::{self, Write}; // 保留实际可写检查错误，不静默回退到系统目录。
use std::sync::atomic::{AtomicU64, Ordering}; // 防止可写探测文件在同一进程并发重名。
static PROBE_SEQUENCE: AtomicU64 = AtomicU64::new(0); // 每次探测使用唯一序号，不覆盖已有文件。
#[derive(Debug, Clone)] // 测试失败时可打印实际路径便于检查。
pub struct PortablePaths { // 桌面所有可控数据都从单一根目录派生。
    pub home: PathBuf, // 应用根目录，可由 AICE_HOME 显式选择。
    pub desktop: PathBuf, // 主程序 WebView2 的浏览数据目录。
    pub launcher: PathBuf, // 启动器独立 WebView2 数据目录，避免与主程序共用同一进程配置。
    pub temp: PathBuf, // 桌面及其子进程的专用临时目录。
    pub logs: PathBuf, // 启动失败诊断目录。
} // 结束路径契约。
pub fn resolve(executable: &Path, configured_home: Option<OsString>, configured_desktop: Option<OsString>) -> io::Result<PortablePaths> { // 参数化解析便于不修改环境的确定性测试。
    let executable_directory = executable.parent().ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "无法定位程序目录"))?; // 不依赖快捷方式或终端工作目录。
    let home = if let Some(value) = configured_home { // 显式根目录始终优先。
        let path = PathBuf::from(value); // 不进行环境变量或相对工作目录展开。
        if !path.is_absolute() { return Err(io::Error::new(io::ErrorKind::InvalidInput, "AICE_HOME必须为绝对路径")); } // 防止工作目录影响数据位置。
        path // 保留使用者明确指定的根目录。
    } else { // 编译产物可在项目中直接运行，独立发布程序以自身目录为根。
        executable_directory.ancestors().find(|directory| executable_directory.starts_with(directory.join("desktop/src-tauri/target")) && directory.join("start.ps1").is_file() && directory.join("gateway/pom.xml").is_file() && directory.join("desktop/src-tauri/Cargo.toml").is_file()).unwrap_or(executable_directory).to_path_buf() // 仅识别完整项目标记，其他位置不向任意父目录写入。
    }; // 结束应用根目录选择。
    if !home.is_absolute() { return Err(io::Error::new(io::ErrorKind::InvalidInput, "应用根目录必须为绝对路径")); } // 实际 exe 路径必须是完整路径。
    let desktop = configured_desktop.map(PathBuf::from).unwrap_or_else(|| home.join("runtime/desktop")); // 兼容已有显式数据配置，但仍要求位于便携根目录。
    if !desktop.is_absolute() || !desktop.starts_with(&home) || desktop.components().any(|part| matches!(part, std::path::Component::ParentDir)) { return Err(io::Error::new(io::ErrorKind::InvalidInput, "桌面数据目录必须位于AICE_HOME内")); } // 不让旧环境覆盖将数据重新写到C盘。
    let launcher = desktop.join("launcher"); // 启动器数据目录固定在桌面数据目录内，仍受便携边界约束。
    let temp = home.join("runtime/tmp/desktop"); // 无论系统临时目录是否可写都使用此目录。
    let logs = home.join("runtime/logs"); // 所有启动日志与后端运行数据统一归档。
    Ok(PortablePaths { home, desktop, launcher, temp, logs }) // 返回纯解析结果，尚不改环境或现有数据。
} // 结束便携路径解析。
pub fn ensure_writable(directory: &Path) -> io::Result<()> { // 实际创建和写入，不能只依赖目录存在性。
    std::fs::create_dir_all(directory)?; // 新目录按使用者当前权限创建，不修改系统权限。
    let sequence = PROBE_SEQUENCE.fetch_add(1, Ordering::Relaxed); // 组合进程编号与序号避免覆盖探测文件。
    let probe = directory.join(format!(".aice-write-probe-{}-{sequence}", std::process::id())); // 探测文件仅属于本次调用。
    let mut file = std::fs::OpenOptions::new().write(true).create_new(true).open(&probe)?; // 已有同名文件时明确失败，绝不覆盖用户文件。
    let result = file.write_all(b"probe"); // 真正测试写权限。
    drop(file); // Windows 删除探测文件前必须关闭句柄。
    let cleanup = std::fs::remove_file(&probe); // 只删除本函数刚独占创建的唯一探测路径。
    result.and(cleanup) // 写入或清理失败都不宣称目录可用。
} // 结束可写性检查。
impl PortablePaths { // 将纯路径解析与进程初始化分开。
    pub fn prepare(&self) -> io::Result<()> { // 所有目录成功后才允许启动 WebView2。
        ensure_writable(&self.home)?; // 根目录不可写时直接报错，不降级到C盘。
        let real_home = self.home.canonicalize()?; // 根目录真实位置作为链接边界。
        for directory in [&self.desktop, &self.launcher, &self.temp, &self.logs] { // 每个写入目录均验证既有祖先链接。
            let existing = directory.ancestors().find(|ancestor| ancestor.exists()).ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "无法验证运行目录"))?; // 未创建的尾部仅从可信祖先建立。
            if !existing.canonicalize()?.starts_with(&real_home) { return Err(io::Error::new(io::ErrorKind::PermissionDenied, "运行目录链接越出应用根目录")); } // 不通过联接或符号链接写到根目录外。
            ensure_writable(directory)?; // 全部操作均位于已校验的便携边界。
            if !directory.canonicalize()?.starts_with(&real_home) { return Err(io::Error::new(io::ErrorKind::PermissionDenied, "运行目录越出应用根目录")); } // 创建后再次核对真实路径。
        } // 结束所有写入目录检查。
        Ok(()) // 没有任何系统用户目录回退路径。
    } // 结束目录准备。
    pub fn configure_environment(&self, launcher_mode: bool) { // 在 Tauri 和 WebView2 创建前配置当前进程，不能改变系统环境。
        std::env::set_var("AICE_HOME", &self.home); // 子进程继承同一便携根目录。
        std::env::set_var("AICE_DESKTOP_DATA_DIR", &self.desktop); // 显式覆盖遗留目录配置。
        let webview = if launcher_mode { &self.launcher } else { &self.desktop }; // 启动器与主程序使用独立 WebView2 数据目录。
        std::env::set_var("WEBVIEW2_USER_DATA_FOLDER", webview); // 避免外部 WebView2 环境覆盖到C盘。
        for variable in ["TEMP", "TMP", "TMPDIR"] { std::env::set_var(variable, &self.temp); } // 所有常见临时目录变量始终指向项目目录。
    } // 结束当前进程环境设置。
} // 结束便携初始化实现。
#[cfg(test)] // 路径测试不需要加载 Tauri、模型或后端服务。
mod tests { // 仅在显式测试时创建隔离合成目录。
    use super::*; // 检验真实路径选择与可写逻辑。
    fn fixture() -> PathBuf { // 测试目录位于仓库已忽略的运行目录。
        let directory = std::env::current_dir().unwrap().join("runtime/portable-path-tests").join(format!("{}-{}", std::process::id(), PROBE_SEQUENCE.fetch_add(1, Ordering::Relaxed))); // 不依赖系统C盘临时目录。
        std::fs::create_dir_all(&directory).unwrap(); // 创建当前测试的独占路径。
        directory // 返回明确的测试目录供结果比对。
    } // 结束测试夹具。
    #[test] // 独立exe不依赖当前目录或系统用户目录。
    fn standalone_defaults_to_executable_directory() { // 默认布局必须全部落到exe目录下。
        let root = fixture(); // 专用隔离根目录。
        let paths = resolve(&root.join("Aice.exe"), None, None).unwrap(); // 模拟根目录双击。
        assert_eq!(paths.home, root); // 根目录由exe推导。
        assert_eq!(paths.desktop, root.join("runtime/desktop")); // 浏览数据统一位置。
        assert_eq!(paths.launcher, root.join("runtime/desktop/launcher")); // 启动器使用独立浏览数据子目录。
        assert_eq!(paths.temp, root.join("runtime/tmp/desktop")); // 即使系统临时目录可写也不采用。
        paths.prepare().unwrap(); // 真正测试可写路径创建。
        assert!(paths.logs.is_dir()); // 启动日志目录已准备。
        assert!(paths.launcher.is_dir()); // 启动器数据目录随桌面目录一起准备。
    } // 结束独立程序默认路径验收。
    #[test] // 开发编译产物需要回到项目根目录而不是target子目录。
    fn development_artifact_finds_project_root() { // 标记必须全部存在才识别根目录。
        let root = fixture(); // 隔离模拟项目。
        std::fs::create_dir_all(root.join("gateway")).unwrap(); // 准备项目构建标记。
        std::fs::create_dir_all(root.join("desktop/src-tauri/target/release")).unwrap(); // 模拟编译输出目录。
        std::fs::write(root.join("start.ps1"), b"test").unwrap(); // 放置根启动入口标记。
        std::fs::write(root.join("gateway/pom.xml"), b"test").unwrap(); // 放置网关标记。
        std::fs::write(root.join("desktop/src-tauri/Cargo.toml"), b"test").unwrap(); // 放置桌面项目标记。
        let paths = resolve(&root.join("desktop/src-tauri/target/release/aice-desktop.exe"), None, None).unwrap(); // 从编译产物定位。
        assert_eq!(paths.home, root); // 所有运行数据仍在应用根。
    } // 结束开发产物路径验收。
    #[test] // 显式配置必须为绝对路径且不能越出便携边界。
    fn explicit_configuration_is_checked() { // 不接受旧环境把数据导向任意用户目录。
        let root = fixture(); // 生成绝对测试路径。
        let exe = root.join("Aice.exe"); // 模拟独立exe。
        assert!(resolve(&exe, Some(OsString::from("relative")), None).is_err()); // 拒绝相对AICE_HOME。
        assert!(resolve(&exe, None, Some(root.parent().unwrap().join("outside").into_os_string())).is_err()); // 拒绝外部桌面目录。
        assert!(resolve(&exe, None, Some(root.join("runtime/../outside").into_os_string())).is_err()); // 拒绝歧义上跳。
        let selected = root.join("chosen"); // 明确另一便携根路径。
        let paths = resolve(&exe, Some(selected.clone().into_os_string()), None).unwrap(); // 显式根覆盖exe目录。
        assert_eq!(paths.home, selected); // 不依赖用户环境或当前目录。
    } // 结束配置边界验收。
    #[test] // 不可写结构必须失败，不能静默回退系统临时目录。
    fn blocked_directory_never_falls_back() { // 通过普通文件制造可复现目录冲突。
        let root = fixture(); // 创建专用隔离目录。
        std::fs::write(root.join("runtime"), b"blocked").unwrap(); // runtime被文件占用。
        let paths = resolve(&root.join("Aice.exe"), None, None).unwrap(); // 纯解析仍应返回计划内位置。
        assert!(paths.prepare().is_err()); // 路径不可用必须明确报错。
        assert_eq!(paths.home, root); // 不会改变到C盘或其他候选目录。
    } // 结束失败行为验收。
} // 结束确定性路径测试。
