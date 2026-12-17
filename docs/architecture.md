# 系统架构与数据流

## 本地运行拓扑

```mermaid
flowchart LR
  UI[工作台] -->|127.0.0.1:8081| WEB[Nginx]
  WEB --> API[Spring Boot API]
  API --> DB[(H2 文件库)]
  API --> IDX[(Lucene)]
  API --> MV[(Milvus)]
  API --> TEI[BGE reranker base]
  API -->|Spring AI| P[内部模型代理]
  P -->|11435| O[宿主机 Ollama]
  O --> E[Qwen3 Embedding 0.6B]
  O --> G[Qwen2.5 3B]
```

模型代理与工作台入口共用一个 Nginx 容器，监听不同端口。业务账号、问答、反馈及工单存储在 H2。Lucene 保存检索分块、元数据和可用于重建的原文件。Milvus 负责向量召回，返回结果需要通过已发布分块检查。

## 一次回答如何产生

```mermaid
flowchart TD
  Q[问题与最近对话] --> R{型号和检索范围}
  R -->|多个型号| C[询问型号]
  R -->|未知型号或空库| X[说明资料不足]
  R -->|可以检索| L[Lucene 关键词召回]
  R -->|可以检索| V[向量查询与文档过滤]
  L --> F[RRF 名次融合]
  V --> F
  F -->|最多 12 条| B[BGE 重排]
  B --> P[展开父块并去重]
  P -->|最多 4 条| M[生成 JSON]
  M --> A{校验引用编号}
  A -->|有效| S[展示回答与原文]
  A -->|无依据| X
  M -->|格式异常| D{已确定型号且首条证据一致}
  D -->|是| T[标注并显示手册原文]
  D -->|否| H[提示重试或转人工]
```

双路候选分别按名次计分，未入选的一路贡献为零，其余按 1/(60+名次) 计算后相加。BGE 接收原始问题和候选标题、正文。编号校验只能保证引用可定位，仍需核对事实。流程图描述逻辑分支，没有假设两路并发执行。

## 问答、工单与案例

```mermaid
erDiagram
  workspace_account ||--o{ chat_conversation : owns
  chat_conversation ||--o{ chat_turn : contains
  chat_turn ||--o| service_ticket : escalates
  workspace_account o|--o{ service_ticket : handles
  service_ticket ||--|{ ticket_event : records
  service_ticket ||--o| ticket_article : publishes
  knowledge_library ||--o{ library_document : contains
  indexed_document ||--o{ library_document : linked
  indexed_document ||--o| ticket_article : source
```

indexed_document 表示跨索引的逻辑文档。文档 ID 与业务表的关联由应用维护。同一问答轮次只允许一张工单。更新通过状态和版本号作条件，失败返回 409。H2 事务覆盖状态、事件及审计，跨索引写入需要补偿，仍有进程异常退出时的数据对账风险。知识库只限定检索范围，未实现部门级权限隔离。
