# ADR-0024：持久化模型控制面、运行快照与 RAG 自动评估

个人问答与评测裁判的连接选择和凭据来源按 [ADR-0029](0029-model-connections.md) 执行。

- 状态：已接受
- 日期：2026-07-17

## 背景

Answer、Fast、Grader 与 Evaluator 过去由 `MODEL`、`FAST_MODEL`、`GRADE_MODEL` 等环境变量直接决定，部分 RAG Module 还在导入期读取配置并创建模型单例。调用者无法在不重启进程的情况下管理模型，也无法证明一个 Run 在 HITL 恢复、重试或并行子问题期间始终使用同一组模型。

ADR-0014 已建立纯评分 Interface、Dataset fingerprint、baseline 和 GatePolicy，但旧命令行评估仍是进程内同步动作。它缺少 durable job identity、可恢复进度、取消、worker ownership、Case 级结果和面向管理员的产品入口，也没有独立 Evaluator 角色来自动评分生成答案。

## 决策

建立相邻的 Model Control 与 RAG Evaluation 深 Module：

1. `ModelControlService` 是 Model Profile 生命周期、Model Assignment 与 Model Snapshot 的正式 Interface。PostgreSQL 持久化无 Secret 的 Model Profile 和四个角色的当前 Assignment；环境变量只在首次启动且角色尚未分配时提供种子，不再是运行时事实来源。
2. Model Profile 保存 provider、model name、Base URL、timeout、Stream/Structured Output 能力、启用状态和单调 version。`ARK_API_KEY` 仍只由服务端设置读取，不进入数据库、HTTP 响应、Run、Checkpoint、Evaluation Job 或前端状态。
3. Answer 必须支持 Stream；Fast、Grader 与 Evaluator 必须支持 Structured Output。创建 Assignment、修改已分配 Profile 或停用 Profile 时统一验证角色要求；已分配 Profile 不可删除或停用。
4. 每个新 Run 在预留事务中冻结完整 Model Snapshot，并保存 `model_catalog_hash` 与 `model_snapshot_json`。幂等请求哈希包含 catalog hash；Agent、RAG、Memory、并行子问题、HITL resume 与 Tool 调用都从 Request Context 读取同一 Snapshot，不再从环境或全局单例动态选择模型。
5. 建立持久化 RAG Evaluation Dataset、Job 与 Case。Job 创建时冻结 Dataset fingerprint、GatePolicy、可选 baseline 与四角色 Model Snapshot，并由独立 Evaluation Worker 通过 lease、heartbeat、fencing token、最大尝试次数和 orphan recovery 驱动。
6. 每个 Case 使用生产 RAG/HITL Interface 生成安全 Observation，由 Answer 角色生成回答，再由 Evaluator 角色输出结构化 Judge。最终 Report 复用 ADR-0014 的评分、切片、baseline 和 Gate seam。
7. Evaluation Worker 与 Indexing Worker、API 由同一 launcher 监督，但拥有独立 owner identity、并发配置和 shutdown 生命周期。HTTP Interface 只负责 Dataset/Job CRUD、查询 Case 和取消，不在请求内执行模型调用。
8. 管理 Interface 只向 `admin` 开放。模型中心支持 Model Profile CRUD 和四角色 Assignment；RAG 评估工作台支持 Dataset JSON 导入、baseline、启动前检查、Job 进度/取消、历史趋势、Gate、Case 与公开 Evidence identity。
9. 前端 Model Store 与 Evaluation Store 是账号作用域状态的正式 Seam。它们集中处理类型化请求、公开错误、Job 恢复和活动轮询；登录主体变化或退出时必须清除目录、Job、Case 与 timer。

## 不变量

- API Key 或其它 Provider Secret 不得成为 Model Profile、Model Snapshot、Evaluation Job、Case、Report、日志或浏览器字段。
- Model Assignment 变化只影响后续创建的 Run 与 Evaluation Job；已经创建的工作在恢复、重试、HITL 和 worker 重领后仍使用原 Snapshot。
- 模块导入不得读取模型角色环境变量、创建模型单例或启动 Provider 资源。环境默认只通过启动期种子写入持久化控制面。
- Model Profile version 每次修改单调递增；Snapshot 同时保存 profile identity 与 version，不能只保存可变名称。
- 缺失必需 Assignment、Profile 已停用、能力不满足或 API Key 未配置时，新运行 fail-closed；不得静默回退到另一环境模型。
- RAG Evaluation Job 必须有 durable identity 和明确的 queued、running、cancelling、cancelled、succeeded 或 failed 状态；dead worker 的过期 lease 只能由 fencing-aware recovery 处理。
- baseline 必须来自相同 Dataset fingerprint；Dataset 内容变化后不得继续比较旧 baseline。
- Case 响应可以包含问题和生成答案，但 Evidence 只暴露稳定 identity；不得暴露正文、endpoint、Secret、原始异常或私有推理。
- Assignment、Run Snapshot 与 Evaluation Job 各只有一套正式 Interface 和实际 Implementation，遵循 ADR-0023，不保留环境变量热切换或同步在线评估旁路。

## 受控检索对比的实施细节

