# CodeTrace：基于 Spring AI Alibaba 与 MCP 的分布式微服务智能排障平台设计方案

> **文档版本**：v1.0（Antigravity 设计版）  
> **适用对象**：吉祥航空 AI 创新大赛初赛方案评审、MVP 系统落地开发与初赛项目书 PPT 编写  
> **核心定位**：面向 Java + SpringCloud Alibaba 微服务技术栈的“主动问询 + 被动事件触发 + 知识自进化”一体化线上问题智能定位平台

---

## 一、作品总览与初赛评审对标

### 1.1 一句话价值主张

**将线上故障排查从“跨 6 个平台人工拼凑线索”的经验驱动模式，重构为“AI 智能体自动多源取证、证据链交叉验真、根因精准触达并持续沉淀知识”的智能化排障新范式。**

### 1.2 核心定位与问题回应

针对研发与运维日常面临的线上异常排查耗时长、跨系统信息割裂、夜间告警响应慢、排查经验难沉淀等核心痛点，本方案提出 **CodeTrace** 智能排障平台，完整回应原始构想中的三大建设目标与三大落地难题：

| 维度 | 核心诉求 | 本方案落地解法 |
| --- | --- | --- |
| **场景一：主动问询** | 用户在对话中输入异常工单/现象，AI 调用多工具推理得到根因与答案 | 基于 Spring AI Alibaba Graph 构建多步推理诊断 Agent，支持自然语言输入订单号/TraceID/报错片段，自动串联日志、数据库、缓存与代码提交给出证据化根因报告 |
| **场景二：事件触发** | 监控到高频错误日志或 CPU/内存/磁盘/GC 异常时，自动排查并通知订阅人 | 接入 Prometheus/Alertmanager 告警 Webhook，经告警收敛降噪后自动触发无人值守诊断流水线，通过企业微信/邮件向服务负责人推送“告警 + 根因 + 止血建议”一体化卡片 |
| **知识沉淀闭环** | 所有异常场景可沉淀为知识库，作为后续排查参考 | 设计标准故障知识卡片 Schema 与“一键采纳/纠偏 → 脱敏入库 → 相似故障优先召回”自进化飞轮，越用越快、越用越准 |
| **落地难题 1：缺完备细节** | 仅有初步设想，缺少工程级系统落地细节 | 完整输出四层架构、MCP 工具契约、状态机流转、数据/知识/本体模型与企业级只读安全护栏 |
| **落地难题 2：无机器资源** | 需在个人 8-16GB 电脑搭建极简完整的靶场与系统 | 采用“本地极简轻量版 ↔ 公司生产栈”双态解耦架构，本地 Docker Compose 总内存控制在 **3.0~5.2GB**，生产环境通过 Spring Profile 零改造平移 |
| **落地难题 3：缺演示案例** | 作品演示需要完整可重演的异常流程案例 | 内置航司轻量 3 服务靶场 + Chaos Controller 故障一键注入台，配套 **3 个主演示闭环案例 + 1 个扩展案例 + 5 分钟现场剧本** |

### 1.3 初赛四大评价维度得分布局

| 评审维度（权重） | 核心评价要点 | 本方案针对性得分设计 |
| --- | --- | --- |
| **方案设计完整性（30%）** | 业务痛点、场景优化、功能规划、关键能力、数据知识本体、可沉淀资产 | 全文严格对齐初赛项目书模板 10 大模块，覆盖 As-Is/To-Be 泳道对比、数据源流向、AI 三要素（数据/知识/本体）及 4 类可沉淀资产 |
| **业务价值性（30%）** | 精准切中真实痛点、AI 重构流程、可量化收益、具备可复制推广潜力 | 紧贴公司 Java/SpringCloud Alibaba 真实技术栈，直击研发运维高频痛点（MTTR 缩短、工时释放、告警降噪），按微服务接入标准可零门槛推广至航司各业务域 |
| **Demo 实现与效果（20%）** | MVP 选择聚焦合理、端到端稳定运行、直观验证 AI 能力提升 | 聚焦“工单链路异常 + 监控可用性异常 + 知识二次命中”最小高价值闭环；内置一键故障注入控制台与本地 8-16GB 极简靶场，确保现场零翻车端到端真跑演示 |
| **方案创新性（20%）** | 独创性与差异化亮点，突破简单套壳通用大模型做法 | 提出“Java 原生 Spring AI Alibaba + MCP 标准化只读工具层 + 服务拓扑本体辅助推理 + 证据溯源防幻觉 + 知识自进化飞轮”五维创新架构 |

---

## 二、业务背景、痛点洞察与流程重构

### 2.1 现有线上排障核心痛点

在典型的航司分布式微服务体系（SpringCloud Alibaba + Nacos + ELK + Prometheus + MySQL + Redis + Kafka + GitLab + Jenkins）中，一次普通的线上异常排查普遍存在以下四大卡点：

1. **多系统割裂，“人肉上下文切换”成本极高**：排查一个“订单状态异常”工单，研发需依次登录工单系统 → MySQL 查订单表 → ELK 搜 TraceID 跨服务日志 → Redis 查缓存锁 → Prometheus 看接口耗时 → GitLab 查最近发布代码，单次排查平均耗时 30~90 分钟。
2. **监控告警“只报现象不报原因”，夜间响应压力大**：Prometheus/ELK 告警往往仅提示“Pod 内存 > 85%”或“5xx 错误率飙升”，且下游雪崩易引发数十条级联告警风暴，值班人员半夜被叫醒后仍需手工拉指标、翻堆栈才能判断根因与止血方式。
3. **跨服务链路异常数据定位门槛高**：业务链路涉及订单、航班舱位、会员积分等多个服务，新人或跨团队研发不熟悉上下游拓扑与隐性缓存/消息逻辑，极易误判根因导致反复转单。
4. **排障经验强依赖个人，“同类坑反复踩”**：故障处理完毕后，根因分析多散落在企业微信聊天记录或个人笔记中，缺乏结构化沉淀与主动召回机制，类似故障复现时仍需从零排查。

### 2.2 场景一流程重构：主动问询（工单/链路异常）

```mermaid
flowchart LR
    subgraph ASIS["原业务流程 As-Is（耗时 30-90 分钟）"]
        A1["客服/业务提异常工单"] --> A2["研发手工查 MySQL 订单状态"]
        A2 --> A3["登录 ELK 按 TraceID 跨服务翻日志"]
        A3 --> A4["登录 Redis/Kafka 核对中间状态"]
        A4 --> A5["登录 GitLab 排查近期代码提交"]
        A5 --> A6["人工汇总回复工单（经验随聊天流失）"]
    end

    subgraph TOBE["AI 重构后流程 To-Be（耗时 1-3 分钟）"]
        B1["研发/运维输入工单描述或订单号"] --> B2["CodeTrace Agent 检索历史故障知识库"]
        B2 --> B3["并行调用 MCP 只读工具自动取证（DB/日志/缓存/代码）"]
        B3 --> B4["交叉验真生成带证据链的根因与修复建议"]
        B4 --> B5["研发复核执行修复并一键沉淀至知识库"]
    end
```

