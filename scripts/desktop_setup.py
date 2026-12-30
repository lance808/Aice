"""桌面首次配置与固定本地服务操作入口；标准输出仅含脱敏状态。"""  # 模块入口不执行环境文件或接受任意命令。
import contextlib  # 管理锁及数据库资源。
import http.client  # 直接访问回环健康端点且不使用代理环境。
import json  # 只解析受限输入及状态数据。
import os  # 读取明确的数据根并控制文件权限。
from pathlib import Path  # 固定代码根和应用数据路径。
import re  # 验证有限环境文件语法。
import secrets  # 生成不可预测密钥和临时文件名。
import socket  # 检测端口而不接管未知服务。
import sqlite3  # 在事务中预置唯一用户。
import subprocess  # 以固定参数启动本项目脚本。
import sys  # 通过标准输入接收敏感字段。
import time  # 记录启动期限以避免永久显示启动中。

CODE_ROOT = Path(__file__).resolve().parents[1]  # 代码根固定由 helper 自身位置确定。
DEFAULT_PORT = 1008  # 网关默认端口与桌面协议一致。
MAX_INPUT = 16384  # 限制通过标准输入传递的配置大小。
CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)  # Windows 后台操作不弹出控制台。
ACL_SCRIPT = "$ErrorActionPreference='Stop';[Console]::InputEncoding=[Text.UTF8Encoding]::new($false);$p=[Console]::In.ReadToEnd();$a=Get-Acl -LiteralPath $p;$a.SetAccessRuleProtection($true,$false);foreach($r in @($a.Access)){$null=$a.RemoveAccessRuleSpecific($r)};$u=[Security.Principal.WindowsIdentity]::GetCurrent().User;$r=[Security.AccessControl.FileSystemAccessRule]::new($u,'FullControl','Allow');$a.AddAccessRule($r);Set-Acl -LiteralPath $p -AclObject $a"  # 固定权限脚本只接受标准输入路径并限制目标文件当前用户访问。
PROCESS_SCRIPT = "[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false);$p=[Console]::In.ReadToEnd()|ConvertFrom-Json;$rows=@(Get-CimInstance Win32_Process|Select-Object ProcessId,ParentProcessId,ExecutablePath,CommandLine,@{n='startedUtc';e={$_.CreationDate.ToUniversalTime().ToString('o')}});ConvertTo-Json -InputObject $rows -Compress"  # 固定只读系统进程快照不执行记录中的命令。
USER_SQL = "CREATE TABLE IF NOT EXISTS user (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL UNIQUE, password_hash TEXT NOT NULL, created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')), updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now')))"  # 仅创建与生产完全一致的用户表。

class SafeError(Exception):  # 只有预先定义的脱敏错误允许返回界面。
    pass  # 异常不拼接外部输入或原始底层错误。

def home_path():  # 显式应用数据根必须为绝对路径。
    value = os.environ.get("AICE_HOME", "")  # 环境只承载数据根，不传递密码。
    if value and not Path(value).is_absolute():  # 拒绝盘符相对等有歧义路径。
        raise SafeError("AICE_HOME 必须为显式绝对路径。")  # 不回显路径内容。
    return Path(value).resolve() if value else CODE_ROOT  # 未配置时与原项目根兼容。

def checked(home, relative):  # 所有可写数据均限定在应用根的普通路径内。
    path = home / relative  # 仅调用内部固定相对路径。
    current = path  # 从目标回溯检查既有节点。
    while current != home:  # 不修改或限制应用根祖先的权限。
        if current.is_symlink() or (current.exists() and bool(getattr(current.stat(), "st_file_attributes", 0) & 1024)):  # 拒绝 Windows 重解析点及符号链接。
            raise SafeError("应用数据路径包含链接或重解析点，请人工核实。")  # 防止运行数据写出应用根。
        current = current.parent  # 检查所有中间目录。
    return path  # 后续仅使用已经检查的固定位置。

def private_file(path):  # 只限制本次新文件或本次替换文件的访问权限。
    if os.name == "nt":  # Windows chmod 无法设置 DACL。
        result = subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", ACL_SCRIPT], input=str(path), text=True, encoding="utf-8", stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=15, creationflags=CREATE_NO_WINDOW)  # 固定脚本从标准输入接收路径且不输出异常。
        if result.returncode:  # 权限设置失败必须拒绝完成配置。
            raise SafeError("无法限制新建敏感文件权限，配置已中止。")  # 不泄漏系统异常。
    else:  # POSIX 原生权限直接控制当前用户访问。
        os.chmod(path, 0o600)  # 用户之外无任何读写权限。

