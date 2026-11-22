package com.aice.gateway.auth; // 包声明：认证模块中的首次启动账号初始化

import com.aice.gateway.common.HttpException; // 引入可识别的密码参数校验异常
import com.aice.gateway.db.UserMapper; // 引入用户存储组件
import org.springframework.beans.factory.annotation.Value; // 引入启动账号配置注入注解
import org.springframework.boot.ApplicationArguments; // 引入应用启动参数类型
import org.springframework.boot.ApplicationRunner; // 引入容器就绪后的启动初始化契约
import org.springframework.dao.DuplicateKeyException; // 引入唯一键冲突以兼容并发启动
import org.springframework.stereotype.Component; // 引入组件注册注解
import org.springframework.transaction.PlatformTransactionManager; // 引入数据库事务管理器
import org.springframework.transaction.support.TransactionTemplate; // 引入显式事务边界工具

@Component // 注册启动时检查预置账号的组件
public class BootstrapUser implements ApplicationRunner { // 在应用启动阶段创建缺失的预置用户

    private final UserMapper userMapper; // 保存用户数据访问组件
    private final PasswordService passwordService; // 保存密码散列服务
    private final TransactionTemplate transactionTemplate; // 将创建账号的写入限制在明确事务内
    private final String username; // 保存允许外部覆盖的预置用户名
    private final String password; // 保存仅首次创建使用的预置明文密码

    public BootstrapUser(UserMapper userMapper, PasswordService passwordService, PlatformTransactionManager transactionManager, @Value("${aice.bootstrap.username:admin}") String username, @Value("${aice.bootstrap.password:}") String password) { // 注入账号配置并默认要求显式提供密码
        this.userMapper = userMapper; // 保存数据库访问依赖
        this.passwordService = passwordService; // 保存密码处理依赖
        this.transactionTemplate = new TransactionTemplate(transactionManager); // 绑定实际数据源的事务管理器
        this.username = username; // 保存原始用户名以保持查询与插入一致
        this.password = password; // 密码不写入日志也不提供任何读取接口
    } // 预置用户组件初始化结束

    @Override // 实现应用启动后的账号初始化流程
    public void run(ApplicationArguments args) { // 只由启动钩子触发账号创建
        if (username.isBlank()) { // 拒绝不可用于登录的预置用户名
            throw new IllegalStateException("aice.bootstrap.username不能为空"); // 在启动阶段指出配置问题
        } // 预置用户名检查结束
        if (userMapper.findByUsername(username).isPresent()) { // 已有预置用户时只读取数据库
            return; // 保留原散列并允许后续启动不再提供初始密码
        } // 现有预置用户检查结束
        if (password.isEmpty()) { // 缺少待创建用户的初始密码时拒绝继续启动
            throw new IllegalStateException("首次创建预置用户必须设置环境变量AICE_ADMIN_PASSWORD（映射到aice.bootstrap.password）"); // 明确提示部署时需要提供的环境变量
        } // 首次启动密码配置检查结束
        String passwordHash; // 声明只在插入阶段使用的不可逆散列
        try { // 将密码长度等输入问题转换为明确的启动配置错误
            passwordHash = passwordService.hash(password); // 在开启写事务前完成耗时的密码计算
        } catch (HttpException exception) { // 捕获密码为空或超过算法字节上限的问题
            throw new IllegalStateException("AICE_ADMIN_PASSWORD配置无效：" + exception.getMessage(), exception); // 保留原因但不打印密码内容
        } // 初始密码校验结束
        try { // 对多个实例同时首次启动进行安全处理
            transactionTemplate.executeWithoutResult(status -> { // 仅账号初始化的写入路径开启事务
                if (userMapper.findByUsername(username).isEmpty()) { // 在事务中复查以降低重复创建风险
                    userMapper.insert(username, passwordHash); // 依赖数据库生成主键和默认时间戳
                } // 事务内账号存在性检查结束
            }); // 账号创建事务结束
        } catch (DuplicateKeyException exception) { // 处理另一实例先完成账号创建的唯一键竞争
            if (userMapper.findByUsername(username).isEmpty()) { // 仅在目标账号确已存在时接受竞争结果
                throw exception; // 其他唯一键错误继续使启动失败
            } // 竞争结果检查结束
        } // 并发账号创建处理结束
    } // 启动账号初始化结束
} // 预置用户组件结束
