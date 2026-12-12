"""检索词表：领域词典、关闭 HMM、问句量词、同义词、相对年份，以及它们在相关性闸门和 BM25 里的效果。"""
import datetime

import pytest

from app.core.config import settings as global_settings
from app.core.config import Settings
from app.services.embedder import EmbeddingService
from app.services.index_store import IndexStore
from app.services.retrieval import RetrievalService
from app.utils import lexicon
from app.utils.text import covers_terms, query_terms, tokenize


@pytest.fixture(autouse=True)
def fixed_today(monkeypatch):
    """固定"今年"为 2026，相对年份的断言不随运行日期变化。"""
    monkeypatch.setattr(lexicon, "_today", lambda: datetime.date(2026, 6, 1))


def test_domain_words_are_not_split():
    assert "幂等" in tokenize("幂等 key 多长时间内有效？")             # 默认词典切成"幂/等"
    assert tokenize("合同法务要审几天")[:2] == ["合同", "法务"]          # 默认切成"合同法/务"
    assert tokenize("合同法规定") == ["合同法", "规定"]                  # 独立出现的"合同法"不受影响


def test_hmm_does_not_invent_words():
    # HMM 会把"最多订""算告警"这类原文里不可能出现的组合猜成新词
    assert "最多订" not in tokenize("会议室一次最多订多久？")
    assert "算告警" not in tokenize("振动上升多少算告警？")


def test_query_terms_drop_quantity_phrases():
    assert query_terms("一个月迟到几次会扣钱？") == ["迟到", "扣钱"]
    assert query_terms("幂等 key 多长时间内有效？") == ["幂等", "key", "有效"]
    assert query_terms("专业版一台设备一年多少钱？") == ["专业版", "设备"]


def test_single_char_synonym_key_becomes_term():
    # "订"本身不当匹配目标（会命中"订单""订阅"），换成所在同义组的第一个词
    assert query_terms("会议室一次最多订多久？") == ["会议室", "预订"]
    assert "订" not in lexicon.variants("预订")


def test_synonyms_count_as_topic_hit():
    terms = query_terms("一个月迟到几次会扣钱？")
    assert covers_terms("每月累计迟到三次以内不做处理；超过三次的，每次扣减当月绩效", terms)
    assert not covers_terms("员工请假须提前在 OA 提交申请", terms)


def test_relative_year_matches_year_number():
    terms = query_terms("去年营收多少？")
    assert lexicon.variants("去年") == ("去年", "2025")
    assert covers_terms("2025 年公司实现营业收入 2.36 亿元", terms)
    assert not covers_terms("2024 年公司实现利润", terms)
    assert "2026" in lexicon.variants("今年")


def test_expansions_exclude_the_term_itself():
    assert lexicon.expansions(["营收", "去年"]) == ["营业收入", "2025"]
    assert lexicon.expansions(["报销", "报账"]) == []                    # 互为同义且都在问题里时不重复


def test_extra_lexicon_dir_is_loaded(tmp_path, monkeypatch):
    (tmp_path / "synonyms.txt").write_text("# 企业自定义\n星图 云帆insight\n", encoding="utf-8")
    monkeypatch.setattr(global_settings, "lexicon_dir", str(tmp_path))
    lexicon._synonym_groups.cache_clear()
    try:
        assert lexicon.variants("星图") == ("星图", "云帆insight")
        assert lexicon.variants("营收") == ("营收", "营业收入")           # 内置词表照常生效
    finally:
        monkeypatch.setattr(global_settings, "lexicon_dir", "")
        lexicon._synonym_groups.cache_clear()


async def test_colloquial_question_finds_formal_wording(tmp_path):
    """问法和原文用词不同（"去年营收" 对 "2025 年营业收入"）：闸门不再把答案过滤掉，检索排第一。"""
    settings = Settings(_env_file=None, data_dir=tmp_path, offline_stream_delay=0)
    store = IndexStore(tmp_path / "index")
    embedder = EmbeddingService(settings)
    docs = {
        "1": "2025 年公司实现营业收入 2.36 亿元，完成年度预算的 107.3%。",
        "2": "差旅报销需要在出差结束后 30 天内提交，超标准需部门负责人审批。",
        "3": "员工每年参加一次信息安全培训，考试合格后方可访问生产系统。",
    }
    for doc_id, text in docs.items():
        vectors = await embedder.embed([text])
        store.add_document("kb", doc_id, f"文档{doc_id}", [(text, tokenize(text), vectors[0])])

    results = await RetrievalService(store, embedder, settings).search("kb", "去年营收多少？", top_k=3)

    assert results and results[0].doc_id == "1"