def atomic_write(path, data, exclusive=False, private=False):  # 原子发布已同步到磁盘的文件。
    temp = path.with_name(path.name + "." + secrets.token_hex(8) + ".tmp")  # 不复用既有临时文件。
    published = False  # 出错时只清理本次创建的产物。
    try:  # 无论写入结果都关闭并回收临时文件。
        with os.fdopen(os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as output:  # 原子占用新文件并默认私有。
            if private: private_file(temp)  # 写入任何敏感字节之前先限制文件访问，避免继承权限读取窗口。
            output.write(data)  # 数据只写入已经完成权限限制的应用根指定文件。
            output.flush()  # 将用户空间缓冲交给内核。
            os.fsync(output.fileno())  # 发布前要求磁盘同步。
        if exclusive:  # 初始化绝不覆盖已经存在的配置。
            with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb"):  # 与外部创建配置的竞争也必须安全失败。
                pass  # 占位文件只属于本次发布。
            published = True  # 跟踪本次占位文件供失败清理。
        os.replace(temp, path)  # 原子替换本次占位或明确允许更新的控制文件。
        published = False  # 成功的正式文件交由调用方管理。
    finally:  # 保留既有文件且仅删除自己的临时产物。
        if temp.exists():  # 原子替换后临时路径自然消失。
            temp.unlink()  # 不遗留可能包含密钥的中间文件。
        if published:  # 只有本次占位尚未成功发布时清理。
            path.unlink()  # 不删除其他进程预先存在的配置。

@contextlib.contextmanager  # 跨进程互斥自动释放内核锁。
def operation_lock(home):  # 初始化、启停和改端口共享一把写锁。
    desktop = checked(home, "runtime/desktop")  # 写入前检查所有现有祖先。
    desktop.mkdir(parents=True, exist_ok=True, mode=0o700)  # 新建目录默认仅当前用户访问。
    path = checked(home, "runtime/desktop/setup.lock")  # 固定锁文件不接受调用方路径。
    handle = open(path, "a+b")  # 锁文件可保留，进程退出由系统释放锁。
    acquired = False  # 区分锁竞争与已经持有的锁。
    try:  # 无论业务异常或进程退出都不遗留逻辑锁。
        if path.stat().st_size == 0:  # Windows 字节锁需要至少一个可锁字节。
            handle.write(b"0"); handle.flush()  # 锁中不记录任何敏感信息。
        handle.seek(0)  # 所有进程争用同一固定字节。
        try:  # 把平台锁竞争转成可理解的状态。
            if os.name == "nt":  # Windows 使用内核文件区间锁。
                import msvcrt  # 仅在 Windows 加载文件锁模块。
                msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)  # 非阻塞失败避免挂住界面。
            else:  # POSIX 同样使用进程级文件锁。
                import fcntl  # 仅在 POSIX 加载文件锁模块。
                fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)  # 不等待另一写操作。
            acquired = True  # 从此允许执行唯一写入流程。
        except OSError:  # 锁被另一进程占用时不继续。
            raise SafeError("另一个桌面配置或启停操作正在进行，请稍后重试。") from None  # 不暴露底层异常。
        yield  # 业务写操作只在持锁期间执行。
    finally:  # 使用文件描述符生命周期释放锁。
        if acquired and os.name == "nt":  # Windows 明确释放相同字节区间。
            handle.seek(0); msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)  # 不删除锁文件以免跨 inode 竞争。
        handle.close()  # POSIX 关闭描述符同样释放 flock。

def valid_port(value):  # 内部 Python 固定使用八千端口。
    if type(value) is not int or not 1 <= value <= 65535 or value == 8000:  # 拒绝布尔、越界及内部冲突。
        raise SafeError("网关端口必须为 1–65535 且不能使用内部端口 8000。")  # 固定提示不回显输入。
    return value  # 只返回严格验证后的整数。

def valid_username(value):  # 管理员用户名只允许英文、数字与中文。
    if not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9_\.\-\u3400-\u4dbf\u4e00-\u9fff]{1,128}", value):  # 控制符、空白和换行均不允许。
        raise SafeError("用户名仅允许英文、数字、中文、下划线、点或横线，长度为 1–128 个字符。")  # 不回显用户名原文。
    return value  # 保留精确大小写及中文内容。

def read_env(home):  # 按原环境模板语法读取字面值且绝不执行文件。
    path = checked(home, ".env")  # 固定读取当前数据根配置。
    if not path.is_file() or path.stat().st_size > 65536:  # 缺失和超限文件都拒绝猜测修复。
        raise SafeError("配置文件缺失或过大，请人工检查，桌面不会重置配置。")  # 既有数据不被自动覆盖。
    values = {}  # 重复键必须明确报错。
    for line in path.read_text(encoding="utf-8-sig").splitlines():  # 接受 Windows 模板编码。
        if not line.strip() or line.lstrip().startswith("#"):  # 跳过空行和整行注释。
            continue  # 不执行注释内容。
        match = re.fullmatch(r"\s*(AICE_[A-Z0-9_]+|FASTEMBED_CACHE_PATH|HF_HOME)\s*=\s*(.*)", line)  # 允许模板中的受限环境键。
        if not match or match[1] in values:  # 不支持表达式或重复定义。
            raise SafeError("配置文件存在无效语法或重复键，请人工检查。")  # 不返回可能带密钥的行。
        key, raw = match[1], match[2].strip()  # 只把右侧当作字面字符串。
        if raw.startswith(("'", '"')):  # 引号只定义边界，不进行插值。
            quoted = re.fullmatch(re.escape(raw[0]) + r"([^" + re.escape(raw[0]) + r"]*)" + re.escape(raw[0]) + r"\s*(?:#.*)?", raw)  # 注释只能位于完整闭合引号之后。
            if not quoted:  # 不接受多行或不完整引号。
                raise SafeError("配置文件引号格式损坏，请人工检查。")  # 明确报错而不重置。
            value = quoted[1]  # 单引号内的 JSON 及路径保持原样。
            if raw[0] == '"' and "\\" in value:  # 与 PowerShell 模板解析规则一致。
                raise SafeError("配置文件含不支持的双引号转义，请使用单引号路径。")  # 不回显路径或配置值。
        else:  # 无引号值按模板规则安全剥离注释。
            value = "" if raw.startswith("#") else re.sub(r"\s+#.*$", "", raw).strip()  # 不把密钥中的井号误当无空格注释。
        if "$" in value or any(ord(char) < 32 for char in value):  # 拒绝插值及控制字符。
            raise SafeError("配置文件包含不支持的插值或控制字符。")  # 始终返回脱敏错误。
        values[key] = value  # 保留模板允许的额外键供启动脚本使用。
    for key in ("AICE_JWT_SECRET", "AICE_INTERNAL_TOKEN"):  # 服务密钥必须已经配置。
        if len(values.get(key, "").encode("utf-8")) < 32 or values[key].startswith("REPLACE_"):  # 不接受模板占位值。
            raise SafeError("配置密钥缺失或无效，请人工检查，桌面不会自动重置。")  # 不暴露密钥。
    valid_username(values.get("AICE_ADMIN_USERNAME", "admin"))  # 兼容旧模板默认管理员。
    valid_port(int(values.get("AICE_GATEWAY_PORT", str(DEFAULT_PORT))))  # 老模板没有端口时使用新默认值。
    configured_home = values.get("AICE_HOME", "")  # 显式配置不能把脚本重定向到另一数据根。
    if configured_home and (not Path(configured_home).is_absolute() or Path(configured_home).resolve() != home):  # 与调用上下文保持一致。
        raise SafeError("配置中的 AICE_HOME 与当前数据目录不一致，请人工检查。")  # 不自行迁移数据。
    spaces = json.loads(values.get("AICE_SPACES", "null"))  # 只接受单空间映射。
    if not isinstance(spaces, dict) or list(spaces.keys()) != ["personal"] or not isinstance(spaces.get("personal"), str):  # 两服务空间映射必须只含 personal。
        raise SafeError("空间配置必须只包含 personal 映射到一个目录。")  # 不展示外部 JSON。
    space = spaces["personal"]  # 目录名必须可安全用于一级子目录。
    if (not space or space in (".", "..") or space.startswith(".") or "/" in space or "\\" in space or ":" in space or space.casefold() in ("pending", "conflicts")):
        raise SafeError("空间目录名不合法，请人工检查。")  # 不执行任意路径。
    return values  # 内部值绝不直接序列化到标准输出。