Evaluation Job 可持有无 Secret 的冻结实验配置，明确 Dense/Hybrid 和 Reranker 开关。三组 Job 在一个事务中创建，共享 Model Snapshot、Dataset、corpus/index identity 和其余固定参数；冻结前检查任一配置失败则均不入队。Case 经同一生产 RAG Interface 执行，检索配置与版本过滤快照由 request context 持有，不通过全局变量切换。Worker 执行前后及重领时拒绝索引或运行配置漂移。

普通评测继续使用原有 Gate/baseline；受控对比不能混用发布 baseline，工作台明确标记实验结果。数据库增加可空的 `experiment_json`，历史普通 Job 不改写。

复杂问题的 Synthesis 按规划顺序汇总可用分支，以稳定 chunk/source identity 执行全局 RRF（k=60），候选不超过冻结的 candidate_k；启用 Rerank 的 profile 对原问题和候选全集再评分一次，再选取全局 top_k。选择先保留各 Document Version 的一个片段，再按当前相关性顺序填充剩余位置，不读取 Dataset/gold。去除子问题间不可直接比较的 rerank 分数，保留融合/原问题评分；实际 context、合并 Grader、Answer、Judge 和 Observation 使用同一选中列表。Provider 失败沿用有界降级并写入现有 Trace，不重新召回或重写。

该共享选择逻辑同时用于 Dense、Hybrid、Hybrid + Rerank，源码纳入 fingerprint。调优只使用开发集；更换源码后重跑三组并保留旧报告，跨源码结果仅作开发实验记录，不能冒充同版本发布 Gate。三组规划仍各自调用同一冻结 Fast 模型，因此结果属于端到端系统对比；严格归因 Reranker 需要另外控制相同 query plan/candidate 输入。

用于验证 C 组优化的四组设计使用独立冻结标识：`dense_baseline` / `hybrid_baseline` / `hybrid_rerank_baseline` / `hybrid_rerank_optimized`。前三组显式选择 `concatenate_v1`（原始分支拼接去重，无全局重排/配额），仅 C1 选择 `source_priority_v1`。实验名称唯一确定策略并与检索 profile 同时绑定 RunRequestContext，不能重绑；普通生产请求及原三组名称保持既有优化行为和序列化身份。策略是同一 Synthesis Interface 内的受控实验选择，不是兼容探测、异常 fallback 或第二套图。

四组在同一事务创建、共享冻结模型与索引；比较器拒绝混合设计、缺组、不同源码/模型/语料和失败/降级。报告输出 C0−A、C1−C0 等有符号变化及实际分母。基础故障修复四组共用，不回退 Provider 协议。原策略保留每分支 TopK 后的完整去重列表，优化策略全局有界；上下文预算相同，实际返回量、额外重排/Grader 调用和时延随结果如实报告，不能视为完全相同推理成本。

Evaluation CLI 可用 `--concurrency 1–8` 在同一进程启动独立的 Worker claimer，默认 1。各 claimer 保留独立实例、owner identity、lease/fence 和 Case request context，进程只启动和关闭一次 Provider Runtime；任一 claimer 异常退出触发全体 drain。共享 Embedding 的 GPU 预算和 Reranker 并发 gate 仍生效，不因并发 Job 绕过上限。

## 结果

### Provider 协议实施细节

`ModelRegistry` 根据冻结 Snapshot 中的 provider 与 Base URL 选择模型 Adapter。
OpenAI 格式且主机精确为 `api.deepseek.com` 的 Profile 使用 DeepSeek Adapter：默认关闭
thinking，并以 `function_calling` 实现 Structured Output，继续使用 Pydantic 校验。
这避免了 DeepSeek 不支持的 `json_schema` 请求以及思考模式下的强制 Tool choice，且不需要
持久化私有 reasoning content。模型名称、环境变量变更、Provider 异常都不能触发协议切换；
其它 Endpoint 保留原 Adapter。SDK 重试仍为 0，由既有 Provider Runtime 统一管理失败。
Adapter 和模型创建代码纳入 RAG source fingerprint，防止跨协议版本比较 live Report。

Pydantic Structured Output 的非 raw Interface 必须验证解析后的对象，包括 HTTP 成功但未返回所要求 Tool call 的情况。此时不能将 `None` 当作成功交给 Planner/Grader/Judge；Adapter 抛出验证错误，由调用端既有 ProviderExecutor 在原 deadline 内有限重试，耗尽后保留 typed Provider failure，不增加 SDK 或 Adapter 重试。

管理员跨越模型中心的小 Interface，即获得 Profile 生命周期、能力验证、角色分配与新运行快照的 Leverage；运行代码只依赖不可变 Model Snapshot，提高模型选择与恢复语义的 Locality。

RAG Evaluation Job 把长耗时模型评估从 HTTP 生命周期移入可恢复 worker，并让 Dataset、baseline、进度、取消、指标、Gate 与 Case 证据共享一个 durable seam。前端不再只是后端能力的展示层，而是完整的模型与质量控制面。

代价是控制面数据库成为模型选择的事实来源，部署需要运行迁移并保证 worker 与 API 访问同一存储。修改 Assignment 不会立即改变正在运行的工作；若需要比较新模型，必须显式创建新的 Run 或 Evaluation Job。
