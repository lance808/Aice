package com.aice.gateway.persona; // 包声明：人设模块的事务业务层

import com.aice.gateway.common.HttpException; // 引入统一业务异常以表达参数、资源和版本错误
import java.util.List; // 引入列表类型承载人设及历史查询结果
import org.springframework.stereotype.Service; // 引入服务注解供容器发现业务组件
import org.springframework.transaction.annotation.Transactional; // 引入事务注解保证快照、变更和审计共同提交

@Service // 声明人设业务服务，供控制器通过构造器注入
public class PersonaService { // 人设服务：集中维护所有权、乐观锁和审计一致性
    private final PersonaMapper mapper; // 人设仓储依赖

    public PersonaService(PersonaMapper mapper) { // 构造器注入仓储
        this.mapper = mapper; // 保存数据库访问入口
    } // 服务构造器结束

    @Transactional // 创建人设和创建审计处于同一个事务，任意写入失败均回滚
    public PersonaResponse create(long userId, PersonaCreateRequest request) { // 创建当前用户的人设
        if (request == null) { // 直接调用服务时同样拒绝空请求
            throw new HttpException(400, 40001, "创建请求不能为空"); // 使用统一参数错误而非空指针异常
        } // 创建请求存在性检查结束
        request.validate(); // 手动校验自由文本长度和策略取值
        long id = mapper.insert(userId, request); // 插入初始版本为一的人设并取得可靠标识
        mapper.insertAction(userId, id, "CREATE", null, 1); // 创建操作不写历史，审计前版本为空且后版本为一
        return requireActive(userId, id); // 返回数据库时间等完整的已创建对象
    } // 创建业务结束

    @Transactional(readOnly = true) // 列表查询使用只读事务
    public List<PersonaResponse> list(long userId) { // 返回当前用户有效人设列表
        return mapper.list(userId); // 仓储查询自带用户及未删除条件
    } // 列表业务结束

    @Transactional(readOnly = true) // 单条读取使用只读事务
    public PersonaResponse get(long userId, long id) { // 获取当前用户的人设详情
        return requireActive(userId, id); // 不存在、非所属和已删除均返回相同的未找到错误
    } // 详情业务结束

    @Transactional // 读取旧值、比较版本、写入快照及审计必须在一个事务中完成
    public PersonaResponse update(long userId, long id, PersonaUpdateRequest request) { // 按客户端版本全量更新指定人设
        PersonaResponse before = requireActive(userId, id); // 先验证所有权并保存真正变更前的旧值
        if (request == null) { // 直接调用服务时也验证请求存在
            throw new HttpException(400, 40001, "更新请求不能为空"); // 空请求返回明确参数错误
        } // 更新请求存在性检查结束
        request.validate(); // 手动检查所有字段并强制要求合法版本
        if (before.version() != request.version()) { // 客户端版本已经过期时直接拒绝更新
            throw conflict(); // 用冲突状态指导客户端重新读取
        } // 读取版本比较结束
        if (mapper.update(userId, id, request) != 1) { // 数据库条件更新进一步防止并发覆盖
            throw conflict(); // 零行更新不能继续写入历史和审计
        } // 数据库乐观锁检查结束
        mapper.insertHistory(userId, before); // 成功更新后写入先前读取的旧快照，失败会回滚更新
        mapper.insertAction(userId, id, "UPDATE", before.version(), before.version() + 1); // 审计记录精确的版本流转
        if (Boolean.TRUE.equals(request.isDefault())) { // 更新为默认人设时清除同用户其他默认
            mapper.setDefault(userId, id);
        }
        return requireActive(userId, id); // 返回递增版本和数据库生成的新更新时间
    } // 更新业务结束

    @Transactional // 默认人设切换与审计同一事务
    public PersonaResponse setDefault(long userId, long id) { // 设置当前用户的默认人设
        requireActive(userId, id); // 不存在或已删除统一 404
        mapper.setDefault(userId, id); // 同一用户只保留一个默认
        return requireActive(userId, id); // 返回最新状态
    } // 默认人设业务结束

    @Transactional // 删除状态、版本递增、旧快照和删除审计共享事务
    public void delete(long userId, long id) { // 软删除指定人设并保留归属信息
        PersonaResponse before = requireActive(userId, id); // 删除仅允许作用于所属且尚未删除的人设
        if (before.version() == Integer.MAX_VALUE) { // 避免版本递增超出服务可表示范围
            throw conflict(); // 已无法递增时拒绝本次变更
        } // 删除版本范围检查结束
        if (mapper.softDelete(userId, id, before.version()) != 1) { // 按刚读取的旧版本执行条件软删除
            throw conflict(); // 并发变更使条件不成立时回滚并返回冲突
        } // 软删除乐观锁检查结束
        mapper.insertHistory(userId, before); // 保存删除前状态，允许用户之后查询历史
        mapper.insertAction(userId, id, "DELETE", before.version(), before.version() + 1); // 软删除也作为独立版本记录审计
    } // 删除业务结束

    @Transactional(readOnly = true) // 所有权判断和历史查询使用同一个只读事务
    public List<PersonaHistoryResponse> history(long userId, long id) { // 返回当前用户的人设旧版本列表
        requireOwned(userId, id); // 所属人设即使已经软删除也可访问历史
        return mapper.history(userId, id); // 历史查询继续绑定用户条件，防止交叉读取
    } // 历史业务结束

    @Transactional(readOnly = true) // 所有权判断和审计查询使用同一个只读事务
    public List<PersonaActionResponse> actions(long userId, long id) { // 返回当前用户的人设操作审计
        requireOwned(userId, id); // 软删除后仍保留所有者的审计查看权限
        return mapper.actions(userId, id); // 审计查询同样绑定人设和用户双重条件
    } // 审计业务结束

    private PersonaResponse requireActive(long userId, long id) { // 统一有效人设访问规则
        return mapper.findActive(userId, id).orElseThrow(PersonaService::notFound); // 所有访问失败均用同一错误隐藏资源存在性
    } // 有效人设检查结束

    private void requireOwned(long userId, long id) { // 统一历史和审计的归属检查
        mapper.findOwned(userId, id).orElseThrow(PersonaService::notFound); // 不过滤删除标记，且不把记录返回给外部
    } // 所有权检查结束

    private static HttpException notFound() { // 构造隐藏跨用户资源存在性的统一异常
        return new HttpException(404, 40401, "人设不存在"); // 不区分已删除、未创建或无访问权限
    } // 未找到异常工厂结束

    private static HttpException conflict() { // 构造乐观锁冲突异常
        return new HttpException(409, 40901, "人设版本冲突，请重新获取后重试"); // 返回冲突状态且不自动覆盖其他更新
    } // 冲突异常工厂结束
} // 人设事务服务类结束
