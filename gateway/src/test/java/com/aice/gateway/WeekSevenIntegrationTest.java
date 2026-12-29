package com.aice.gateway; // 第七周真实鉴权、SQLite和临时Git仓库集成验收
import com.aice.gateway.audit.AuditService; // 等待审计后台队列完成
import com.aice.gateway.auth.JwtUtil; // 为数据库中独立用户签发真实JWT
import com.aice.gateway.auth.PasswordService; // 使用真实密码哈希准备用户
import com.aice.gateway.db.UserMapper; // 在隔离SQLite中创建独立owner
import com.aice.gateway.ingest.DocumentService; // 验证Git成功而元数据失败后的恢复路径
import com.aice.gateway.ingest.MemoryCommitted; // 检查提交成功后的索引事件
import com.fasterxml.jackson.databind.JsonNode; // 解析真实统一响应外壳
import com.fasterxml.jackson.databind.ObjectMapper; // 采用应用JSON契约编码请求
import java.io.IOException; // 明确处理测试目录与Git失败
import java.nio.charset.StandardCharsets; // 精确验证中文Markdown内容
import java.nio.file.Files; // 所有文件均位于临时vault
import java.nio.file.Path; // 使用隔离测试路径
import java.security.MessageDigest; // 独立计算冲突基线摘要
import java.util.ArrayList; // 组合并发请求与路径攻击样本
import java.util.HexFormat; // 独立输出SHA256摘要
import java.util.LinkedHashMap; // 构造包含空baseHash的请求
import java.util.List; // 收集并发审批结果
import java.util.Map; // 构建有限JSON请求
import java.util.UUID; // 为每个测试分配不重叠目标路径
import java.util.concurrent.Callable; // 定义并发真实HTTP任务
import java.util.concurrent.ExecutorService; // 在测试结束时关闭并发线程
import java.util.concurrent.Executors; // 并行发起多个审批请求
import java.util.concurrent.CompletableFuture; // 收集全部并发请求且不因测试截止取消真实审批
import java.util.concurrent.CompletionException; // 将真实HTTP任务异常保留到全部结果收齐之后
import java.util.concurrent.TimeUnit; // 给并发测试设置合理截止
import org.junit.jupiter.api.BeforeEach; // 每个用例独立owner与目标路径
import org.junit.jupiter.api.Test; // 声明真实集成测试
import org.junit.jupiter.api.parallel.Execution; // 共享测试Git仓库的用例顺序执行
import org.junit.jupiter.api.parallel.ExecutionMode; // 阻止JUnit同时执行多个仓库修改用例
import org.springframework.beans.factory.annotation.Autowired; // 注入真实应用组件
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc; // 完整运行MVC认证链路
import org.springframework.boot.test.context.SpringBootTest; // 使用真实Boot和SQLite环境
import org.springframework.jdbc.core.JdbcTemplate; // 直接检查真实元数据与审计记录
import org.springframework.test.context.DynamicPropertyRegistry; // 将配置绑定到临时Git仓库
import org.springframework.test.context.DynamicPropertySource; // 在容器初始化前准备隔离环境
import org.springframework.context.ApplicationListener; // 注册能捕获提交线程事件的显式监听器
import org.springframework.context.ApplicationEvent; // 使用通用事件类型避免lambda泛型擦除误接收其他事件
import org.springframework.context.PayloadApplicationEvent; // 解包record形式的Spring业务事件
import org.springframework.context.event.ApplicationEventMulticaster; // 在测试结束时移除显式事件监听器
import java.util.concurrent.ConcurrentLinkedQueue; // 跨提交线程安全捕获事件
import org.springframework.test.web.servlet.MockMvc; // 测试真实控制器而不启动额外网络端口
import org.springframework.test.web.servlet.MvcResult; // 同时检查HTTP状态和响应体
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder; // 构建JWT与Key请求
import static org.assertj.core.api.Assertions.assertThat; // 引入集合和内容断言
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get; // 构建人工审阅GET请求
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post; // 构建stage与approve请求
@SpringBootTest(properties = {"aice.jwt.secret=week-seven-test-secret-more-than-32-bytes-long", "aice.bootstrap.username=admin", "aice.bootstrap.password=testpassword", "aice.spaces.personal=个人", "aice.spaces.other=其他", "aice.api-key.rate-limit.capacity=1000", "aice.api-key.rate-limit.refill-per-second=1000", "logging.level.com.aice.gateway.ingest.GitExecutor=DEBUG"}) // 测试显式开启安全Git耗时诊断且生产默认不刷屏
@AutoConfigureMockMvc // 保留真实JWT、Key、owner与异常转换
@Execution(ExecutionMode.SAME_THREAD) // 仓库清理和钩子故障注入按用例顺序运行
class WeekSevenIntegrationTest { // 测试不访问真实memory-vault也不修改共享target
    private static final Path TEMP = temporary(); // 所有DB和Git测试都在操作系统临时目录
    private static final Path VAULT = TEMP.resolve("vault"); // 每次测试上下文具有独占Git真相源
    private static final Path DB = TEMP.resolve("gateway.db"); // 测试SQLite不依赖真实数据
    @Autowired MockMvc mvc; // 运行真实HTTP处理链路
    @Autowired ObjectMapper json; // 使用应用JSON编解码
    @Autowired JdbcTemplate jdbc; // 验证真实数据库状态机
    @Autowired UserMapper users; // 准备持久化owner
    @Autowired JwtUtil jwt; // 签发真实JWT
    @Autowired PasswordService passwords; // 避免保存明文密码
    @Autowired AuditService audit; // 给审计检查建立确定性屏障
    @Autowired ApplicationEventMulticaster events; // 显式捕获其他线程发出的提交后事件
    private String token; // 当前owner的JWT
    private long owner; // 当前用例独立owner编号
    private String prefix; // 当前用例独立目标目录
    private static Path temporary() { // 初始化失败必须明确中止测试
        try { // 系统临时位置不会接触真实vault
            return Files.createTempDirectory("aice-week-seven-").toAbsolutePath(); // 每次运行随机隔离目录
        } catch (IOException error) { // 不用真实树作为临时目录的降级方案
            throw new ExceptionInInitializerError(error); // 明确报告测试环境准备失败
        } // 结束初始化错误处理
    } // 结束临时目录创建
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) throws Exception { // 在空间解析器读取配置之前准备Git仓库
        Files.createDirectories(VAULT.resolve("个人")); // 允许空间必须实际存在
        Files.createDirectories(VAULT.resolve("其他")); // 保留跨空间权限测试目标
        git("init"); // 所有Git提交仅对当前临时vault执行
        git("config", "user.name", "Aice Test"); // 临时仓库明确配置验收身份
        git("config", "user.email", "aice-test@localhost"); // 不修改用户global配置
        git("config", "core.quotePath", "false"); // 中文目标路径在验证输出中保持原文
        Files.writeString(VAULT.resolve(".gitignore"), "pending/\nconflicts/\n.index/\n", StandardCharsets.UTF_8); // 内部JSON与派生索引不得进入提交
        git("add", "--", ".gitignore"); // 初始化只提交临时忽略规则
        git("commit", "-m", "Initialize temporary vault"); // 后续精确检查审批只增加一个提交
        registry.add("aice.db.path", () -> DB.toString()); // 绑定隔离SQLite数据库
        registry.add("aice.vault.path", () -> VAULT.toString()); // 绑定隔离Git vault
    } // 结束动态测试配置
    @BeforeEach void isolate() throws Exception { // 每个测试独立owner与文件路径
        String username = "week-seven-" + UUID.randomUUID(); // 用户名不会与其他测试冲突
        users.insert(username, passwords.hash("testpassword")); // 保存真实密码哈希
        owner = users.findByUsername(username).orElseThrow().id(); // 获取真实数据库用户编号
        token = jwt.createToken(owner); // JWT只能对应现存用户
        prefix = "case-" + UUID.randomUUID(); // 不同用例不共享目标文件
        assertThat(git("status", "--porcelain=v1")).isBlank(); // 前一用例必须保留干净仓库
    } // 结束每用例隔离
    @Test void deleteApprovalRemovesFileAndUpdatesIndex() throws Exception { // 审批 DELETE 暂存必须真正删除文件并提交索引
        String target = prefix + "/delete-me.md";
        String content = "# 待删除\n\n这是一份删除测试正文。\n";
        JsonNode created = stage(target, null, content, 201);
        approve(created.path("id").asText(), 200);
        assertThat(Files.isRegularFile(file(target))).isTrue();
        JsonNode stagedDelete = call(auth(post("/v1/ingest")).content(json.writeValueAsString(Map.of(
                "clientId", "week-seven-client", "space", "personal", "targetPath", target,
                "baseHash", sha(content), "content", content, "operation", "DELETE"))), 201);
        assertThat(stagedDelete.path("status").asText()).isEqualTo("STAGED"); // 删除请求不因内容与现有正文相同被去重
        int before = commits();
        JsonNode approved = approve(stagedDelete.path("id").asText(), 200);
        assertThat(approved.path("status").asText()).isEqualTo("COMMITTED");
        assertThat(Files.exists(file(target))).isFalse(); // 删除审批后目标文件消失
        assertThat(commits()).isEqualTo(before + 1); // 删除与目录索引只形成一个提交
        assertThat(git("show", "--pretty=", "--name-status", "HEAD")).contains("delete-me.md");
        assertThat(Files.readString(VAULT.resolve("个人").resolve(prefix).resolve("index.md"), StandardCharsets.UTF_8)).doesNotContain("delete-me.md");
    }

    @Test void stageDoesNotTouchSourceAndApproveMakesExactlyOneCommit() throws Exception { // 验证人工审阅之前不修改真相源
        String target = prefix + "/note.md"; // 当前用户独立新文档
        String content = "# 人工确认\n\n正文只在审批后写入。\n"; // 一个一级标题的有效Markdown
        int count = commits(); // 保存审批前Git历史长度
        JsonNode staged = stage(target, null, content, 201); // 仅暂存不执行Git提交
        String id = staged.path("id").asText(); // id必须来自服务器响应
        assertThat(UUID.fromString(id).toString()).isEqualTo(id); // 编号是规范服务器UUID
        assertThat(staged.path("status").asText()).isEqualTo("STAGED"); // 初始状态固定待人工确认
        assertThat(Files.exists(file(target))).isFalse(); // stage不创建用户Markdown
        assertThat(commits()).isEqualTo(count); // stage不产生任何Git提交
        assertThat(Files.isRegularFile(VAULT.resolve("pending").resolve(id + ".json"))).isTrue(); // 候选正文独立JSON原子落盘
        assertThat(jdbc.queryForObject("SELECT content_hash FROM staged_ingest WHERE id=?", String.class, id)).isEqualTo(sha(content)); // DB只记录可信正文摘要
        JsonNode detail = call(auth(get("/v1/pending/" + id)), 200); // 审批前可查看前后正文
        assertThat(detail.path("beforeContent").asText()).isEmpty(); // 新文件前文为空
        assertThat(detail.path("afterContent").asText()).isEqualTo(content); // 候选正文经过磁盘与DB核验展示
        assertThat(detail.path("diff").path("after").isArray()).isTrue(); // 主UI获得行级前后diff数据
        ConcurrentLinkedQueue<MemoryCommitted> captured = new ConcurrentLinkedQueue<>(); // 显式队列不依赖测试线程本地事件记录
        ApplicationListener<ApplicationEvent> listener = event -> { // 在真实提交线程捕获Spring包装事件
            if (event instanceof PayloadApplicationEvent<?> payload && payload.getPayload() instanceof MemoryCommitted memory) { // 只记录本模块公开的提交成功事件
                captured.add(memory); // 跨线程保存完整空间与目标信息
            } // 结束业务事件筛选
        }; // 结束事件监听器定义
        events.addApplicationListener(listener); // 审批前注册独立可移除监听器
        JsonNode approved; // 所有正常断言使用实际审批结果
        try { // 事件监听器无论审批成功与否都必须移除
            approved = approve(id, 200); // 唯一人工审批触发提交
        } finally { // 不让测试监听器影响后续故障用例
            events.removeApplicationListener(listener); // 移除本测试显式注册的监听器
        } // 结束临时事件监听
        assertThat(approved.path("status").asText()).isEqualTo("COMMITTED"); // Git成功才终结为已提交
        assertThat(approved.path("docId").asLong()).isEqualTo(staged.path("docId").asLong()); // 暂存与提交保持稳定文档编号
        assertThat(approved.path("commitHash").asText()).isEqualTo(git("rev-parse", "HEAD").trim()); // 返回真实生效Git编号
        assertThat(Files.readString(file(target))).isEqualTo(content); // 精确保持中文正文和换行
        assertThat(commits()).isEqualTo(count + 1); // 单次审批只创建一个Git提交
        String changed = git("show", "--pretty=", "--name-only", "HEAD"); // 正文与自动维护的目录索引随同一个提交落盘
        assertThat(changed).contains("个人/" + target, "个人/" + prefix + "/index.md", "个人/index.md").doesNotContain("pending/", ".index/"); // 不提交暂存正文和内部缓存
        assertThat(Files.readString(VAULT.resolve("个人").resolve(prefix).resolve("index.md"), StandardCharsets.UTF_8)).contains("note.md"); // 所在目录索引在同一提交中已更新
        assertThat(captured.stream().anyMatch(event -> event.space().equals("personal") && event.targetPath().equals(target))).isTrue(); // 提供增量索引公共事件
        barrier(); // 确保审批与stage审计实际落库
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ingest_log WHERE user_id=? AND operation='approve' AND status=200", Integer.class, owner)).isEqualTo(1); // 审批成功留下真实审计
    } // 结束基本人工审批链路验收
    @Test void fiveConcurrentApprovalsAreSerializedIntoFiveCommits() throws Exception { // 同一服务跨所有请求串行执行Git
        List<String> ids = new ArrayList<>(); // 保存五个服务器分配编号
        for (int i = 0; i < 5; i++) { // 准备相互独立目标
            ids.add(stage(prefix + "/n" + i + ".md", null, "# 标题" + i + "\n内容" + i + "\n", 201).path("id").asText()); // stage仅写被忽略的pending
        } // 结束五条准备
        int count = commits(); // 仅统计审批导致的新提交
        List<JsonNode> results = parallel(ids.stream().<Callable<JsonNode>>map(id -> () -> approve(id, 200)).toList()); // 同时发出真实审批请求
        assertThat(results).allSatisfy(result -> assertThat(result.path("status").asText()).isEqualTo("COMMITTED")); // 并发不得丢失或伪造失败
        assertThat(commits()).isEqualTo(count + 5); // 每个审批恰好一个提交
        assertThat(results.stream().map(result -> result.path("commitHash").asText()).distinct().count()).isEqualTo(5); // 每条任务返回自己的唯一提交
        for (int i = 0; i < 5; i++) { // 验证每个目标精确存在
            assertThat(Files.readString(file(prefix + "/n" + i + ".md"))).contains("内容" + i); // 串行Git没有覆盖其他目标
        } // 结束目标检查
        assertThat(git("status", "--porcelain=v1")).isBlank(); // 批量审批后工作树干净
    } // 结束五并发验收
    @Test void twentyMixedRequestsPreserveDirtyUserFileAndLoseNoTasks() throws Exception { // 混合审批和拒绝不得吸收外部dirty内容
        List<String> ids = new ArrayList<>(); // 本轮二十个待审任务
        for (int i = 0; i < 20; i++) { // 所有任务预先落盘
            ids.add(stage(prefix + "/mixed" + i + ".md", null, "# 混合" + i + "\n", 201).path("id").asText()); // 每项对应独立Markdown目标
        } // 结束二十任务准备
        Path dirty = VAULT.resolve("user-dirty.txt"); // 模拟真实用户未跟踪编辑
        Files.writeString(dirty, "用户不能丢失的脏文件\n"); // 故意保持未提交状态
        int count = commits(); // dirty存在期间不能创建审批提交
        List<Callable<JsonNode>> tasks = new ArrayList<>(); // 一半审批一半人工拒绝
        for (int i = 0; i < 20; i++) { // 构造混合真实HTTP请求
            String id = ids.get(i); // 每个请求捕获独立编号
            boolean approval = i % 2 == 0; // 十条审批十条拒绝
            tasks.add(() -> approval ? approve(id, 500) : call(auth(post("/v1/pending/" + id + "/reject")), 200)); // dirty导致审批ERROR但拒绝仍可成功
        } // 结束混合任务构建
        try { // 用finally确保故障断言失败也不污染后续测试
            parallel(tasks); // 同时发出二十个管理请求
            assertThat(Files.readString(dirty)).isEqualTo("用户不能丢失的脏文件\n"); // 外部用户内容精确保留
            assertThat(commits()).isEqualTo(count); // 不把dirty文件混入任何提交
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staged_ingest WHERE user_id=? AND status='ERROR'", Integer.class, owner)).isEqualTo(10); // 每个受阻审批都有明确终结状态
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staged_ingest WHERE user_id=? AND status='REJECTED'", Integer.class, owner)).isEqualTo(10); // 每个拒绝都没有丢失
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staged_ingest WHERE user_id=?", Integer.class, owner)).isEqualTo(20); // 二十个任务完整保留
            assertThat(Files.exists(file(prefix + "/mixed0.md"))).isFalse(); // dirty拒绝发生在写正文之前
        } finally { // 仅删除本测试明确创建的绝对dirty路径
            Files.deleteIfExists(dirty); // 不执行任何hard reset或clean
        } // 结束dirty文件清理
    } // 结束二十混合并发验收
    @Test void twentyMixedCleanRequestsCommitAndRejectWithoutLosingAnyDocument() throws Exception { // 干净库中二十混合请求完成真实提交和拒绝
        List<String> ids = new ArrayList<>(); // 保存二十个独立待审任务
        for (int i = 0; i < 20; i++) { // 批量准备候选正文
            ids.add(stage(prefix + "/clean" + i + ".md", null, "# 干净并发" + i + "\n", 201).path("id").asText()); // 每项都具有服务器编号和稳定文档
        } // 结束混合任务暂存
        int count = commits(); // 精确记录本轮提交增量
        List<Callable<JsonNode>> tasks = new ArrayList<>(); // 审批和拒绝并发进入统一队列
        for (int i = 0; i < 20; i++) { // 十项提交十项拒绝
            String id = ids.get(i); // 独立捕获UUID
            boolean approval = i % 2 == 0; // 交错的决策顺序
            tasks.add(() -> approval ? approve(id, 200) : call(auth(post("/v1/pending/" + id + "/reject")), 200)); // 所有真实HTTP请求都应成功
        } // 结束请求构建
        parallel(tasks); // 并发发送全部二十项
        assertThat(commits()).isEqualTo(count + 10); // 仅被人工批准的十个任务产生提交
        for (int i = 0; i < 20; i++) { // 不遗漏任何结果目标
            assertThat(Files.exists(file(prefix + "/clean" + i + ".md"))).isEqualTo(i % 2 == 0); // 批准正文存在且拒绝正文从未写入
        } // 结束逐项目标检查
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staged_ingest WHERE user_id=? AND status='COMMITTED'", Integer.class, owner)).isEqualTo(10); // 成功状态完整落库
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staged_ingest WHERE user_id=? AND status='REJECTED'", Integer.class, owner)).isEqualTo(10); // 拒绝状态完整落库
        assertThat(git("status", "--porcelain=v1")).isBlank(); // 串行提交没有遗留任何dirty目标
    } // 结束二十混合成功验收
    @Test void conflictKeepsOriginalAndReturns409IncludingMissingExistingBase() throws Exception { // 已有文件必须提供精确baseHash
        String target = prefix + "/conflict.md"; // 独立冲突目标
        JsonNode initial = stage(target, null, "# 原文\n", 201); // 准备已提交真相源
        approve(initial.path("id").asText(), 200); // 第一次人工确认成功
        int count = commits(); // 后续冲突不应增加历史
        for (String base : List.of("", "0".repeat(64))) { // 缺失已有文件基线和错误摘要都禁止覆盖
            String id = stage(target, base, "# 不得覆盖\n", 201).path("id").asText(); // 暂存阶段允许人工查看冲突候选
            approve(id, 409); // 审批时基线不一致明确409
            assertThat(Files.readString(file(target))).isEqualTo("# 原文\n"); // 原始真相保持不变
            assertThat(Files.exists(VAULT.resolve("conflicts").resolve(id + ".json"))).isTrue(); // 独立冲突记录已原子落盘
            assertThat(call(auth(get("/v1/pending/" + id)), 200).path("status").asText()).isEqualTo("CONFLICT"); // owner可查询冲突详情
        } // 结束所有冲突基线检查
        assertThat(commits()).isEqualTo(count); // 冲突不创建Git提交
    } // 结束冲突验收
    @Test void traverseHiddenAbsoluteAndDoubleHeadingAreRejected() throws Exception { // 路径与内容规则在写入pending之前生效
        for (String target : List.of("../escape.md", "/escape.md", "C:/escape.md", "a\\escape.md", ".secret/a.md", "a/../b.md", "pending/a.md", "a/conflicts/x.md", "a//b.md", "a.txt")) { // 同时覆盖Windows与POSIX攻击形式
            stage(target, null, "# 有效正文\n", 400); // 非法路径不能进入后续人工审批
        } // 结束路径样本
        stage(prefix + "/double.md", null, "# 一级\n# 第二个一级\n", 400); // 两个真实一级标题禁止保存
        stage(prefix + "/_index.md", null, "# 没有元数据\n", 400); // 索引缺少frontmatter禁止保存
        String valid = "---\nsummary: 测试目录\ntags: [测试]\nlast_updated: 2026-11-23\n---\n# 目录\n```md\n# 代码中的一级标题\n```\n"; // 围栏内标题不能计为第二个一级标题
        stage(prefix + "/_index.md", null, valid, 201); // 合法索引和代码围栏允许暂存
    } // 结束路径与Markdown规则验收
    @Test void keyCanStageButCannotApproveAndOtherOwnerSees404() throws Exception { // 外部write权限不包含人工审阅权限
        JsonNode key = call(auth(post("/v1/api-keys")).content(json.writeValueAsString(Map.of("scope", "write", "space", "personal"))), 201); // 通过真实JWT创建Key且遵循既有创建状态
        String raw = key.path("key").asText(); // 仅用于本轮认证请求
        String request = json.writeValueAsString(body(prefix + "/key.md", null, "# 外部提议\n")); // 正文不含客户端可指定id
        String id = call(post("/v1/ingest").header("X-API-Key", raw).contentType("application/json").content(request), 201).path("id").asText(); // write Key允许创建STAGED
        call(post("/v1/pending/" + id + "/approve").header("X-API-Key", raw), 403); // APIKey不允许批准自己的提议
        call(get("/v1/pending/" + id).header("X-API-Key", raw), 403); // APIKey不可查看人工审阅正文
        String name = "other-" + UUID.randomUUID(); // 准备另一个真实owner
        users.insert(name, passwords.hash("testpassword")); // 不伪造请求上下文
        String other = jwt.createToken(users.findByUsername(name).orElseThrow().id()); // 另一个真实用户的JWT
        call(get("/v1/pending/" + id).header("Authorization", "Bearer " + other), 404); // 所有权不符统一隐藏404
        call(post("/v1/pending/" + id + "/approve").header("Authorization", "Bearer " + other), 404); // 不能通过审批差异探测其他用户资源
        JsonNode listed = call(auth(get("/v1/pending")), 200); // 当前owner列表只包含自己记录
        assertThat(listed.findValuesAsText("id")).contains(id); // owner可发现自己的暂存任务
    } // 结束Key与owner边界验收
    @Test void gitHookFailureRestoresOriginalAndUnstagesOnlyOwnTarget() throws Exception { // 用Git自身钩子制造真实提交失败
        String target = prefix + "/rollback.md"; // 已有目标用于验证精确原文恢复
        approve(stage(target, null, "# 提交前原文\n", 201).path("id").asText(), 200); // 准备已提交基线
        String id = stage(target, sha("# 提交前原文\n"), "# 本次失败正文\n", 201).path("id").asText(); // 使用合法baseHash确保错误来自Git
        Path hook = VAULT.resolve(".git/hooks/pre-commit"); // 仅对临时仓库注入测试钩子
        Files.writeString(hook, "#!/bin/sh\nexit 1\n", StandardCharsets.UTF_8); // Git for Windows也支持标准钩子脚本
        hook.toFile().setExecutable(true); // 类Unix测试环境必须给钩子执行权限
        int count = commits(); // Git失败后历史不应增加
        try { // 删除故障钩子必须在所有断言之后执行
            approve(id, 500); // 提交失败返回明确服务器错误
            assertThat(Files.readString(file(target))).isEqualTo("# 提交前原文\n"); // 原文精确恢复
            assertThat(git("diff", "--cached", "--name-only")).isBlank(); // 撤销本次目标staging
            assertThat(git("status", "--porcelain=v1")).isBlank(); // 不遗留失败正文变更
            assertThat(commits()).isEqualTo(count); // 失败不会产生半成功Git历史
            assertThat(jdbc.queryForObject("SELECT status FROM staged_ingest WHERE id=?", String.class, id)).isEqualTo("ERROR"); // 数据库可观察Git失败状态
        } finally { // 仅清理本测试已创建的钩子绝对路径
            Files.deleteIfExists(hook); // 不触碰任何真实仓库钩子
        } // 结束故障注入清理
    } // 结束Git失败补偿验收
    @Test void dedupSamePathUsesStableDocButDifferentPathRemainsIndependent() throws Exception { // 去重边界必须避免错误的文档目标
        String target = prefix + "/same.md"; // 同一路径保持稳定docId
        String content = "# 完全相同\n"; // 两个路径可以拥有相同正文
        JsonNode initial = stage(target, null, content, 201); // 首次stage创建文档编号
        approve(initial.path("id").asText(), 200); // 首次正文由人工提交
        int count = commits(); // 相同内容请求不得创建重复提交
        JsonNode duplicate = stage(target, sha(content), content, 201); // 同路径同hash且实际正文相符即去重
        assertThat(duplicate.path("status").asText()).isEqualTo("DEDUPLICATED"); // 去重明确区别于STAGED
        assertThat(duplicate.path("docId").asLong()).isEqualTo(initial.path("docId").asLong()); // 同路径返回已有稳定编号
        JsonNode different = stage(prefix + "/different.md", null, content, 201); // 相同内容但不同路径仍独立审阅
        assertThat(different.path("status").asText()).isEqualTo("STAGED"); // 不跨路径误返回已有文档
        assertThat(different.path("docId").asLong()).isNotEqualTo(initial.path("docId").asLong()); // 新路径拥有正确目标元数据
        assertThat(commits()).isEqualTo(count); // 去重和新暂存均不提交正文
    } // 结束去重策略验收
    @Test void illegalStateTransitionsReturn409AndAreAudited() throws Exception { // REJECTED终结后不可再审批或拒绝
        String id = stage(prefix + "/reject.md", null, "# 拒绝的提议\n", 201).path("id").asText(); // 准备可拒绝记录
        call(auth(post("/v1/pending/" + id + "/reject")), 200); // 人工拒绝第一次成功
        approve(id, 409); // 已拒绝任务不能重新批准
        call(auth(post("/v1/pending/" + id + "/reject")), 409); // 重复拒绝同样是非法流转
        barrier(); // 等待失败审计实际落库
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ingest_log WHERE user_id=? AND status=409", Integer.class, owner)).isEqualTo(2); // 非法状态两次都不能吞掉审计
        assertThat(jdbc.queryForObject("SELECT status FROM staged_ingest WHERE id=?", String.class, id)).isEqualTo("REJECTED"); // 非法操作不覆盖原有终态
    } // 结束状态机审计验收
    @Test void tamperedPendingContentCannotBecomeMarkdown() throws Exception { // 文件系统JSON不是可信授权数据源
        String target = prefix + "/tamper.md"; // 独立篡改目标
        String id = stage(target, null, "# 原始候选\n", 201).path("id").asText(); // 创建可信DB摘要
        Path pending = VAULT.resolve("pending").resolve(id + ".json"); // 只篡改当前测试生成的UUID记录
        var payload = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(Files.readString(pending)); // 保留其他元数据以单独验证contentHash绑定
        payload.put("content", "# 磁盘注入正文\n"); // 攻击者修改正文但无法修改数据库可信摘要
        Files.writeString(pending, json.writeValueAsString(payload)); // 覆盖仅测试临时pending文件
        call(auth(get("/v1/pending/" + id)), 409); // 详情不得展示篡改正文为可信候选
        approve(id, 500); // 审批禁止写入不符数据库的JSON
        assertThat(Files.exists(file(target))).isFalse(); // 篡改正文永远不进入Markdown真相源
        assertThat(jdbc.queryForObject("SELECT status FROM staged_ingest WHERE id=?", String.class, id)).isEqualTo("ERROR"); // 数据库保留可观察失败状态
    } // 结束暂存完整性验收
    @Test void indexListenerFailurePreservesGitSuccessAndRecordsRetry() throws Exception { // 索引钩子故障不能伪装成正文提交失败
        String target = prefix + "/index-retry.md"; // 独立索引失败目标
        String id = stage(target, null, "# 正文成功索引待重试\n", 201).path("id").asText(); // 正文和数据库暂存正常完成
        ApplicationListener<ApplicationEvent> listener = event -> { // 只对本用例目标注入同步索引失败
            if (event instanceof PayloadApplicationEvent<?> payload && payload.getPayload() instanceof MemoryCommitted memory && memory.targetPath().equals(target)) { // 避免影响其他任务
                throw new IllegalStateException("test index listener failure"); // 模拟主代理同步增量索引调用失败
            } // 结束故障目标筛选
        }; // 结束临时监听器定义
        int count = commits(); // 即使索引失败仍应存在唯一Git提交
        events.addApplicationListener(listener); // 在审批前接入同步故障监听器
        try { // 故障监听器必须在用例结束时移除
            JsonNode approved = approve(id, 200); // 人工界面仍收到正文COMMITTED成功
            assertThat(approved.path("status").asText()).isEqualTo("COMMITTED"); // 不把索引失败改写成Git错误
            assertThat(approved.path("indexRetryRequired").asBoolean()).isTrue(); // 响应明确提示索引待恢复
            assertThat(commits()).isEqualTo(count + 1); // Git提交恰好生效一次
            assertThat(Files.readString(file(target))).isEqualTo("# 正文成功索引待重试\n"); // 正文不能被索引异常回滚
            assertThat(jdbc.queryForObject("SELECT error_message FROM staged_ingest WHERE id=?", String.class, id)).isEqualTo("INDEX_RETRY_REQUIRED"); // 主代理可扫描持久化重试状态
        } finally { // 不保留故障监听器到其他测试
            events.removeApplicationListener(listener); // 仅移除本测试注册的监听器
        } // 结束索引故障清理
    } // 结束索引失败不掩盖Git成功验收
    @Test void successfulGitCommitSurvivesDatabaseFailureAndExplicitApprovalRecoversMetadata() throws Exception { // Git与SQLite非原子边界必须保留已生效提交
        String target = prefix + "/recover.md"; // 独立恢复目标
        String content = "# 已生效提交不能回滚\n"; // 用Git对象摘要验证恢复证据
        String id = stage(target, null, content, 201).path("id").asText(); // 先让暂存元数据和JSON正常落盘
        int count = commits(); // 恢复前后只允许一次真实Git提交
        String trigger = "fail_commit_" + id.replace("-", ""); // 触发器标识仅来自服务器UUID
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE UPDATE OF status ON staged_ingest WHEN NEW.id='" + id + "' AND NEW.status='COMMITTED' BEGIN SELECT RAISE(ABORT,'test metadata failure'); END"); // 仅故障注入临时数据库的本条元数据终结
        try { // 故障触发器必须明确移除
            JsonNode response = approve(id, 200); // Git成功不能因为DB失败而返回伪Git失败
            assertThat(response.path("status").asText()).isEqualTo("COMMITTED"); // 向人工确认Git已经生效
            assertThat(response.path("metadataPending").asBoolean()).isTrue(); // 明确公开元数据待恢复状态
            assertThat(Files.readString(file(target))).isEqualTo(content); // 绝不能回滚已提交正文
            assertThat(commits()).isEqualTo(count + 1); // 首次审批已产生唯一提交
            assertThat(jdbc.queryForObject("SELECT status FROM staged_ingest WHERE id=?", String.class, id)).isEqualTo("STAGED"); // 数据库失败保留可再次人工恢复状态
        } finally { // 只移除本测试显式创建的临时触发器
            jdbc.execute("DROP TRIGGER " + trigger); // 不改变生产schema契约
        } // 结束故障注入清理
        JsonNode recovered = approve(id, 200); // 再次显式人工审批仅恢复元数据
        assertThat(recovered.path("status").asText()).isEqualTo("COMMITTED"); // Git证据验证后终结数据库状态
        assertThat(recovered.path("metadataPending").asBoolean()).isFalse(); // 恢复成功消除待同步信号
        assertThat(commits()).isEqualTo(count + 1); // 不重写正文且不创建第二次提交
        assertThat(jdbc.queryForObject("SELECT status FROM staged_ingest WHERE id=?", String.class, id)).isEqualTo("COMMITTED"); // 元数据与既有Git结果最终一致
    } // 结束Git成功数据库失败恢复验收
    private Map<String, Object> body(String target, String base, String content) { // 组合允许空baseHash的有限请求对象
        Map<String, Object> value = new LinkedHashMap<>(); // Map.of不允许空基线
        value.put("clientId", "week-seven-client"); // 固定非秘密来源标识
        value.put("space", "personal"); // 只使用测试配置空间
        value.put("targetPath", target); // 空间内目标路径
        value.put("baseHash", base); // 新文件使用明确空基线
        value.put("content", content); // 原始候选正文
        return value; // 交给应用JSON编码器
    } // 结束请求正文构造
    private JsonNode stage(String target, String base, String content, int status) throws Exception { // 所有暂存通过真实认证控制器
        return call(auth(post("/v1/ingest")).content(json.writeValueAsString(body(target, base, content))), status); // 不直接调用Service绕过HTTP边界
    } // 结束stage请求辅助
    private JsonNode approve(String id, int status) throws Exception { // 审批只由当前JWT调用
        return call(auth(post("/v1/pending/" + id + "/approve")), status); // 控制器必须等待串行提交结果
    } // 结束审批请求辅助
    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request) { // 为真实MVC链路附带JWT
        return request.header("Authorization", "Bearer " + token).contentType("application/json"); // 不伪造UserContext属性
    } // 结束认证请求构建
    private JsonNode call(MockHttpServletRequestBuilder request, int expected) throws Exception { // 同时验证状态与统一外壳
        MvcResult result = mvc.perform(request).andReturn(); // 运行真实控制器、拦截器与异常处理器
        assertThat(result.getResponse().getStatus()).as("HTTP响应=%s", result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(expected); // 错误时输出有限测试响应便于定位
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data"); // 成功返回业务对象而失败使用缺失节点
    } // 结束HTTP响应辅助
    private static Path file(String target) { // 测试目标仅解析到隔离个人空间
        return VAULT.resolve("个人").resolve(target); // 不引用真实memory-vault
    } // 结束测试文件路径
    private static String sha(String content) throws Exception { // 测试独立实现摘要以防镜像实现错误
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8))); // 与Git文件实际字节比较
    } // 结束测试SHA256
    private static int commits() throws Exception { // 精确计数临时Git库历史
        return Integer.parseInt(git("rev-list", "--count", "HEAD").trim()); // 不依赖运行顺序的固定历史长度
    } // 结束提交数读取
    private static String git(String... arguments) throws Exception { // 测试只允许操作静态临时vault根目录
        List<String> command = new ArrayList<>(List.of("git", "-C", VAULT.toString())); // 不通过shell执行Git
        command.addAll(List.of(arguments)); // 调用位置仅包含测试固定参数
        Path output = Files.createTempFile(TEMP, "git-output-", ".txt"); // 避免管道阻塞且不污染vault工作树
        Process process = null; // 出错时也可停止本次测试子进程
        try { // 所有输出文件在命令结束后清理
            process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start(); // 直接执行固定Git程序
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue(); // 不允许测试无限等待Git
            String value = Files.readString(output, StandardCharsets.UTF_8); // 读取有限测试命令输出
            assertThat(process.exitValue()).as("Git结果=%s", value).isZero(); // 初始化或验证失败必须明确中止
            return value; // 交给各测试做精确历史与路径断言
        } finally { // 不留活动Git或输出文件
            if (process != null && process.isAlive()) { // 处理命令超时
                process.destroyForcibly(); // 停止仍活跃的测试进程
            } // 结束进程清理
            Files.deleteIfExists(output); // 删除本次已确认创建的测试输出文件
        } // 结束Git辅助清理
    } // 结束测试Git执行
    private static List<JsonNode> parallel(List<Callable<JsonNode>> tasks) throws Exception { // 每次并发批次显式回收线程
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size()); // 保证所有请求可以同时进入控制器
        try { // 必须收集每一个并发任务的结果
            List<CompletableFuture<JsonNode>> futures = tasks.stream().map(task -> CompletableFuture.supplyAsync(() -> { // 同时启动所有真实请求且保留独立完成状态
                try { // Callable受检异常需要包装成可观察任务失败
                    return task.call(); // 请求自行等待全局串行提交队列
                } catch (Exception failure) { // 不丢弃HTTP或存储异常
                    throw new CompletionException(failure); // 全部任务收齐后统一传播失败
                } // 结束单任务异常包装
            }, pool)).toList(); // 每个请求只启动一次不重放审批
            CompletableFuture<Void> all = CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)); // 任一任务失败也等待其他真实任务完成
            long timeout = tasks.size() <= 5 ? 180 : 360; // 五并发三分钟且二十混合六分钟适配串行Git进程开销
            try { // 截止只判断性能不取消真实任务
                all.get(timeout, TimeUnit.SECONDS); // 最长任务完成后再进行所有结果断言
            } catch (Exception failure) { // 失败或截止都必须先排空任务避免下一用例看到中间工作树
                all.handle((ignored, error) -> null).join(); // 保留所有真实审批直到完成而不调用cancel
                throw failure; // 原始截止或任务失败仍使当前用例明确失败
            } // 结束截止及排空处理
            return futures.stream().map(CompletableFuture::join).toList(); // 完整收齐成功结果且不丢任何任务
        } finally { // 成功与失败均关闭测试线程池
            pool.shutdown(); // 任务已完整收齐不再以中断污染后台审批
        } // 结束并发线程清理
    } // 结束并发请求辅助
    private void barrier() throws Exception { // 通过单线程审计队列建立确定完成屏障
        audit.recordIngest(owner, null, "personal", "test_barrier", 200, 0, 0).get(10, TimeUnit.SECONDS); // 所有此前审计已落库后才进行断言
    } // 结束审计队列等待
} // 结束临时Git vault第七周集成测试
