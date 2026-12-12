"""切片策略评测：新的结构感知切分（structure）与旧的按字数切分（legacy）在同一批文档、同一套检索上对比。

知识库 = 演示语料（干扰项，同 ``retrieval_eval``）+ ``tests/data/chunking`` 下 5 篇长文档：
带页眉页脚和目录的制度 PDF、按"第X条"组织的合同、问答格式的 FAQ、没有标题的会议纪要、按 1 / 4.1 / 3.1.1 编号的规程 PDF。

指标：
- Hit@1 / Hit@3 / MRR：答案出现在第几个切片（判定"出自期望文档且包含全部答案片段"，忽略空白差异，
  否则旧切法里被 PDF 折行拆开的句子会被冤枉）；
- 完整率@3：前 3 个切片里有没有**一个切片**同时包含全部答案片段（答案跨好几句的题，要求整条条款在同一片里）；
- 切片质量：页眉页脚残留、混了两个以上条款的切片、带章节路径的切片、结构识别的召回率 / 准确率。

既能单独运行打印对比表（``python -m tests.chunk_eval``），也是 pytest 用例（``test_chunk_eval.py``）。
"""
from __future__ import annotations

import asyncio
import json
import re
from dataclasses import dataclass, field
from pathlib import Path

from app.core.config import Settings
from app.services.chunker import split_text
from app.services.embedder import EmbeddingService
from app.services.extract import extract_text
from app.services.index_store import IndexStore
from app.services.retrieval import RetrievalService
from app.services.structure import parse, split_structured
from app.utils.text import normalize_text, tokenize
from tests.retrieval_eval import _corpus_files, CORPUS

DATA = Path(__file__).resolve().parent / "data" / "chunking"
LONG_DOCS = ["报销管理制度.pdf", "软件许可合同.txt", "IT服务台常见问题.txt", "经营分析会纪要.txt", "机床维护保养规程.pdf"]

