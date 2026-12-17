# 检索实验和复现步骤

[固定清单](../evaluation/manuals.txt)包含原有三份 A100、A200 手册。B310 标签机、C420 扫描仪、D530 投影仪、F640 会议终端各有七份新增文档。每份新增手册含概述和三个章节，总计 127 个分块。

[题集](../evaluation/benchmark.tsv)为无标题 UTF-8 TSV，三列分别为问题、预期型号、预期章节。前 16 题沿用原集，新增 84 题。每道题仅对应一个型号与目标章节组合。语料与问题由同一项目设计，不能代表真实客户分布。

## 复现

1. 离线基线。在项目根目录用 Java 21 运行 `mvn -Dtest=RetrievalEvaluationTest test`。临时索引不写入工作台，日志中 EXTENDED 为逐题名次，CORPUS 为汇总。
2. 启动 Docker 版，管理员进入运营看板的检索评测。运行后导出 CSV。仅使用固定教学文件，后台串行执行。接口是 `GET /api/admin/benchmark` 和带 CSRF 的 `POST /api/admin/benchmark`。运行中重复启动返回 409。
3. 检查 compose 的 milvus、reranker、api 服务及界面上的引擎类型。SimpleVectorStore 与保留 RRF 顺序的隔离结果不可作为 Milvus 或 BGE 成绩。
4. 评测库只关联固定手册，库内资料也可从全部资料检索。相同文件复用索引。同名库成员不同时程序提示重命名，不覆盖原有关联。运行前核对原资料使用文档结构分块。重跑和服务重启会替换或清空上次内存报告。

## 如何读结果

keyword 和 vector 是两路前 10 的目标名次，fusion 为 RRF 前 12 中的名次，rerank 为重排后前 4 的名次。0 表示截断范围内未命中。vectors 和 candidates 是向量候选数与融合保留数量。wrongModel 统计型号或范围不符的候选数。error 非空的题保留在分母内。ms 统计路由、双路检索与重排的服务端耗时，排除手册导入和回答生成。

- Hit@K 为目标名次在 1 到 K 之间的题数除以总题数。
- MRR@3 为前三命中时的名次倒数之和除以总题数。未进前三记 0。
- P50、P95 采用最近秩法。失败样本也计入，需结合错误数解读。
- scripts/evaluate-local.ps1 用于旧版 16 题端到端引用检查，不能与 100 题章节检索混用。
