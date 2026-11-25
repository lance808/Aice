# 在隔离测试库上执行真实浏览器、网关、Python和Git链路，不改个人记忆树。
import argparse  # 只接受显式指定的测试配置
import hashlib  # 核对浏览文档及写入的真实内容
import http.server  # 提供与桌面内嵌资源相同的静态前端
import json  # 读取测试配置及实际API响应
import os  # 从已忽略环境配置读取验收凭证
from pathlib import Path  # 限定运行输出和测试记忆库位置
import socketserver  # 只绑定本机静态资源端口
import subprocess  # 只读核对临时库Git历史
import threading  # 在同一验收进程运行静态资源服务
import time  # 有界等待真实异步索引任务
import urllib.error  # 捕获预期权限错误
import urllib.request  # 调用实际网关准备待审提议
import urllib.parse  # 仅接受合法本机端口，兼容新的1008默认值
import uuid  # 每次验收使用新目标避免重复运行覆盖旧内容
from functools import partial  # 固定静态资源目录，不切换全局工作目录
ROOT = Path(__file__).resolve().parents[1]  # 根据脚本位置定位生产前端

def load_environment(path):  # 仅支持验收工具生成的JSON配置，不执行任意代码
    data = json.loads(Path(path).read_text(encoding="utf-8"))  # 凭证文件位于已忽略运行目录
    required = ("base_url", "vault", "username", "password", "output")  # 必须显式指定测试库和输出位置
    if any(not isinstance(data.get(key), str) or not data[key] for key in required):  # 配置不能退回真实默认库
        raise ValueError("验收配置缺少必需字段")  # 不回显任何凭证
    vault = Path(data["vault"]).resolve(strict=True)  # 验证已存在的测试记忆库
    if vault == (ROOT / "memory-vault").resolve() or not (vault / ".aice-evaluation-only").is_file():  # 写入测试必须有专用标记且不是个人库
        raise ValueError("仅允许带显式验收标记的隔离记忆库")  # 防止示例脚本误写真实内容
    return data  # 后续不会把配置整体打印到日志

