package com.aice.gateway.model; // 模型配置模块
import java.util.ArrayList; // 构建启动时的模型列表
import java.util.HashSet; // 防止模型标识重复
import java.util.List; // 暴露不可变模型列表
import java.util.Map; // 读取 YAML 映射结构
import org.springframework.beans.factory.config.YamlMapFactoryBean; // 复用 Spring 的 YAML 安全配置读取器
import org.springframework.core.io.ClassPathResource; // 从构建资源加载静态配置
import org.springframework.stereotype.Component; // 注册模型目录组件
@Component // 模型配置读取不调用上游模型网络
public class ModelCatalog { // 将配置面与运行时推理服务解耦
    public record Capability(boolean stream, boolean tools, int context) {} // 模型能力：流式、工具调用与上下文长度
    public record Model(String id, Capability capability) {} // 对外稳定模型描述
    private final List<Model> models; // 仅启动时构造的不可变目录
    public ModelCatalog() { // 从类路径读取模型能力文件
        YamlMapFactoryBean yaml = new YamlMapFactoryBean(); // 使用项目现有 SnakeYAML 支持
        yaml.setResources(new ClassPathResource("models.yml")); // 配置来自受版本控制的本地资源
        Map<String, Object> root = yaml.getObject(); // 解析 YAML 根映射
        if (root == null || !(root.get("models") instanceof List<?> entries)) { // 缺失目录时拒绝悄悄返回空列表
            throw new IllegalStateException("models.yml缺少models列表"); // 提供明确启动错误
        } // 结束根配置验证
        List<Model> parsed = new ArrayList<>(); // 准备构建有效条目
        HashSet<String> ids = new HashSet<>(); // 校验配置中的模型编号唯一
        for (Object entry : entries) { // 逐一读取能力定义
            if (!(entry instanceof Map<?, ?> map) || !(map.get("id") instanceof String id) || id.isBlank() || !ids.add(id) || !(map.get("capability") instanceof Map<?, ?> capabilities)) { // 检查模型标识及能力映射
                throw new IllegalStateException("模型配置结构无效或编号重复"); // 停止加载损坏配置
            } // 结束模型结构验证
            if (!(capabilities.get("stream") instanceof Boolean stream) || !(capabilities.get("tools") instanceof Boolean tools) || !(capabilities.get("context") instanceof Number context) || context.intValue() <= 0) { // 验证三个能力字段类型
                throw new IllegalStateException("模型能力必须包含stream、tools和正数context"); // 不把错误配置传给客户端
            } // 结束能力字段验证
            parsed.add(new Model(id, new Capability(stream, tools, context.intValue()))); // 保存经过检查的安全 DTO
        } // 结束模型列表构造
        models = List.copyOf(parsed); // 禁止请求过程中修改目录
    } // 结束启动加载
    public List<Model> list() { // 返回当前配置的模型能力
        return models; // 不包含凭证或上游地址
    } // 结束模型目录读取
} // 结束模型配置组件
