package com.aice.gateway.chat; // 声明内置问答变更提交模块

import com.aice.gateway.common.HttpException; // 复用统一业务异常与状态码
import com.aice.gateway.ingest.IngestController; // 复用唯一暂存与人工审批入口
import com.aice.gateway.ingest.IngestPaths; // 复用路径、摘要与 Markdown 校验
import java.io.IOException; // 读取现有文件失败时按可公开错误返回
import java.nio.file.Files; // 只在验证后的目标上读取当前基线
import java.nio.file.LinkOption; // 禁止跟随链接
import java.nio.file.Path; // 使用经过校验的目标路径
import java.util.ArrayList; // 累积变更结果
import java.util.LinkedHashMap; // 保持结果字段顺序并允许空值
import java.util.List; // 返回多个提案结果
import java.util.Locale; // 操作类型统一大写
import java.util.Map; // 表达提案属性与提交结果
import java.util.regex.Matcher; // 解析围栏信息串
import java.util.regex.Pattern; // 识别受控提案围栏
import org.springframework.http.ResponseEntity; // 接收共享暂存响应
import org.springframework.stereotype.Service; // 注册为共享服务

@Service // 只解析受控围栏并把候选正文交给既有暂存流程
public class AssistantChanges { // 内置问答永远不能直接改正文或批准自己的提交
    public static final String CLIENT_ID = "内置问答"; // 审批页显示的来源标识
    public static final int MAX_CHANGES = 3; // 单轮回答最多提交的变更数量
    private static final Pattern OPEN = Pattern.compile("^ {0,3}`{3,}[ \\t]*aice-change\\b(.*)$"); // 只接受明确的受控语言标记
    private static final Pattern CLOSE = Pattern.compile("^ {0,3}`{3,}[ \\t]*$"); // 结束围栏必须只含反引号
    private static final Pattern ATTRIBUTE = Pattern.compile("([A-Za-z][A-Za-z0-9_-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s]+))"); // 支持双引号、单引号与无空格值
    private final IngestController ingest; // 唯一暂存与审批入口
    private final IngestPaths paths; // 唯一空间内路径与摘要规则

    public AssistantChanges(IngestController ingest, IngestPaths paths) { // 通过构造器注入既有组件
        this.ingest = ingest; // 不复制暂存逻辑
        this.paths = paths; // 不复制路径安全规则
    } // 服务初始化结束

    public record Proposal(String targetPath, String reason, String operation, String content) {} // 一个待提交文档候选

    public record Parsed(List<Proposal> proposals, String cleaned) {} // 解析结果与去除提案后的正文

    public static boolean isOpening(String line) { // 供流式过滤与最终解析共用同一规则
        return OPEN.matcher(line).matches(); // 只匹配受控语言标记
    } // 开始围栏判断结束

    public static boolean isClosing(String line) { // 结束围栏只允许反引号
        return CLOSE.matcher(line).matches(); // 不接受带内容的结束行
    } // 结束围栏判断结束

    public static Parsed parse(String answer) { // 一次扫描同时得到提案与展示正文
        List<Proposal> proposals = new ArrayList<>(); // 保存受控提案
        StringBuilder cleaned = new StringBuilder(); // 保存剥离提案后的正文
        if (answer == null || answer.isEmpty()) { // 空回答没有可提交内容
            return new Parsed(List.of(), answer == null ? "" : answer); // 保持调用方原始空值语义
        } // 空值检查结束
        String[] lines = answer.split("\n", -1); // 按行保留空行以维持原文格式
        boolean inBlock = false; // 当前是否位于提案围栏内
        String openLine = null; // 保存开始围栏原文以便未闭合时原样展示
        Map<String, String> attributes = Map.of(); // 当前围栏的信息串
        List<String> body = new ArrayList<>(); // 当前提案正文行
        for (String raw : lines) { // 逐行识别围栏边界
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw; // 只移除 Windows 行尾
            if (!inBlock) { // 正文状态只识别开始围栏
                if (proposals.size() < MAX_CHANGES && isOpening(line)) { // 超过上限的提案不做部分提交
                    inBlock = true; // 进入提案块
                    openLine = raw; // 保留原始行供未闭合分支回填
                    attributes = attributes(OPEN.matcher(line).replaceFirst("$1")); // 解析 path/reason/operation
                    body.clear(); // 新提案从空正文开始
                    continue; // 开始围栏不进入展示正文
                } // 开始围栏检查结束
                cleaned.append(raw).append('\n'); // 普通行原样保留
            } else if (isClosing(line)) { // 只在提案块内识别结束围栏
                String target = value(attributes, "path"); // 路径是唯一必填属性
                if (!target.isBlank()) { // 无路径的块不进入提交
                    proposals.add(new Proposal(target, value(attributes, "reason"), value(attributes, "operation"), String.join("\n", body))); // 正文保持模型输出原文
                } // 必填属性检查结束
                inBlock = false; // 回到正文状态
                openLine = null; // 结束围栏已消费
                attributes = Map.of(); // 清理上一块属性
                body.clear(); // 释放正文缓冲
            } else { // 提案块内部只累积正文
                body.add(line); // 保留原始行内容
            } // 围栏状态处理结束
        } // 结束逐行扫描
        if (inBlock) { // 未闭合的提案不能提交也不能吞掉用户可见正文
            cleaned.append(openLine).append('\n'); // 恢复开始围栏
            for (String line : body) { // 恢复全部正文行
                cleaned.append(line).append('\n'); // 保持原样展示
            } // 恢复正文结束
        } // 未闭合块处理结束
        String text = cleaned.toString(); // 统一移除最后一条扫描追加的换行
        if (!answer.isEmpty() && text.endsWith("\n")) { // 只移除扫描补出的单一换行
            text = text.substring(0, text.length() - 1); // 保持与输入相同的换行语义
        } // 尾部换行处理结束
        return new Parsed(List.copyOf(proposals), text); // 返回不可变结果
    } // 解析结束