def database_users(home, username=None):  # 仅读取用户信息而不创建数据库。
    path = checked(home, "runtime/gateway/app.db")  # 业务库始终在数据根运行目录。
    if not path.exists():  # 没有文件时视为尚未创建用户。
        return False  # 状态查询不触发 SQLite 创建文件。
    with contextlib.closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True, timeout=2)) as database:  # 只读打开并限制锁等待。
        if not database.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='user'").fetchone():  # 空数据库允许安全初始化。
            return False  # 不创建其余生产表。
        query = "SELECT 1 FROM user LIMIT 1" if username is None else "SELECT 1 FROM user WHERE username=? LIMIT 1"  # 所有动态值使用绑定参数。
        return database.execute(query, () if username is None else (username,)).fetchone() is not None  # 绝不读取或返回密码散列。

def powershell(script, payload, timeout=10):  # 固定只读系统检查的封装。
    result = subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script], input=json.dumps(payload), stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, encoding="utf-8", errors="replace", timeout=timeout, creationflags=CREATE_NO_WINDOW)  # 标准输入只传非秘密系统检查数据。
    if result.returncode or len(result.stdout) > 2097152:  # 外部输出超限或失败时不误认为服务正常。
        raise SafeError("无法核实本地服务进程，请人工检查运行记录。")  # 不返回系统命令输出。
    return json.loads(result.stdout.lstrip("\ufeff"))  # 系统数据只作为 JSON 处理。

def owned_running(home):  # 只有固定运行记录和实际进程身份相符才承认现有服务。
    path = checked(home, "runtime/run.json")  # 复用启动脚本拥有的状态文件。
    if not path.exists():  # 未记录的占用端口绝不接管。
        return False  # 健康端点本身不能证明归属。
    if path.stat().st_size > 65536:  # 限制本地状态文件体积。
        raise SafeError("运行记录过大，请人工检查。")  # 不覆盖损坏记录。
    records = json.loads(path.read_text(encoding="utf-8-sig"))  # 记录仅作为数据解析。
    if not isinstance(records, list) or len(records) != 2 or {record.get("kind") for record in records} != {"gateway", "capability"}:  # 必须有恰好两个服务记录。
        raise SafeError("运行记录格式损坏，请人工检查后使用停止操作。")  # 禁止静默接管。
    values = read_env(home)  # 快速路径只读取已经校验的配置。
    fast_ports = {"gateway": int(values.get("AICE_GATEWAY_PORT", DEFAULT_PORT)), "capability": 8000}  # 两条服务的固定回环端口。
    fast = True  # 网络栈归属一致时无需枚举全部进程。
    for record in records:  # 先验证固定标记文件。
        marker = CODE_ROOT / ("gateway/target/gateway-0.0.1-SNAPSHOT.jar" if record["kind"] == "gateway" else ".venv/Scripts/python.exe")  # 标记由固定代码根重新计算。
        if os.path.normcase(str(record.get("marker", ""))) != os.path.normcase(str(marker)):  # 拒绝其他项目的记录。
            raise SafeError("运行记录不属于当前完整项目，拒绝连接。")  # 不把任意进程视为本应用。
        expected = {int(record["pid"])} | {int(child["pid"]) for child in record.get("children", [])}  # 主进程与启动器子进程。
        if listening_pid(fast_ports[record["kind"]]) not in expected:  # 端口必须由记录进程监听。
            fast = False  # 回退到完整进程身份核验。
            break  # 不再继续快速判断。
    if fast:  # 回环端口与记录归属一致。
        return True  # 不扫描全部进程，避免状态查询被系统进程表拖慢。
    snapshot = powershell(PROCESS_SCRIPT, {})  # 读取实际进程路径和启动时间。
    processes = {int(item["ProcessId"]): item for item in snapshot}  # 快照只用于身份核验。
    allowed_python = {os.path.normcase(str(CODE_ROOT / ".venv/Scripts/python.exe"))}  # 解释器允许列表只来自固定虚拟环境。
    venv_config = CODE_ROOT / ".venv/pyvenv.cfg"  # 仅读取标准虚拟环境元数据。
    if venv_config.is_file():  # Windows 启动器可能创建配置中的基础解释器进程。
        for line in venv_config.read_text(encoding="utf-8-sig").splitlines():  # 不执行配置文件内容。
            match = re.fullmatch(r"executable\s*=\s*(.+)", line)  # 只接受标准解释器路径字段。
            if match and Path(match[1]).is_absolute():  # 不基于当前目录猜测可执行路径。
                allowed_python.add(os.path.normcase(str(Path(match[1]).resolve())))  # 与启动脚本相同允许固定基础解释器。
    for record in records:  # 网关和能力服务都必须存在。
        marker = CODE_ROOT / ("gateway/target/gateway-0.0.1-SNAPSHOT.jar" if record["kind"] == "gateway" else ".venv/Scripts/python.exe")  # 标记由固定代码根重新计算。
        if os.path.normcase(str(record.get("marker", ""))) != os.path.normcase(str(marker)):  # 拒绝其他项目的记录。
            raise SafeError("运行记录不属于当前完整项目，拒绝连接。")  # 不把任意进程视为本应用。
        candidates = [record] + (record.get("children", []) if record["kind"] == "capability" else [])  # Windows venv 启动器退出后允许实际解释器记录。
        matched = False  # 至少一个固定身份仍然存活。
        for candidate in candidates:  # 每个候选都与启动时的完整命令及创建时间比较。
            actual = processes.get(int(candidate["pid"]))  # PID 单独不构成身份。
            if actual and actual.get("CommandLine") == candidate["commandLine"] and os.path.normcase(actual.get("ExecutablePath") or "") == os.path.normcase(candidate["executable"]) and actual["startedUtc"][:26] == candidate["startedUtc"][:26]:  # CIM 创建时间精度为微秒，丢弃进程句柄时间额外的百纳秒位后核验同一创建时间。
                command = actual["CommandLine"]  # 命令来自系统且必须匹配记录。
                expected = (Path(actual["ExecutablePath"]).name.lower() == "java.exe" and re.search(r'-jar\s+"?' + re.escape(str(marker)) + r'"?(?:\s|$)', command, re.IGNORECASE)) if record["kind"] == "gateway" else (os.path.normcase(actual["ExecutablePath"]) in allowed_python and re.search(r"-m\s+uvicorn\s+aice\.main:app\s+--host\s+127\.0\.0\.1\s+--port\s+8000(?:\s|$)", command))  # 归属还必须符合固定 Java 产物或虚拟环境解释器服务命令。
                matched = matched or bool(expected)  # 只有固定服务命令通过校验。
        if not matched:  # CIM 受限视图可能看不到其他会话的进程，使用网络栈交叉验证。
            values = read_env(home)  # 端口只来自已校验配置。
            port = int(values.get("AICE_GATEWAY_PORT", DEFAULT_PORT)) if record["kind"] == "gateway" else 8000  # 固定内部端口。
            expected = {int(record["pid"])} | {int(child["pid"]) for child in record.get("children", [])}  # 记录中的主进程与子进程。
            if listening_pid(port) in expected:  # 仅当记录 PID 正在监听对应回环端口时承认归属。
                matched = True  # 进程枚举不可见但端口归属一致。
        if not matched:  # 退出或 PID 被复用时不可报告 ready。
            return False  # 保留原记录供启动脚本安全停止。
    return True  # 只有两个服务归属都得到确认才通过。