def evaluate(config):  # 浏览器执行真实生产页面按钮操作
    from playwright.sync_api import sync_playwright, expect  # 仅运行UI验收时需要单独安装Playwright
    base = config["base_url"].rstrip("/")  # 固定唯一网关地址
    address = urllib.parse.urlsplit(base)  # 只允许固定回环主机和数字端口。
    if address.scheme != "http" or address.hostname not in ("127.0.0.1", "localhost") or address.path not in ("", "/") or address.username or address.query or address.fragment or address.port in (None, 8000) or not 1 <= address.port <= 65535:  # 不允许任意远程网关或内部能力端口。
        raise ValueError("验收网关必须为有效本机端口")  # 不发送凭证到远程地址
    vault = Path(config["vault"]).resolve()  # 所有Git只读命令固定该测试仓库
    output = Path(config["output"]).resolve()  # 截图和证据不进入源码目录
    output.mkdir(parents=True, exist_ok=True)  # 建立本轮产物目录
    def api(path, payload=None, token=None, key=None):  # 用真实API准备和核验界面操作
        headers = {"Content-Type": "application/json"}  # 标准JSON类型
        if token: headers["Authorization"] = "Bearer " + token  # 管理请求只携带测试JWT
        if key: headers["X-API-Key"] = key  # 外部提议使用真实新建write Key
        body = None if payload is None else json.dumps(payload, ensure_ascii=False).encode()  # 省略正文对应GET
        request = urllib.request.Request(base + path, data=body, headers=headers)  # 请求只发送至已校验的回环地址
        with urllib.request.urlopen(request, timeout=120) as response:  # 为首次真实模型推理留有明确时限
            result = json.loads(response.read())  # 检查实际业务外壳
        if result.get("code") != 0: raise AssertionError("API验收准备失败")  # 不打印带密钥的响应
        return result["data"]  # 返回真实业务数据供后续验证
    def commits():  # 只读核对临时库提交次数
        result = subprocess.run(["git", "-C", str(vault), "rev-list", "--count", "HEAD"], capture_output=True, text=True, check=True)  # 不经过shell也不修改Git配置
        return int(result.stdout.strip())  # 相对次数比对避免依赖固定编号
    login = api("/v1/auth/login", {"username": config["username"], "password": config["password"]})  # 实际登录取得会话
    token = login["token"]  # 令牌不写入证据报告
    raw_key = api("/v1/api-keys", {"scope": "write", "space": "personal"}, token=token)["key"]  # 验证明文仅创建时返回
    content = "# 界面批准的合成记忆\n\n蓝色风筝与月光是本轮验收的固定关键词。\n"  # 单一标题的无隐私测试文档
    target = "界面验收/批准样例-" + str(uuid.uuid4())[:8] + ".md"  # 仅写测试专属子目录
    staged = api("/v1/ingest", {"clientId": "desktop-evaluation", "space": "personal", "targetPath": target, "baseHash": None, "content": content}, key=raw_key)  # 外部工具只能暂存
    if staged["status"] != "STAGED" or (vault / "个人" / target).exists(): raise AssertionError("暂存提前修改了正文")  # UI决定前正文必须不存在
    before = commits()  # 保存人工批准之前的Git历史长度
    class QuietHandler(http.server.SimpleHTTPRequestHandler):  # 静态服务不输出HTTP请求明细
        def log_message(self, format, *args): pass  # 防止测试终端被静态请求刷屏
    class LocalServer(socketserver.ThreadingTCPServer):  # 每次请求使用独立线程，关闭时完整回收
        allow_reuse_address = True  # 允许短期重复运行相同本机开发端口
        daemon_threads = True  # 脚本结束不遗留服务线程
    handler = partial(QuietHandler, directory=str(ROOT / "desktop" / "src"))  # 只提供当前生产静态前端
    with LocalServer(("127.0.0.1", 1430), handler) as server:  # 网关已明确允许该本机桌面开发来源
        thread = threading.Thread(target=server.serve_forever, daemon=True)  # 无额外独立服务器进程
        thread.start()  # 在同一次验收期间提供资源
        try:  # 即使浏览器断言失败也关闭资源服务
            with sync_playwright() as playwright:  # 浏览器和驱动在退出时回收
                browser = playwright.chromium.launch(channel="msedge", headless=True)  # 使用系统已安装Edge，避免额外下载
                try:  # 所有浏览器资源均有明确生命周期
                    page = browser.new_page(viewport={"width": 1440, "height": 1000})  # 固定便于复核的桌面尺寸
                    errors = []  # 只收集不含凭证的运行异常分类
                    page.on("pageerror", lambda error: errors.append(type(error).__name__))  # 运行错误不得被成功按钮掩盖
                    page.goto("http://127.0.0.1:1430", wait_until="networkidle")  # 加载生产页面与CSP
                    page.locator("#service-port").fill(str(address.port))  # 通过真实表单选择本机服务
                    page.locator("#username").fill(config["username"])  # 测试账号不来自个人库
                    page.locator("#password").fill(config["password"])  # 密码只在登录框短期存在
                    page.locator("#login-submit").click()  # 使用与回车相同的真实表单提交流程
                    expect(page.locator("#workspace")).to_be_visible(timeout=30000)  # 登录必须完成实际me验证和页面切换
                    page.locator('#vault-tree .file-name[data-path="演示资料.md"]').click()  # 真实点击文档读取受保护正文
                    expect(page.locator("#document-status")).to_have_text("正文已加载")  # 确认真实文件接口可读
                    expect(page.locator("#document-content")).to_contain_text("合成演示资料")  # Markdown只作为原文安全展示
                    page.locator("[data-page='pending']").click()  # 进入人工审阅页并加载本人待审列表
                    page.locator(f'#pending-list .pending-item[data-id="{staged["id"]}"]').click()  # 精确选择本轮服务器编号
                    expect(page.locator("#approve")).to_be_enabled()  # 只有待审状态可批准
                    page.screenshot(path=str(output / "review-before.png"), full_page=True)  # 只截无隐私合成提议
                    page.locator("#approve").click()  # 人工按钮才允许服务器串行写入
                    expect(page.locator("#review-message")).to_have_text("已批准修改", timeout=60000)  # 等待真实Git操作成功
                    if commits() != before + 1: raise AssertionError("一次UI批准没有精确产生一次Git提交")  # 不允许重复提交或混入其他变化
                    if (vault / "个人" / target).read_text(encoding="utf-8") != content: raise AssertionError("批准后正文不一致")  # 校验真实源文档
                    page.locator("[data-page='ops']").click()  # 进入运维页
                    page.locator("#reindex").click()  # 点击完整重建按钮
                    expect(page.locator("#task-status")).to_have_text("知识整理已完成", timeout=120000)  # 必须观察真实Python FTS和向量同步完成
                    page.screenshot(path=str(output / "operations-done.png"), full_page=True)  # 保存最终真实任务证据
                    result = api("/v1/retrieve", {"query": "蓝色风筝", "space": "personal", "mode": "rrf"}, token=token)  # 用实际模型检索刚批准的源内容
                    if not any(item["doc_id"] == target for item in result["chunks"]): raise AssertionError("重建后未检索到批准文档")  # 引用必须准确定位到新文档
                    if errors: raise AssertionError("桌面页面发生脚本运行错误")  # 没有吞掉前端异常
                    report = {"ui_approved": True, "git_commits_added": commits() - before, "task_done": True, "retrieved_doc": target, "content_sha256": hashlib.sha256(content.encode()).hexdigest(), "page_errors": len(errors)}  # 只保存无凭证统计
                    (output / "evidence.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")  # 供文档引用实际验收结果
                    print(json.dumps(report, ensure_ascii=False))  # 终端不打印JWT、Key或密码
                finally: browser.close()  # 成功失败都关闭浏览器窗口与进程
        finally: server.shutdown()  # 完整退出静态资源服务
if __name__ == "__main__":  # 脚本只在用户显式运行时执行真实合成写入
    parser = argparse.ArgumentParser(description="在隔离测试库上验收桌面批准与重建链路")  # 写清有实际Git写入
    parser.add_argument("--config", required=True, type=Path)  # 必须明确选择已忽略的验收配置
    args = parser.parse_args()  # 不默认连接真实个人库
    evaluate(load_environment(args.config))  # 所有路径和身份都通过前置校验