    public static String strip(String answer) { // 只保留剥离提案后的展示正文
        return parse(answer).cleaned(); // 与提交解析使用同一规则
    } // 正文剥离结束

    public List<Map<String, Object>> submit(long userId, String space, List<Proposal> proposals) { // 逐个提交候选正文并返回可展示结果
        List<Map<String, Object>> results = new ArrayList<>(); // 保持提案顺序
        int limit = Math.min(proposals.size(), MAX_CHANGES); // 防御调用方传入超额列表
        for (int index = 0; index < limit; index++) { // 单个失败不影响其他提案
            Proposal proposal = proposals.get(index); // 读取当前候选
            Map<String, Object> result = new LinkedHashMap<>(); // 稳定字段顺序并允许空编号
            result.put("targetPath", proposal.targetPath()); // 前端可展示目标文件
            try { // 所有预期错误都转成单条失败结果
                String operation = proposal.operation() == null || proposal.operation().isBlank() ? "WRITE" : proposal.operation().trim().toUpperCase(Locale.ROOT); // 缺省按新增或更新处理
                if (!"WRITE".equals(operation)) { // 内置问答不提交删除或配置变更
                    throw new IllegalArgumentException("内置问答只提交新增或更新，删除请到文档页人工操作"); // 明确能力边界
                } // 操作类型检查结束
                if (proposal.content() == null || proposal.content().isBlank()) { // 空正文不可能形成候选
                    throw new IllegalArgumentException("提案正文为空"); // 不提交空内容
                } // 正文检查结束
                String baseHash = null; // 新文件使用空基线
                Path target = paths.target(space, proposal.targetPath()); // 先验证路径与空间边界
                if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) { // 更新已有文件时自动取当前基线
                    baseHash = IngestPaths.hash(Files.readAllBytes(target)); // 审批时仍会校验基线是否变化
                } // 基线读取结束
                ResponseEntity<com.aice.gateway.common.ApiResponse<Map<String, Object>>> response = ingest.stageForAssistant(userId, space,
                        new IngestController.IngestRequest(CLIENT_ID, space, proposal.targetPath(), baseHash, proposal.content(), proposal.reason(), "WRITE")); // 交给唯一暂存入口
                Map<String, Object> data = response.getBody() == null || response.getBody().getData() == null ? Map.of() : response.getBody().getData(); // 读取暂存结果
                result.put("status", data.get("status") == null ? "STAGED" : data.get("status")); // STAGED 或 DEDUPLICATED
                result.put("id", data.get("id")); // 暂存编号供用户查询
                result.put("docId", data.get("docId")); // 稳定文档编号
            } catch (HttpException error) { // 权限、路径与冲突保留真实分类
                result.put("status", "ERROR"); // 前端显示失败状态
                result.put("message", error.getMessage()); // 不包含正文或磁盘路径
            } catch (IllegalArgumentException error) { // 参数与 Markdown 契约错误
                result.put("status", "ERROR"); // 单条失败不影响其他提案
                result.put("message", error.getMessage()); // 使用可操作提示
            } catch (IOException | SecurityException error) { // 文件状态无法验证时失败关闭
                result.put("status", "ERROR"); // 不提交无法确认基线的候选
                result.put("message", "目标文件状态无法验证"); // 不泄露真实路径
            } catch (RuntimeException error) { // 其余内部错误统一脱敏
                result.put("status", "ERROR"); // 保留失败语义
                result.put("message", "提交失败，请稍后重试"); // 不输出堆栈与正文
            } // 异常分类结束
            results.add(result); // 收集当前结果
        } // 提案遍历结束
        return results; // 返回按顺序的提交结果
    } // 提交结束

    private static Map<String, String> attributes(String info) { // 只解析有限键值属性
        Map<String, String> values = new LinkedHashMap<>(); // 保持最后出现的同名属性
        Matcher matcher = ATTRIBUTE.matcher(info == null ? "" : info); // 扫描信息串
        while (matcher.find()) { // 逐个取出属性
            String value = matcher.group(2) != null ? matcher.group(2) : matcher.group(3) != null ? matcher.group(3) : matcher.group(4); // 兼容三种写法
            values.put(matcher.group(1).toLowerCase(Locale.ROOT), value == null ? "" : value); // 键统一小写
        } // 属性扫描结束
        return values; // 返回解析结果
    } // 属性解析结束

    private static String value(Map<String, String> values, String key) { // 读取可选属性
        String value = values.get(key); // 缺失时返回空字符串
        return value == null ? "" : value; // 不把 null 带入暂存请求
    } // 属性读取结束
} // 内置问答变更提交服务结束