def listening_pid(port):  # 受限进程视图下用网络栈核对记录 PID。
    result = subprocess.run(["netstat", "-ano", "-p", "tcp"], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, encoding="utf-8", errors="replace", timeout=15, creationflags=CREATE_NO_WINDOW)  # 只读系统网络表。
    if result.returncode:  # 查询失败不改变状态判断。
        return None  # 不能确认归属时返回空。
    prefix = "127.0.0.1:" + str(port)  # 只接受回环监听。
    for line in result.stdout.splitlines():  # 每行一个 TCP 端点。
        fields = line.split()  # 标准列至少包含协议、本地、远端、状态、PID。
        if len(fields) >= 5 and fields[0] == "TCP" and fields[1] == prefix and fields[3] == "LISTENING":  # 精确端口与监听状态。
            try:
                return int(fields[4])  # 返回监听进程编号。
            except ValueError:
                return None  # 异常输出不当作证据。
    return None  # 没有匹配监听。

def healthy(port, path):  # 只检查直接回环 HTTP，不遵循重定向或代理。
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=0.6)  # 查询不传任何密钥。
    try:  # 失败只影响健康状态，不输出响应体。
        connection.request("GET", path)  # 固定只读健康入口。
        reply = connection.getresponse()  # 不自动附着其他服务。
        body = reply.read(4097)  # 限制健康响应体大小。
        return reply.status == 200 and len(body) <= 4096 and json.loads(body).get("status") == "ok"  # 只接受约定结构。
    except (OSError, ValueError, http.client.HTTPException):  # 网络或格式异常按未就绪处理。
        return False  # 不把响应文本带入日志。
    finally:  # 短连接避免状态轮询积累句柄。
        connection.close()  # 无论成功失败都释放套接字。

def free_port(port):  # 未知占用一律拒绝连接或接管。
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:  # 不影响既有服务。
        try:  # 实际探测回环监听是否可绑定。
            listener.bind(("127.0.0.1", port))  # 立即释放探测端口。
            return True  # 端口目前空闲。
        except OSError:  # 占用或权限错误都拒绝启动。
            return False  # 不尝试终止占用者。

def probe_process_alive(pid):  # 只查询进程是否存在，绝不终止任何进程。
    try:  # 使用受限查询句柄避免权限要求过高。
        import ctypes  # 仅在需要时加载系统绑定。
        handle = ctypes.windll.kernel32.OpenProcess(0x1000, False, int(pid))  # PROCESS_QUERY_LIMITED_INFORMATION。
        if not handle:  # 无法打开说明进程不存在或已退出。
            return False  # 保守视为已退出。
        ctypes.windll.kernel32.CloseHandle(handle)  # 立即释放查询句柄。
        return True  # 进程仍存在。
    except (OSError, AttributeError, ValueError):  # 非 Windows 或参数异常时按未知处理。
        return True  # 无法确认时保留记录，不冒险删除。


