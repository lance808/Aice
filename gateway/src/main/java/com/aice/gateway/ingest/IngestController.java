package com.aice.gateway.ingest; // 声明暂存与人工审阅HTTP入口
import com.aice.gateway.audit.AuditService; // 复用所有写入操作审计
import com.aice.gateway.auth.UserContext; // 只从认证上下文读取owner和Key
import com.aice.gateway.changelog.ChangeLogService; // 审批结果写统一变更日志
import com.aice.gateway.common.ApiResponse; // 使用既有统一JSON外壳
import com.aice.gateway.common.HttpException; // 明确所有权和状态冲突响应
import com.aice.gateway.key.ScopeChecker; // 复用空间写权限检查
import jakarta.servlet.http.HttpServletRequest; // 获取已认证请求上下文
import java.io.IOException; // 将存储错误转为安全业务异常
import java.io.UncheckedIOException; // 在数据库事务回调内传播落盘失败
import java.nio.charset.StandardCharsets; // 将现有正文按固定编码展示
import java.nio.file.Files; // 只读目标正文用于人工审阅
import java.nio.file.Path; // 保存经授权解析的目标
import java.util.LinkedHashMap; // 允许详情中出现空baseHash和commitHash
import java.util.List; // 返回当前owner的暂存列表
import java.util.Map; // 表达审阅信息与逐行diff
import java.util.UUID; // 只由服务器产生暂存编号
import java.util.concurrent.CompletableFuture; // 等待单线程审批工作
import java.util.concurrent.ExecutionException; // 恢复提交线程中明确的HTTP异常
import java.util.concurrent.TimeUnit; // 统计审计耗时
import java.util.function.Supplier; // 集中所有业务审计完成路径
import org.springframework.http.ResponseEntity; // 暂存响应明确返回201
import org.springframework.web.bind.annotation.GetMapping; // 开放owner审阅读取
import org.springframework.web.bind.annotation.PathVariable; // 接收服务器生成的暂存编号
import org.springframework.web.bind.annotation.PostMapping; // 暂存和人工决策均通过POST
import org.springframework.web.bind.annotation.RequestBody; // 明确接收有限请求字段
import org.springframework.web.bind.annotation.RestController; // 注册MVC控制器
@RestController // 管理路由同时依赖现有JWT拦截器白名单
public class IngestController { // 外部Key只能暂存且永远不可批准
    public record IngestRequest(String clientId, String space, String targetPath, String baseHash, String content, String reason, String operation) {} // 请求没有可由客户端指定的id和owner
    private final ScopeChecker scopes; // 保存既有空间授权入口
    private final IngestPaths paths; // 保存唯一安全目标路径入口
    private final DocumentService documents; // 保存owner绑定元数据服务
    private final PendingStore pending; // 保存原子JSON存储
    private final CommitterService committer; // 保存全局唯一串行提交者
    private final AuditService audit; // 保存写入统计审计入口
    private final ChangeLogService changes; // 保存统一变更日志入口
    public IngestController(ScopeChecker scopes, IngestPaths paths, DocumentService documents, PendingStore pending, CommitterService committer, AuditService audit, ChangeLogService changes) { // 仅通过构造器注入共享依赖
        this.scopes = scopes; // 沿用既有授权策略
        this.paths = paths; // 不在控制器自行拼空间目录
        this.documents = documents; // 所有归属和状态以数据库为准
        this.pending = pending; // 原文不写数据库
        this.committer = committer; // 请求线程不能直接运行Git
        this.audit = audit; // 每个业务调用均留审计
        this.changes = changes; // 审批与拒绝都写变更日志
    } // 结束构造
    @PostMapping("/v1/ingest") // JWT和拥有write scope的Key可创建待审记录
    public ResponseEntity<ApiResponse<Map<String, Object>>> stage(HttpServletRequest request, @RequestBody(required = false) IngestRequest body) { // 固定请求对象拒绝客户端选择内部文件名
        String space = body == null ? "" : body.space(); // 即使参数为空也有安全审计空间
        return audited(request, space, "stage", 201, () -> { // 记录权限失败、参数错误与落盘结果
            scopes.require(request, space, "write"); // 正文中的空间必须再次验证
            String operation = operation(body); // 先归一化操作类型供删除能力与风险判断
            if ("DELETE".equals(operation)) { // 删除与写入拆分为不同能力
                scopes.require(request, space, "delete"); // 只有显式 delete 能力的工具 Key 才能提交删除
            }
            String sourceType = UserContext.keyId(request) == null ? "HUMAN" : "TOOL"; // 来源由认证方式决定
            return stageCore(UserContext.currentId(request), UserContext.keyId(request), body, space, operation, sourceType); // 共享暂存实现
        }); // 结束stage审计包装
    } // 结束暂存端点

