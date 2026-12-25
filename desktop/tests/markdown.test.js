import test from 'node:test'; // 使用Node内置测试执行器，不额外引入依赖。
import assert from 'node:assert/strict'; // 严格断言直接比对渲染出的HTML片段。
import { readFileSync } from 'node:fs'; // 渲染器以普通脚本形式提供，测试用vm加载。
import vm from 'node:vm';

const source = readFileSync(new URL('../src/markdown.js', import.meta.url), 'utf8');
const sandbox = { window: {} };
vm.runInNewContext(source, sandbox, { filename: 'markdown.js' });
const render = (text, options) => sandbox.window.AiceMarkdown.render(text, options); // 页面与测试走同一次实现

test('回答里的强调、行内代码与删除线渲染成标签且不再露出星号', () => {
  assert.equal(render('**结论：可以接入。**'), '<p><strong>结论：可以接入。</strong></p>'); // 整段加粗
  assert.equal(render('这是 *斜体* 和 `inline <b>` 混排'), '<p>这是 <em>斜体</em> 和 <code>inline &lt;b&gt;</code> 混排</p>'); // 行内代码内字符被转义
  assert.equal(render('~~过期~~ 与 __强调__'), '<p><del>过期</del> 与 <strong>强调</strong></p>'); // 删除线与双下划线加粗
  assert.equal(render('**`code` 加粗**'), '<p><strong><code>code</code> 加粗</strong></p>'); // 行内代码与加粗可以嵌套
  assert.equal(render('2 * 3 = 6'), '<p>2 * 3 = 6</p>'); // 单个星号不会被误判为斜体
});

test('GFM表格渲染为真实表格并保留对齐方式', () => {
  const table = ['| 表单项 | 对应 MCP 配置 |', '|---|---:|', '| 连接方式 | stdio 传输 |', '| 认证 | Bearer 令牌 |'].join('\n');
  assert.equal(render(table),
    '<div class="md-table"><table><thead><tr><th>表单项</th><th style="text-align:right">对应 MCP 配置</th></tr></thead>'
    + '<tbody><tr><td>连接方式</td><td style="text-align:right">stdio 传输</td></tr><tr><td>认证</td><td style="text-align:right">Bearer 令牌</td></tr></tbody></table></div>'); // 竖线与分隔行不再原样输出
  const centered = render(['| a | b |', '|:--:|--|', '| 1 | 2 |'].join('\n'));
  assert.match(centered, /<th style="text-align:center">a<\/th>/); // 居中对齐生效
  assert.match(render('| 只有表头 |\n|---|'), /<tbody>|<\/table>/); // 只有表头也能成型
  assert.equal(render('| 不是表格 |'), '<p>| 不是表格 |</p>'); // 缺少分隔行时保持段落
  assert.equal(render('| a | b |\n|---|---|\n| 含 \\| 转义 | x |'), '<div class="md-table"><table><thead><tr><th>a</th><th>b</th></tr></thead><tbody><tr><td>含 | 转义</td><td>x</td></tr></tbody></table></div>'); // 转义竖线留在单元格内
});

test('围栏代码块带语言头与复制按钮且代码内容不被格式化', () => {
  const html = render(['```html', '<input type="text" value="**not bold**">', '```'].join('\n'));
  assert.match(html, /^<div class="code-card"><div class="code-head"><span class="code-lang">html<\/span>/); // 语言标签来自真实围栏信息
  assert.match(html, /<pre><code>&lt;input type=&quot;text&quot; value=&quot;\*\*not bold\*\*&quot;&gt;<\/code><\/pre><\/div>$/); // 代码内标签与星号原样保留
  assert.match(html, /data-copy-text="&lt;input type=&quot;text&quot;/); // 复制按钮携带原始代码
  const multiline = render(['```css', 'a {', '  color: red;', '}', '```'].join('\n'));
  assert.match(multiline, /data-copy-text="a \{&#10;  color: red;&#10;\}"/); // 换行以实体保存，dataset仍还原为多行
  assert.equal(render(['```', 'no language', '```'].join('\n')).includes('<span class="code-lang">text</span>'), true); // 未标语言给出默认标签
  const streaming = render(['```js', 'const a = 1;'].join('\n'));
  assert.match(streaming, /<pre><code>const a = 1;<\/code><\/pre>/); // 未闭合围栏按代码渲染，流式中间态不露出反引号
});

test('标题、分隔线、引用与嵌套列表结构正确', () => {
  const doc = ['# 一级标题', '', '正文段落第一行', '第二行同样在段内', '', '## 二级标题', '', '> 引用内容', '', '- 项目一', '  - 子项', '- 项目二', '', '---'].join('\n');
  const html = render(doc);
  assert.match(html, /<h1>一级标题<\/h1>/);
  assert.match(html, /<p>正文段落第一行<br>第二行同样在段内<\/p>/); // 段内换行保留为换行
  assert.match(html, /<h2>二级标题<\/h2>/);
  assert.match(html, /<blockquote><p>引用内容<\/p><\/blockquote>/);
  assert.match(html, /<ul><li>项目一<ul><li>子项<\/li><\/ul><\/li><li>项目二<\/li><\/ul>/); // 两级列表嵌套闭合正确
  assert.match(html, /<hr \/>/);
  assert.equal(render(['1. 第一', '2. 第二'].join('\n')), '<ol><li>第一</li><li>第二</li></ol>'); // 有序列表
  assert.equal(render(['- 甲', '- 乙', '', '- 丙'].join('\n')), '<ul><li>甲</li><li>乙</li><li>丙</li></ul>'); // 松散列表合并成一列
});

test('正文里的HTML与危险链接被转义而不是执行', () => {
  assert.equal(render('<img src=x onerror=alert(1)>'), '<p>&lt;img src=x onerror=alert(1)&gt;</p>'); // 原始标签不直出
  assert.equal(render('[点我](javascript:alert(1))'), '<p>[点我](javascript:alert(1))</p>'); // 危险协议保留原文，不生成链接
  assert.equal(render('[文档](https://example.com/a?b=1&c=2)'), '<p><a href="https://example.com/a?b=1&amp;c=2" target="_blank" rel="noreferrer noopener">文档</a></p>'); // 外链保留并转义参数
  assert.equal(render('<script>alert(1)</script>'), '<p>&lt;script&gt;alert(1)&lt;/script&gt;</p>'); // 脚本标签只作为文本
});

test('引用编号只在真实来源存在时变成可点角标', () => {
  const withCite = render('睡眠不足会影响恢复 [2]，这是结论。', { citations: [{ number: 2 }] });
  assert.match(withCite, /<button type="button" class="cite" data-cite-num="2">2<\/button>/); // 真实编号可点
  assert.equal(render('睡眠不足会影响恢复 [2]。'), '<p>睡眠不足会影响恢复 [2]。</p>'); // 无来源时保持原文
  assert.equal(render('代码 `[2]` 内的编号不动', { citations: [2] }), '<p>代码 <code>[2]</code> 内的编号不动</p>'); // 行内代码内的编号不被改写
  assert.equal(render('引用 [3]', { citations: ['2', 0, 'x', null] }), '<p>引用 [3]</p>'); // 非法编号被忽略
});

test('空输入与纯空白不产生空标签', () => {
  assert.equal(render(''), '');
  assert.equal(render('   \n\n'), '');
  assert.equal(render(null), '');
  assert.equal(render('单行回答'), '<p>单行回答</p>');
});