def clear_stale_record(home):  # 只有记录中的进程全部退出才清理失效运行记录。
    path = checked(home, "runtime/run.json")  # 只处理固定运行记录。
    if not path.exists():  # 没有记录时无需清理。
        return True  # 视为可继续。
    try:  # 记录损坏时必须保留给人工核实。
        records = json.loads(path.read_text(encoding="utf-8-sig"))  # 仅按数据解析。
    except (OSError, ValueError):  # 无法读取或格式错误。
        return False  # 不删除可能仍有归属的记录。
    if not isinstance(records, list) or not records:  # 结构异常时保留。
        return False  # 交由启动脚本人工核实。
    pids = set()  # 收集主进程与启动器子进程编号。
    for record in records:  # 兼容网关与能力服务记录。
        if not isinstance(record, dict):  # 单条记录必须是对象。
            return False  # 不猜测损坏记录的含义。
        try:  # 编号只接受正整数。
            pids.add(int(record.get("pid", 0)))  # 主进程编号。
            for child in record.get("children", []) or []:  # 启动器可能派生真实解释器。
                pids.add(int(child.get("pid", 0)))  # 子进程编号。
        except (TypeError, ValueError):  # 非法编号视为损坏。
            return False  # 保留记录等待人工处理。
    pids.discard(0)  # 忽略缺省编号。
    if not pids:  # 没有任何可核验进程。
        return False  # 不自动删除空记录。
    if any(probe_process_alive(pid) for pid in pids):  # 任一记录进程仍存在就必须人工核实。
        return False  # 不覆盖仍可能运行的记录。
    try:  # 全部进程已退出才允许清理。
        path.unlink()  # 删除失效记录，下一次启动重新写入。
    except OSError:  # 文件被占用时保持原状。
        return False  # 状态查询仍报告需要停止操作。
    return True  # 已清理失效记录。


def status(home):  # 对外只暴露无秘密的固定状态对象。
    result = {"native": True, "configured": False, "username": "", "port": DEFAULT_PORT, "phase": "unconfigured", "message": "请完成首次账号与端口配置。"}  # 保持前后端契约固定。
    if not checked(home, ".env").exists():  # 未配置时仍须检查原库是否已有用户。
        if database_users(home):  # 有用户而无配置不得显示可覆盖初始化。
            result.update(phase="error", message="已有用户数据库但缺少配置，请人工恢复原配置，不能重新初始化。")  # 保留所有既有用户。
        return result  # 查询不创建运行目录。
    values = read_env(home)  # 损坏配置由顶层转换成明确 error。
    result.update(configured=True, username=values.get("AICE_ADMIN_USERNAME", "admin"), port=int(values.get("AICE_GATEWAY_PORT", DEFAULT_PORT)))  # 从不返回其他环境字段。
    if not database_users(home, result["username"]):  # DesktopMode 只能使用已经存在的 bootstrap 用户。
        result.update(phase="error", message="配置账号在用户数据库中不存在，请人工检查；桌面不会创建或重置已有配置。")  # 不退回首次向导覆盖。
        return result  # 账号不完整时禁止启动。
    control = checked(home, "runtime/desktop/control.json")  # 控制记录不包含凭证。
    if control.exists():  # 启停期间允许其他 helper 并行查询。
        if control.stat().st_size > 4096:  # 控制文件必须保持很小。
            raise SafeError("桌面控制记录损坏，请人工检查。")  # 不自动重置状态。
        metadata = json.loads(control.read_text(encoding="utf-8"))  # 文件仅按数据读取。
        if metadata.get("phase") in ("starting", "stopping"):  # 有限期限避免永久卡住启动中。
            if 0 <= time.time() - float(metadata["updated"]) <= 135:  # 同步启动最多一百二十秒并留少量收尾余量。
                result.update(phase=metadata["phase"], message="正在启动本地服务。" if metadata["phase"] == "starting" else "正在停止本地服务。")  # 不返回底层异常或日志内容。
                return result  # 写锁不会阻塞进度轮询。
            result.update(phase="error", message="上次启停操作已超时，请检查日志并使用停止操作核实运行记录。")  # 过期控制记录不继续报告启动中。
            return result  # 不自动删除可能仍有归属进程的记录。
        if metadata.get("phase") == "error":  # 上次失败但服务可能已由命令行或外部修复。
            result.update(message="上次本地服务操作失败，请检查 runtime/logs/desktop-service.log 并核实运行记录。")  # 先保留安全提示，继续核验实际服务。
    if owned_running(home):  # 健康响应前必须先确认进程归属。
        ready = healthy(result["port"], "/v1/health") and healthy(8000, "/health")  # 两服务都必须健康。
        result.update(phase="ready" if ready else "error", message="本地服务已就绪。" if ready else "本项目服务进程存在但健康检查未通过，请先停止后重试。")  # 不把未知服务当作本应用。
    elif checked(home, "runtime/run.json").exists() and not clear_stale_record(home):  # 只有确认全部进程退出才自动清理
        result.update(phase="error", message="存在过期或未能核实的运行记录，请先使用停止操作。")  # 不自动删除原进程记录。
    elif not free_port(result["port"]) or not free_port(8000):  # 没有归属证据的监听不能连接。
        result.update(phase="error", message="网关或内部端口已被未知服务占用，桌面不会接管，请更换端口或人工核实。")  # 不按端口杀进程。
    elif not checked(home, "memory-vault/.git").exists():  # 初始化配置不自动改正文树。
        result.update(phase="stopped", message="配置已完成；正文目录缺少 .git，请准备现有 memory-vault 仓库后启动。")  # 新数据根明确提示缺失条件。
    else:  # 所有静态前置条件均已满足。
        result.update(phase="stopped", message="配置已完成，本地服务尚未启动。")  # 用户可显式启动。
    return result  # 唯一返回结构不含密码、散列或密钥。

