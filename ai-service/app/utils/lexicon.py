"""检索词表：领域词典（喂给 jieba）、同义词、相对年份换算。

口语问法和制度原文的用词经常不一样——"去年营收多少"对"2025 年实现营业收入"、"迟到几次会扣钱"对
"从第四次起每次扣减"。相关性闸门、本地重排、离线抽取式回答都按"主题词是否出现在原文里"判断，
用词一不一致就会把正确答案过滤掉。这里给每个主题词提供"变体"：同义词，以及把"今年 / 去年"换算成年份。

词表文件在 ``app/resources/lexicon/``；``LEXICON_DIR`` 指向的目录里同名文件会追加加载，
用于部署时补充企业自己的产品名、部门名，不用改镜像。
"""
from __future__ import annotations

import datetime
import logging
from functools import lru_cache
from pathlib import Path

logger = logging.getLogger(__name__)

_BUILTIN_DIR = Path(__file__).resolve().parent.parent / "resources" / "lexicon"

#: 相对年份 -> 相对今年的偏移
_RELATIVE_YEARS = {
    "今年": 0, "本年": 0, "本年度": 0, "今年度": 0,
    "去年": -1, "上年": -1, "上一年": -1, "去年度": -1, "上年度": -1,
    "明年": 1, "下一年": 1, "明年度": 1,
    "前年": -2,
}


def lexicon_files(name: str) -> list[Path]:
    """内置词表 + ``LEXICON_DIR`` 里的同名文件（存在时）。"""
    files = [_BUILTIN_DIR / name]
    from app.core.config import settings

    if settings.lexicon_dir:
        extra = Path(settings.lexicon_dir) / name
        if extra.is_file():
            files.append(extra)
        else:
            logger.warning("LEXICON_DIR set but %s not found", extra)
    return files


def _lines(name: str) -> list[str]:
    lines: list[str] = []
    for path in lexicon_files(name):
        for raw in path.read_text(encoding="utf-8").splitlines():
            line = raw.split("#", 1)[0].strip()
            if line:
                lines.append(line.lower())
    return lines


#: 领域词的默认词频：介于"告警"(106) 与"合同"(3572) 之间。只让词"能被切出来"不够——
#: "合同法务"里"合同法 / 务"的概率比"合同 / 法务"高，领域词要有足够的频率才能在组合里胜出
DEFAULT_WORD_FREQ = 1000


def user_words() -> list[tuple[str, int | None]]:
    """领域词典：``[(词, 文件里写的词频或 None)]``。"""
    words: list[tuple[str, int | None]] = []
    for line in _lines("user_dict.txt"):
        parts = line.split()
        freq = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else None
        words.append((parts[0], freq))
    return words


@lru_cache(maxsize=1)
def _synonym_groups() -> dict[str, tuple[str, ...]]:
    """词 -> 它所在同义组的全部"可匹配"写法。

    单字只当查询端的键（"最多订" 里的 "订" 能找到 "预订"），不当匹配目标——"订"会命中"订单""订阅"。
    同一个词出现在多组时合并。
    """
    # dict 当有序集合用：保持文件里的书写顺序，单字键对应的主题词取所在行的第一个词，结果稳定
    groups: dict[str, dict[str, None]] = {}
    for line in _lines("synonyms.txt"):
        words = line.split()
        targets = [w for w in words if len(w) > 1 or w.isascii()]
        for word in words:
            groups.setdefault(word, {}).update(dict.fromkeys(targets))
    return {word: tuple(targets) for word, targets in groups.items()}


def _today() -> datetime.date:
    """当前日期（单测替换它来固定"今年"）。"""
    return datetime.date.today()


def canonical(token: str) -> str | None:
    """单字同义词键对应的主题词（"订" -> "预订"）；不是键时返回 None。"""
    targets = _synonym_groups().get(token)
    if not targets or len(token) > 1:
        return None
    return next((t for t in targets if t != token), None)


def variants(term: str) -> tuple[str, ...]:
    """主题词的全部可匹配写法：自身 + 同义词 + 相对年份对应的年份数字。"""
    found = [term]
    for target in _synonym_groups().get(term, ()):
        if target not in found:
            found.append(target)
    offset = _RELATIVE_YEARS.get(term)
    if offset is not None:
        found.append(str(_today().year + offset))
    return tuple(found)


def contains(haystack: str, term: str) -> bool:
    """``haystack``（已小写）里是否出现了主题词的任意一种写法。"""
    return any(v in haystack for v in variants(term))


def expansions(terms: list[str]) -> list[str]:
    """主题词的额外写法（不含自身），用于扩展 BM25 查询。"""
    extra: list[str] = []
    for term in terms:
        for v in variants(term)[1:]:
            if v not in extra and v not in terms:
                extra.append(v)
    return extra