#: (问题, 期望文档, 答案片段——全部要落在同一个切片里)。问题用员工的口语，尽量不照抄原文。
CASES: list[tuple[str, str, list[str]]] = [
    # 报销制度（PDF：页眉页脚、目录页、折行）
    ("出差去上海住宿一晚最多报多少钱？", "报销管理制度.pdf", ["每人每晚不超过 600 元"]),
    ("两个同事一起出差住酒店怎么报？", "报销管理制度.pdf", ["合住一间", "1.5 倍"]),
    ("总监出差住宿标准能高一点吗？", "报销管理制度.pdf", ["上浮 30%"]),
    ("报销单要在多久之内交？", "报销管理制度.pdf", ["30 日内提交报销申请"]),
    ("去年 12 月的费用最晚什么时候报？", "报销管理制度.pdf", ["次年 1 月 15 日前提交"]),
    ("报销的钱什么时候打到卡上？", "报销管理制度.pdf", ["每周三、周五统一支付"]),
    ("两万多的报销要谁审批？", "报销管理制度.pdf", ["20000 元以上的,还须经分管副总裁审批"]),
    ("出差坐飞机能坐公务舱吗？", "报销管理制度.pdf", ["副总裁及以上可乘坐公务舱", "单程飞行超过 6 小时的国际航班"]),
    ("晚上加班打车能报销吗？", "报销管理制度.pdf", ["22:00 以后加班打车可全额报销"]),
    ("出差补助一天多少钱？有人请吃饭还发吗？", "报销管理制度.pdf", ["一线城市每天 150 元", "当日伙食补助减半发放"]),
    ("请客户吃饭人均能花多少？", "报销管理制度.pdf", ["人均标准不超过 300 元"]),
    ("公司出钱参加培训要签服务期吗？", "报销管理制度.pdf", ["服务期 1 年", "服务期 2 年"]),
    ("发票丢了还能报销吗？", "报销管理制度.pdf", ["发票记账联复印件", "不超过 2 次"]),
    ("开发票用的公司税号是多少？", "报销管理制度.pdf", ["91310000MA1FL5XQ2K"]),
    ("预借的差旅费多久要还？", "报销管理制度.pdf", ["15 日内报销冲账或归还"]),
    ("把一张大单拆成几张报销会怎样？", "报销管理制度.pdf", ["拆分报销规避审批的", "追回全部款项"]),
    ("做销售的每月有多少话费补贴？", "报销管理制度.pdf", ["销售和客户成功岗位每月 300 元"]),
    # 合同（TXT：第X条 + 1.1 / （1））
    ("华东精密这个合同总价是多少？", "软件许可合同.txt", ["1,860,000 元"]),
    ("签完合同先付多少钱？", "软件许可合同.txt", ["30%,即 558,000 元"]),
    ("质保金什么时候付？", "软件许可合同.txt", ["质保期满且无未解决的重大问题后"]),
    ("终验要达到什么标准？", "软件许可合同.txt", ["可用率不低于 99.5%", "预警准确率不低于 85%"]),
    ("系统挂了我们多久要恢复？", "软件许可合同.txt", ["4 小时内恢复"]),
    ("我们上线晚了违约金怎么算？", "软件许可合同.txt", ["0.05% 支付违约金", "不超过合同总价的 10%"]),
    ("质保期过了续费多少钱？", "软件许可合同.txt", ["软件许可费的 15%", "第 4 年起按 12% 计价"]),
    ("合同纠纷要去哪个法院起诉？", "软件许可合同.txt", ["浦东新区人民法院"]),
    # FAQ（问答格式）
    ("域账号密码多久要改一次？", "IT服务台常见问题.txt", ["每 90 天必须修改一次"]),
    ("密码输错几次会被锁？锁多久？", "IT服务台常见问题.txt", ["连续输错密码 5 次", "锁定 30 分钟"]),
    ("公司笔记本丢了怎么办？", "IT服务台常见问题.txt", ["远程锁定电脑并擦除数据", "3 个工作日内"]),
    ("在国外出差怎么连 VPN？", "IT服务台常见问题.txt", ["提前 3 天在 IT 门户申请境外 VPN 权限"]),
    ("邮箱满了能扩容吗？", "IT服务台常见问题.txt", ["扩至 100GB"]),
    # 会议纪要（没有标题）
    ("上半年营业收入是多少？", "经营分析会纪要.txt", ["1.28 亿元"]),
    ("实施工程师内推奖金调到多少？", "经营分析会纪要.txt", ["从 3000 元提高到 5000 元"]),
    ("轴承故障模型新版本什么时候发？", "经营分析会纪要.txt", ["9 月 15 日发布"]),
    ("华东事业部下半年目标是多少？", "经营分析会纪要.txt", ["华东事业部 6200 万元"]),
    # 规程（PDF：1 / 4.1 / 3.1.1）
    ("机床二级保养多久做一次？", "机床维护保养规程.pdf", ["每运行 2500 小时或每半年"]),
    ("冷却液浓度要保持多少？", "机床维护保养规程.pdf", ["5% 至 8%"]),
    ("冬天开机要预热多久？", "机床维护保养规程.pdf", ["预热 20 分钟"]),
    ("主轴跳动超过多少要修？", "机床维护保养规程.pdf", ["0.005 mm"]),
    ("机床坏了维修组多久到？", "机床维护保养规程.pdf", ["30 分钟内到达现场"]),
    ("同一个故障反复出现怎么办？", "机床维护保养规程.pdf", ["30 天内重复发生 2 次以上", "重复故障分析报告"]),
]

#: 页眉页脚、目录残留的特征
_RESIDUE = re.compile(r"请勿外传|受控文件|第 ?\d+ ?页 ?共|\.{6,}")


def _squash(text: str) -> str:
    return re.sub(r"\s+", "", normalize_text(text))


def splitter(strategy: str):
    """``legacy`` / ``structure`` / ``structure:500``（指定打包上限，调参用）。"""
    if strategy == "legacy":
        return split_text
    if ":" in strategy:
        pack = int(strategy.split(":", 1)[1])
        return lambda text, size, overlap: split_structured(text, size, overlap, pack)
    return split_structured


def long_doc_text(name: str) -> str:
    path = DATA / name
    return extract_text(path.read_bytes(), path.suffix.lstrip("."), name)


@dataclass
class Report:
    strategy: str
    hit1: float = 0
    hit3: float = 0
    mrr: float = 0
    complete3: float = 0
    chunks: int = 0
    residue: int = 0
    mixed: int = 0
    complete_sections: float = 0
    with_path: float = 0
    misses: list[tuple[str, int]] = field(default_factory=list)
    old_sets: dict[str, tuple[float, float, float]] = field(default_factory=dict)


