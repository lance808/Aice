package com.aice.gateway; // 包声明：网关模块的根包，后续所有代码都在它下面

import org.springframework.boot.SpringApplication; // 引入启动入口：负责创建 Spring 容器并启动内嵌 Tomcat
import org.springframework.boot.autoconfigure.SpringBootApplication; // 引入自动配置注解：组件扫描 + 自动装配
import org.springframework.context.ConfigurableApplicationContext; // 保存启动后的上下文用于受控训练退出

/**
 * 网关应用启动类。
 * 关键点：@SpringBootApplication 默认扫描本类所在包及其子包，所以控制器必须放在 com.aice.gateway 下。
 */
@SpringBootApplication // 组合注解：开启自动配置、组件扫描、配置类能力
public class GatewayApplication { // 启动类本身不需要任何业务逻辑

    public static void main(String[] args) { // Java 程序入口：JVM 从这里开始执行
        ConfigurableApplicationContext context = SpringApplication.run(GatewayApplication.class, args); // 启动 Spring 容器与内嵌 Web 服务器，默认 8080 端口
        if (Boolean.getBoolean("aice.cds.training")) { // AppCDS 训练运行：上下文就绪后正常退出，让 JVM 在退出时写出类共享归档，不改变正常运行路径。
            System.exit(SpringApplication.exit(context, () -> 0)); // 触发正常关闭与归档写出。
        } // 结束训练运行分支。
    } // main 方法结束

} // 启动类结束