def setup(home, payload):  # 仅空配置且无任何用户时执行首次初始化。
    username = valid_username(payload.get("username"))  # 用户名校验不修改原输入。
    password = payload.get("password")  # 密码只存在当前进程内存与标准输入。
    if not isinstance(password, str) or len(password) < 12 or len(password.encode("utf-8")) > 72:  # 与 BCrypt 字节上限一致。
        raise SafeError("密码至少 12 个字符且 UTF-8 编码不超过 72 字节。")  # 绝不返回密码。
    if password != payload.get("confirmPassword"):  # 确认字段只用于内存比较。
        raise SafeError("两次输入的密码不一致。")  # 不保留确认内容。
    port = valid_port(payload.get("port", DEFAULT_PORT))  # 禁止内部端口冲突。
    with operation_lock(home):  # 多个 exe 或 helper 不会并发初始化。
        env_path = checked(home, ".env")  # 固定配置发布目标。
        if env_path.exists() or database_users(home):  # 已有配置或任何用户都拒绝覆盖。
            raise SafeError("已有配置或用户，首次初始化被拒绝；不会覆盖原账号或配置。")  # 不允许借初始化重置密码。
        import bcrypt  # 只在真正初始化时加载 BCrypt。
        password_hash = bcrypt.hashpw(password.encode("utf-8"), bcrypt.gensalt(rounds=10)).decode("ascii")  # 使用生产兼容的十轮 BCrypt。
        db_path = checked(home, "runtime/gateway/app.db")  # 不创建正文目录。
        db_path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)  # 新数据库目录仅当前用户权限。
        new_database = not db_path.exists()  # 失败只清理本次创建的数据库。
        if new_database:  # 先以独占方式占用文件并限制权限。
            descriptor = os.open(db_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)  # 不覆盖并发产生的数据库。
            os.close(descriptor)  # SQLite 随后用固定路径打开文件。
        database = None  # 统一失败回滚和句柄收尾。
        env_created = False  # 只回收本次成功发布的配置。
        try:  # 数据库提交失败时删除本次配置并回滚事务。
            if new_database:  # 不触碰任何既有数据库 ACL。
                private_file(db_path)  # 新数据库在写入账号前先私有化。
            database = sqlite3.connect(db_path, timeout=5, isolation_level=None)  # 显式控制事务范围。
            database.execute("BEGIN IMMEDIATE")  # 写锁内再次检查用户防止外部数据库写入竞争。
            database.execute(USER_SQL)  # 其余业务表继续由生产 schema 初始化。
            if database.execute("SELECT 1 FROM user LIMIT 1").fetchone():  # 事务内绝不覆盖已存在用户。
                raise SafeError("已有用户，首次初始化已拒绝。")  # 保留原散列。
            database.execute("INSERT INTO user(username,password_hash) VALUES(?,?)", (username, password_hash))  # 密码仅以哈希绑定入库。
            model_root = checked(home, ".venv/models")  # 模型只从当前应用数据根识别。
            models = sorted(item for item in model_root.iterdir() if item.is_dir() and not item.is_symlink() and (item / "config.json").is_file()) if model_root.is_dir() else []  # 不下载或写入任何权重。
            model = str(models[0].relative_to(home)).replace("\\", "/") if models else ""  # 相对模型路径保持可移植。
            home_value = "" if home == CODE_ROOT else str(home).replace("\\", "/")  # 默认项目根无需写入绝对路径。
            if any(char in home_value + model for char in "'\n\r$"):  # 与模板受限语法保持兼容。
                raise SafeError("数据目录包含配置文件不支持的字符，请更换目录。")  # 不写入不能安全解析的路径。
            content = "\n".join(["AICE_JWT_SECRET=" + secrets.token_hex(32), "AICE_INTERNAL_TOKEN=" + secrets.token_hex(32), "AICE_ADMIN_USERNAME=" + username, "AICE_ADMIN_PASSWORD=", "AICE_GATEWAY_PORT=" + str(port), "AICE_HOME='" + home_value + "'", "AICE_SPACES='" + json.dumps({"personal": "主空间"}, ensure_ascii=False, separators=(",", ":")) + "'", "AICE_EMBED_MODEL_PATH='" + model + "'", ""])  # 配置只保存随机密钥与非秘密启动字段，密码始终为空。
            atomic_write(env_path, content.encode("utf-8"), exclusive=True, private=True)  # 文件同步及权限完成后原子发布，拒绝覆盖。
            env_created = True  # 只记录本次成功创建的配置。
            database.execute("COMMIT")  # 用户与表在同一事务完成。
        except BaseException:  # 提交失败或受控中断都尽力回收本次文件。
            if database is not None and database.in_transaction:  # 没有提交的变更必须撤销。
                database.execute("ROLLBACK")  # 不保留半初始化用户。
            if env_created:  # 只清理自己创建的配置。
                env_path.unlink()  # 绝不删除调用前就存在的配置。
            if database is not None:  # 删除本次数据库前关闭句柄。
                database.close(); database = None  # Windows 文件删除需要释放 SQLite 句柄。
            if new_database:  # 既有无用户库始终保留。
                db_path.unlink(missing_ok=True)  # 删除本次创建但未成功初始化的数据库。
            raise  # 顶层只输出安全错误或固定通用错误。
        finally:  # 成功失败都释放数据库。
            if database is not None:  # 避免重复关闭失败路径句柄。
                database.close()  # 不持续占用业务库。
    return status(home)  # 初始化成功仍不启动任何服务。

def write_control(home, phase):  # 控制文件只记录非秘密阶段与时间。
    path = checked(home, "runtime/desktop/control.json")  # 固定当前数据根控制路径。
    atomic_write(path, json.dumps({"phase": phase, "updated": time.time(), "pid": os.getpid()}, separators=(",", ":")).encode("utf-8"))  # 原子写入供并行状态查询使用。

def now_ms():  # 统一使用 UTC 毫秒时间戳便于计算各阶段耗时。
    return int(time.time() * 1000)

def record_service_timing(home, marks):  # 将 helper 各阶段时间合并进启动耗时记录，失败不影响启停。
    try:
        logs = checked(home, "runtime/logs")
        logs.mkdir(parents=True, exist_ok=True, mode=0o700)
        path = logs / "startup-timing.json"
        data = {}
        if path.is_file() and path.stat().st_size < 65536:
            try:
                data = json.loads(path.read_text(encoding="utf-8"))
            except ValueError:
                data = {}
        if not isinstance(data, dict):
            data = {}
        data["helper"] = marks
        temp = path.with_name(path.name + "." + secrets.token_hex(6) + ".tmp")
        temp.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(temp, path)
        with (logs / "startup-timing-history.jsonl").open("a", encoding="utf-8") as output:
            output.write(json.dumps(data, ensure_ascii=False, separators=(",", ":")) + "\n")
    except Exception:  # 计时仅用于分析，任何写入异常都不能影响启停。
        pass

