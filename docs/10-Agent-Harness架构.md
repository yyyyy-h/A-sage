# A-sage Agent Harness 现行架构

核对日期为 2026-12-29，范围为当前工作区。本文描述运行中的设计。[文档索引](README.md)列出历史资料和候选方案。

## 两个入口共用什么

普通对话和幕僚长都使用 Java 的 [TurnHarness](../backend/src/main/java/com/notesagent/chat/TurnHarness.java) 发送流式事件，使用 Python 的 [run_loop](../agent-service/app/agent_loop.py) 调用同一个进程内编译一次的 LangGraph StateGraph。两个入口共用 AgentRuns 的运行登记、续约和接管调度，各自负责消息状态、上下文组装和业务恢复。

| 环节 | 普通对话 | 幕僚长自然语言对话 |
| --- | --- | --- |
| 请求与状态 | [DialogueTurns](../backend/src/main/java/com/notesagent/chat/DialogueTurns.java) 在原消息上保存尝试、阶段、结果与错误 | [ChiefOfStaffChat](../backend/src/main/java/com/notesagent/chat/ChiefOfStaffChat.java) 保存轮次和回执，[AgentRuns](../backend/src/main/java/com/notesagent/chat/AgentRuns.java) 保存运行中的请求 |
| 模型入口 | [DialogueService](../backend/src/main/java/com/notesagent/chat/DialogueService.java) → [dialogue.py](../agent-service/app/dialogue.py) | [AgentModelClient](../backend/src/main/java/com/notesagent/agent/llm/AgentModelClient.java) → [model_api.py](../agent-service/app/model_api.py) → [workspace_loop.py](../agent-service/app/workspace_loop.py) |
| 工具 | 按权限检索笔记、资料库、个人上下文和公开资料 | 按权限查询日历、任务和个人上下文，可提出日历与任务变更 |
| 进程中断 | 自动接管过期运行，从原消息恢复 | 后台接管过期运行，按已提交步骤继续 |
| 用户澄清 | 当前轮结束，下轮承接 | 当前轮结束，下轮承接。待确认写入由服务端保存操作快照 |

普通对话的笔记等业务动作有各自的处理路径。普通对话的读取凭据不能用于日历、任务变更。手动应用日程方案、确认码和直接撤销走 Java 快捷路径，不需要模型重新决定。

## 共享运行时

[架构测试](../agent-service/tests/test_harness_architecture.py) 用两个实际适配器验证同一个编译图。角色决定提供哪些回调和能力，图不判断角色名。

~~~mermaid
flowchart LR
    A([开始]) --> D[decide]
    D -->|Read| R[read]
    D -->|Submit| W[submit]
    R --> D
    W --> D
    D -->|Finish| E([结束])
    D -->|重复或预算耗尽| S[stop]
    S --> E
~~~

图状态包含可用读写次数、下一步路由与停止原因。每次调用的上下文单独持有决策回调、工具调用、去重集合、截止时间和结果。读写成功后由适配器向下一轮模型提供实际观察。写入预算默认是零，幕僚长持有读写凭据后才能按剩余额度启用。模型重试额度在节点间共享，写节点未启用自动重放。

两个入口使用同一份 LangGraph InMemorySaver，每次调用分配独立线程，结束时清理。已登记的请求在每次工具完成后进入 boundary 节点，通过 interrupt 暂停。Java 按当前租约校验、单调更新 [graph_state](../backend/src/main/resources/db/migration/V62__graph_checkpoint.sql)，成功后用 Command 恢复。确认失败时停止推进。此处为内部确认，用户审批仍由 Java 处理。

重启后以新租约和新线程重新组装上下文，用 update_state 从最近已确认的边界恢复读写额度与模型重试标志。权限与已提交回执可进一步降低额度。只读调用可重做，原始参数、授权令牌、工具结果和回调不进入图存档。进程在业务提交后、图状态落库前退出时，以业务回执为准。迁移进度见[演进方案](17-Harness演进方案.md)。

## 一轮多步任务如何执行

以“新增 Essay，核对待办状态，再标为已完成”为例。下面的每次提交都要通过授权。图中省略了失败和追问分支。

~~~mermaid
sequenceDiagram
    participant P as Python 决策循环
    participant J as Java 工作区工具
    participant DB as PostgreSQL
    P->>J: Submit 1 新增任务
    J->>DB: 事务提交任务、变更日志、回执与检查点
    J-->>P: APPLIED 和实际回执
    P->>J: Read 查询任务
    J-->>P: 当前状态为待办
    P->>J: Submit 2 标为已完成
    J->>DB: 新事务提交状态与本步记录
    J-->>P: APPLIED 和实际回执
    P-->>J: Finish 核对说明
