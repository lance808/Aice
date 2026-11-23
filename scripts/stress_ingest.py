import argparse  # 仅向用户明确指定的隔离测试网关发送并发请求
import concurrent.futures  # 并发暂存与审批，用于检查服务器单写者队列
import json  # 编码标准请求体
import os  # 从环境读取管理 JWT，避免凭证进入命令行历史
import urllib.error  # 显式处理 HTTP 错误码
import urllib.parse  # 严格限定本机验收地址
import urllib.request  # 使用标准库 HTTP 客户端
import uuid  # 为每轮压测生成独立目标目录

def run(base_url, token, space, count):  # 脚本执行用户明确要求的合成写入验收
    parsed = urllib.parse.urlsplit(base_url)  # 防止把压测凭证发送到任意远程主机
    if parsed.scheme != "http" or parsed.hostname not in ("localhost", "127.0.0.1") or parsed.path not in ("", "/") or parsed.username or parsed.query or parsed.fragment:  # 只允许本机服务根地址
        raise ValueError("仅允许本机隔离验收网关")  # 不接收未经审阅的远程目标
    prefix = "stress-" + str(uuid.uuid4())  # 不覆盖任何已有用户路径
    def call(path, payload):  # 认证、编码和响应断言使用统一入口
        data = json.dumps(payload).encode()  # 请求体保持标准 JSON
        request = urllib.request.Request(base_url.rstrip("/") + path, data=data, headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"}, method="POST")  # 所有审批使用明确管理身份
        with urllib.request.urlopen(request, timeout=180) as response:  # 队列可能串行等待，但有明确截止
            result = json.loads(response.read())  # 只读取统一业务外壳
        if result.get("code") != 0:  # 不忽略服务端业务失败
            raise RuntimeError("合成验收请求失败")  # 不把凭证或正文写入异常
        return result["data"]  # 返回本次真实任务结果
    def stage(number):  # 并发接收不同目标，不产生冲突覆盖
        return call("/v1/ingest", {"clientId": "explicit-stress-test", "space": space, "targetPath": f"{prefix}/{number}.md", "baseHash": None, "content": f"# 并发验收 {number}\n\n合成资料，不含用户记忆。\n"})  # 新文件基线必须为空
    with concurrent.futures.ThreadPoolExecutor(max_workers=5) as workers:  # 五个外部请求并发进入服务器
        staged = list(workers.map(stage, range(count)))  # 收集每个暂存编号，任何失败均中止验收
        decisions = [(item["id"], "reject" if number % 5 == 0 else "approve") for number, item in enumerate(staged)]  # 二十次混合人工决定，四次拒绝
        results = list(workers.map(lambda item: call(f"/v1/pending/{item[0]}/{item[1]}", {}), decisions))  # 服务器审批队列必须串行安全落库与提交
    committed = [item for item in results if item["status"] == "COMMITTED"]  # 统计真实提交结果
    rejected = [item for item in results if item["status"] == "REJECTED"]  # 统计不会写正文的拒绝结果
    assert len(committed) + len(rejected) == count  # 不允许丢失或未知状态
    assert len({item["commitHash"] for item in committed}) == len(committed)  # 每个成功文档有独立可追溯提交
    return {"directory": prefix, "submitted": count, "committed": len(committed), "rejected": len(rejected)}  # 仅输出状态统计，不输出 JWT

if __name__ == "__main__":  # 只有显式运行才向网关发请求
    parser = argparse.ArgumentParser(description="仅用于隔离临时vault的并发暂存与审批验收")  # 写清会产生真实合成提交
    parser.add_argument("--base-url", required=True)  # 不能默认连接个人生产网关
    parser.add_argument("--space", default="personal")  # 仍受服务器白名单限制
    parser.add_argument("--count", type=int, default=20)  # 计划要求二十次混合请求
    parser.add_argument("--confirm-test-vault", action="store_true", required=True)  # 用户必须明确声明这是可写测试库
    args = parser.parse_args()  # 解析显式运行意图
    token = os.environ.get("AICE_TEST_JWT", "")  # 从独立变量取得测试会话
    if not token or not 1 <= args.count <= 100:  # 缺少凭证或无界压测都拒绝
        raise SystemExit("需设置AICE_TEST_JWT，count范围1–100")  # 不打印实际凭证
    print(json.dumps(run(args.base_url, token, args.space, args.count), ensure_ascii=False))  # 输出可保存的本次真实计数
