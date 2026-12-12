"""检索效果评测：把演示语料整体建成一个知识库，用一组"问题 → 含答案的原文"测召回质量。

指标（只看排在前面的切块里有没有答案，与回答生成无关）：
- Hit@1：第一个切块包含标准答案的比例，离线抽取式回答几乎只用它；
- Hit@3：前三个切块里有答案的比例，大模型回答一般会读到前 3~5 个；
- MRR：答案所在名次的倒数的平均值（第 1 名记 1、第 2 名记 0.5……前 10 名都没有记 0）。

判定"切块里有答案"：切块文本包含标准答案片段，且出自期望的文档——同一个数字
（"5 个工作日"）在很多制度里都有，只比文本会把别的文档的命中也算对。

既是 pytest 用例（``test_rerank_eval.py`` 断言重排不比融合差），也能单独运行打印对比表：
    python -m tests.retrieval_eval
"""
from __future__ import annotations

import asyncio
from dataclasses import dataclass
from pathlib import Path

from app.core.config import Settings
from app.services.chunker import split_document
from app.services.embedder import EmbeddingService
from app.services.index_store import IndexStore
from app.services.retrieval import RetrievalService
from app.utils.text import tokenize

CORPUS = Path(__file__).resolve().parents[2] / "deploy" / "demo" / "corpus"

#: (问题, 期望文档的相对路径, 标准答案片段)。问题用员工的口语说法，尽量不照抄原文措辞。
CASES: list[tuple[str, str, str]] = [
    # 人事
    ("年假有多少天？", "hr/员工手册.md", "年假 5 天"),
    ("工资每个月几号发？", "general/新员工常见问题.md", "10 日"),
    ("试用期工资打几折？", "hr/员工手册.md", "试用期工资为转正工资"),
    ("一个月迟到几次会扣钱？", "hr/员工手册.md", "迟到三次以内"),
    ("一周能远程办公几天？", "hr/员工手册.md", "不超过两天的远程办公"),
    ("周末加班怎么算加班费？", "hr/考勤与休假管理办法.md", "200%"),
    ("打卡范围有多大？", "hr/考勤与休假管理办法.md", "300 米"),
    ("推荐 P5 工程师入职有多少奖金？", "hr/招聘与入职流程.md", "6000 元"),
    ("今年研发中心调薪预算多少？", "hr/2026年度薪酬调整方案.md", "9.0%"),
    ("绩效拿 A 的比例是多少？", "hr/绩效考核管理办法.md", "25%"),
    # 财务
    ("去北京出差酒店能住多少钱一晚？", "finance/差旅与费用报销制度.md", "600 元"),
    ("开车出差油费怎么报？", "finance/差旅与费用报销制度.md", "每公里 1 元"),
    ("5 万块的采购要比几家价？", "finance/采购管理制度.md", "3 家"),
    ("硬件销售开票税率多少？", "finance/发票开具与收款流程.md", "13%"),
    ("客户逾期多久提醒销售负责人？", "finance/发票开具与收款流程.md", "逾期 60 天"),
    ("去年营收多少？", "finance/2025年度财务预算执行报告.md", "2.36 亿元"),
    # 研发与 IT
    ("代码合并要几个人 review？", "rd/研发流程与代码评审规范.md", "2 名"),
    ("新增代码覆盖率要求多少？", "rd/研发流程与代码评审规范.md", "70%"),
    ("P1 故障多长时间内要响应？", "rd/线上故障应急预案.md", "30 分钟"),
    ("大表加索引用什么工具？", "rd/数据库变更管理规范.md", "gh-ost"),
    ("开放接口限流是每秒多少次？", "rd/API接口设计规范.md", "每秒 50 次"),
    ("幂等 key 多长时间内有效？", "rd/API接口设计规范.md", "24 小时"),
    ("搜索框防抖多少毫秒？", "rd/前端开发规范.md", "300 毫秒"),
    ("时序数据保留多久？", "rd/系统架构设计说明.md", "保留 2 年"),
    ("密码至少几位？", "it/信息安全管理规定.md", "至少 10 位"),
    ("密码忘了重置要多久？", "it/IT服务指南.md", "30 分钟"),
    ("IT 值班电话是多少？", "it/IT服务指南.md", "138-1688-6600"),
    # 法务、行政、客服
    ("对方给的合同法务要审几天？", "legal/合同管理办法.md", "5 个工作日"),
    ("个人信息泄露多久内要上报？", "legal/个人信息保护制度.md", "1 小时内"),
    ("餐补一天多少钱？", "admin/行政办公管理规定.md", "30 元"),
    ("会议室一次最多订多久？", "admin/行政办公管理规定.md", "不超过 2 小时"),
    ("服务器折旧几年？", "admin/固定资产管理办法.md", "5 年"),
    ("专业版承诺的可用性是多少？", "cs/客户服务等级协议SLA.md", "99.95%"),
    ("一般投诉几天内给处理方案？", "cs/客户投诉处理流程.md", "3 个工作日"),
    ("振动上升多少算告警？", "cs/设备故障诊断知识库-轴承.md", "上升 100% 为告警"),
    # 销售与产品
    ("专业版一台设备一年多少钱？", "sales/销售政策与折扣审批.md", "3,600 元"),
    ("客户要 6 折谁来批？", "sales/销售常见问题答疑.md", "CEO 审批"),
    ("A 类客户多久拜访一次？", "sales/客户拜访与商机管理规范.md", "每月至少 1 次"),
    ("试点一般做多长时间？", "sales/销售常见问题答疑.md", "30 天"),
    ("一个网关最多能接多少台设备？", "product/云帆Insight用户操作手册.md", "32 台设备"),
    ("公司有多少员工？", "general/公司介绍与组织架构.md", "约 280 人"),
    ("今年收入目标是多少？", "general/2026年度经营会议纪要.md", "3.0 亿元"),
]