### 2.3 场景二流程重构：事件触发（监控/可用性异常）

```mermaid
flowchart LR
    subgraph ASIS2["原监控响应流程 As-Is（被动救火）"]
        C1["Prometheus/日志触发多条级联告警"] --> C2["值班群告警刷屏难辨主因"]
        C2 --> C3["值班研发人工登录 Grafana/ELK/Jenkins"]
        C3 --> C4["逐项排查 JVM/连接池/错误堆栈/发布记录"]
        C4 --> C5["定位根因并人工止血恢复"]
    end

    subgraph TOBE2["AI 重构后流程 To-Be（事件驱动自动诊断）"]
        D1["Alertmanager Webhook 推送原始告警"] --> D2["告警聚合去重与拓扑根因抑制"]
        D2 --> D3["自动触发诊断 Agent 拉取指标+高频Error+最近发布"]
        D3 --> D4["30秒内推送企微/邮件根因诊断与应急止血卡片"]
        D4 --> D5["负责人按建议快速止血并确认沉淀知识"]
    end
```

### 2.4 核心痛点与变革点对照

| 环节 | 现状痛点 | AI 重构变革点 |
| --- | --- | --- |
| **信息采集** | 人工在 5~6 个运维平台间复制粘贴 TraceID 与时间窗 | **工具编排自动化**：MCP 统一封装只读工具，Agent 一键并行拉取多源证据 |
| **告警处置** | 告警只报症状、级联风暴噪音频发 | **从“报现象”到“送根因”**：告警先收敛降噪，再自动出诊断报告主动推给责任人 |
| **根因推理** | 依赖资深工程师脑内拓扑与经验猜测 | **拓扑本体 + 证据验真**：结合服务依赖图谱与代码变更记录，结论强制附带原始证据 |
| **知识复用** | 复盘文档沉睡，下次故障继续从头查 | **诊断即沉淀，沉淀即提速**：一键归档故障卡片，同类问题二次发生秒级命中历史解法 |

---

## 三、总体架构与 Java 原生技术选型

### 3.1 四层系统总体架构

本方案坚持 **Java 原生主导**，充分复用公司 Spring Boot / SpringCloud Alibaba 技术栈积累，降低研发学习成本与后续内部推广阻力。

```mermaid
flowchart TD
    subgraph L1["应用交互与触达层"]
        W1["Web 智能诊断工作台（对话问询/证据链抽屉/知识管理）"]
        W2["Chaos Controller 靶场故障注入控制台（Demo演示专用）"]
        W3["企业微信 Webhook / 邮件通知触达与反馈回调"]
    end

    subgraph L2["AI 编排与推理层（Spring Boot 3 + Spring AI Alibaba）"]
        A1["路由与意图识别节点（主动问询 / 告警事件分发）"]
        A2["告警收敛与降噪引擎（滑动窗口 + 指纹去重 + 拓扑抑制）"]
        A3["诊断状态机 Graph（知识召回 -> 并行取证 -> 交叉验真 -> 报告生成）"]
        A4["安全护栏与防幻觉校验器（SQL AST只读校验 / PII脱敏 / 证据绑定）"]
        A5["大模型统一适配层（OpenAI兼容API：Qwen / DeepSeek / 公司模型网关）"]
    end

    subgraph L3["MCP 标准化工具接入层（只读隔离）"]
        M1["LogQueryTool（日志检索）"]
        M2["MetricQueryTool（PromQL指标）"]
        M3["TraceLookupTool（链路追踪）"]
        M4["DbReadOnlyTool（只读查数）"]
        M5["RedisInspectTool（缓存检查）"]
        M6["CodeCommitTool（源码与变更）"]
        M7["KnowledgeRagTool（历史故障召回）"]
    end

    subgraph L4["数据、知识与基础设施层（双态适配：local-lite / prod）"]
        D1["可观测数据（本地 Loki+Prometheus / 生产 ELK+Prometheus）"]
        D2["业务与中间件（本地极简 MySQL+Redis+Kafka / 生产集群）"]
        D3["代码与发布（本地 JGit 源码库 / 生产 GitLab+Jenkins API）"]
        D4["知识与本体库（本地 pgvector+JSON拓扑 / 生产 Milvus+CMDB）"]
    end

    W1 --> A1
    W2 -.->|"注入演示故障"| D2
    D1 -.->|"Alertmanager Webhook"| A2
    A2 --> A3
    A1 --> A3
    A3 <--> A4
    A3 <--> A5
    A3 --> W1
    A3 --> W3
    A4 --> M1 & M2 & M3 & M4 & M5 & M6 & M7
    M1 & M2 & M3 --> D1
    M4 & M5 --> D2
    M6 --> D3
    M7 --> D4
```

### 3.2 核心设计原则：本地极简靶场 ↔ 公司生产栈“零改造”双态映射

针对“当前无机器资源、需在 8-16GB 个人电脑运行，但又要对接公司生产全栈”的矛盾，系统在 MCP 工具层采用 **Hexagonal Adapter（六边形适配器）模式 + Spring Profile 切换**：所有 AI Agent 只面向统一 MCP 工具接口编程，底层数据源通过 `spring.profiles.active=local-lite` 或 `prod` 一键切换。

| 技术领域 | 公司生产技术栈（`prod`） | 本地极简靶场平替（`local-lite`，8-16GB 适用） | 统一抽象层与无缝切换说明 |
| --- | --- | --- | --- |
| **AI 编排框架** | Spring Boot 3.3 + Spring AI Alibaba | **完全一致** | 本地与生产零差异，直接复用公司 Java 研发技能 |
| **大语言模型** | 公司内部大模型网关 / 私有化 Qwen/DeepSeek | OpenAI 兼容 API（如 DeepSeek / Qwen 云端 API） | 修改 `spring.ai.openai.base-url` 与 `api-key` 即可切换，本机 0 显存占用 |
| **微服务架构** | SpringCloud Alibaba + Nacos 集群 | 3 个轻量航司微服务（`-Xmx192m`）+ 轻量 Nacos 单机（8GB 模式可降级静态配置） | 保留真实 HTTP/Feign/Kafka 调用链路与 TraceID 透传 |
| **日志系统** | ELK（Elasticsearch + Logstash + Kibana，单机吃 4GB+） | **Grafana Loki + Promtail**（单容器仅 ~150MB） | 统一 `LogQueryTool` 接口；本地调 Loki LogQL，生产切 `ElasticsearchLogAdapter` |
| **监控与告警** | Prometheus + Alertmanager | **完全一致**（轻量配置，合计 ~220MB） | 100% 复用真实 PromQL、Micrometer 埋点与 Alertmanager Webhook 协议 |
| **关系型数据库** | MySQL 集群（只读从库） | **MySQL 8.0 极简配置**（缓冲池 128MB，容器 ~300MB） | 统一 `DbReadOnlyTool`，严格绑定只读账号与表白名单 |
| **缓存系统** | Redis 集群 | **Redis 7 Alpine**（~40MB） | 统一 `RedisInspectTool`，生产与本地命令一致（仅放行只读命令） |
| **消息队列** | Kafka 集群 | **Kafka KRaft 单节点 / Redpanda**（~300MB，8GB 模式可选启） | 保留原生 Kafka 协议与 Consumer Lag 监控指标 |
| **向量知识库** | Milvus 集群 | **PostgreSQL 16 + pgvector**（~150MB，兼任系统元数据表与向量库） | 基于 Spring AI `VectorStore` 统一抽象；生产引入 `spring-ai-milvus-store` 即可平滑迁移 |
| **代码与发布** | GitLab + Jenkins | **JGit 直读本地靶场 Git 仓库**（0 额外容器内存） | 统一 `CodeCommitTool` 接口；生产切换 `GitLabApiCodeAdapter` + `JenkinsBuildAdapter` |
| **通知触达** | 企业微信机器人 / 公司 SMTP 邮件 | **企业微信测试群 Webhook + 本地 Mailpit 邮件捕获器**（~30MB） | Mailpit 提供 Web 界面实时查看发出的 HTML 诊断邮件，断网环境也可流畅演示 |

