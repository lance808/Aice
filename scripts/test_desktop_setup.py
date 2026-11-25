import importlib.util  # 按固定源码位置加载真实首次配置逻辑。
import json  # 检查生成的无密码配置与控制记录。
import os  # 记录本平台权限处理边界。
from pathlib import Path  # 所有测试只写项目已忽略的运行目录。
import secrets  # 每例随机目录避免覆盖既有测试数据。
import sqlite3  # 检查真实SQLite事务和用户哈希。
import unittest  # 使用标准库测试，不引入生产测试依赖。
from unittest.mock import patch  # 仅在单元测试替换Windows文件权限边界。
ROOT = Path(__file__).resolve().parents[1]  # 不依赖调用者工作目录。
SPEC = importlib.util.spec_from_file_location("desktop_setup_under_test", ROOT / "scripts/desktop_setup.py")  # 固定导入生产辅助入口。
setup = importlib.util.module_from_spec(SPEC)  # 不运行CLI主函数。
SPEC.loader.exec_module(setup)  # 测试真实校验、事务、锁和配置算法。
class DesktopSetupTest(unittest.TestCase):  # 逻辑测试与真实原生权限验收明确分开。
    def setUp(self):  # 每例新根，不访问真实个人账号或配置。
        self.home = ROOT / "runtime/setup-unit-tests" / secrets.token_hex(8)  # 应用根位于项目忽略目录。
        self.home.mkdir(parents=True)  # 不删除其他测试的目录。
        self.payload = {"username": "单元测试", "password": "Unit-test-password-2026", "confirmPassword": "Unit-test-password-2026", "port": 1008}  # 明确合成密码，不用于实际部署。
        self.enterContext(patch.object(setup, "private_file"))  # 单元测试只替换DACL，真实权限已有GUI隔离实测。
    def create(self):  # 复用完整生产初始化入口。
        return setup.setup(self.home, self.payload)  # 实际写SQLite与原子配置文件。
    def test_setup_hashes_password_and_never_returns_secrets(self):  # 密码只存BCrypt，输出与配置都没有明文。
        import bcrypt  # 使用已安装且生产兼容的哈希算法。
        status = self.create()  # 调用真实首次初始化。
        values = setup.read_env(self.home)  # 以生产受限配置解析器读取。
        self.assertEqual(status["port"], 1008)  # 默认外部端口一致。
        self.assertTrue(status["configured"])  # 初始配置已经原子发布。
        self.assertEqual(values["AICE_ADMIN_PASSWORD"], "")  # 不长期保存明文密码。
        self.assertEqual(len(values["AICE_JWT_SECRET"]), 64)  # 独立256位随机内部密钥。
        self.assertNotEqual(values["AICE_JWT_SECRET"], values["AICE_INTERNAL_TOKEN"])  # 两项内部凭证不能相同。
        self.assertNotIn(self.payload["password"], (self.home / ".env").read_text(encoding="utf-8"))  # 文件内容不泄露用户密码。
        self.assertNotIn("SECRET", json.dumps(status))  # 状态接口不返回密钥字段。
        with sqlite3.connect(self.home / "runtime/gateway/app.db") as database:  # 用户只存在于测试库。
            encoded = database.execute("SELECT password_hash FROM user").fetchone()[0]  # 不把哈希输出到日志。
        self.assertTrue(bcrypt.checkpw(self.payload["password"].encode(), encoded.encode()))  # 哈希可以实际验证密码。
    def test_duplicate_setup_never_replaces_user_or_config(self):  # 重复点击或再次启动不能重置用户。
        self.create()  # 首次完成初始化。
        original = (self.home / ".env").read_bytes()  # 保存配置精确字节。
        with self.assertRaises(setup.SafeError): setup.setup(self.home, {**self.payload, "password": "Other-password-2026", "confirmPassword": "Other-password-2026"})  # 第二次初始化必须拒绝。
        self.assertEqual((self.home / ".env").read_bytes(), original)  # 原密钥和配置保持不变。
    def test_username_rules_match_graphical_form(self):  # 图形界面与真实初始化使用同一用户名范围。
        for value in ("admin_1", "图形-测试.2", "管理员"): self.assertEqual(setup.valid_username(value), value)  # 常用中英文和标点账号均可用。
        for value in ("é", "用户 空格", "name$", "name'", "bad\nname"):  # 不允许配置分隔符或界面未声明字符。
            with self.assertRaises(setup.SafeError): setup.valid_username(value)  # 不在前端通过后才产生意外规则差异。
    def test_invalid_inputs_do_not_publish_configuration(self):  # 错误请求不能留下半配置文件。
        for change in ({"port": 8000}, {"port": 0}, {"port": True}, {"port": 65536}, {"username": "bad\nname"}, {"password": "short"}, {"confirmPassword": "mismatch"}, {"password": "界" * 25, "confirmPassword": "界" * 25}):  # 覆盖端口、注入、长度与UTF八边界。
            with self.subTest(change=list(change)), self.assertRaises(setup.SafeError): setup.setup(self.home, {**self.payload, **change})  # 不打印输入值。
        self.assertFalse((self.home / ".env").exists())  # 任一失败不会发布配置。
    def test_port_change_preserves_credentials_and_existing_hash(self):  # 修改服务地址不能重建账号。
        self.create()  # 建立真实测试账号。
        before = setup.read_env(self.home)  # 原随机密钥保留在内存中。
        with sqlite3.connect(self.home / "runtime/gateway/app.db") as database: original = database.execute("SELECT password_hash FROM user").fetchone()[0]  # 保存既有哈希。
        with patch.object(setup, "free_port", return_value=True): result = setup.set_port(self.home, {"port": 1009})  # 仅替换端口占用边界，配置修改仍真实执行。
        self.assertEqual(result["port"], 1009)  # 端口保存为新的数字。
        after = setup.read_env(self.home)  # 核对配置其余秘密没有变化。
        self.assertEqual(after["AICE_JWT_SECRET"], before["AICE_JWT_SECRET"])  # 旧会话签名密钥不变。
        with sqlite3.connect(self.home / "runtime/gateway/app.db") as database: self.assertEqual(database.execute("SELECT password_hash FROM user").fetchone()[0], original)  # 原密码哈希不变。
    def test_failed_permission_write_rolls_back_new_database(self):  # 权限失败不能留半初始化账号。
        with patch.object(setup, "private_file", side_effect=setup.SafeError("permission denied")), self.assertRaises(setup.SafeError): self.create()  # 模拟固定文件权限边界拒绝。
        self.assertFalse((self.home / ".env").exists())  # 未发布配置。
        self.assertFalse((self.home / "runtime/gateway/app.db").exists())  # 本次新建数据库回滚清理。
    def test_existing_user_without_configuration_cannot_reinitialize(self):  # 原库存在但配置丢失时只能恢复原配置。
        path = self.home / "runtime/gateway/app.db"  # 当前测试库固定路径。
        path.parent.mkdir(parents=True)  # 准备单独现有用户场景。
        with sqlite3.connect(path) as database: database.execute(setup.USER_SQL); database.execute("INSERT INTO user(username,password_hash) VALUES('existing','preserved')")  # 不创建任何生产账号。
        with self.assertRaises(setup.SafeError): self.create()  # 初次向导不能覆盖旧数据库用户。
        self.assertEqual(setup.status(self.home)["phase"], "error")  # 状态应明确要求人工恢复配置。
    def test_operation_lock_rejects_concurrent_changes(self):  # 多个exe不能同时创建账号或改端口。
        with setup.operation_lock(self.home):  # 持有真实跨进程兼容文件锁。
            with self.assertRaises(setup.SafeError):  # 同一文件上的第二次非阻塞锁必须拒绝。
                with setup.operation_lock(self.home): pass  # 不执行重复写操作。
    def test_private_atomic_write_restricts_empty_file_before_secrets(self):  # 权限收紧必须早于任何敏感字节写入。
        target = self.home / "private.env"  # 只写隔离测试文件。
        observed = []  # 记录权限函数实际观察的文件内容。
        def restrict(path): observed.append(path.read_bytes())  # 权限处理时临时文件必须还是空文件。
        with patch.object(setup, "private_file", side_effect=restrict): setup.atomic_write(target, b"synthetic-secret", private=True)  # 真实原子发布仅替换权限调用边界。
        self.assertEqual(observed, [b""])  # 阻止凭证写入到继承的宽权限文件。
        self.assertEqual(target.read_bytes(), b"synthetic-secret")  # 完成权限收紧后正文才发布。
    def test_malformed_configuration_fails_closed(self):  # 损坏配置不能被解释执行或当首次使用覆盖。
        self.create()  # 先创建完整有效配置。
        with (self.home / ".env").open("a", encoding="utf-8") as output: output.write("AICE_GATEWAY_PORT=1009\n")  # 注入重复配置键。
        with self.assertRaises(setup.SafeError): setup.read_env(self.home)  # 不悄悄选择最后一个值。
if __name__ == "__main__":  # 只在显式运行时执行隔离逻辑测试。
    unittest.main()  # 权限和真实原生链路由eval_first_run另行验收。
