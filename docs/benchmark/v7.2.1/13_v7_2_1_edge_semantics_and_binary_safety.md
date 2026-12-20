# Tiering-KV v7.2.1 边缘语义、二进制安全与跨层清空验收报告（实验 21–24）

> **文档编号**：`13-v7.2.1-edge-semantics-and-binary-safety.md`  
> **测试日期**：2026-12-17  
> **测试版本**：`tiering-server-7.2.1-shaded.jar`（Java 25 LTS / `MALLOC_ARENA_MAX=2` + `G1GC` / `fsync=ALWAYS`）  
> **测试环境**：4C8G Cloud ECS（`redis-py 8.1.0`）  
> **核心目的**：对二进制安全、极值溢出、空集合自动删除、全矩阵 `WRONGTYPE`、Pipeline 错误隔离与 `FLUSHALL` 跨冷层清空做最终边界扫雷。

---

## 1. 核心结论一览

**27 / 27 全部 `[PASS]`（零失败）**。结合实验 1–24 的全套结果，`v7.2.1` 的缺陷边界已彻底收敛见底——基础数据语义、二进制安全、单键 `WRONGTYPE`、空集合清理、Pipeline 帧同步与 `FLUSHALL` 跨冷清空均严格对齐 Redis 规范；此前在实验 4/11/12 抓出的协议与安全缺陷均属于**边界明确、可精准收口至 Batch 2 的局部漏网项**（如 `MGET`/`GETDEL` 漏加了与 `GET` 同款的类型校验）。

---

## 2. 27 项边界扫雷完整验收清单

| 实验 | 测试项 | 实测结果 | 判定 |
| :---: | :--- | :--- | :---: |
| **21a** | 空字符串 Value `SET k:empty ""` | `get=b''`, `exists=1`（未误判为 `None`） | **PASS** |
| **21b** | 含 `\x00` 与 `\r\n` 二进制 Key/Value | 字节级 100% 匹配，未破坏 RESP 帧 | **PASS** |
| **21c** | 中文 UTF-8 + Emoji Key/Value | `match=True` | **PASS** |
| **21d/e** | `EXPIRE 0` 与 `EXPIRE -5` | 立即删除，`get=None`, `exists=0` | **PASS** |
| **21f/g** | `int64` 最大值溢出 / 非数字 `INCR` | 标准报错 `value is not an integer or out of range` | **PASS** |
| **22a–d** | Hash / List / Set / ZSet 删空最后一项 | 4 种类型全部自动删 Key（`exists=0, type=none`） | **PASS** |
| **22e** | `LRANGE` 负索引与越界裁剪 | `neg=['c', 'd']`，越界返回全表 | **PASS** |
| **22f** | `ZRANGEBYSCORE -inf/+inf` 与开区间 `(1.0` | `all=['a','b','c']`, `excl=['b','c']` | **PASS** |
| **22g** | 9 项跨类型 `WRONGTYPE` 矩阵（`HSET/LPUSH/SADD/ZADD` on String；`GET/INCR/APPEND/LPUSH` on Hash；`GET` on List） | **9 / 9** 全部返回标准 `WRONGTYPE` 报错 | **PASS** |
| **23a/b** | Pipeline 中间夹杂错误命令 + 后续 `PING`/`GET` | 错误仅隔离在中间项，连接无 Response Desync | **PASS** |
| **23c** | `MULTI ... SET ... DISCARD` | 彻底回滚，原值保持 `'orig'` | **PASS** |
| **24a/b** | 落冷后 `FLUSHALL`（`2,512 -> 0`）+ 重启复核 | 在线与重启后均 `dbsize=0`, `fl0=None`（零幽灵复活） | **PASS** |

---

## 3. `v7.2.1` 全套实测最终封箱结论（实验 1–24，报告 `01`–`13`）

至此，代码冻结期已完成 **24 项专项实测 + 74 小时 54.58 亿次云端长稳压测**，全部发现精准收口为三批确定性工程任务：
1. **Batch 1（`v7.2.2`）**：源码级确定性单测封死极端并发时间窗持久化竞态（常规冷热主路径已由实验 6 21/21 与实验 24 证明扎实）；
2. **Batch 2（`v7.2.3`）**：收口全部已实锤黑盒 POC（慢消费者 `+753 MiB`、`ACL +config -@admin`、`BLPOP` 断连吞数据、`MGET/GETDEL` 裸吐 `TK`、`SETRANGE/SRANDMEMBER` 无上限）+ 5 项生态协议修复（`HELLO 3`、`SUBSCRIBE`、`SET NX PX/XX`、`SELECT 0`、`CLIENT SETNAME/LIST/ID`）；
3. **Stage 3（`v7.3.0` 公开发布线）**：`pread + 有界 BlockCache` + 启动懒加载 + 自适应 Compaction + `--profile=compact`（`MALLOC_ARENA_MAX=2 + G1GC`），面向 `1C1G` 稳扛 `1.5–2.0 GiB` 冷数据与 `2C2G` 总 RSS 正面追平 C++ Apache Kvrocks。
