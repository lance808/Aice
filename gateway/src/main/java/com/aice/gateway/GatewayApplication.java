package com.aice.gateway; // 包声明：网关模块的根包，后续所有代码都在它下面

import org.springframework.boot.SpringApplication; // 引入启动入口：负责创建 Spring 容器并启动内嵌 Tomcat
import org.springframework.boot.autoconfigure.SpringBootApplication; // 引入自动配置注解：组件扫描 + 自动装配

/**
 * 网关应用启动类。
 * 关键点：@SpringBootApplication 默认扫描本类所在包及其子包，所以控制器必须放在 com.aice.gateway 下。
 */
@SpringBootApplication // 组合注解：开启自动配置、组件扫描、配置类能力
public class GatewayApplication { // 启动类本身不需要任何业务逻辑

    public static void main(String[] args) { // Java 程序入口：JVM 从这里开始执行
        SpringApplication.run(GatewayApplication.class, args); // 启动 Spring 容器与内嵌 Web 服务器，默认 8080 端口
    } // main 方法结束

} // 启动类结束