### 3.3 业务数据源及集成流向（对应 PPT Slide 13）

| 数据域 | 数据源 | 采集/访问方式 | 核心字段内容 | 实时性要求 |
| --- | --- | --- | --- | --- |
| **指标与告警域** | Prometheus / Alertmanager | HTTP Webhook 推送 + PromQL 按需拉取 | CPU、JVM Heap/GC、Hikari 连接池、HTTP 5xx/P99、Kafka Lag | 秒级（15s 抓取） |
| **日志与链路域** | Loki（生产 ELK） | LogQL / ES DSL 按 TraceID、服务名、时间窗查询 | `timestamp`、`traceId`、`service`、`level`、`exceptionStack` | 秒级 |
| **业务状态域** | MySQL（只读库）/ Redis | JDBC 只读连接 / Lettuce 只读命令 | 机票订单表、舱位锁定表、分布式锁与缓存快照 | 实时 |
| **代码变更域** | Local Git（生产 GitLab/Jenkins） | JGit / REST API | 最近 N 次 Commit Diff、报错类行号上下文、构建发布时间 | 准实时 |
| **拓扑与知识域** | CMDB 拓扑配置 + 向量知识库 | 内存/数据库加载 + Hybrid Vector Search | 服务上下游依赖、责任人映射、历史故障卡片、SRE SOP | 实时 |

---

## 四、核心场景与 AI 智能体详细设计

### 4.1 场景一：主动问询（工单/调用链路数据异常定位）

#### 4.1.1 适用人群与场景描述
- **使用人群**：一线业务研发、值班 SRE、技术支持/客服二线。
- **触发时机**：收到异常业务工单（如“旅客已支付但机票未出票”、“航班余座扣减与订单数不一致”），用户在 Web 诊断工作台用自然语言描述问题（可粘贴工单号、订单号、TraceID 或报错截图文字）。

#### 4.1.2 Spring AI Alibaba Graph 状态机设计

采用 **确定性工作流 + 自主工具调用（Hybrid Graph + ReAct）** 模式，避免纯自由 ReAct 导致的死循环、Token 爆炸和排查漏项：

```mermaid
sequenceDiagram
    actor User as 研发/运维人员
    participant UI as CodeTrace Web工作台
    participant Graph as Spring AI Alibaba 诊断Graph
    participant KB as 历史故障知识库
    participant MCP as MCP只读工具集
    participant LLM as 大模型推理引擎

    User->>UI: 输入工单问题（例：订单HO20261213001已支付但仍待出票）
    UI->>Graph: 创建诊断会话（SSE流式推送思考与取证步骤）
    Graph->>LLM: 1. 实体提取与意图识别（orderNo / service / timeWindow）
    Graph->>KB: 2. 检索相似历史故障案例（Hybrid Search Top3）
    KB-->>Graph: 返回相似案例（或空）
    Graph->>MCP: 3. 第一轮并行取证：查订单DB + 查舱位DB + 提取TraceID
    MCP-->>Graph: 返回业务快照与关键TraceID
    Graph->>MCP: 4. 第二轮深度取证：按TraceID查跨服务日志 + 查Redis锁 + 查近期Git提交
    MCP-->>Graph: 返回异常堆栈、缓存状态与可疑代码Commit Diff
    Graph->>LLM: 5. 交叉验真（Cross-Check）：对齐数据状态/日志/代码逻辑
    LLM-->>Graph: 输出结构化根因报告（含证据引用ID、影响面、修复建议）
    Graph-->>UI: 流式渲染诊断报告 + 原始证据抽屉 + 一键沉淀知识按钮
```

#### 4.1.3 结构化诊断报告输出规范

Agent 最终输出严格遵循结构化模板，前端渲染为可读性极强的诊断卡片：
1. **根因结论摘要**（一句话定性 + 置信度评分，如 `92%`）
2. **故障时间线与跨服务证据链**（按时间排序，每条附带可展开查看的原始日志/SQL 结果/代码片段）
3. **代码级/数据级根因定位**（精确到类、方法、行号与可疑 Git Commit）
4. **影响范围评估**（是否影响其他订单、是否存在脏数据扩散风险）
5. **处置与修复建议**（应急数据订正 SQL 草案 + 代码修复 Diff 建议，标注“需人工复核执行”）
6. **相似历史案例引用**（若命中知识库，展示关联历史工单与当时处置结果）

---

### 4.2 场景二：事件触发（监控指标/错误日志可用性异常）

#### 4.2.1 告警收敛降噪引擎（防告警风暴核心模块）

当底层服务（如 `flight-seat-service`）发生 Full GC 或数据库连接池耗尽时，上游 `ticket-order-service` 也会同时触发超时与 5xx 告警。若不对原始告警做前置处理，AI 会被重复触发数十次并浪费大量 Token。

因此系统设计了三层前置收敛策略：
1. **指纹去重（Fingerprint Dedup）**：按 `alertName + serviceName + instance` 生成告警指纹，在 **3 分钟滑动窗口** 内合并重复触发，仅启动一次诊断任务。
2. **拓扑根因抑制（Topology Suppression）**：读取服务依赖本体（`ticket-order -> flight-seat -> mysql`），若 60 秒内上下游同时告警，自动将上游超时告警归并为“受影响症状”，优先对最底层根因节点发起诊断。
3. **冷却抑制（Cooldown）**：同一服务同一类型告警在未恢复前进入 15 分钟静默期，仅在严重度升级（Warning → Critical）时追加通知。

#### 4.2.2 无人值守自动诊断流水线与触达机制