def service(home, stop=False):  # 使用固定启动脚本同步完成启停。
    marks = {"action": "stop" if stop else "start", "helperStarted": now_ms()}  # 记录 helper 各阶段时间戳用于启动耗时分析。
    with operation_lock(home):  # 与初始化和端口变更互斥。
        marks["lockAcquired"] = now_ms()
        try:  # 诊断记录失败不能阻断启停。
            log_path = home / "runtime" / "logs" / "desktop-helper.log"  # 只写应用根日志。
            log_path.parent.mkdir(parents=True, exist_ok=True)  # 日志目录与启动脚本共用。
            with log_path.open("ab") as diagnostic:
                diagnostic.write((json.dumps({"python": sys.executable, "stop": stop, "time": time.strftime("%Y-%m-%dT%H:%M:%S")}, ensure_ascii=False) + "\n").encode("utf-8"))  # 记录实际解释器便于定位权限差异。
        except OSError:  # 日志不可写不影响正式启停。
            pass  # 继续执行固定启动流程。
        if not (CODE_ROOT / "start.ps1").is_file():  # 单独复制 exe 不能凭空启动缺失后端。
            raise SafeError("服务不可用：需要包含 scripts、start.ps1 和 .venv 的完整项目。")  # 不自动下载任何代码。
        if not stop:  # 启动前验证配置、用户和端口。
            values = read_env(home)  # 配置损坏明确失败而不自动修复。
            if not database_users(home, values.get("AICE_ADMIN_USERNAME", "admin")):  # 空密码模式必须已有预置用户。
                raise SafeError("配置账号尚不存在，无法以桌面模式启动。")  # 不把密码带给启动脚本。
            if checked(home, "runtime/run.json").exists() and owned_running(home):  # 只有仍存活的记录才拒绝启动；失效记录由启动脚本清理。
                raise SafeError("已有运行记录，请先核实状态或使用停止操作。")  # 既有记录只由受控停止脚本处理。
            if not checked(home, "memory-vault/.git").exists():  # 不自动初始化正文 Git 仓库。
                raise SafeError("正文目录缺少 .git，请准备当前数据根的 memory-vault 仓库后启动。")  # 防止写入生产正文原树。
            if not free_port(int(values.get("AICE_GATEWAY_PORT", DEFAULT_PORT))) or not free_port(8000):  # 未知监听明确拒绝启动。
                raise SafeError("网关或内部端口被占用，桌面不会接管未知服务。")  # 不扫描或终止占用者。
        marks["prechecksDone"] = now_ms()
        logs = checked(home, "runtime/logs")  # 脚本输出只进入应用根日志。
        logs.mkdir(parents=True, exist_ok=True, mode=0o700)  # 不写全局临时位置。
        command = ["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(CODE_ROOT / "start.ps1"), "-DesktopMode", "-SkipBuild", "-EnvFile", str(checked(home, ".env")), "-RuntimePath", str(checked(home, "runtime")), "-VaultPath", str(checked(home, "memory-vault"))]  # 参数完全固定且不包含密码或任意调用者命令。
        if stop:  # 停止使用脚本原有进程归属核验。
            command.append("-Stop")  # 不按端口或任意 PID 强杀。
        environment = {key: value for key, value in os.environ.items() if not key.startswith("AICE_")}  # 不继承外部密钥或密码覆盖配置。
        environment.update(AICE_HOME=str(home), PYTHONDONTWRITEBYTECODE="1")  # 环境只显式传递数据根。
        write_control(home, "stopping" if stop else "starting")  # 先发布阶段供 UI 并行轮询。
        try:  # 所有失败都留下非秘密错误阶段。
            with open(checked(home, "runtime/logs/desktop-service.log"), "ab") as log:  # 使用固定日志文件。
                process = subprocess.Popen(command, cwd=CODE_ROOT, env=environment, stdin=subprocess.DEVNULL, stdout=log, stderr=log, creationflags=CREATE_NO_WINDOW)  # 不使用 shell 且不让脚本继承敏感标准输入。
                marks["scriptSpawned"] = now_ms()
                try:  # 启停超过期限后不永久等待。
                    result = process.wait(timeout=120)  # helper 同步等待，Rust 使用后台阻塞线程。
                except subprocess.TimeoutExpired:  # 仅结束本次持有的 PowerShell 句柄。
                    process.kill(); process.wait()  # 不猜测或杀死任何后端进程。
                    raise SafeError("本地服务操作超过 120 秒，请检查日志及运行记录后停止重试。") from None  # 不报告原始异常。
                marks["scriptExited"] = now_ms()
            if result:  # 脚本失败必须显示 error。
                raise SafeError("本地服务操作失败，请检查 runtime/logs/desktop-service.log。")  # 不把脚本日志或环境回传前端。
            write_control(home, "stopped" if stop else "completed")  # 结束启动中期限。
        except BaseException:  # 启动失败与超时都更新有限状态。
            write_control(home, "error")  # 下次状态查询不会永久卡住。
            marks["outcome"] = "failed"
            marks["helperFailed"] = now_ms()
            record_service_timing(home, marks)  # 失败时也记录已到达阶段便于定位。
            raise  # 由顶层处理脱敏输出。
    result = status(home)  # 通过归属与健康核验决定最终 ready。
    marks["outcome"] = "success"
    marks["helperFinished"] = now_ms()
    record_service_timing(home, marks)  # 合并 helper 各阶段时间并追加历史记录。
    return result  # 返回最终状态。

def reset_password(home, payload):  # 本地管理员忘记密码时只重置散列，不覆盖配置或其他用户。
    username = valid_username(payload.get("username"))  # 复用初始化用户名校验。
    password = payload.get("password")  # 密码只存在本进程内存与标准输入。
    if not isinstance(password, str) or len(password) < 12 or len(password.encode("utf-8")) > 72:  # 与 BCrypt 字节上限一致。
        raise SafeError("密码至少 12 个字符且 UTF-8 编码不超过 72 字节。")  # 绝不返回密码。
    if password != payload.get("confirmPassword"):  # 确认字段只用于内存比较。
        raise SafeError("两次输入的密码不一致。")  # 不保留确认内容。
    if checked(home, "runtime/run.json").exists():  # 改库前先按受控流程停止本地服务。
        service(home, True)  # 复用启动脚本的进程归属核验与过期记录清理。
    with operation_lock(home):  # 与初始化、启停和端口变更互斥。
        values = read_env(home)  # 配置损坏时拒绝自动修改。
        if values.get("AICE_ADMIN_USERNAME", "admin") != username:  # 只允许重置当前配置的管理员。
            raise SafeError("只能重置当前配置的管理员账号。")  # 不按任意用户名修改数据。
        db_path = checked(home, "runtime/gateway/app.db")  # 固定业务数据库位置。
        if not db_path.exists():  # 没有数据库时无法重置。
            raise SafeError("用户数据库不存在，请先完成首次初始化。")  # 不创建空库。
        import bcrypt  # 只在真正重置时加载 BCrypt。
        password_hash = bcrypt.hashpw(password.encode("utf-8"), bcrypt.gensalt(rounds=10)).decode("ascii")  # 使用与生产一致的十轮散列。
        database = sqlite3.connect(db_path, timeout=5, isolation_level=None)  # 显式控制事务范围。
        try:  # 数据库失败必须回滚且不泄漏底层异常。
            database.execute("BEGIN IMMEDIATE")  # 在写锁内确认用户仍然存在。
            row = database.execute("SELECT id FROM user WHERE username=?", (username,)).fetchone()  # 只读取主键。
            if not row:  # 账号可能在停止期间被删除。
                raise SafeError("指定账号不存在，无法重置密码。")  # 不创建新账号。
            database.execute("UPDATE user SET password_hash=?,updated_at=strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE id=?", (password_hash, row[0]))  # 仅替换散列与更新时间。
            database.execute("COMMIT")  # 成功后才视为重置完成。
        except BaseException:  # 任何失败都不能留下半个密码。
            if database.in_transaction:
                database.execute("ROLLBACK")
            raise  # 顶层只输出安全错误。
        finally:  # 释放业务库句柄。
            database.close()
        write_control(home, "stopped")  # 清除上次失败或启动阶段，便于随即启动。
    return status(home)  # 返回未启动状态，由前端随后调用启动命令。

def set_port(home, payload):  # 端口变更只修改环境中的单个键。
    port = valid_port(payload.get("port"))  # 不允许内部端口及越界值。
    with operation_lock(home):  # 与启动、停止及初始化互斥。
        read_env(home)  # 损坏配置禁止自动改写。
        if checked(home, "runtime/run.json").exists():  # 活跃或过期记录都先要求停止核实。
            raise SafeError("请先停止并清理本项目运行记录，再修改端口。")  # 不改变正在运行的服务配置。
        if not free_port(port):  # 不保存当前已被未知服务占用的端口。
            raise SafeError("所选端口已被占用，请选择其他端口。")  # 不接管其他监听。
        path = checked(home, ".env")  # 原始配置其余内容逐字保留。
        content = path.read_text(encoding="utf-8-sig")  # 读取已验证的字面配置。
        replacement = "AICE_GATEWAY_PORT=" + str(port)  # 只有通过验证的整数可写入。
        if re.search(r"(?m)^\s*AICE_GATEWAY_PORT\s*=", content):  # 已有端口键直接替换对应行。
            content = re.sub(r"(?m)^\s*AICE_GATEWAY_PORT\s*=.*$", replacement, content)  # 不改密码散列、用户或其他密钥。
        else:  # 兼容原先没有端口项的模板配置。
            content = content.rstrip("\r\n") + "\n" + replacement + "\n"  # 仅追加新端口键。
        atomic_write(path, content.encode("utf-8"), private=True)  # 新替换配置继续仅当前用户可读。
        write_control(home, "stopped")  # 清除上次已结束的错误阶段以便展示新配置。
    return status(home)  # 返回当前端口与实际服务状态。

def main():  # 仅五种固定动作允许调用。
    home = None  # 出错时仍能生成固定安全状态。
    try:  # 所有底层异常必须脱敏。
        if len(sys.argv) != 2 or sys.argv[1] not in ("status", "setup", "start", "stop", "set-port", "reset-password"):  # 不开放任意路径或命令入口。
            raise SafeError("仅支持 status、setup、start、stop、set-port、reset-password 操作。")  # 参数不回显。
        raw = sys.stdin.buffer.read(MAX_INPUT + 1)  # 密码只经标准输入传递且限制总长度。
        if len(raw) > MAX_INPUT:  # 超长输入不继续解析。
            raise SafeError("输入内容过大。")  # 不返回原文。
        payload = json.loads(raw or b"{}")  # 不执行任何输入表达式。
        if not isinstance(payload, dict):  # 契约要求对象。
            raise SafeError("输入必须为 JSON 对象。")  # 不接受任意序列命令。
        home = home_path()  # 代码根与应用根独立。
        action = sys.argv[1]  # 动作本身不含秘密。
        result = status(home) if action == "status" else setup(home, payload) if action == "setup" else set_port(home, payload) if action == "set-port" else reset_password(home, payload) if action == "reset-password" else service(home, action == "stop")  # 分派到固定实现。
    except BaseException as error:  # 最外层保证不打印栈或秘密异常。
        result = {"native": True, "configured": bool(home and (home / ".env").exists()), "username": "", "port": DEFAULT_PORT, "phase": "error", "message": str(error) if isinstance(error, SafeError) else "本地配置或运行数据无效，操作未完成；请人工检查，桌面不会自动重置。"}  # 仅安全自定义异常原文可显示。
    sys.stdout.buffer.write((json.dumps(result, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8"))  # 标准输出恰好一个无秘密 JSON 对象。
    sys.stdout.buffer.flush()  # 让 Rust 立即读取完成状态。

if __name__ == "__main__":  # 导入模块用于隔离测试时不执行任何操作。
    main()  # 直接执行时只进入受限命令协议。
