package com.aice.gateway.ops; // 声明可热加载设置的读取组件

import java.util.List; // 只按单一键读取有限字符串
import java.util.Locale; // 权限枚举统一小写比较
import org.springframework.jdbc.core.JdbcTemplate; // 复用既有业务库连接
import org.springframework.stereotype.Service; // 注册为共享只读组件

@Service // 设置读取不缓存，保存后下一次请求立即生效
public class RuntimeSettings { // 为问答权限、AI 提示词与 JWT 有效期提供单一读取入口
    public static final String CHAT_PERMISSION = "chat.permission"; // 内置问答可执行的权限档位
    public static final String CHAT_PROMPT = "chat.systemPrompt"; // 内置问答追加的系统提示词
    public static final String JWT_TTL = "security.jwtTtl"; // 登录会话有效期（秒）
    public static final int MAX_PROMPT_CHARS = 8000; // 提示词长度上限，与保存校验保持一致
    public static final long MIN_JWT_TTL = 300; // 最短五分钟，避免误配置出不可用的会话
    public static final long MAX_JWT_TTL = 2_592_000; // 最长三十天，与保持登录有效期一致
    private final JdbcTemplate jdbc; // 保存共享参数化数据库入口

    public RuntimeSettings(JdbcTemplate jdbc) { // 通过构造器注入既有数据库模板
        this.jdbc = jdbc; // 不新建连接池也不绕过业务库
    } // 组件初始化结束

    public String value(String key, String fallback) { // 读取单个设置项并在缺省时使用调用方默认值
        try { // 设置表尚未迁移完成时不影响服务启动
            List<String> rows = jdbc.queryForList("SELECT value FROM app_setting WHERE key=?", String.class, key); // 精确键查询避免前缀匹配
            return rows.isEmpty() ? fallback : rows.getFirst(); // 未保存过时使用代码默认值
        } catch (RuntimeException error) { // 数据库瞬时错误不能让设置读取变成 500
            return fallback; // 回到安全默认值并保留主业务可用性
        } // 查询异常处理结束
    } // 设置读取结束

    public boolean chatCanWrite() { // 内置问答是否允许提交待审批变更
        return "write".equals(chatPermission()); // 只有明确写入档位才放开提交
    } // 问答写权限判断结束

    public String chatPermission() { // 归一化后的权限档位，未知值一律退化为只读
        String value = value(CHAT_PERMISSION, "read").trim().toLowerCase(Locale.ROOT); // 忽略配置中的大小写与空白
        return "write".equals(value) ? "write" : "read"; // 只接受两档真实实现的能力
    } // 问答权限读取结束

    public String chatSystemPrompt() { // 用户自定义系统提示词，按固定上限截断
        String value = value(CHAT_PROMPT, ""); // 未设置时保持空字符串
        return value.length() > MAX_PROMPT_CHARS ? value.substring(0, MAX_PROMPT_CHARS) : value; // 防御历史超长值
    } // 提示词读取结束

    public long jwtTtlSeconds(long fallback) { // 登录签发使用的有效期，非法配置退回归属默认值
        String raw = value(JWT_TTL, ""); // 空值表示沿用部署配置
        long parsed; // 保存解析后的秒数
        try { // 只接受明确整数秒
            parsed = Long.parseLong(raw.trim());
        } catch (NumberFormatException error) { // 空白和历史脏值都退回默认
            return fallback;
        } // 解析异常处理结束
        if (parsed < MIN_JWT_TTL || parsed > MAX_JWT_TTL) { // 超出安全区间时不放大会话
            return fallback;
        } // 区间检查结束
        return parsed; // 返回经过区间验证的有效期
    } // JWT 有效期读取结束
} // 运行设置读取组件结束
