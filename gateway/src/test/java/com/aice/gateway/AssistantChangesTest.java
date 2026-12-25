package com.aice.gateway; // 内置问答受控变更的纯解析验收

import com.aice.gateway.chat.AssistantChanges; // 复用生产解析与剥离规则
import org.junit.jupiter.api.Test; // 声明确定性单元测试
import static org.assertj.core.api.Assertions.assertThat; // 对提案与展示正文做实际断言

class AssistantChangesTest { // 不启动网关即可验证协议边界
    @Test // 受控代码块被提取且不污染展示正文
    void extractsControlledBlocksAndKeepsProse() {
        String answer = "先给出结论。\n\n```aice-change path=\"个人/笔记.md\" reason=\"整理\"\n# 标题\n\n正文\n```\n\n以上为提案。"; // 完整回答包含一个受控块
        AssistantChanges.Parsed parsed = AssistantChanges.parse(answer); // 使用生产解析入口
        assertThat(parsed.proposals()).hasSize(1); // 只接受受控语言标记
        AssistantChanges.Proposal proposal = parsed.proposals().getFirst(); // 读取唯一提案
        assertThat(proposal.targetPath()).isEqualTo("个人/笔记.md"); // 双引号属性原样读取
        assertThat(proposal.reason()).isEqualTo("整理"); // 说明字段进入暂存请求
        assertThat(proposal.content()).isEqualTo("# 标题\n\n正文"); // 正文按行保留而不被截断
        assertThat(parsed.cleaned()).isEqualTo("先给出结论。\n\n\n以上为提案。"); // 只移除受控块与围栏行
        assertThat(AssistantChanges.strip(answer)).doesNotContain("aice-change"); // 展示正文不暴露协议
    }

    @Test // 未闭合块不能被当作提交，也不能吞掉用户可见正文
    void unclosedBlockStaysVisible() {
        String answer = "说明\n```aice-change path=\"个人/草稿.md\"\n# 草稿"; // 缺少结束围栏
        AssistantChanges.Parsed parsed = AssistantChanges.parse(answer); // 未闭合不提交
        assertThat(parsed.proposals()).isEmpty(); // 不能提交不完整正文
        assertThat(parsed.cleaned()).isEqualTo(answer); // 原文完整保留给用户
    }

    @Test // 属性兼容单引号与无空格值，并限制单轮数量
    void parsesAttributesAndCapsCount() {
        String block = "```aice-change path='个人/一.md' operation=WRITE\n正文一\n```\n"; // 单引号与裸值
        AssistantChanges.Parsed parsed = AssistantChanges.parse(block.repeat(4)); // 四个块只接受前三个
        assertThat(parsed.proposals()).hasSize(3); // 超过上限的部分不提交
        assertThat(parsed.proposals().getFirst().operation()).isEqualTo("WRITE"); // 操作类型由调用方继续校验
        assertThat(parsed.cleaned()).contains("aice-change"); // 超过上限的块保持可见而不静默丢失
    }

    @Test // 普通代码块与非受控语言不会被当成提交
    void ignoresOtherFences() {
        String answer = "```markdown\n# 普通示例\n```\n```aice\n{} \n```"; // 普通代码块没有受控标记
        AssistantChanges.Parsed parsed = AssistantChanges.parse(answer); // 解析器只识别 aice-change
        assertThat(parsed.proposals()).isEmpty(); // 不误提交示例代码
        assertThat(parsed.cleaned()).isEqualTo(answer); // 普通围栏原样保留
    }
}
