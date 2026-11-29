package com.aice.gateway.persona; // 包声明：人设更新请求位于人设模块
import com.aice.gateway.common.HttpException; // 引入统一状态异常以表达参数错误
public record PersonaUpdateRequest( // 全量更新请求：所有业务字段和当前版本均为必填
        String name, // 更新后的名称：最多一百个字符
        String tone, // 更新后的自由语气文本：最多两千个字符
        String citationPolicy, // 更新后的引用策略
        String refusalPolicy, // 更新后的拒答策略
        Integer version, // 客户端读取的当前版本：包装类型用于区分缺失值
        String description, // 简介
        String prompt, // 系统提示词
        String modelId, // 绑定模型编号
        Double temperature, // 温度
        String avatar, // 头像标记
        Boolean isDefault // 是否默认人设
) { // 更新请求记录体开始
    public void validate() { // 服务入口调用的手动校验
        PersonaCreateRequest.validateFields(name, tone, citationPolicy, refusalPolicy); // 复用创建请求的字段规则
        if (description != null && description.length() > 500) {
            throw new HttpException(400, 40001, "description最多500字");
        }
        if (prompt != null && prompt.length() > 8000) {
            throw new HttpException(400, 40001, "prompt最多8000字");
        }
        if (modelId != null && modelId.length() > 100) {
            throw new HttpException(400, 40001, "modelId最多100字");
        }
        if (avatar != null && avatar.length() > 40) {
            throw new HttpException(400, 40001, "avatar最多40字");
        }
        if (temperature != null && (temperature < 0 || temperature > 2)) {
            throw new HttpException(400, 40001, "temperature必须在0到2之间");
        }
        if (version == null || version < 1 || version == Integer.MAX_VALUE) { // 版本必须存在且能够安全递增
            throw new HttpException(400, 40001, "version必填且必须为可递增的正整数"); // 缺失或非法版本返回参数错误
        } // 版本校验结束
    } // 更新校验结束
} // 更新请求记录结束