1. **告警接收**：Alertmanager 将告警 JSON 推送至 `/api/v1/webhooks/alertmanager`。
2. **上下文自动装配**：根据告警标签中的 `service` 匹配本体图谱，自动获取该服务的 Git 仓库路径、关联中间件、责任人企微账号/邮箱及最近 24 小时发布记录。
3. **定向取证（按告警类型路由 SOP）**：
   - **JVM / 内存 / GC 类告警**：拉取最近 15 分钟 Heap 使用率、Old Gen 曲线、Full GC 次数/耗时 + 高频 `OutOfMemoryError` 日志 + 最近代码变更（重点检索集合/缓存相关 Diff）。
   - **数据库 / 连接池 / 5xx 高频错误告警**：拉取 HikariCP Active/Pending 连接数、HTTP 5xx 速率与 P99 耗时 + Loki 高频 Error 堆栈聚合 Top3 + 对应 Controller/DAO 代码。
   - **磁盘 / CPU / Kafka 积压类告警**：拉取系统负载/线程状态/Consumer Group Lag 指标 + 消费端异常日志。
4. **精准触达（企业微信 Markdown 卡片 + HTML 邮件）**：
   - 推送内容包含：**故障级别、影响服务、一句话根因、核心指标异常截图数据、定位到的代码行/变更人、应急止血建议（如临时限流/重启/回滚版本）**。
   - 卡片底部提供交互链接：`[查看完整证据链]`、`[确认根因并沉淀知识库]`、`[标记误报/纠偏]`。

---

### 4.3 MCP 标准化只读工具契约设计

系统基于 MCP（Model Context Protocol）思想封装 7 个标准工具（通过 Spring AI `@Tool` 注解或独立 MCP Server 暴露），所有工具强制只读、限流、超时熔断（单工具超时 5s）：

| 工具名称 | 核心职责 | 关键入参 | 返回摘要结构 | 本地/生产适配 |
| --- | --- | --- | --- | --- |
| `query_logs` | 按服务、TraceID、关键词、级别检索并聚合错误日志 | `service`, `traceId`, `keyword`, `level`, `minutes` | 匹配日志条数、TopN 错误堆栈聚类、原始日志片段 | 本地 Loki / 生产 ELK |
| `query_metrics` | 查询服务 CPU、JVM GC、连接池、QPS、5xx 指标趋势 | `service`, `metricPreset`, `minutes` | 当前值、峰值、基线对比、异常波动时间点 | Prometheus PromQL |
| `trace_lookup` | 根据订单号或 TraceID 串联跨服务调用耗时与报错节点 | `traceId` / `bizKey` | 调用树 Span 列表、各节点耗时与状态码 | 日志 TraceID 聚合 / 生产 SkyWalking/Zipkin |
| `query_db_readonly` | 执行只读 SQL 核查业务数据与状态一致性 | `bizDomain`, `sql` | 字段列表与数据行（强制 `LIMIT 50` 且脱敏） | MySQL 只读账号 + AST 校验 |
| `inspect_redis_key` | 检查分布式锁、幂等键、业务缓存值及 TTL | `keyPattern` | Key 存在性、类型、脱敏后 Value、剩余 TTL | Redis 只读命令（仅 `GET/TTL/HGETALL`） |
| `search_code_and_commits` | 读取报错类附近源码片段及最近 N 次 Git 提交 Diff | `service`, `className`, `lineNumber`, `recentCommits` | 源码上下文（前后 20 行）、最近提交作者/时间/Diff | 本地 JGit / 生产 GitLab API |
| `search_incident_kb` | 从异常知识库召回相似历史故障与处置 SOP | `symptomText`, `service`, `errorType`, `topK` | 匹配度评分、历史根因、当时验证的排查路径与修复方案 | 本地 pgvector / 生产 Milvus |

---

### 4.4 AI 支撑三要素设计：数据、知识与本体（对应 PPT Slide 17）

#### 4.4.1 AI 能力三元支撑矩阵

| 关键 AI 能力 | AI 需要什么数据（事实与信息） | AI 需要什么知识（规则、SOP 与经验） | AI 需要理解什么业务/系统关系（本体 Ontology） |
| --- | --- | --- | --- |
| **跨服务链路异常定位** | 订单/舱位 DB 状态、跨服务 Trace 日志、Redis 缓存与锁、Git 变更记录 | 微服务交易状态机流转规则、幂等与分布式事务排查 SOP、历史数据不一致案例 | `业务工单 -> 订单 -> 航班舱位 -> 微服务接口 -> 数据库表/缓存Key -> 代码仓库` |
| **监控告警自动归因** | Prometheus 指标时序（JVM/CPU/连接池/5xx）、高频 Error 堆栈、发布记录 | 告警收敛抑制规则、GC/OOM/连接池耗尽诊断决策树、应急止血预案 | `告警事件 -> 监控指标 -> 微服务实例 -> 下游中间件依赖 -> 发布变更 -> 值班责任人` |
| **故障知识自动沉淀** | 本次会话完整证据链、最终采纳根因、研发纠偏记录、修复前后状态 | 故障分类体系（代码缺陷/配置错误/资源瓶颈/中间件异常）、敏感数据脱敏规则 | `历史故障卡片 -> 故障指纹 -> 关联服务与报错类 -> 推荐排查工具链 -> 命中反馈分` |

#### 4.4.2 轻量级服务与故障本体关系图谱

在传统纯文本 RAG 之外引入轻量级本体（存储于 PostgreSQL 关系表 + 内存图缓存），让 Agent 天生理解“谁依赖谁、谁负责哪块代码、告警该找谁”：

```mermaid
erDiagram
    BUSINESS_DOMAIN ||--o{ MICROSERVICE : contains
    MICROSERVICE ||--o{ MICROSERVICE : depends_on
    MICROSERVICE ||--o{ MIDDLEWARE_RESOURCE : uses
    MICROSERVICE ||--o{ CODE_REPOSITORY : mapped_to
    MICROSERVICE ||--o{ ALERT_RULE : monitored_by
    MICROSERVICE }o--|| OWNER_TEAM : owned_by
    ALERT_RULE ||--o{ INCIDENT_RECORD : triggers
    INCIDENT_RECORD }o--o{ KNOWLEDGE_CARD : precipitates_or_hits
```

---

## 五、异常知识库沉淀与自进化闭环设计

### 5.1 标准化故障知识卡片 Schema

每次排查结束后，系统将非结构化的对话与取证过程提炼为标准 **Incident Knowledge Card**（同时存关系型字段与向量 Embedding）：

```json
{
  "cardId": "KB-20261213-001",
  "title": "机票订单支付回调重试缺少幂等控制导致舱位超扣与状态卡死",
  "category": "DATA_INCONSISTENCY",
  "services": ["ticket-order-service", "flight-seat-service"],
  "symptomFingerprint": {
    "keywords": ["待出票", "已支付", "SeatLockConflictException", "锁座重复扣减"],
    "errorClasses": ["SeatInventoryService.deductSeat"],
    "alertNames": []
  },
  "recommendedToolPath": [
    "query_db_readonly(t_ticket_order, t_flight_seat)",
    "query_logs(traceId)",
    "inspect_redis_key(seat:lock:{orderNo})",
    "search_code_and_commits(SeatInventoryService)"
  ],
  "rootCauseSummary": "flight-seat-service 扣减接口在网络超时后被上游重试，因未校验 Redis 幂等键导致重复扣减并抛出冲突异常，回调中断使订单停留在 PAY_PROCESSING。",
  "mitigationAndFix": {
    "emergencyAction": "核对支付流水后执行状态订正 SQL 并释放多余锁座",
    "permanentFix": "在 deductSeat 入口增加基于 orderNo 的 Redis 幂等键检查与状态机条件更新"
  },
  "metrics": {
    "verifiedBy": "研发负责人",
    "hitCount": 3,
    "adoptionRate": 1.0,
    "confidenceWeight": 0.95
  }
}
```

