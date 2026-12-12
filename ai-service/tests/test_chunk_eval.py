"""切片评测的达标线（见 ``tests/chunk_eval.py``）：结构感知切分在长文档上必须优于旧切法，且切片质量全部达标。"""
import tempfile
from pathlib import Path

import pytest

from tests import chunk_eval, retrieval_eval


@pytest.fixture(scope="module")
def reports():
    import asyncio

    async def run():
        out = {}
        for strategy in ("legacy", "structure"):
            with tempfile.TemporaryDirectory() as tmp:
                out[strategy] = await chunk_eval.evaluate(strategy, Path(tmp))
        return out

    return asyncio.run(run())


pytestmark = pytest.mark.skipif(not retrieval_eval.CORPUS.exists(), reason="演示语料不在仓库中")


def test_structure_beats_legacy_on_long_documents(reports):
    """长文档题集：Hit@3 不低于 85%，Hit@1 / Hit@3 / MRR 都不低于旧切法。"""
    new, old = reports["structure"], reports["legacy"]
    assert new.hit3 >= 0.85
    assert new.hit1 >= old.hit1 and new.hit3 >= old.hit3 and new.mrr >= old.mrr


def test_structure_chunk_quality(reports):
    """切片质量：零页眉页脚残留、零跨章混杂、放得下的节全部完整、除正文开头外每片都带章节路径。"""
    new = reports["structure"]
    assert new.residue == 0
    assert new.mixed == 0
    assert new.complete_sections == 1.0
    assert new.with_path == 1.0


def test_heading_recognition():
    """结构识别：每篇的标题召回率、准确率都不低于 90%。"""
    for name, (recall, precision) in chunk_eval.heading_quality().items():
        assert recall >= 0.9 and precision >= 0.9, name


def test_every_multi_sentence_answer_lands_in_one_chunk():
    """答案跨好几句的题：所有答案片段都完整落在同一片里（检索排得到排不到另算，切法不能把答案切散）。"""
    for question, doc, facts in chunk_eval.CASES:
        chunks = chunk_eval.splitter("structure")(chunk_eval.long_doc_text(doc), 700, 100)
        wanted = [chunk_eval._squash(fact) for fact in facts]
        assert any(all(w in chunk_eval._squash(c) for w in wanted) for c in chunks), question
