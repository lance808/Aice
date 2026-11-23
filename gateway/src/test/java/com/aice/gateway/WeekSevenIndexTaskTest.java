package com.aice.gateway; // 第七周持久索引任务的独立集成验收
import com.aice.gateway.common.HttpException; // 检查归属隐藏与上游故障
import com.aice.gateway.index.ReindexService; // 使用实际持久任务队列
import com.aice.gateway.retrieve.CapabilityClient; // 测试只替换网络边界
import com.fasterxml.jackson.databind.ObjectMapper; // 使用真实结果序列化
import java.nio.file.Files; // 创建隔离数据库目录
import java.nio.file.Path; // 构造测试文件路径
import java.util.List; // 保存内部端点调用顺序
import java.util.Map; // 读取原始任务状态
import java.util.concurrent.CopyOnWriteArrayList; // 线程安全观察后台调用
import org.junit.jupiter.api.Test; // 声明确定性集成测试
import org.springframework.core.io.ClassPathResource; // 读取生产 SQL 表结构
import org.springframework.jdbc.core.JdbcTemplate; // 使用真实 SQLite 数据库
import org.springframework.jdbc.datasource.DataSourceTransactionManager; // 使用真实本地短事务
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator; // 初始化测试表结构
import org.sqlite.SQLiteDataSource; // 使用与应用相同的持久数据库驱动
import static org.assertj.core.api.Assertions.*; // 对任务、归属和结果做实际断言
class WeekSevenIndexTaskTest { // 不启动第八周控制器也可验证提交后的持久任务基础
    @Test // 全量、增量、失败与重启遗留任务具有明确持久状态
    void persistedQueueRoutesAndRecoversWithoutReplaying() throws Exception { // 全部文件位于测试专属临时目录
        Path database = Files.createTempDirectory("aice-index-task-").resolve("app.db"); // 不改用户业务库
        SQLiteDataSource source = new SQLiteDataSource(); // 创建真实 SQLite 数据源
        source.setUrl("jdbc:sqlite:" + database); // 本例数据库独占路径
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source); // 使用实际生产表定义
        JdbcTemplate jdbc = new JdbcTemplate(source); // 保存所有持久断言入口
        jdbc.update("INSERT INTO user(username,password_hash) VALUES('task-owner','test-hash'),('task-other','test-hash')"); // 仅为外键准备两名隔离用户
        ObjectMapper json = new ObjectMapper(); // 对嵌套统计保持真实 JSON 编解码
        List<String> paths = new CopyOnWriteArrayList<>(); // 捕获实际队列的网络调用顺序
        CapabilityClient client = new CapabilityClient(json, "http://127.0.0.1:1", "test-internal", 1) { // 显式替换唯一外部网络边界
            @Override public Map<String, Object> post(String path, Object payload) { // 模拟能力服务完成或故障，不模拟模型质量
                paths.add(path); // 每次真实队列执行均记录端点
                if (((Map<?, ?>) payload).get("space").equals("broken")) { // 仅此逻辑空间用于故障注入
                    throw new HttpException(502, 50201, "private-upstream-secret"); // 验证任务持久错误不会泄露原始异常
                } // 结束故障分支
                return Map.of("changed_documents", 1, "chunks", 2); // 固定统计验证结果原样持久化
            } // 结束测试网络边界
        }; // 保留真实任务和数据库行为
        ReindexService tasks = new ReindexService(jdbc, json, client, new DataSourceTransactionManager(source)); // 使用实际单线程执行器与事务
        try { // 不论断言是否成功都停止后台线程
            tasks.recoverRunning(); // 直接实例调用启动恢复回调
            String full = tasks.start(1, "personal", true).get("id").toString(); // 先持久接受完整重建任务
            assertThat(await(tasks, full).get("status")).isEqualTo("done"); // 两阶段全部成功才完成
            assertThat(paths).containsExactly("/reindex", "/sync"); // 全量必须先 FTS 后向量
            String incremental = tasks.start(1, "personal", false).get("id").toString(); // 再接受单个增量任务
            Map<String, Object> result = await(tasks, incremental); // 等待真实后台状态更新
            assertThat(result.get("status")).isEqualTo("done"); // 增量成功状态可查询
            assertThat(((Map<?, ?>) result.get("result")).containsKey("changed_documents")).isTrue(); // 实际统计保留而非替换空对象
            assertThat(paths.getLast()).isEqualTo("/incremental"); // 增量调用固定内部路径
            assertThatThrownBy(() -> tasks.get(2, incremental)).isInstanceOf(HttpException.class).extracting(error -> ((HttpException) error).getStatus()).isEqualTo(404); // 其他用户不能探测任务
            String failed = tasks.start(1, "broken", false).get("id").toString(); // 注入上游失败
            Map<String, Object> failure = await(tasks, failed); // 失败也必须持久终结
            assertThat(failure.get("status")).isEqualTo("error"); // 不会残留假运行状态
            assertThat(failure.get("error").toString()).doesNotContain("private-upstream-secret"); // 不泄露上游正文或凭证
            jdbc.update("INSERT INTO index_task(id,user_id,space,status) VALUES('interrupted',1,'personal','running')"); // 模拟进程崩溃遗留任务
            int before = paths.size(); // 记录恢复前已发生的网络调用
            tasks.recoverRunning(); // 重启只终结状态，不自动重放文档变更
            assertThat(tasks.get(1, "interrupted").get("status")).isEqualTo("error"); // 遗留任务可人工重试
            assertThat(paths).hasSize(before); // 恢复不会发送重复上游任务
        } finally { // 清理本例实际创建的资源
            tasks.close(); // 等待单线程队列完成后关闭
        } // 结束任务资源范围
    } // 结束持久任务验收
    private static Map<String, Object> await(ReindexService service, String id) throws Exception { // 等待有界短任务而不依赖固定长睡眠
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5); // 最多等待五秒
        Map<String, Object> result; // 保存每次从数据库读取的真实状态
        do { // 持久状态为准，避免 Future 与事务可见性竞态
            result = service.get(1, id); // 只以本人身份查询
            if (!result.get("status").equals("running")) { return result; } // 后台提交终态后立即继续
            Thread.sleep(10); // 给后台事务短暂执行机会
        } while (System.nanoTime() < deadline); // 明确限制轮询总时间
        throw new AssertionError("索引任务没有在截止时间内终结"); // 超时作为测试失败，不伪造完成
    } // 结束短任务等待
} // 结束第七周任务验收