    public ResponseEntity<ApiResponse<Map<String, Object>>> stageForAssistant(long userId, String space, IngestRequest body) { // 内置问答在网关内以当前登录用户身份提交候选
        return auditedAs(userId, space, "assistant_stage", 201, () -> { // 与外部写入共用同一暂存、审计与人工审批边界
            scopes.requireTrusted(space, "write"); // 只要求目标空间在配置白名单内且具备写档位
            if (body == null || !space.equals(body.space())) { // 内部调用不能借请求字段改换空间
                throw new IllegalArgumentException("问答提交的空间与请求不一致"); // 不扩大当前问答的空间边界
            } // 空间一致性检查结束
            return stageCore(userId, null, body, space, "WRITE", "ASSISTANT"); // 内置问答只提交新增或更新候选
        }); // 结束内置问答提交审计
    } // 结束内置问答提交入口

    private static String operation(IngestRequest body) { // 归一化操作类型且不信任客户端大小写
        return body == null || body.operation() == null || body.operation().isBlank() ? "WRITE" : body.operation().toUpperCase(java.util.Locale.ROOT); // 缺省为新增或更新
    } // 操作类型归一化结束

    private ResponseEntity<ApiResponse<Map<String, Object>>> stageCore(long user, Long keyId, IngestRequest body, String space, String operation, String sourceType) { // 已完成权限判断的共享暂存实现
        if (body.clientId() == null || body.clientId().isBlank() || body.clientId().length() > 200 || body.baseHash() != null && !body.baseHash().isEmpty() && !body.baseHash().matches("[0-9a-f]{64}")) { // 客户端标识有限且hash只允许精确规范SHA256
            throw new IllegalArgumentException("clientId必填且最多200字，baseHash必须为空或SHA256"); // 不回显正文和任意标识
        } // 结束请求字段校验
        if (!java.util.Set.of("WRITE", "DELETE", "CONFIG").contains(operation)) { // 只允许明确操作类型
            throw new IllegalArgumentException("operation必须为WRITE、DELETE或CONFIG");
        }
        Path target = paths.target(space, body.targetPath()); // 校验相对md路径、隐藏目录与所有链接
        IngestPaths.markdown(body.targetPath(), body.content()); // 验证正文和索引导航格式
        String risk = "DELETE".equals(operation) ? "HIGH" : java.nio.file.Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS) ? "MEDIUM" : "LOW"; // 后端推导风险等级
        String hash = IngestPaths.hash(body.content()); // 数据库只保存候选正文摘要
        Long duplicate = documents.duplicate(user, space, body.targetPath(), hash); // 只检查同一实际路径的已提交内容
        try { // 文件读取和原子暂存失败都返回明确服务器错误
            if (!"DELETE".equals(operation) && duplicate != null && Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS) && hash.equals(IngestPaths.hash(Files.readAllBytes(target)))) { // 数据库与真实正文必须同时证明去重；删除请求不能被内容去重吞掉
                return ResponseEntity.status(201).body(ApiResponse.ok(Map.<String, Object>of("status", "DEDUPLICATED", "docId", duplicate))); // 同一路径无需重复审批或重复Git提交
            } // 结束已提交去重分支
            String id = UUID.randomUUID().toString(); // 客户端无法指定磁盘文件名与暂存主键
            StagedIngest row; // 数据库和JSON必须同时成功才能返回已暂存
            try { // DB提交失败时清除本次已落盘的孤立JSON
                row = documents.stage(id, user, keyId, body.clientId(), space, body.targetPath(), body.baseHash(), hash, body.reason(), risk, operation, sourceType, staged -> { // 短事务绑定数据库分配docId
                    try { // Consumer内以非受检异常传播文件失败
                        pending.write(new PendingStore.Payload(id, user, keyId, body.clientId(), space, body.targetPath(), body.baseHash(), hash, staged.docId(), body.content())); // 在数据库提交前完整原子落盘正文
                    } catch (IOException error) { // 文件失败必须使数据库事务回滚
                        throw new UncheckedIOException(error); // 不吞掉正文落盘失败
                    } // 结束文件写入错误处理
                }); // 结束数据库与JSON共同暂存
            } catch (RuntimeException failure) { // 数据库提交失败不保留无主JSON
                try { // 清理失败作为附加异常而不覆盖原始失败
                    pending.delete(id); // 只删除本次生成并已核验的UUID文件
                } catch (IOException cleanup) { // 权限或文件系统异常同样可见
                    failure.addSuppressed(cleanup); // 保留补偿失败供日志定位
                } // 结束清理异常处理
                throw failure; // 保持数据库失败语义
            } // 结束暂存事务失败补偿
            return ResponseEntity.status(201).body(ApiResponse.ok(CommitterService.result(row, "STAGED", null, false))); // 只有磁盘和数据库均成功才响应201
        } catch (IOException | UncheckedIOException error) { // 不向客户端披露真实目录和原文
            throw new HttpException(500, 50072, "暂存文件保存失败"); // 文件失败不可伪造已暂存成功
        } // 结束暂存文件异常处理
    } // 结束共享暂存实现
    @GetMapping("/v1/ingest") // 外部 AI 查询自己提交的审批状态列表，永不含正文
    public ApiResponse<List<Map<String, Object>>> statusList(HttpServletRequest request) { // 仅返回脱敏元数据
        long user = UserContext.currentId(request); // 身份只来自认证上下文
        Long key = UserContext.keyId(request); // 登录令牌保持管理视图，Key 只看自己提交的记录
        return ApiResponse.ok(documents.listByKey(user, key).stream().map(IngestController::statusView).toList()); // 不读取 pending 正文
    } // 结束状态列表端点
    @GetMapping("/v1/ingest/{id}") // 外部 AI 查询单条提交的审批结果
    public ApiResponse<Map<String, Object>> status(HttpServletRequest request, @PathVariable String id) { // 编号只用于归属限定查询
        long user = UserContext.currentId(request); // 可信用户编号
        Long key = UserContext.keyId(request); // Key 归属过滤条件
        return ApiResponse.ok(statusView(documents.ownedByKey(id, user, key))); // 其他 Key 与不存在统一 404
    } // 结束单条状态端点
    public static Map<String, Object> statusView(StagedIngest row) { // 固定脱敏字段集合，避免把前后正文带出
        Map<String, Object> value = new LinkedHashMap<>(); // 保持稳定字段顺序
        value.put("id", row.id()); // 服务器生成编号
        value.put("space", row.space()); // 逻辑空间
        value.put("targetPath", row.targetPath()); // 空间内相对路径
        value.put("status", row.status()); // STAGED / COMMITTED / REJECTED / CONFLICT / ERROR
        value.put("docId", row.docId()); // 稳定文档编号
        value.put("commitHash", row.commitHash()); // 成功提交后的 Git 编号
        value.put("errorMessage", row.errorMessage()); // 脱敏失败分类或索引提示
        value.put("operation", row.operation()); // WRITE / DELETE / CONFIG
        value.put("risk", row.risk()); // 后端推导的风险等级
        value.put("sourceType", row.sourceType()); // TOOL / HUMAN
        value.put("clientId", row.clientId()); // 提交来源标识
        value.put("createdAt", row.createdAt()); // 暂存时间
        value.put("updatedAt", row.updatedAt()); // 最近状态迁移时间
        return value; // 不含 beforeContent、afterContent 与 diff
    } // 结束状态视图
    @GetMapping("/v1/pending") // 列表只供JWT人工审阅
    public ApiResponse<List<StagedIngest>> list(HttpServletRequest request) { // 所有查询以当前owner过滤
        return audited(request, "", "pending_list", 200, () -> { // 读取操作同样保留统计
            jwtOnly(request); // 即使绕过外部拦截器也不接受Key管理
            return ApiResponse.ok(documents.list(UserContext.currentId(request))); // 不读取其他用户元数据或正文
        }); // 结束列表审计
    } // 结束列表端点
    @GetMapping("/v1/pending/{id}") // 人工查看前后正文与可直接展示的diff
    public ApiResponse<Map<String, Object>> detail(HttpServletRequest request, @PathVariable String id) { // 编号只用于owner限定查询
        return audited(request, "", "pending_detail", 200, () -> { // 所有权失败同样留痕
            jwtOnly(request); // Key不可读取待审敏感正文
            StagedIngest row = documents.owned(id, UserContext.currentId(request)); // 不存在和其他owner统一404
            request.setAttribute("aice.ingest.auditSpace", row.space()); // 审计空间仅使用owner验证后的数据库字段
            scopes.require(request, row.space(), "read"); // 保持当前空间白名单有效
            try { // 磁盘篡改不能被人工界面当作可信正文
                PendingStore.Payload payload = pending.read(row); // 摘要与全部元数据核对后才展示
                Path target = paths.target(row.space(), row.targetPath()); // 详情也重新验证目标真实边界
                String before = Files.exists(target) ? Files.readString(target, StandardCharsets.UTF_8) : ""; // 缺失文件作为新文件的空前文
                Map<String, Object> value = new LinkedHashMap<>(CommitterService.result(row, row.status(), row.commitHash(), false)); // 固定状态响应字段
                value.put("space", row.space()); // 前端可显示逻辑空间
                value.put("targetPath", row.targetPath()); // 前端显示将写入的空间内路径
                value.put("clientId", row.clientId()); // 人工审阅可识别外部提交来源
                value.put("baseHash", row.baseHash()); // 显示提议基线
                value.put("currentHash", Files.exists(target) ? IngestPaths.hash(before) : null); // 显示当前冲突摘要
                value.put("contentHash", row.contentHash()); // 显示提议内容摘要
                value.put("beforeContent", before); // 人工UI直接显示当前真相正文
                value.put("afterContent", payload.content()); // 仅向owner公开已核对的候选正文
                value.put("diff", Map.of("format", "before-after-lines", "before", before.lines().toList(), "after", "DELETE".equals(row.operation()) ? List.<String>of() : payload.content().lines().toList())); // 主UI可用行数组直接展示前后差异，删除请求展示为清空
                value.put("errorMessage", row.errorMessage()); // 冲突和索引待重试状态均可查询
                value.put("reason", row.reason()); // 变更目的供人工判断
                value.put("risk", row.risk()); // 后端推导的风险等级
                value.put("operation", row.operation()); // WRITE/DELETE/CONFIG
                value.put("sourceType", row.sourceType()); // TOOL/HUMAN/SYSTEM
                return ApiResponse.ok(value); // 不读取不可信conflict JSON来授权
            } catch (IOException error) { // 缺失和篡改记录不泄露磁盘内容
                throw new HttpException(409, 40973, "暂存文件不完整或已被修改"); // 阻止以错误正文完成审阅
            } // 结束详情文件错误处理
        }); // 结束详情审计
    } // 结束详情端点
    @PostMapping("/v1/pending/{id}/approve") // 人工审批通过才触发唯一提交者
    public ApiResponse<Map<String, Object>> approve(HttpServletRequest request, @PathVariable String id) { // 仅JWT身份有审批能力
        return audited(request, "", "approve", 200, () -> { // 非法状态与冲突保留真实HTTP审计
            jwtOnly(request); // 显式禁止Key审批
            long userId = UserContext.currentId(request); // 可信审批人
            StagedIngest row = documents.owned(id, userId); // 在入队之前先隐藏其他用户资源
            request.setAttribute("aice.ingest.auditSpace", row.space()); // 为审批成功和冲突审计保留可信空间
            scopes.require(request, row.space(), "write"); // 审批仍受空间白名单限制
            Map<String, Object> result = await(committer.approve(id, row.userId())); // 同步响应只等待future而Git始终在串行线程执行
            ChangeLogService.Actor actor = changes.stagedActor(userId, row.keyId(), row.sourceType(), row.clientId()); // 来源按提交该变更的接入工具记录
            changes.record(userId, actor.type(), actor.name(), "批准" + ("DELETE".equals(row.operation()) ? "删除" : "写入"), row.targetPath(), "SUCCESS", String.valueOf(result.get("commitHash")), ChangeLogService.TYPE_APPROVE, row.reason().isBlank() ? "审批通过并提交" : row.reason(), null); // 审批结果写入统一变更日志
            return ApiResponse.ok(result); // 保持既有响应字段
        }); // 结束审批审计
    } // 结束审批端点
    @PostMapping("/v1/pending/{id}/reject") // 拒绝不会写目标正文或Git历史
    public ApiResponse<Map<String, Object>> reject(HttpServletRequest request, @PathVariable String id, @RequestBody(required = false) ReasonRequest body) { // 明确拒绝操作为JWT人工管理
        return audited(request, "", "reject", 200, () -> { // 统一记录状态非法与成功拒绝
            jwtOnly(request); // 禁止外部Key替人工决策
            long userId = UserContext.currentId(request); // 可信审批人
            StagedIngest row = documents.owned(id, userId); // 只接收本人暂存编号
            request.setAttribute("aice.ingest.auditSpace", row.space()); // 拒绝与非法流转也记录数据库可信空间
            scopes.require(request, row.space(), "write"); // 当前空间权限必须依旧有效
            String reason = body == null || body.reason() == null ? "" : body.reason().trim(); // 拒绝原因可选但有界
            if (reason.length() > 500) { // 防止把任意长正文写入日志
                throw new IllegalArgumentException("拒绝原因最多500字");
            }
            documents.noteReason(id, userId, reason); // 原因随暂存记录保留
            Map<String, Object> result = await(committer.reject(id, row.userId())); // 与审批使用相同队列避免同时终结
            ChangeLogService.Actor actor = changes.stagedActor(userId, row.keyId(), row.sourceType(), row.clientId()); // 拒绝同样归属提交方工具
            changes.record(userId, actor.type(), actor.name(), "拒绝" + ("DELETE".equals(row.operation()) ? "删除" : "写入"), row.targetPath(), "FAIL", null, ChangeLogService.TYPE_APPROVE, reason.isBlank() ? "审批拒绝" : "拒绝原因：" + reason, null); // 拒绝也进入变更日志
            return ApiResponse.ok(result); // 保持既有响应字段
        }); // 结束拒绝审计
    } // 结束拒绝端点
    @GetMapping("/v1/pending/stats") // 审批页统计
    public ApiResponse<Map<String, Object>> stats(HttpServletRequest request) {
        jwtOnly(request);
        return ApiResponse.ok(documents.pendingStats(UserContext.currentId(request)));
    } // 结束统计端点
    @PostMapping("/v1/pending/batch-approve") // 批量批准：逐条串行提交，失败不影响其他条
    public ApiResponse<List<Map<String, Object>>> batchApprove(HttpServletRequest request, @RequestBody(required = false) BatchRequest body) {
        return audited(request, "", "batch_approve", 200, () -> {
            jwtOnly(request);
            if (body == null || body.ids() == null || body.ids().isEmpty() || body.ids().size() > 50) {
                throw new IllegalArgumentException("ids必填且最多50条");
            }
            long userId = UserContext.currentId(request);
            List<Map<String, Object>> results = new java.util.ArrayList<>();
            for (String id : body.ids()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", id);
                try {
                    StagedIngest row = documents.owned(id, userId);
                    scopes.require(request, row.space(), "write");
                    Map<String, Object> result = await(committer.approve(id, row.userId()));
                    item.put("status", result.get("status"));
                    item.put("commitHash", result.get("commitHash"));
                    ChangeLogService.Actor actor = changes.stagedActor(userId, row.keyId(), row.sourceType(), row.clientId()); // 批量批准逐条归属各自接入工具
                    changes.record(userId, actor.type(), actor.name(), "批量批准" + ("DELETE".equals(row.operation()) ? "删除" : "写入"), row.targetPath(), "SUCCESS", String.valueOf(result.get("commitHash")), ChangeLogService.TYPE_APPROVE, row.reason().isBlank() ? "批量审批通过" : row.reason(), null);
                } catch (HttpException error) {
                    item.put("status", "ERROR");
                    item.put("error", error.getMessage());
                } catch (RuntimeException error) {
                    item.put("status", "ERROR");
                    item.put("error", "审批失败");
                }
                results.add(item);
            }
            return ApiResponse.ok(results);
        });
    } // 结束批量审批
    public record ReasonRequest(String reason) {} // 拒绝原因
    public record BatchRequest(List<String> ids) {} // 批量审批编号
    private void jwtOnly(HttpServletRequest request) { // 控制器自带防御避免测试或未来配置绕过Key限制
        UserContext.currentId(request); // JWT必须已有认证用户
        if (UserContext.keyId(request) != null) { // Key永远没有人工审阅权限
            throw new HttpException(403, 40371, "人工审阅仅允许JWT认证"); // 不扩大write scope为审批能力
        } // 结束认证方式检查
    } // 结束JWT限制
    private static <T> T await(CompletableFuture<T> future) { // 保留工作线程的业务异常与取消信号
        try { // 不在HTTP线程执行提交工作
            return future.get(); // 等待全局串行队列处理本次审批
        } catch (InterruptedException error) { // 请求中断不会伪造Git失败或取消已排队提交
            Thread.currentThread().interrupt(); // 保留容器中断信号
            throw new HttpException(503, 50371, "审批结果待确认，请查询暂存详情"); // 客户端通过详情确认实际最终结果
        } catch (ExecutionException error) { // 状态冲突必须保留原始409
            if (error.getCause() instanceof RuntimeException failure) { // Git服务已分类的异常直接交给统一处理器
                throw failure; // 不把冲突改成500或成功
            } // 结束运行时异常解包
            throw new HttpException(500, 50073, "审批处理失败"); // 未分类错误保留失败语义
        } // 结束future异常处理
    } // 结束审批等待
    private <T> T audited(HttpServletRequest request, String space, String operation, int success, Supplier<T> action) { // 每个控制器调用严格记录一次审计
        long user = UserContext.currentId(request); // 只记录已认证身份
        long start = System.nanoTime(); // 使用单调时钟计算耗时
        int status = 500; // 未知失败默认是服务器错误
        try { // 正常与所有异常共享最终审计路径
            T value = action.get(); // 执行已授权业务
            status = success; // 成功才标记规定HTTP结果
            return value; // 保持原有响应对象
        } catch (HttpException error) { // 授权、冲突和状态异常保留实际状态
            status = error.getStatus(); // 记录最终HTTP状态
            throw error; // 不吞掉任何业务失败
        } catch (IllegalArgumentException error) { // 参数错误映射与全局处理器一致
            status = 400; // 非法Markdown和字段均为400
            throw error; // 返回参数错误而非成功
        } finally { // 不把原始正文、JWT或Key写入审计
            String recordedSpace = request.getAttribute("aice.ingest.auditSpace") instanceof String trusted ? trusted : space == null ? "" : space; // 不从未验证磁盘记录提取审计归属
            audit.recordIngest(user, UserContext.keyId(request), recordedSpace, operation, status, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), status == success ? 1 : 0); // 异步失败由现有AuditService计数和日志保留
        } // 结束统一审计路径
    } // 结束审计包装

    private <T> T auditedAs(long user, String space, String operation, int success, Supplier<T> action) { // 内部可信身份沿用同一审计语义
        long start = System.nanoTime(); // 使用单调时钟计算耗时
        int status = 500; // 未知失败默认是服务器错误
        try { // 正常与所有异常共享最终审计路径
            T value = action.get(); // 执行已授权业务
            status = success; // 成功才标记规定HTTP结果
            return value; // 保持与外部入口一致的响应对象
        } catch (HttpException error) { // 授权与冲突保留实际状态
            status = error.getStatus(); // 记录最终HTTP状态
            throw error; // 不吞掉任何业务失败
        } catch (IllegalArgumentException error) { // 参数错误映射与全局处理器一致
            status = 400; // 非法Markdown和字段均为400
            throw error; // 返回参数错误而非成功
        } finally { // 不把原始正文或提示词写入审计
            audit.recordIngest(user, null, space == null ? "" : space, operation, status, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), status == success ? 1 : 0); // 与外部来源使用同一统计表
        } // 结束内部审计路径
    } // 结束内部审计包装
} // 结束暂存与人工审批控制器
