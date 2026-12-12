"""离线抽取式回答的质量回归：用演示语料里的真实制度文档提问，回答的第一句必须包含标准答案里的关键事实。

只验证"检索到正确文档之后，抽出来的第一句是不是答案"——覆盖表格行（审批权限、住宿标准）、
时长（"多久"）、带单位的数字（"几号""几名"）、被 jieba 切开的词（"陪产假"）等容易抽错的情况。
"""
from pathlib import Path

import pytest

from app.services.agent import _extractive_answer
from app.services.chunker import split_text
from app.services.retrieval import RetrievedChunk

CORPUS = Path(__file__).resolve().parents[2] / "deploy" / "demo" / "corpus"

CASES = [
    ("hr/员工手册.md", "年假有多少天？", "5 天"),
    ("hr/员工手册.md", "工资几号发？", "10 日"),
    ("hr/员工手册.md", "婚假几天？", "13 天"),
    ("hr/员工手册.md", "陪产假几天？", "15 天"),
    ("hr/员工手册.md", "试用期工资是多少？", "90%"),
    ("hr/考勤与休假管理办法.md", "休息日加班怎么补偿？", "200%"),
    ("finance/差旅与费用报销制度.md", "出差去上海住宿标准是多少？", "600"),
    ("finance/差旅与费用报销制度.md", "报销多久能到账？", "5 个工作日"),
    ("finance/采购管理制度.md", "10 万元的采购需要几家比价？", "3 家"),
    ("rd/研发流程与代码评审规范.md", "合并请求需要几个人评审？", "2 名"),
    ("rd/线上故障应急预案.md", "P0 故障多久响应？", "15 分钟"),
    ("sales/销售政策与折扣审批.md", "客户要 8 折需要谁审批？", "区域销售总监"),
    ("cs/客户服务等级协议SLA.md", "紧急工单多久响应？", "30 分钟"),
    ("legal/合同管理办法.md", "对方文本合同法务审核要几天？", "5 个工作日"),
    ("it/信息安全管理规定.md", "密码多久要换一次？", "90 天"),
]


@pytest.mark.skipif(not CORPUS.exists(), reason="演示语料不在仓库中")
@pytest.mark.parametrize("path, question, fact", CASES)
def test_first_sentence_contains_the_answer(path, question, fact):
    text = (CORPUS / path).read_text(encoding="utf-8")
    chunks = [RetrievedChunk(f"c{i}", "d", Path(path).stem, piece, 0.1) for i, piece in enumerate(split_text(text))]
    answer = _extractive_answer(question, chunks, [], "QA")
    first = answer.split("\n\n", 1)[-1].split("\n")[0]
    assert fact in first, first