### 5.2 知识自进化飞轮机制

```mermaid
flowchart LR
    S1["1. AI 完成故障诊断输出证据链报告"] --> S2["2. 研发/运维审核（一键采纳 / 编辑纠偏）"]
    S2 --> S3["3. LLM 自动抽提标准故障卡片 + 敏感信息脱敏"]
    S3 --> S4["4. 双路入库（结构化标签表 + 向量库 Embedding）"]
    S4 --> S5["5. 下次相似故障优先召回（Hybrid Search）"]
    S5 --> S6["6. Agent 按推荐工具路径定向快速验真（耗时缩短70%+）"]
    S6 --> S2
```

### 5.3 混合检索与防误导策略

- **混合召回（Hybrid Search）**：先按 `service`、`category` 等结构化元数据预过滤，再对症状描述与异常堆栈做向量余弦相似度检索，取 Top 3。
- **动态置信度阈值**：
  - 相似度 `>= 0.85` 且历史采纳率 `>= 0.8`：进入 **“快速验真通道”**，直接优先执行卡片中记录的 `recommendedToolPath` 验证当前现场是否吻合，吻合则 5 秒内给出高置信结论。
  - 相似度 `0.65 ~ 0.85`：仅作为“参考线索”注入 Prompt，仍完整执行常规多工具取证，防止历史经验先入为主导致误判。
  - 相似度 `< 0.65`：忽略历史案例，走全量从零探索路径。

---

## 六、企业级安全护栏与防幻觉机制

线上排障直接涉及生产日志、业务数据库与代码库，必须把“零生产事故风险”和“结论可信度”作为架构红线：

1. **严格只读物理隔离**：所有数据库工具强制使用独立 `readonly` 账号；Redis 工具仅白名单放行 `GET`/`HGETALL`/`TTL`/`EXISTS`，严禁 `SET`/`DEL`/`FLUSH*`。
2. **SQL AST 白名单拦截器**：使用 JSqlParser 对 LLM 生成的 SQL 做语法树解析：
   - 仅放行单条 `SELECT` 语句，拦截 `UPDATE/DELETE/DROP/INSERT/SLEEP` 等一切写操作与慢查询函数；
   - 仅允许查询注册在本体白名单中的业务表；
   - 自动改写补齐 `LIMIT 50`，防止全表扫描打挂从库。
3. **PII 敏感信息出境脱敏**：在数据返回给大模型之前，于本地 Java 脱敏拦截器完成正则掩码：旅客姓名（`张*`）、身份证号（`310***********1234`）、手机号（`138****8888`）、银行卡与 Token 密钥统一脱敏，确保敏感信息不外泄。
4. **证据绑定防幻觉（Evidence-Grounded Output）**：Prompt 与后端校验器强制要求：报告中的每一项根因判断都必须引用本轮工具返回的真实 `evidenceId`（如 `[E1: MySQL订单记录]`、`[E3: Loki异常堆栈]`、`[E5: Git Commit a1b2c3]`）；若某工具未返回数据，明确标注“未获取到该维度证据”，严禁大模型编造日志或代码行号。
5. **变更操作 Human-in-the-Loop**：任何止血或修复动作（如数据订正 SQL、重启容器、回滚代码、修改限流阈值）只以“建议方案”呈现，由研发人工审核执行，绝不自动篡改生产状态。

---

## 七、本地极简靶场与一键搭建方案（8-16GB 电脑适用）

针对“无公司机器资源、需在本地个人电脑搭建极简完整环境”的核心需求，本方案专门设计了一套 **极简低配靶场（Lite Chaos Lab）**，包含 3 个超轻量航司语义微服务 + 精简可观测/中间件栈。

### 7.1 工程目录规划

```text
codetrace/
├── codetrace-platform/                 # AI 排障平台主工程（Spring Boot 3 + Spring AI Alibaba）
│   ├── codetrace-agent/                # Graph 状态机、告警降噪引擎、知识沉淀服务
│   ├── codetrace-mcp-tools/            # 7大只读MCP工具 + local-lite/prod 双态适配器 + 安全护栏
│   └── codetrace-web/                  # 极简前端工作台（Vue3/React单页：对话、证据链、知识库、故障注入台）
├── chaos-lab-services/                 # 本地极简靶场（3个航司业务微服务，支持JVM极简内存运行）
│   ├── ticket-order-service/           # 机票订单服务（端口 8081，模拟下单/支付回调/出票状态机）
│   ├── flight-seat-service/            # 航班舱位服务（端口 8082，模拟锁座/扣减/含预设故障注入点）
│   └── member-notify-service/          # 会员积分通知服务（端口 8083，模拟Kafka消费/积分入账，可选启）
└── deploy/
    ├── docker-compose-lite.yml         # 16GB标准极简版编排（含全部组件）
    ├── docker-compose-ultra-lite.yml   # 8GB超轻量模式编排（省略Kafka/Nacos，静态服务发现）
    ├── prometheus/                     # prometheus.yml + alert_rules.yml + alertmanager.yml
    ├── loki/                           # loki-config.yml + promtail-config.yml
    ├── init-sql/                       # 航司订单/舱位初始化脚本 + pgvector 知识库建表脚本
    └── scripts/
        ├── start-lab.sh                # 一键启动基础设施 + 靶场 + CodeTrace 平台
        └── reset-demo.sh               # 一键重置演示数据与故障开关（复演只需3秒）
```

### 7.2 内存与资源精确预算（支持 8GB / 16GB 两档）

通过限制各容器 `mem_limit` 及 Java 服务的 `-Xms128m -Xmx192m -XX:+UseSerialGC`，确保在普通笔记本上流畅运行不卡顿：