~~~

- **Read** 执行只读工具，将结果、空记录或失败状态交回模型。幕僚长每批最多请求 4 项独立查询，依次执行。依赖查询分轮发起。提交后允许重查相同目标。
- **Submit** 提交一项或一批操作。Java 返回实际结果，Python 通过 `writeReceipt` 和 `workspaceObservations` 决定下一步。仅 `APPLIED` 允许继续提交。需要确认时用户看到后端生成的明细。
- **Finish** 结束本次循环。正文不能把未执行的变更标为成功。即使后续模型输出失败，已提交回执仍可从数据库读取。

| 预算 | 生效范围 |
| --- | --- |
| 50 次决策 | 图内每次模型决策计一次，包括格式修正。传输重试单独计费，批量读取排队本身不消耗模型轮次。 |
| 50 次工具调用 | 读取与提交合计。已发起的调用和工具重试都占额度。 |
| 40 次读取 | 每轮读取上限，具体工具仍可设更低上限。接管时继承最近保存的余额。 |
| 20 次提交 | 幕僚长每轮上限。恢复时扣除已经提交的步骤。一次 `tools` 批量命令可包含 2 至 8 个独立操作，日历导入另有校验。 |
| 600 秒 | 单次循环的默认期限，在决策边界检查。网络调用另受连接与读取超时控制。 |
| 模型重试 | [provider.py](../agent-service/app/provider.py) 与循环共用三次临时故障重试额度。已公开输出的正文不会从头自动重发。幕僚长在发布前缓冲候选决策。 |

## 记忆和执行状态分别保存在哪里

[MemoryPolicy](../backend/src/main/java/com/notesagent/chat/MemoryPolicy.java) 决定本轮取用资料的范围。幕僚长在 `CONVERSATION` 范围不领取工作区读取凭据，`ON_DEMAND` 可按需读取，`PERSONAL` 还会预先组装授权资料。范围限制决定模型能看到什么，写入仍需单独授权。

[UserMemory](../backend/src/main/java/com/notesagent/chat/UserMemory.java) 和 [ContextBuilder](../backend/src/main/java/com/notesagent/chat/ContextBuilder.java) 按账户、来源、时效与使用入口筛选画像。带日期的近况、长期画像、用户写下的规划偏好分别提供背景。画像证据图可选。更正记录和阶段评测见[记忆系统演进](12-记忆系统目标架构.md)。

[上下文预算](../agent-service/app/context_budget.py) 配置为 320,000 个 token，其中 16,000 个留给生成。它限制单次模型输入，不决定历史消息的保留时间。对话历史用于理解前文，执行检查点用于中断恢复，工具是否已成功以业务回执为准。

## 谁能改动数据

Python 通过内部接口请求操作。Java 持有工作区变更权限。这个边界适用于日历和任务。Python 也会保存[对话追踪](../agent-service/app/dialogue_store.py)、维护教学状态，并在启用时参与[画像证据图](../agent-service/app/profile_graph.py)同步。

1. [WorkspaceReads](../backend/src/main/java/com/notesagent/chat/WorkspaceReads.java) 绑定账户、当前执行凭据和步骤号。提交还需要独立的写入凭据。同一有效凭据下重放相同步骤和相同命令可取回缓存回执。篡改或乱序会被拒绝。
2. [ToolHarness](../backend/src/main/java/com/notesagent/agent/ToolHarness.java) 限制角色和操作权限。[WorkspaceWrite](../backend/src/main/java/com/notesagent/chat/WorkspaceWrite.java) 核对本轮原话、意图、字段和目标。模型、笔记、附件和工具结果都不能自行授予权限。删除、批量或存在冲突的操作可能需要确认。确认码只适用于同一账户最近一轮、十分钟内的待确认快照。
3. [WorkspaceCommand](../backend/src/main/java/com/notesagent/chat/WorkspaceCommand.java) 校验目标和提交结果。单次批量操作在同一事务执行。不同提交分别生效，其他请求可能在两步之间修改记录。

## 动态预算和执行轨迹

[预算配置](../contracts/agent-budget.json) 随 Java 和 Python 一起构建，修改后需同步更新两个服务。每轮向模型提供剩余决策、总工具、读写和时间预算。在总额度、决策或可用读写额度接近耗尽、剩余时间不足 30 秒或连续两次未取得进展时要求优先收尾。连续三次空结果、失败或无效提交时停止。重复工具请求仍受原有去重规则约束。到达期限或额度时会返回进度摘要。