#: 演示语料里的子目录即一个知识库主题；评测把全部文档放进同一个知识库，模拟"全公司知识库"，干扰最大
_SKIP = {"_built", "special", "xinghe"}


#: 索引里的文档 ID -> 语料相对路径
DOC_IDS: dict[str, str] = {}


@dataclass
class EvalResult:
    hit1: float
    hit3: float
    mrr: float
    misses: list[tuple[str, int]]


def _corpus_files() -> list[Path]:
    return sorted(p for p in CORPUS.rglob("*") if p.is_file() and p.suffix in (".md", ".txt")
                  and p.relative_to(CORPUS).parts[0] not in _SKIP and p.stat().st_size > 0)


async def build_retrieval(tmp_dir: Path, rerank: bool, strategy: str = "structure") -> RetrievalService:
    """离线配置（本地哈希向量 + 本地 JSON 索引），与没有接入模型时的线上行为一致。切法默认与线上一致。"""
    settings = Settings(_env_file=None, data_dir=tmp_dir, offline_stream_delay=0, rerank_enabled=rerank,
                        chunk_strategy=strategy)
    store = IndexStore(tmp_dir / "index")
    embedder = EmbeddingService(settings)
    for doc_id, path in enumerate(_corpus_files(), start=1):
        pieces = split_document(path.read_text(encoding="utf-8"), settings.chunk_size, settings.chunk_overlap,
                                settings.chunk_strategy)
        vectors = await embedder.embed(pieces)
        # 索引里的文档 ID 只允许字母数字，用序号；评测按 DOC_IDS 换回相对路径比对
        DOC_IDS[str(doc_id)] = path.relative_to(CORPUS).as_posix()
        store.add_document("eval", str(doc_id), path.stem,
                           [(piece, tokenize(piece), vector) for piece, vector in zip(pieces, vectors)])
    return RetrievalService(store, embedder, settings)


async def evaluate(retrieval: RetrievalService, depth: int = 10,
                   cases: list[tuple[str, str, str]] | None = None) -> EvalResult:
    hit1 = hit3 = 0
    reciprocal = 0.0
    misses: list[tuple[str, int]] = []
    cases = CASES if cases is None else cases
    for question, doc, fact in cases:
        results = await retrieval.search("eval", question, top_k=depth)
        rank = next((i for i, r in enumerate(results, 1) if DOC_IDS.get(r.doc_id) == doc and fact in r.text), 0)
        hit1 += rank == 1
        hit3 += 0 < rank <= 3
        reciprocal += 1 / rank if rank else 0
        if rank != 1:
            misses.append((question, rank))
    total = len(cases)
    return EvalResult(hit1 / total, hit3 / total, reciprocal / total, misses)


async def _main() -> None:
    import sys
    import tempfile

    from tests.retrieval_holdout import HOLDOUT

    sets = (("调优集", CASES), ("验收集", HOLDOUT))
    # 参数是切法：python -m tests.retrieval_eval legacy structure（默认只跑线上默认的 structure）
    strategies = sys.argv[1:] or ["structure"]
    rows = []
    for strategy in strategies:
        for rerank in (False, True):
            with tempfile.TemporaryDirectory() as tmp:
                retrieval = await build_retrieval(Path(tmp), rerank, strategy)
                for set_name, cases in sets:
                    label = ("RRF 融合" + (" + 重排" if rerank else "")
                             + (f"（{strategy}）" if len(strategies) > 1 else ""))
                    rows.append((set_name, label, await evaluate(retrieval, cases=cases)))
    print(f"调优集 {len(CASES)} 题、验收集 {len(HOLDOUT)} 题（不参与调词），知识库 {len(_corpus_files())} 篇文档\n")
    print(f"{'题集':<6}{'方案':<26}{'Hit@1':>8}{'Hit@3':>8}{'MRR':>8}")
    for set_name, name, r in sorted(rows, key=lambda row: row[0] != "调优集"):
        print(f"{set_name:<6}{name:<26}{r.hit1:>8.1%}{r.hit3:>8.1%}{r.mrr:>8.3f}")
    for set_name, name, r in rows:
        if "重排" not in name:
            continue
        print(f"\n{set_name} {name} 未排第一（名次，0 表示前 10 都没有）：")
        for question, rank in r.misses:
            print(f"  {rank:>2}  {question}")


if __name__ == "__main__":
    asyncio.run(_main())
