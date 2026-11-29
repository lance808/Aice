package com.aice.gateway.persona; // 包声明：人设创建请求位于人设模块
import com.aice.gateway.common.HttpException; // 引入带有状态码的统一业务异常
public record PersonaCreateRequest( // 创建请求：使用驼峰字段并在服务入口手动校验
        String name, // 人设名称：必填且最多一百个字符
        String tone, // 自由语气文本：必填且最多两千个字符
        String citationPolicy, // 引用策略：只接受规定的大写枚举值
        String refusalPolicy, // 拒答策略：只接受规定的大写枚举值
        String description, // 简介：最多五百字
        String prompt, // 系统提示词：最多八千字
        String modelId, // 绑定模型编号：可空
        Double temperature, // 温度：0 到 2
        String avatar, // 头像标记：最多四十字
        Boolean isDefault // 是否默认人设
) { // 创建请求记录体开始
    public void validate() { // 手动校验请求，供控制器外的服务调用共同复用
        validateFields(name, tone, citationPolicy, refusalPolicy); // 校验创建和更新共用的业务字段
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
    } // 创建校验结束

    static void validateFields(String name, String tone, String citationPolicy, String refusalPolicy) { // 统一字段校验避免创建与更新规则漂移
        if (name == null || name.isBlank() || name.length() > 100) { // 名称拒绝空白以及超长内容
            throw new HttpException(400, 40001, "name必填且长度不能超过100"); // 返回明确的参数错误
        } // 名称校验结束
        if (tone == null || tone.isBlank() || tone.length() > 2000) { // 语气是自由短文本，不限制为预设枚举
            throw new HttpException(400, 40001, "tone必填且长度不能超过2000"); // 返回明确的语气校验错误
        } // 语气校验结束
        if (!"REQUIRED".equals(citationPolicy) && !"OPTIONAL".equals(citationPolicy)) { // 引用策略严格匹配约定值
            throw new HttpException(400, 40001, "citationPolicy必须为REQUIRED或OPTIONAL"); // 非法引用策略返回参数错误
        } // 引用策略校验结束
        if (!"STRICT".equals(refusalPolicy) && !"EXPLAIN".equals(refusalPolicy)) { // 拒答策略严格匹配约定值
            throw new HttpException(400, 40001, "refusalPolicy必须为STRICT或EXPLAIN"); // 非法拒答策略返回参数错误
        } // 拒答策略校验结束
    } // 共用字段校验结束
} // 创建请求记录结束