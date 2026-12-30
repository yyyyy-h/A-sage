# A-sage 架构与工程文档

[项目首页](../README.md) · [现行执行架构](10-Agent-Harness架构.md) · [LangGraph 迁移进度](17-Harness演进方案.md)

## 从问题进入代码

| 想了解的问题 | 阅读入口 |
| --- | --- |
| 一句话如何触发工具调用，写入后谁决定下一步 | [Agent Harness 现行架构](10-Agent-Harness架构.md) |
| 为什么某条记录可被引用，用户更正如何生效 | [记忆系统的目标与阶段实现](12-记忆系统目标架构.md)，结合 [MemoryPolicy](../backend/src/main/java/com/notesagent/chat/MemoryPolicy.java) 和 [UserMemory](../backend/src/main/java/com/notesagent/chat/UserMemory.java) |
| 教学工作流使用哪些数据库、服务和权限 | [教学子系统参考](09-教学Agent与持久层架构.md) |
| 为什么早期查询会中断，后来如何支持写后核对、撤销与恢复 | [执行循环审计时间线](16-Agent执行循环审计.md) |
| LangGraph 已接管哪些环节，哪些仍待迁移 | [Harness 演进方案](17-Harness演进方案.md) |

## 历史资料

- [早期 Harness 设计](10-早期Harness设计记录.md) 保留教学节点、记忆压缩、工具和评测的旧设计。
- [8.1 记忆系统审计](11-记忆系统审计.md) 与[第八阶段架构审计](13-第八阶段架构审计.md) 记录当时的问题和证据。
- [前端优化交接](14-前端优化交接.md) 与[动效优化汇报](15-前端动效优化汇报.md) 记录界面迭代。

## 维护约定

执行入口、工具预算、权限或恢复语义变化时，同步检查项目首页的英文架构摘要、现行架构和对应测试链接。审计报告按当时的事实保留，后续修订注明阶段。候选设计通过验证并合入主路径后，再更新现行架构。