| 组件名称 | 作用 | 16GB 标准极简档 | 8GB 超轻量档 | 备注 |
| --- | --- | --- | --- | --- |
| **CodeTrace 平台** | AI Agent + MCP + Web UI | 384 MB | 320 MB | Java 17/21 轻量运行 |
| `ticket-order-service` | 靶场：机票订单服务 | 220 MB | 192 MB | 含 TraceID 透传与 Micrometer |
| `flight-seat-service` | 靶场：航班舱位服务 | 256 MB | 220 MB | 含内存泄漏/连接池耗尽注入点 |
| `member-notify-service` | 靶场：会员通知服务 | 192 MB | 按需合并 | 8GB 模式可不单独起进程 |
| **MySQL 8.0** | 靶场业务库（订单/舱位） | 350 MB | 300 MB | 关闭 performance_schema 省内存 |
| **PostgreSQL + pgvector** | 平台元数据 + 向量知识库 | 180 MB | 150 MB | 替代重型 Milvus |
| **Redis 7 Alpine** | 分布式锁/缓存状态 | 48 MB | 48 MB | 极低开销 |
| **Prometheus + Alertmanager** | 指标采集 + 告警触发 | 240 MB | 220 MB | 原生兼容公司监控体系 |
| **Grafana Loki + Promtail** | 轻量日志收集与检索 | 200 MB | 180 MB | 替代 4GB+ 的 ELK |
| **Mailpit** | 本地邮件可视化捕获器 | 32 MB | 32 MB | 演示邮件推送零配置 |
| **Nacos Standalone** | 注册与配置中心 | 512 MB | 关闭（静态路由） | 16GB 展示完整 SpringCloud 栈 |
| **Kafka (KRaft单节点)** | 消息队列（案例 D 使用） | 450 MB | 关闭（仅演核心案例A/B/C） | 16GB 完整支持消息积压演示 |
| **合计容器/进程内存** | — | **~3.1 GB**（峰值 ≤ 4.5GB） | **~1.7 GB**（峰值 ≤ 2.4GB） | 为 OS、IDE 与浏览器留足余量 |

### 7.3 内置 Chaos Controller（演示专用故障一键注入台）

为彻底消除比赛现场“手工改代码/手动造脏数据容易翻车”的风险，在靶场服务中内置统一故障控制开关（仅在 `local-lite` Profile 激活）：

| 注入 API / 前端按钮 | 注入效果 | 对应演示案例 |
| --- | --- | --- |
| `POST /chaos/case-a/trigger` | 自动创建一笔机票订单并模拟支付回调超时重试，触发无幂等重复扣座与状态卡死 | 案例 A（主动问询） |
| `POST /chaos/case-b/trigger?mode=pool` | 向 `flight-seat-service` 注入慢 SQL 与连接池占满 + 模拟并发流量，15 秒内触发 5xx 暴增与连接池耗尽告警 | 案例 B（事件触发） |
| `POST /chaos/case-b/trigger?mode=gc` | 触发静态缓存对象持续堆积，20 秒内拉高 JVM Old Gen 超过 85% 并触发 Full GC 告警 | 案例 B 备选模式 |
| `POST /chaos/case-d/trigger` | 阻断 `member-notify-service` 消费逻辑，制造 Kafka 消费异常与积压告警 | 案例 D（扩展备选） |
| `POST /chaos/reset-all` | 清理所有注入开关、释放泄漏内存与连接池、恢复初始测试数据 | 每次演练后 3 秒一键复位 |

---

## 八、完整演示异常案例与 5 分钟现场剧本

本方案精心设计 **3 个必演核心案例（完整覆盖双场景 + 知识库闭环）+ 1 个扩展案例**，全部采用贴近吉祥航空业务的真实微服务故障原型。

### 8.1 案例 A（主动问询）：机票订单已支付但状态卡死“待出票”

- **业务背景与用户提问**：
  > 研发在 CodeTrace 对话框输入：“客服升级工单，旅客反映订单 `HO20261213001` 已经微信付款成功，但 APP 里一直显示‘待出票’，而且后台看航班 `HO1252` 经济舱余座好像多扣了 1 个，帮忙查下怎么回事？”
- **预埋真实根因（模拟近期一次不良 Git 提交）**：
  - `ticket-order-service` 在支付回调中调用 `flight-seat-service` 的 `/api/seat/confirm` 接口，超时时间为 `1000ms` 且配置了 Feign 重试 1 次；
  - `flight-seat-service` 在一次刚提交的 Git Commit（`feat: 优化舱位扣减逻辑`）中误删了基于 `orderNo` 的 Redis 幂等键校验，且接口因慢查询耗时 `1200ms`；
  - 第一次请求实际扣座成功，但上游超时触发第二次重试，二次扣座导致余座多扣 1 个并触发状态校验异常 `SeatLockConflictException`，回调返回 500，订单表状态卡死在 `PAY_PROCESSING`（待出票）。
- **AI Agent 端到端排查轨迹（前端实时可视化展示）**：
  1. **Step 1（实体识别 + 知识召回）**：提取 `orderNo=HO20261213001`、`flightNo=HO1252`，检索知识库未命中高相似案例，进入深度排查。
  2. **Step 2（查业务库）**：调用 `query_db_readonly` 查 `t_ticket_order`，发现 `pay_status=PAID`、`order_status=PAY_PROCESSING`、`trace_id=tr-98a7f61c`；同时查 `t_flight_seat_log` 发现该订单存在 **2 条扣座流水**。
  3. **Step 3（查跨服务日志）**：调用 `query_logs(traceId="tr-98a7f61c")`，清晰看到 `ticket-order-service` 在 `14:02:11.005` 出现 `ReadTimeoutException` 并发起 Retry；`flight-seat-service` 在 `14:02:12.103` 抛出 `SeatLockConflictException: duplicate confirm for order HO20261213001`。
  4. **Step 4（查 Redis 状态）**：调用 `inspect_redis_key("seat:idempotent:HO20261213001")`，返回 `NOT_FOUND`，证实幂等键未写入。
  5. **Step 5（查代码与提交）**：调用 `search_code_and_commits(service="flight-seat-service", className="SeatConfirmService")`，定位到最近一次 Commit `8f3e21a` 误删了 `redisTemplate.opsForValue().setIfAbsent(...)` 幂等判断代码段！
  6. **Step 6（交叉验真与输出报告）**：在约 **18~25 秒** 内生成结构化报告：
     - **根因**：超时重试叠加 Commit `8f3e21a` 误删幂等校验，造成重复扣座及回调失败；
     - **证据链**：`[E1 DB双流水]` + `[E2 Trace超时重试日志]` + `[E3 Redis无幂等键]` + `[E4 Git Diff对比]`；
     - **修复建议**：给出恢复幂等校验的 Java 代码 Diff + 供人工复核的数据订正 SQL（补回 1 个余座并将订单状态推进至 `TICKETED`）。

---

### 8.2 案例 B（事件触发）：监控触发数据库连接池耗尽 / Full GC 可用性异常

- **触发方式**：在 Chaos Controller 点击【注入连接池耗尽故障】（或【注入内存泄漏 Full GC 故障】），模拟突发流量打向 `flight-seat-service` 的舱位查询接口。
- **监控告警链条**：
  - 15 秒内 Prometheus 检测到 `hikaricp_connections_pending > 20` 及 `http_server_requests_5xx_rate > 30%`，上游 `ticket-order-service` 同时触发 `upstream_timeout_high` 告警；
  - Alertmanager 将 2 条告警推送至 CodeTrace Webhook。