async def build(tmp: Path, strategy: str, size: int = 700, overlap: int = 100):
    """演示语料 + 5 篇长文档建成一个知识库，返回 (检索服务, 文档 ID -> 文件名, 长文档的切片)。"""
    settings = Settings(_env_file=None, data_dir=tmp, offline_stream_delay=0, rerank_enabled=True)
    store = IndexStore(tmp / "index")
    embedder = EmbeddingService(settings)
    split = splitter(strategy)
    doc_ids: dict[str, str] = {}
    long_chunks: dict[str, list[str]] = {}
    sources = [(p.relative_to(CORPUS).as_posix(), p.read_text(encoding="utf-8")) for p in _corpus_files()]
    sources += [(name, long_doc_text(name)) for name in LONG_DOCS]
    for index, (name, text) in enumerate(sources, start=1):
        pieces = split(text, size, overlap)
        if name in LONG_DOCS:
            long_chunks[name] = pieces
        vectors = await embedder.embed(pieces)
        doc_ids[str(index)] = name
        store.add_document("eval", str(index), Path(name).stem,
                           [(piece, tokenize(piece), vector) for piece, vector in zip(pieces, vectors)])
    return RetrievalService(store, embedder, settings), doc_ids, long_chunks


async def evaluate(strategy: str, tmp: Path, size: int = 700, overlap: int = 100) -> Report:
    from tests.retrieval_eval import CASES as TUNE
    from tests.retrieval_holdout import HOLDOUT

    retrieval, doc_ids, long_chunks = await build(tmp, strategy, size, overlap)
    report = Report(strategy)
    reciprocal = 0.0
    for question, doc, facts in CASES:
        results = await retrieval.search("eval", question, top_k=10)
        wanted = [_squash(f) for f in facts]
        rank = next((i for i, r in enumerate(results, 1)
                     if doc_ids.get(r.doc_id) == doc and all(w in _squash(r.text) for w in wanted)), 0)
        report.hit1 += rank == 1
        report.hit3 += 0 < rank <= 3
        report.complete3 += 0 < rank <= 3 and len(facts) > 1
        reciprocal += 1 / rank if rank else 0
        if rank != 1:
            report.misses.append((question, rank))
    total = len(CASES)
    multi = sum(1 for _, _, facts in CASES if len(facts) > 1)
    report.hit1, report.hit3, report.mrr = report.hit1 / total, report.hit3 / total, reciprocal / total
    report.complete3 = report.complete3 / multi

    # 原有两套题：出自期望文档、包含答案片段（同样忽略空白和全半角差异，两种切法一视同仁）
    for set_name, cases in (("调优集", TUNE), ("验收集", HOLDOUT)):
        h1 = h3 = 0
        rr = 0.0
        for question, doc, fact in cases:
            results = await retrieval.search("eval", question, top_k=10)
            rank = next((i for i, r in enumerate(results, 1)
                         if doc_ids.get(r.doc_id) == doc and _squash(fact) in _squash(r.text)), 0)
            h1 += rank == 1
            h3 += 0 < rank <= 3
            rr += 1 / rank if rank else 0
        report.old_sets[set_name] = (h1 / len(cases), h3 / len(cases), rr / len(cases))

    gold = json.loads((DATA / "headings.json").read_text(encoding="utf-8"))
    chunks = [c for name in LONG_DOCS for c in long_chunks[name]]
    report.chunks = len(chunks)
    report.residue = sum(1 for c in chunks if _RESIDUE.search(c))
    whole = fits = 0
    for name in LONG_DOCS:
        leaves = _gold_leaves(name)
        squashed = [_squash(c) for c in long_chunks[name]]
        for _, title, body in leaves:
            if len(title) + len(body) <= size * 0.85:
                fits += 1
                whole += any(title + body in c for c in squashed)
        # 跨上级混杂：一片里有两个不同上级（章）下的内容。同一上级下完整兄弟节打包在一起不算
        parents = {(parent, title) for parent, title, _ in leaves}
        report.mixed += sum(1 for c in squashed if len({p for p, t in parents if t in c}) >= 2)
    report.complete_sections = whole / max(1, fits)
    leaf_titles = {name: {_squash(t) for level, t in heads if level >= 2} for name, heads in gold.items()}
    structured = [c for name in LONG_DOCS if gold.get(name) for c in long_chunks[name]]
    # 每篇的第一片是正文开头（文件编号、合同双方），还没进入任何一节，不计
    report.with_path = sum(1 for name in LONG_DOCS if gold.get(name) for i, c in enumerate(long_chunks[name])
                           if i == 0 or _has_context(c, leaf_titles)) / max(1, len(structured))
    return report


