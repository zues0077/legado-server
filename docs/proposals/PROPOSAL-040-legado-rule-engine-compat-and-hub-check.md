---
id: PROPOSAL-040
title: 书源规则执行引擎 Legado 语义补齐与搜索规则体检端点（hub-check）
status: draft # draft | review | accepted | implemented | rejected
author: Agent & User
date: 2026-12-20
---

# PROPOSAL-040: 书源规则执行引擎 Legado 语义补齐与搜索规则体检端点

## 1. 业务背景与问题痛点

对 1739 个真实书源跑 `GET /api/sources/{id}/debug?keyword=我的` 的**生产实测**结果是：

| 结果 | 占比 | 含义 |
| :--- | ---: | :--- |
| HAS（有结果） | 5.3% | 搜得到书 |
| EMPTY（跑通但 0 结果） | 53.6% | **不报错但拿不到任何书** |
| ERR（抛异常） | 41.1% | 规则执行失败 |

224 条 ERR 的原因分布：

| 原因 | 条数 | 代表错误 |
| :--- | ---: | :--- |
| 网络类（超时/握手/DNS/连接重置/证书） | 68 | `javax.net.ssl.SSLHandshakeException` —— **环境问题，不改** |
| HTTP 4xx / 5xx | 36 / 9 | `上游返回 HTTP 404` —— **站点问题，不改** |
| searchUrl JS 报错 | 35 | `TypeError: Cannot find function headers in object <!DOCTYPE html>…`、`invalid flag 'a' after regular expression`、`ReferenceError: "QDSign"/"org"/"cache" is not defined` |
| URL 选项/模板未解析 | 33 | `url,{ 'charset': '', 'method': 'POST', … }`（单引号伪 JSON）、`/api-search,{…}` 相对路径、`{{cookie.removeCookie(...)}}` 残留、`##$##` 残留 |
| Jsoup 选择器解析报错 | 21 | `tag.tr\|\|id.bookdetail`、`//div[ class="s_list"]`、`.novel-grid-item&&.layui-tab-item-novelContainer[-2]`、`JSon:$..books[*]` |
| SSRF 拦截 | 12 | `拒绝访问内网或本机地址`（11 个域名解析到 `0.0.0.0`，**属真死域名，保持拦截**） |
| JSON 结构不符 | 3 | `Element class kotlinx.serialization.json.JsonLiteral is not a JsonObject` |
| 其它 | 7 | `Invalid header name: "@js\`、`String must not be empty`、`restricted header name: "Connection"`、`Illegal character in fragment/path`、`重定向次数超过限制` |

### 现状代码事实（只读核查）

1. `RuleRunner.splitUrlOptions`（原 1109 行）只认 `,{` 之后的**严格 JSON**；解析失败直接 `return value to null`，
   于是 POST 变 GET、请求头全丢，整串选项被当成 URL 的一部分。
2. `RuleRunner.renderUrl`（原 1243 行）只有 7 条字面 `replace`（`{{page}}`/`{{key}}`/`{{keyword}}`/`<key>`/`{{source.key}}`/`{{source.bookSourceUrl}}`/`{{cookie.removeCookie(source.key)}}`），
   任何其它合法 `{{…}}` 表达式都会原样留在 URL 里。
3. `RuleRunner.nodes()`（原 1260 行）只认「以 `$` 开头」或「JSON 响应且长得像 JSONPath」这一条 JSON 分支，
   其余一律交给 `String.css()` 当 CSS；`@json:`/`@xpath:`/`//` 前缀与 `||`/`&&`/`%%` 并集、负下标（`[-2]`）全部不支持。
4. `NodeValue.selectAllLegado`（原 1700 行）另写了一份 `id.x`/`tag.x`/`class.x` 特判，与 `nodes()` 的 `css()` **口径漂移**。
5. `JsSandbox` 的 `java.get`/`java.post`/`java.connect` 返回**裸字符串**（而不是 Legado 的响应对象），
   书源写 `.headers()` 时直接 `TypeError: Cannot find function headers in object <!DOCTYPE html>…`；
   `cache`/`org`/`Packages` 未注入 ⇒ `ReferenceError`。
6. 生产代码里多处 `Json.parseToJsonElement(text).jsonObject`，对非对象输入抛
   `SerializationException: Element class kotlinx.serialization.json.JsonLiteral is not a JsonObject`。
7. 没有面向「搜不搜得到书」的诊断入口：既有 `POST /api/sources/health-check` 只发一个测活 GET（站点通不通），
   回答不了「这个源搜得到吗、搜不到是为什么」。

---

## 2. 目标与非目标（Goals & Non-Goals）

### Goals

- 按**根因**补齐规则执行引擎的 Legado 语义：URL 选项/模板、选择器（并集/前缀/负下标/区间/专名）、JS 桥接对象、JSON 安全降级。
- 新增 `POST /api/sources/hub-check`：对每个书源跑**真实搜索**，输出三态（OK / EMPTY / FAILED）+ 错误分类（`network`/`ssrf`/`http_4xx`/`http_5xx`/`url_option`/`js_error`/`parse_query`/`json`/`other`）。
- 保持**既有能力与测试语义不变**（`id.x`→`#x`、`tag.x`→`x`、`!a:b:c` 排除、`##正则##替换`、`@js:` 后置处理、`<js>` 链式规则）。

### Non-Goals

- **不**为网络类（68 条）与上游 4xx/5xx（45 条）做任何绕过或重试加重 —— 那是环境/站点问题。
- **不**放宽 SSRF 拦截（12 条里 11 个域名解析到 `0.0.0.0`，属真死域名）。
- **不**为无法安全实现的 JS 能力造替身：`QDSign` 等局部变量级 `ReferenceError` 仍按原样抛出（书源自身缺 jsLib）。
- **不**改上游 `gedoor/legado`；不引入新依赖；不触碰 TTS/缓存/书架等无关模块。
- **不**改既有 `POST /api/sources/health-check` 的语义与返回结构。

---

## 3. 方案设计

### 3.1 URL 选项：宽容解析 Legado 的 `,{…}` JS 字面量

- `splitUrlOptions` 改用**逐个候选试探**：找 `,` 后允许空白再接 `{`，余下部分先严格 JSON、
  失败再走新增的 `parseLooseJson`（**字符级递归下降**，支持单引号字符串、无引号键、尾随逗号、`//` 与 `/* */` 注释、嵌套对象/数组；
  解析不出**完整对象**时返回 null，宁可当没选项也不误切）。
- `headers` 既支持对象也支持字符串形态（`"headers":"{\"Referer\":\"…\"}"`）。
- 选项解析出来后与书源 header 走同一套 `mergeOptions`（不产生重复头）。

### 3.2 URL 模板：`{{…}}` 走 JS 沙箱 + 相对路径 + `##$##`

- `renderUrl`：先剥离 Legado 的 `##$##` 标记；保留 `{{page±N}}`/`{{key}}`/`{{keyword}}`/`<key>` 的**快路径**（性能与语义不变），
  其余 `{{任意 JS 表达式}}`（如 `{{cookie.removeCookie(source.getKey())}}`、`{{source.getKey()}}`、`{{(page-1)*20}}`）
  交给 `JsSandbox.eval` 求值，失败/undefined 回退空串（对齐 Legado `evalJS(it) ?: ""`）。
- `String.absolute(base)`：协议相对 `//host/x` 补 scheme；根相对 `/api-search` 用 `URI(base).resolve`；
  已带 scheme 原样返回；base 不是 http(s)（聚合源 `data:` 载荷）时**不**造假地址。

### 3.3 选择器引擎：并集、前缀、负下标、区间（两条路径统一到一份实现）

新增文件级 `internal` 实现，`RuleRunner.nodes()` 与 `NodeValue.selectAllLegado()` **共用**：

| 语法 | 处理 |
| :--- | :--- |
| `A \|\| B` | 回退：A 命中即取，否则 B（`&&` 并集、`%%` 交错） |
| `@css:` / `@json:` / `@xpath:` / `@js:` / `//…` | `ruleMode()` + `rulePayload()` 判型与剥前缀 |
| `id.x` / `tag.x` / `class.x` / `children` | 段内专名前缀（先剥下标后缀再识别） |
| `!0:1:2` | 排除这些下标；负数从末尾数 |
| `[-1]` / `.-1` | 倒数第 1 个；`[a:b:c]` 为区间（含步长） |

关键点：
- `splitUnion` / `splitAtChain` **引号与括号感知**（`[data-x='a\|\|b']`、属性里的 `@` 不会被切碎）。
- 负下标**不再**丢给 CSS 的 `:nth-of-type(0)`（JSoup 会抛 `SelectorParseException`），改为**取到元素后按个数精确展开**。
- `valueJson` / `valuePlain` 同样支持并集与 `@json:` 前缀；`valuePlain` 增补 `@xpath:` / `//` XPath 取值的支持。

### 3.4 JS 沙箱：响应对象 + `cache`/`org` 只读桥接

- `java.get` / `java.post` / `java.connect` 返回**响应对象**（`body()`、`headers()`、`statusCode()`/`code()`、`url()`、`isSuccessful()`、`cookies()`、`toString()`/`valueOf()`），
  并挂宿主标记 `__legadoResponseBody` 使 `jsValueToString` 取正文而非 `{}`。
  底层新增 `RuleRunner.fetchResponse/fetchDetailed`（保留状态码与响应头），`fetch` 行为不变。
- `cache`：**进程内、会话私有、有上限（512 条 FIFO 淘汰）** 的 KV（`put/get/delete/putMemory/getFromMemory/deleteMemory`），不落盘、不跨源。
- `org.jsoup.Jsoup.parse` / `Packages.org.jsoup.Jsoup.parse`：宿主侧的**只读** HTML 解析桥接（`text/html/outerHtml/attr/select/selectFirst/size`），
  不暴露真实 Java 反射；`Packages` 的其它命名空间**故意不补**（保持 ReferenceError 原貌，见 AGENTS.md 部落知识「缺失 API 严禁张冠李戴」）。

### 3.5 JSON 安全降级

- 新增 `RuleRunner.parseJsonObjectOrNull()`；所有 `jsonObject` 调用点改为 `as? JsonObject` 判空并跳过坏条目
  （`JsSourceRunner.search/chapters`、`AudioTrackSpec` 解析、`jsObjectOrEmpty`、`objectValue` 等），
  不再因 `JsonLiteral is not a JsonObject` 让整条目录/搜索崩掉。

### 3.6 新端点：`POST /api/sources/hub-check`

- **鉴权**：`auth.requireSession(call)`（只读，不强制 CSRF，与 `health-check` 一致）。
- **入参**：`HubCheckRequest(ids: List<String>? = null, keyword: String = "我的", timeoutMs: Long = 30000)`。
- **并发**：`boundedConcurrentMap(targetSources, sourceSearchConcurrency())`。
- **分类**：`hubCheckOneSource` → 有结果 `OK`（`resultCount>0`）/ 无结果 `EMPTY` / 抛错 `FAILED`；
  错误分类由**纯函数** `classifyHubCheckError` 按 message 判据给出（见 §1 表），`summarizeHubCheckError` 单行化并截断到 300 字符。
- **返回**：`HubCheckResponse(total, checkedAt, keyword, results: List<HubCheckItem>)`，
  `HubCheckItem(id, name, url, status, category, error, latencyMs, resultCount)`。
- `SearchSourceOutcome` 新增 `error: Throwable? = null`（默认值，向后兼容），`searchSourceOutcome` 新增 `timeoutMs` 参数（默认 `SEARCH_TIMEOUT_MS`）。
- `legadoApplication` 新增测试注入接缝 `injectedRunner: RuleRunner? = null`（与既有 `injectedImageFetcher` 同风格），
  便于契约测试不触网。

---

## 4. 验收与回归

- 单测：`server/src/test/kotlin/io/legado/server/HubCheckRouteTest.kt`
  - 未登录 401；
  - 正常返回结构与三态（注入 fetcher：OK / EMPTY / FAILED）；
  - `ids` 过滤、未知 id 返回空列表；
  - 错误分类纯函数逐条对应生产实测的 ERR 形态；
  - 摘要截断/单行化/空 message 兜底；分类纯函数可重复。
- 既有回归面（不动语义，需与基线失败集合逐条比对，见 AGENTS.md `[测试/Windows]`）：
  `LegadoRuleCompatTest`、`LegadoRuleCompatAdversarialTest`、`ScriptThrowableNormalizationTest`、
  `JsSandboxCompletionValueTest`、`Issue107RuleTemplateRenderingTest`、`RuleRunnerTest`、`SearchRoutesTest` 等。
- **环境限制（如实记录）**：本次交付机器没有 JDK/Gradle（`java`/`gradle` 均不存在），
  Kotlin 代码**未在本地编译**、`gradlew :server:test` 未运行；上线前必须在有 JDK 21 的环境补跑。

---

## 5. 风险与遗留

| 风险 / 遗留 | 处置 |
| :--- | :--- |
| `java.get/post/connect` 由字符串变成响应对象 | 保留 `toString()/valueOf()` 返回 body，老书源把返回值当字符串拼接行为不变；`java.ajax` 仍返回字符串 |
| 选择器负下标改为「取到元素后展开」 | 旧实现遇负下标直接抛异常（功能本就不存在），新语义严格更健壮；正下标与 `!` 排除语义逐条对照原用例 |
| `QDSign` 等 `ReferenceError` | 属书源自身依赖（外部 jsLib 缺失），**不**造替身，保持原样报错 |
| 生产 5.3% / 53.6% / 41.1% 的分布变化 | 需在有 JDK 的环境重跑同一批 1739 源对照；本提案不改站点/网络侧，预期 EMPTY 中规则类问题减少、ERR 中 `url_option`/`js_error`/`parse_query` 三类显著下降 |
| `doc` 编号 | 本提案顺延为 PROPOSAL-040（039 已被 release-process 占用） |