- **AI 无人值守自动诊断过程**：
  1. **告警降噪与拓扑抑制**：识别 `ticket-order-service` 依赖 `flight-seat-service`，自动将上游超时告警归并为衍生症状，锁定 `flight-seat-service` 为根因排查对象（2 条告警收敛为 1 次诊断）。
  2. **指标与日志自动取证**：
     - 调用 `query_metrics("flight-seat-service")`：获取 `Hikari Active=10/10（100%打满）`、`Pending Threads=34`、`P99 Latency=6200ms`；
     - 调用 `query_logs(service="flight-seat-service", level="ERROR")`：聚合出高频异常 `SQLTransientConnectionException: HikariPool-1 - Connection is not available, request timed out after 3000ms`（1 分钟内出现 128 次），同时发现紧前慢日志 `FlightSeatMapper.queryAllFlightsWithoutIndex` 耗时 4.8s。
  3. **代码定位**：调用 `search_code_and_commits` 定位到 `FlightSeatService.java:87` 在 `@Transactional` 长事务内同步调用了慢查询且包含外部 HTTP 等待，持续占住数据库连接不释放。
  4. **自动推送触达（30 秒内完成）**：通过企业微信测试群 Webhook + Mailpit 邮件推送《【P1 高优故障自动诊断报告】flight-seat-service 可用性异常》，包含：
     - **根因定位**：长事务内嵌套慢查/远程调用导致 HikariCP 10 个连接全部打满，级联引发上游订单接口超时；
     - **应急止血**：1) 临时开启订单入口降级/限流开关；2) 调高只读查询走缓存或临时扩容副本；
     - **代码修复**：拆分 `@Transactional` 事务边界，移除事务内外部调用并补充航班号联合索引；
     - **交互按钮**：`[查看完整证据链]`、`[采纳并沉淀知识库]`。

---

### 8.3 案例 C（知识沉淀与二次命中闭环）：越用越快的“记忆进化”

- **操作步骤**：
  1. 在案例 A（或案例 B）的诊断报告页面，点击 **【确认根因并一键沉淀至知识库】**；
  2. 系统展示自动提炼的脱敏故障卡片（标题、故障指纹、推荐工具路径、根因与修复方案），确认入库（写入 PostgreSQL + pgvector）；
  3. 点击 Chaos Controller 生成一笔新的类似异常订单 `HO20261213009`（同属支付回调幂等缺失引发的待出票异常），向 CodeTrace 再次提问。
- **直观对比效果（评委最易感知的亮点）**：
  - **首次排查（冷启动）**：需要 5~6 步全量摸索，调用 5 个工具，耗时约 **20~25 秒**；
  - **二次排查（知识库热命中）**：第一步 `search_incident_kb` 即以 **0.93 相似度** 命中刚刚沉淀的卡片 `KB-20261213-001` → Agent 跳过盲目试探，直接按推荐路径定向查 DB 与幂等键核验 → **5~8 秒内** 秒出根因报告，并在顶部高亮标识 **`已命中历史知识库案例 KB-20261213-001`**！

---

### 8.4 案例 D（扩展备选）：Kafka 消费异常与会员积分未到账

- **适用场景**：16GB 环境下若评委要求加测消息中间件或异步链路能力，可一键开启。
- **故障链路**：航班状态变更事件发往 Kafka `flight-status-topic` → `member-notify-service` 消费端因新增字段反序列化 `JsonMappingException` 导致反复重试阻塞，Kafka Consumer Lag 持续飙升 → 同时支持“被动 Lag 告警触发”与“主动问询积分未到账”双入口排查。

---

### 8.5 5 分钟初赛现场演示剧本（Demo Runbook）

| 时间段 | 演示环节 | 屏幕展示与操作 | 讲解核心话术（紧扣评分维度） |
| --- | --- | --- | --- |
| **0:00 - 0:45** | 开场破题与环境亮明 | 展示架构图 + 本地 Docker 运行状态页 | 强调痛点与“本地 4GB 极简靶场 ↔ 公司生产栈零改造平移”的设计巧思 |
| **0:45 - 2:15** | **演示案例 A（主动问询）** | 点击注入按钮 → 在对话框输入订单异常工单 → 实时看 SSE 工具取证流 → 展开 DB/日志/Git Diff 证据抽屉 | 突出 **跨系统自动串查** 与 **代码行级/Commit 级根因定位**，强调只读 SQL 护栏与防幻觉证据绑定 |
| **2:15 - 3:35** | **演示案例 B（事件触发）** | 点击注入连接池耗尽故障 → Prometheus 告警变红 → 30 秒内企业微信群 & Mailpit 弹出自动诊断报告卡片 | 突出 **告警降噪与拓扑根因抑制**，展示从“半夜看告警猜原因”变成“睡醒直接看根因+止血建议” |
| **3:35 - 4:30** | **演示案例 C（知识自进化）** | 将案例 A 一键沉淀入库 → 展示知识库卡片 → 复现新异常订单提问 → 对比 22s vs 6s 秒级命中 | 突出 **业务数据与经验资产化沉淀**，证明系统越用越聪明 |
| **4:30 - 5:00** | 价值量化与收尾 | 切换价值评估与推广路线图页 | 总结效率提升、复制推广路径与安全合规保障 |

> **现场兜底预案**：提前录制一份 1080P 无剪辑高清端到端录屏，若现场网络波动导致外部大模型 API 超时，可在 5 秒内无缝切入备选 API 通道或演示录像并现场互动问答。

---

## 九、方案创新点、价值量化评估与可沉淀资产

### 9.1 四大核心创新点（对标“方案创新性 20%”）

1. **Java 原生 Spring AI Alibaba + MCP 标准化架构，告别“玩具级脚本”**：区别于常见的 Python Demo 难以融入公司 Java 研发体系的问题，采用公司主流 Java 技术栈原生构建，通过 MCP 协议将日志、指标、DB、缓存、代码解耦为可复用的标准只读能力插件。
2. **“拓扑本体 + RAG 知识库”双引擎推理**：传统 RAG 只做纯文本检索，看不懂微服务上下游依赖；本方案引入轻量服务拓扑本体，实现告警级联抑制与跨服务定向取证，大幅降低推理噪声与 Token 消耗。
3. **证据驱动防幻觉 + 四重企业级只读安全护栏**：通过 SQL AST 拦截、PII 自动脱敏、结论强制绑定原始证据 ID、写操作人工审批（Human-in-the-loop），彻底打消企业对 AI 接入生产排障的“安全顾虑”与“幻觉担忧”。
4. **本地极简靶场 ↔ 生产技术栈双态平替设计**：一套代码通过 Spring Profile 适配个人 8-16GB 电脑与公司全套生产中间件（ELK/Milvus/GitLab/Nacos），既解决了参赛无资源的现实困境，又验证了架构的工程解耦与可移植性。

### 9.2 业务价值分析与量化评估（对标 PPT Slide 18）

- **定性价值一句话总结**：将航司微服务线上排障从“专家跨平台人工救火”升级为“AI 7×24 小时自动取证、精准归因、越用越稳的数字化排障中枢”。