def _gold_leaves(name: str) -> list[tuple[str, str, str]]:
    """源文件（Markdown 标题即标准结构）里的最小节：[(上级标题, 标题, 正文)]，都已去掉空白。

    上级取二级标题（"第三章 差旅费"）；本身就是二级标题的最小节（合同的"第X条"、FAQ 的分类）上级是全文。
    """
    src = next((DATA / "src").glob(Path(name).stem + ".*"))
    lines = normalize_text(src.read_text(encoding="utf-8")).split("\n")
    heads = [(len(m.group(1)), m.group(2).strip(), i) for i, raw in enumerate(lines)
             if (m := re.match(r"^(#{1,6})\s+(.*)$", raw.strip()))]
    leaves: list[tuple[str, str, str]] = []
    chapter = ""
    for k, (level, title, start) in enumerate(heads):
        if level == 2:
            chapter = _squash(title)
        end, next_level = (heads[k + 1][2], heads[k + 1][0]) if k + 1 < len(heads) else (len(lines), 0)
        if level >= 2 and next_level <= level:
            leaves.append((chapter if level > 2 else "", _squash(title), _squash("".join(lines[start + 1:end]))))
    return leaves


def _has_context(chunk: str, leaf_titles: dict[str, set[str]]) -> bool:
    """切片开头一行是章节路径或标题（读者知道它属于哪一节）。"""
    first = _squash(chunk.split("\n", 1)[0])
    return any(first.endswith(t) or t in first for titles in leaf_titles.values() for t in titles)


def heading_quality() -> dict[str, tuple[float, float]]:
    """结构识别的召回率 / 准确率（与 headings.json 的标准标题比较，不含文档标题）。"""
    gold = json.loads((DATA / "headings.json").read_text(encoding="utf-8"))
    out = {}
    for name in LONG_DOCS:
        expected = {_squash(t) for level, t in gold.get(name, []) if level >= 2}
        if not expected:
            continue
        found: set[str] = set()

        def walk(section):
            for child in section.children:
                found.add(_squash(child.title))
                walk(child)

        walk(parse(normalize_text(_clean(long_doc_text(name)))))
        hit = len(expected & found)
        out[name] = (hit / len(expected), hit / max(1, len(found)))
    return out


def _clean(text: str) -> str:
    from app.services.layout import clean_layout
    return clean_layout(text)


async def _main() -> None:
    import sys
    import tempfile

    reports = []
    for strategy in (sys.argv[1:] or ["legacy", "structure"]):
        with tempfile.TemporaryDirectory() as tmp:
            reports.append(await evaluate(strategy, Path(tmp)))
    print(f"长文档题集 {len(CASES)} 题（其中答案跨多句 {sum(1 for c in CASES if len(c[2]) > 1)} 题）\n")
    print(f"{'切法':<10}{'Hit@1':>8}{'Hit@3':>8}{'MRR':>8}{'完整率@3':>10}{'切片':>6}{'页眉残留':>8}{'跨章':>6}"
          f"{'整节':>6}{'带路径':>8}")
    for r in reports:
        print(f"{r.strategy:<10}{r.hit1:>8.1%}{r.hit3:>8.1%}{r.mrr:>8.3f}{r.complete3:>10.1%}{r.chunks:>6}"
              f"{r.residue:>8}{r.mixed:>6}{r.complete_sections:>6.0%}{r.with_path:>8.0%}")
    print("\n原有题集（Hit@1 / Hit@3 / MRR）")
    for r in reports:
        print(f"{r.strategy:<10}" + "   ".join(f"{k} {v[0]:.1%} / {v[1]:.1%} / {v[2]:.3f}" for k, v in r.old_sets.items()))
    print("\n结构识别（召回率 / 准确率）")
    for name, (recall, precision) in heading_quality().items():
        print(f"  {name:<20}{recall:>7.0%}{precision:>7.0%}")
    for r in reports:
        print(f"\n{r.strategy} 未排第一（名次，0 表示前 10 都没有）：")
        for question, rank in r.misses:
            print(f"  {rank:>2}  {question}")


if __name__ == "__main__":
    asyncio.run(_main())
