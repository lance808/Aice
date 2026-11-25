import argparse  # 仅接受显式隔离根，禁止在个人生产根自动初始化。
import json  # 读取隔离凭证并保存无秘密验收证据。
import os  # 为本次桌面设置便携根和WebView2调试端口。
from pathlib import Path  # 限定配置、数据库和证据的应用根边界。
import socket  # 检查调试端口不接管未知服务。
import sqlite3  # 独立核对密码散列与端口变更未重建用户。
import subprocess  # 启动本次已构建的桌面并执行固定停止辅助程序。
import time  # 有界等待原生WebView2调试握手。
import urllib.request  # 读取本机调试协议健康端点。
ROOT = Path(__file__).resolve().parents[1]  # 代码根只由脚本实际位置确定。
def run(home, executable, username, password, debug_port):  # 测试全程使用真实Tauri窗口和原生命令。
    from playwright.sync_api import sync_playwright, expect  # 生产程序不依赖浏览器测试库。
    home = home.resolve(strict=True)  # 必须使用已经准备的隔离数据根。
    if home == ROOT or not (home / ".aice-wizard-evaluation").is_file() or (home / ".env").exists():  # 已有配置不能被测试覆盖。
        raise ValueError("只允许带测试标记且尚未配置的隔离根")  # 明确拒绝真实首次用户数据。
    env = os.environ.copy()  # 本次进程环境不改变系统配置。
    for key in list(env):  # 清理旧账户和数据目录覆盖。
        if key.startswith("AICE_") or key == "WEBVIEW2_USER_DATA_FOLDER": env.pop(key)  # 原生宿主独立选择当前测试根。
    env["AICE_HOME"] = str(home)  # 唯一允许的测试数据目录。
    env["WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS"] = f"--remote-debugging-port={debug_port}"  # 仅此验收实例开启本机调试接口。
    with socket.socket() as probe:  # 不能连接或接管已有调试服务。
        probe.bind(("127.0.0.1", debug_port))  # 占用时直接失败。
    (home / "evidence").mkdir(exist_ok=True)  # 截图和结果不进入Git。
    log = (home / "evidence/native.log").open("wb")  # 原生错误只保存在隔离验收根。
    process = subprocess.Popen([str(executable.resolve())], cwd=ROOT, env=env, stdin=subprocess.DEVNULL, stdout=log, stderr=log)  # 程序与参数固定，不传密码到进程命令行。
    try:  # 测试异常也必须关闭本次窗口及已登记服务。
        deadline = time.monotonic() + 30  # WebView2首次创建最多等待三十秒。
        while True:  # 等待真实原生调试接口，不能使用模拟网页原生命令。
            if process.poll() is not None: raise AssertionError("原生窗口提前退出")  # 启动失败不能转为浏览器假验收。
            try:  # 只接受本次事先确认空闲的本机端口。
                with urllib.request.urlopen(f"http://127.0.0.1:{debug_port}/json/version", timeout=1) as response: json.loads(response.read())  # 确认完整调试协议。
                break  # 之后连接该真实WebView2。
            except Exception:  # 原生窗口尚在创建阶段时短暂等待。
                if time.monotonic() >= deadline: raise AssertionError("原生调试接口没有就绪")  # 有界失败，不无限等待。
                time.sleep(.2)  # 给真实窗口初始化时间。
        with sync_playwright() as playwright:  # 驱动资源明确回收。
            browser = playwright.chromium.connect_over_cdp(f"http://127.0.0.1:{debug_port}")  # 连接当前Tauri真实窗口。
            context = browser.contexts[0]  # 使用原生宿主已经建立的浏览器上下文。
            page = context.pages[0] if context.pages else context.wait_for_event("page")  # 等待当前唯一主窗口。
            expect(page.locator("#setup-form")).to_be_visible(timeout=30000)  # 无配置时必须展示首次向导。
            expect(page.locator("#setup-port")).to_have_value("1008")  # 新用户默认端口准确。
            page.locator("#setup-username").fill(username)  # 密码只通过真实输入框交给原生命令。
            page.locator("#setup-password").fill(password)  # 不输出凭证。
            page.locator("#setup-confirm").fill(password)  # 同一进程内验证两次输入。
            page.locator("#setup-submit").click()  # 保存与启动必须由真实按钮触发。
            expect(page.locator("#service-state")).to_have_attribute("data-phase", "ready", timeout=130000)  # 两个服务真实就绪才通过。
            expect(page.locator("#setup-form")).to_be_hidden()  # 初始化完成后不再开放覆盖。
            expect(page.locator("#setup-password")).to_have_value("")  # 密码不保留在初始化表单。
            expect(page.locator("#service-address")).to_contain_text("http://127.0.0.1:1008")  # 登录地址由端口生成。
            page.locator("#username").fill(username)  # 使用刚创建的实际数据库用户。
            page.locator("#password").fill(password)  # 登录密码只停留在本次表单。
            page.locator("#login-submit").click()  # 真实HTTP登录。
            expect(page.locator("#workspace")).to_be_visible(timeout=30000)  # 不能以虚假token或仅按钮提示替代登录成功。
            expect(page.locator("#account-name")).to_have_text(username)  # 身份响应必须与新用户一致。
            page.screenshot(path=str(home / "evidence/first-run-login.png"), full_page=True)  # 只截合成账户无秘密内容。
            values = (home / ".env").read_text(encoding="utf-8")  # 检查配置实际写入。
            assert password not in values and "AICE_ADMIN_PASSWORD=\n" in values  # 不保存管理员明文密码。
            with sqlite3.connect(home / "runtime/gateway/app.db") as database:  # 真实数据库校验稳定用户。
                original_hash = database.execute("SELECT password_hash FROM user WHERE username=?", (username,)).fetchone()[0]  # 只在内存比较哈希。
            assert original_hash.startswith("$2")  # BCrypt格式与生产认证兼容。
            page.locator("#logout").click()  # 退出只清会话不停止后端。
            page.locator("#service-stop").click()  # 使用实际原生停止命令。
            expect(page.locator("#service-state")).to_have_attribute("data-phase", "stopped", timeout=30000)  # 必须按身份核验回收服务。
            page.locator("#service-port").fill("1009")  # 停止后才允许修改服务端口。
            page.locator("#service-save-port").click()  # 原子保存端口且保留原账号。
            expect(page.locator("#service-address")).to_contain_text("http://127.0.0.1:1009")  # 界面来源与保存值一致。
            page.locator("#service-start").click()  # 新端口实际重新启动。
            expect(page.locator("#service-state")).to_have_attribute("data-phase", "ready", timeout=130000)  # 新监听与探活均成功。
            page.locator("#username").fill(username)  # 旧账号必须继续可用。
            page.locator("#password").fill(password)  # 不因端口变化重建用户。
            page.locator("#login-submit").click()  # 在新端口真实登录。
            expect(page.locator("#workspace")).to_be_visible(timeout=30000)  # 修改服务地址端到端通过。
            with sqlite3.connect(home / "runtime/gateway/app.db") as database:  # 比较原密码哈希不变。
                assert database.execute("SELECT password_hash FROM user WHERE username=?", (username,)).fetchone()[0] == original_hash  # 不重置已有密码。
            page.locator("#logout").click()  # 回到服务管理区域。
            page.locator("#service-stop").click()  # 测试成功后也停止后端。
            expect(page.locator("#service-state")).to_have_attribute("data-phase", "stopped", timeout=30000)  # 不遗留验收服务。
            report = {"nativeWizard": True, "firstPort": 1008, "changedPort": 1009, "firstLogin": True, "changedPortLogin": True, "plaintextPasswordSaved": False, "passwordHashUnchanged": True, "servicesStopped": True}  # 证据只包含布尔和端口。
            (home / "evidence/result.json").write_text(json.dumps(report, indent=2), encoding="utf-8")  # 保存可复核结果。
            print(json.dumps(report))  # 不打印token、Key或密码。
    finally:  # 即使UI断言失败也尝试原命令停止当前测试服务。
        if (home / "runtime/run.json").exists(): subprocess.run([str(ROOT / ".venv/Scripts/python.exe"), "-B", str(ROOT / "scripts/desktop_setup.py"), "stop"], input=b"{}", env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=130)  # 只停本数据根记录且身份匹配的服务。
        if process.poll() is None:  # 用户或调试器已关闭窗口时不再终止失效句柄。
            try: process.terminate(); process.wait(timeout=5)  # 只处理本次启动句柄，不按端口杀进程。
            except subprocess.TimeoutExpired: process.kill(); process.wait(timeout=5)  # 无响应窗口回收不影响其他程序。
        log.close()  # 释放本次日志文件。
if __name__ == "__main__":  # 仅显式运行的隔离验收会创建合成账号。
    parser = argparse.ArgumentParser(description="真实Tauri首次配置、1008登录与改端口验收")  # 测试不会触碰根目录真实账号。
    parser.add_argument("--home", type=Path, required=True)  # 必须选择专用隔离数据根。
    parser.add_argument("--input", type=Path, required=True)  # 私有JSON只存合成测试输入，不进入Git。
    parser.add_argument("--debug-port", type=int, default=9223)  # 本机验收调试端口默认9223。
    args = parser.parse_args()  # 参数无明文密码。
    payload = json.loads(args.input.read_text(encoding="utf-8"))  # 只从已忽略私有输入文件读取密码。
    run(args.home, ROOT / "desktop/src-tauri/target/release/aice-desktop.exe", payload["username"], payload["password"], args.debug_port)  # 用当前编译程序执行真实原生命令。