| 分类 | 子类 | 传统基线（估算） | 引入 CodeTrace 后预期目标 | 量化收益测算 |
| --- | --- | --- | --- | --- |
| **业务收益** | **排障效率提升（MTTR）** | 复杂链路/告警平均定位 30~60 分钟 | 首次定位 1~3 分钟，知识命中 < 15 秒 | **平均故障定位耗时缩短 70% 以上** |
| **业务收益** | **告警降噪与质量保障** | 级联故障单次产生 10~30 条告警 | 拓扑抑制合并为 1 条根因诊断报告 | **无效衍生告警降噪 60%+，根因首判准确率 ≥ 85%** |
| **业务收益** | **研发工时成本优化** | 值班研发每周约 6~10 小时投入重复查数/翻日志 | AI 自动完成 80% 信息采集与初判 | **单团队年化释放研发排障工时 300+ 人时** |
| **业务收益** | **业务与旅客体验** | 异常工单流转慢，影响旅客购票/值机体验 | 快速定位异常订单与系统可用性隐患 | **核心航司交易链路异常响应时效提升 5 倍** |
| **数字化收益** | **内部能力与经验沉淀** | 故障复盘零散，新人上手慢 | 诊断即沉淀标准故障卡片与排障 SOP | **形成可检索、可执行的航司故障知识资产库** |
| **数字化收益** | **推广复制潜力** | 单项目定制脚本难以复用 | 标准化 MCP 工具插件，接入新服务仅需配置本体元数据 | **零代码改造即可快速推广至公司其他 SpringCloud 业务域** |

### 9.3 可沉淀四大资产清单（对标 PPT Slide 19）

1. **数据资产**：标准化脱敏故障工单语料集、多源告警-根因标注数据集、AI 诊断报告采纳率与纠偏反馈数据集（用于后续模型微调与评测）。
2. **知识资产**：《航司分布式微服务常见故障知识库》（结构化卡片 + 向量索引）、《核心业务域微服务依赖与中间件本体图谱》、标准化 SRE 排障决策树 SOP。
3. **工具资产**：面向公司技术栈的 7 个标准化只读 **MCP 工具插件库**（ELK/Prometheus/MySQL/Redis/GitLab/Jenkins/Milvus 适配器）、SQL AST 只读安全网关组件、可复用的本地轻量微服务故障靶场（Chaos Lab，亦可用于团队新人演练与混沌测试）。
4. **方法论沉淀**：《企业级 Java 微服务接入 AI 智能排障实施指南与安全规范》，涵盖只读隔离、敏感脱敏、防幻觉校验与效果评测指标体系。

---

## 十、MVP 分阶段实施路线图与 PPT 映射索引

### 10.1 分阶段落地计划

| 阶段 | 周期 | 核心交付目标 | 验收里程碑 |
| --- | --- | --- | --- |
| **Phase 1：初赛 MVP 冲刺** | 第 1~3 周 | 完成 8-16GB 本地极简靶场（3 微服务 + Docker Compose）+ CodeTrace 核心 Agent + 7 个本地 MCP 工具 + 案例 A/B/C 端到端跑通 + 极简 Web 演示台 | 单机一键启动，完整录屏及现场 5 分钟无卡顿演示案例 A/B/C |
| **Phase 2：复赛增强与准生产验证** | 第 4~6 周 | 补充生产适配器（接入测试环境真实 ELK、Milvus、GitLab、Jenkins、企业微信应用卡片）；扩展案例 D（Kafka 消费异常）；建立 20+ 故障评测集量化准确率 | 真实测试环境端到端验证通过；诊断首判准确率 ≥ 85% |
| **Phase 3：生产灰度与全公司推广** | 赛后 1~2 月 | 对接公司 CMDB 自动同步服务拓扑与负责人；完成安全审计与只读权限最小化审批；先在 1~2 个核心业务域灰度试点并逐步推广 | 生产环境只读安全运行，沉淀 50+ 真实线上故障知识卡片 |

#### Phase 1（3 周 MVP）细化排期
- **第 1 周（靶场与基础设施）**：搭建 `deploy/docker-compose-lite.yml`（MySQL + pgvector + Redis + Prometheus + Alertmanager + Loki + Mailpit）；开发 3 个轻量航司靶场微服务与 Chaos Controller 故障注入点；验证案例 A/B 故障可稳定复现。
- **第 2 周（AI 排障核心与 MCP 工具）**：搭建 `codetrace-platform`（Spring Boot 3 + Spring AI Alibaba）；实现 7 个只读 MCP 工具与 SQL AST/脱敏护栏；打通主动问询 Graph、告警降噪引擎与企微/Mailpit 推送。
- **第 3 周（知识库闭环、UI 与演示打磨）**：实现故障卡片一键沉淀与二次秒级命中；完成极简 Web 工作台（对话流式输出 + 证据链抽屉 + 知识库列表 + 故障注入按钮）；反复压测 5 分钟演示剧本并录制兜底视频。

---

### 10.2 附录：初赛项目书 PPT（v1.0 模板）章节映射索引

可直接按以下对照表将本文内容快速填充至 `吉祥航空-AI创新大赛-初赛项目书模板v1.0.pptx`：

| PPT 页码 | 模板标题 | 本文对应章节与可直接复用内容 |
| --- | --- | --- |
| Slide 1 ~ 3 | 封面与参赛信息总览 | 1.1 一句话价值主张、1.2 作品定位、9.2 核心价值摘要 |
| Slide 5 ~ 6 | 业务背景洞察 & 业务目标及价值 | 2.1 四大现实痛点、1.2 建设目标、9.2 定性与量化目标 |
| Slide 8 | 业务场景识别 | 1.2 双场景定义、4.1.1 & 4.2 适用人群与场景范围 |
| Slide 9 ~ 11 | 原业务流程 / 优化点挖掘 / 优化后流程 | 2.2 & 2.3 As-Is vs To-Be 流程图、2.4 痛点与变革点对照表 |
| Slide 12 | 基于 AI 的整体交互/业务流程设计 | 4.1.2 主动问询时序图、4.2.2 事件触发自动诊断流水线 |
| Slide 13 | 业务数据源及流向图设计 | 3.3 业务数据源及集成流向表 |
| Slide 14 | 整体场景功能设计 | 3.1 四层系统总体架构图（交互层 / AI 能力层 / MCP 工具层 / 数据与知识层） |
| Slide 15 ~ 16 | 关键场景需求设计（附原型/Demo 截图） | 8.1 案例 A（主动问询）、8.2 案例 B（事件触发）、8.3 案例 C（知识闭环） |
| Slide 17 | AI 场景支撑设计（数据/知识/本体） | 4.4.1 三元支撑矩阵表 + 4.4.2 轻量本体关系图 |
| Slide 18 | 价值分析与评估 | 9.2 定性价值与量化收益测算表 |
| Slide 19 | 资产沉淀 | 9.3 数据/知识/工具/方法论四大资产清单 |
| Slide 21 | 作品创新点 | 9.1 四大核心创新点 |
| Slide 23 ~ 24 | 团队分工/个人介绍与心得 | 结合 10.1 Phase 1 排期补充团队分工或个人独立全栈研发说明 |