[共享组件](../frontend/src/views/ExecutionTrace.tsx) 在展开时读取当前账户和轮次的[事件](../backend/src/main/resources/db/migration/V64__agent_trace.sql)。运行时约每 1.6 秒刷新，折叠即停止。展示模型调用、工具类别、耗时、回执状态、重试和恢复，省略工具原文、隐私资料与凭据。轨迹上报为尽力而为，网络异常可能导致事件缺失。工具台账与业务回执仍是核对写入的依据。历史消息没有轨迹时保留原阶段展示。新事件随账户删除。

重启自动接管继承最近检查点及截止时间。达到上限后用户可预填继续请求，编辑并发送后开启新一轮，使用对话历史和回执核对进度，不自动重放写入。普通对话没有工作区写权限。

## 工具调用台账与对账

普通对话和幕僚长的已登记运行都经共享图的 _dispatch 分配调用 UUID。Java 在执行前登记到 [tool_calls](../backend/src/main/resources/db/migration/V63__tool_calls.sql)，按账户、入口、轮次和调用 ID 隔离，并校验租约与尝试编号。指纹用于绑定本次参数，不比较不同请求的语义。只读工具保留指纹和调度结果，工具返回空值或受控错误仍表示回调正常完成。不会保存查询结果。旧客户端提交时由 Java 补发调用 ID。

工作区提交使用原始 UTF-8 命令的 SHA-256 绑定参数，并沿用原授权、执行序号和撤销规则。提交结果与业务写入同事务保存。台账记录当时的回执，后续撤销或补偿以变更日志及最新业务状态为准。单次批量工具记录一条调用。

丢失响应时用原调用 ID 报告 UNKNOWN，记录 uncertain_at。已落库的回执直接返回，未落库的调用在 [ToolLedger](../backend/src/main/java/com/notesagent/chat/ToolLedger.java) 中持有运行锁核对。只有同一事务内必须写回执的本地变更才适用此规则。缺少回执时关闭原调用，迟到的事务不能提交。接管和结束也清理未决状态。对账连接失败时停止本次工具推进。外部服务的副作用需要独立的查询协议。

台账随账户删除，目前没有单独的保留期限。无运行登记的兼容接口、快捷操作及图外后台任务不经过此调度路径。

## 失败、撤销与恢复

| 发生了什么 | 系统行为 |
| --- | --- |
| 浏览器断流 | [幕僚长客户端](../frontend/src/api/chief-chat.ts) 按原消息 ID 查询结果。浏览器不自动重发写入。 |
| 后续步骤校验或匹配失败 | 对进入补偿路径的失败，后端尝试用本轮变更日志撤销已提交步骤。外部修改可能阻止补偿，此时保留记录并提示核对。等待确认时保留之前的提交。 |
| 用户撤销 | [变更日志与撤销函数](../backend/src/main/resources/db/migration/V54__chief_undo.sql) 按轮次恢复记录。后续冲突会阻止不安全的覆盖。 |
| 幕僚长进程失联 | [agent_runs](../backend/src/main/resources/db/migration/V61__agent_runs.sql) 保存原请求、附件引用及已提交命令。每 5 秒续约和扫描，租约约 30 秒失效。接管时重新获取资料和凭据，读取已提交记录，从下一序号继续。 |
| 恢复超过上限 | 包含首次在内最多执行 3 次。接管时发现运行开始已超过 15 分钟则停止。正常结束后删除临时运行记录。 |
| 普通对话进程失联 | 带 sourceMessageId 的请求与原消息一起登记。接管时重读原消息、模型配置和笔记意图，最终回复、任务结果和租约清理在同一事务提交。无原消息的兼容接口仍只支持即时响应。 |

业务检查点记录已提交操作，图检查点只持久化预算字段。模型生成到一半的文字和只读调用栈不会原样恢复。不能据此承诺任意外部副作用恰好发生一次。

## 验证入口

- [Python 循环测试](../agent-service/tests/test_agent_loop.py) 覆盖读写交替、重复命令、断流和恢复额度。
- [后端集成测试](../backend/src/test/java/com/notesagent/api/WorkspaceScheduleTest.java) 覆盖账户隔离、回执、补偿、撤销与接管。
- [浏览器验证脚本](../scripts/verify-chief-loop.cjs) 仅用于一次性测试环境。故障注入模式会强制停止并重启测试后端。
- [执行循环审计](16-Agent执行循环审计.md) 保留问题发现和修复顺序。旧阶段的限制只适用于当时的版本。
