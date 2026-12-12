"""文本工具：清洗、分词、分句、Token 估算、截断。

被解析流水线（清洗、为 BM25 预分词）、检索（查询分词）、Agent（离线打分、用量估算）共用。
入库与查询必须走同一个 ``tokenize``，否则 BM25 的词项对不上。
"""
from __future__ import annotations

import math
import re
import threading
import unicodedata

from app.utils import lexicon

# CJK 统一表意文字基本区 U+4E00 ~ U+9FFF，仅在 jieba 不可用时的降级分词中使用：
# 英文数字按连续串成词，中文按单字成词
_CJK = "一-鿿"
_TOKEN_RE = re.compile(rf"[a-zA-Z0-9_]+|[{_CJK}]")
# 分句：句末标点之后，或任意换行处
_SENTENCE = re.compile(r"(?<=[。！？!?；;])\s*|\n+")


def normalize_text(text: str) -> str:
    """统一换行、去掉控制字符与多余空白。

    PDF 抽取经常带 \x00、零宽字符和连续空行，先清理能显著提升切块质量。
    """
    if not text:
        return ""
    # NFKC 把全角字母数字、兼容字符（如 ﬁ 连字、①）折叠成标准形式，入库与查询分词才能对齐
    text = unicodedata.normalize("NFKC", text)
    text = text.replace("\r\n", "\n").replace("\r", "\n")
    # 第二个 replace 的目标是零宽空格 U+200B（肉眼不可见），NFKC 不会处理它
    text = text.replace("\x00", "").replace("​", "")
    text = re.sub(r"[ \t　]+", " ", text)
    # 保留一个空行：切块器以 "\n\n" 作为段落边界
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


def tokenize(text: str) -> list[str]:
    """检索用分词。

    中文用 jieba，英文与数字保留原词；去掉空白词。
    jieba 首次加载词典较慢，进程内只初始化一次。

    Returns:
        小写化后的词列表，已去掉空白词。标点不会被去掉，会作为独立词项保留。
    """
    if not text:
        return []
    # 小写化保证 "Token" 与 "token" 命中同一 BM25 词项
    lowered = text.lower()
    tokens = [token.strip() for token in _cut(lowered)]
    return [token for token in tokens if token and not token.isspace()]


#: 问句里的功能词：疑问词、语气词、代词、泛化动词。它们在任何制度文档里都大量出现，
#: 用来判断"资料是否回答了问题"时只会制造假命中（"有多少"几乎每篇都有）。
#: 只用于查询端的相关性判断，不影响入库分词和 BM25 本身。
_QUESTION_WORDS = frozenset({
    "我", "我们", "你", "你们", "他", "她", "它", "咱们", "自己", "大家",
    "的", "了", "吗", "呢", "吧", "啊", "呀", "嘛", "么", "着", "过", "得", "地",
    "是", "有", "在", "和", "与", "及", "或", "跟", "把", "被", "让", "给", "对", "向", "从", "到", "为",
    "什么", "怎么", "怎么样", "怎样", "如何", "哪", "哪里", "哪儿", "哪些", "哪个", "哪种", "哪家",
    "多少", "几", "几个", "几天", "几号", "几名", "几家", "几次", "几点", "几年", "几月", "几岁",
    "多久", "多长", "多大", "多", "谁", "为什么", "是否", "能否",
    "可以", "能", "能不能", "会", "要", "需要", "应该", "该", "想", "请问", "请", "一下", "帮", "帮我",
    "怎么办", "咋办", "办", "做", "弄", "用", "去", "来",
    "没有", "有没有", "是不是", "还", "也", "都", "就", "又", "再", "才", "很", "最", "更",
    "一个", "这个", "那个", "这", "那", "这些", "那些", "些", "个", "上", "下", "中", "里", "内",
    "公司", "规定", "情况", "问题", "时候",
    # 问句里的量词短语："一个月迟到几次""会议室一次最多订多久""幂等 key 多长时间内有效"——
    # 问的是"多少"，原文写的是"每月""单次""24 小时内"，这些词出现在主题词里只会制造漏判
    "一个月", "每个月", "每个", "一次", "一台", "一年", "一天", "一周", "一个人",
    "多长时间", "长时间", "最多", "最少", "至少", "算", "钱", "多少钱",
    "一般", "通常", "大概", "大约", "左右",
})


#: 追问开头的承接词。"那餐补呢"会被 jieba 切成"那餐/补"，承接词不去掉，检索和主题判断都会跑偏
_FOLLOW_UP = re.compile(r"^\s*(那么|那如果|那|还有|另外|然后|再问一下|顺便问下)[，,、\s]*")


def strip_follow_up(text: str) -> str:
    """去掉追问开头的承接词：检索用的问题和主题词判断都基于去掉之后的文本。"""
    stripped = _FOLLOW_UP.sub("", text or "")
    return stripped if stripped.strip() else (text or "")


def query_terms(text: str) -> list[str]:
    """问句里有检索意义的词：去掉标点、单字和问句功能词，去重并保持顺序。

    用于判断召回的切块是否真的命中了问题的主题——BM25 的分数会被"公司""多少"这类高频词抬高，
    一个问题即使在知识库里没有任何答案，也总能召回几篇"看起来有关"的文档。
    """
    text = strip_follow_up(text)
    terms: list[str] = []
    singles: list[str] = []

    def add(term: str) -> None:
        if term not in terms:
            terms.append(term)

    def flush() -> None:
        # jieba 会把不在词典里的词切成单字（"年假" → "年"/"假"），连续的单字重新拼回一个词
        if len(singles) >= 2:
            add("".join(singles))
        singles.clear()

    for token in tokenize(text):
        if token in _QUESTION_WORDS or not any(ch.isalnum() for ch in token):
            flush()
            continue
        if len(token) == 1 and not token.isascii():
            # 单字的同义词键（"最多订"里的"订"）换成它的主题词（"预订"），否则会被当成碎片丢掉
            mapped = lexicon.canonical(token)
            if mapped:
                flush()
                add(mapped)
                continue
            singles.append(token)
            continue
        if singles:
            # 前面挂着单字：可能是被切开的前缀（"陪/产假"），也可能是上一个词的尾巴（"人/评审"、"法务"被切成
            # "合同法/务"）。分不清时两种都试：拼起来的词命中更准，原词保证不漏
            joined = "".join(singles) + token
            singles.clear()
            if len(joined) <= 4:
                add(joined)
        add(token)
    flush()
    return terms


_JIEBA_LOCK = threading.Lock()
_jieba_ready = False


def _jieba():
    """加载 jieba 并追加领域词典（进程内只做一次）。"""
    global _jieba_ready
    import jieba

    if not _jieba_ready:
        with _JIEBA_LOCK:
            if not _jieba_ready:
                for word, freq in lexicon.user_words():
                    current = jieba.get_FREQ(word) or 0
                    jieba.add_word(word, freq=freq or max(current, lexicon.DEFAULT_WORD_FREQ))
                _jieba_ready = True
    return jieba


def _cut(text: str) -> list[str]:
    """jieba 精确模式分词（关闭 HMM 新词发现）；jieba 缺失或异常时退回正则切分。

    HMM 会把词典外的相邻单字"猜"成新词：问句里的"最多订""务要""算告警"都是这样拼出来的，
    原文里不可能出现，拿去当主题词只会把正确答案过滤掉。关掉后词典外的字保持单字，
    ``query_terms`` 再按规则把连续单字拼回去。
    """
    try:
        return list(_jieba().cut(text, HMM=False))
    except Exception:  # pragma: no cover - 仅在依赖异常时降级
        return _TOKEN_RE.findall(text)


def estimate_tokens(text: str) -> int:
    """粗略 Token 估算，按字符类别分别计价。

    - 中日韩文字与全角标点：主流分词器下每字约 1.2~1.8 token，按 1.5 计；
    - 其余字符（英文、数字、半角标点、空白）：约 4 个字符 1 token，按 3.5 个字符 1 token 计。

    没有可信 usage 时用于配额记账，两个系数都取偏高的一侧，宁可贵一点也不要少算；结果向上取整。
    """
    if not text:
        return 0
    wide = sum(1 for char in text if _is_wide(char))
    narrow = len(text) - wide
    return max(1, math.ceil(wide * 1.5 + narrow / 3.5))


def _is_wide(char: str) -> bool:
    """是否按中日韩文字计价：CJK 表意文字、假名、谚文，以及全角标点和全角字符。"""
    code = ord(char)
    return (
        0x3000 <= code <= 0x30FF      # CJK 标点、平假名、片假名
        or 0x3400 <= code <= 0x4DBF   # CJK 扩展 A
        or 0x4E00 <= code <= 0x9FFF   # CJK 统一表意文字
        or 0xAC00 <= code <= 0xD7AF   # 谚文音节
        or 0xF900 <= code <= 0xFAFF   # CJK 兼容表意文字
        or 0xFF00 <= code <= 0xFFEF   # 全角 ASCII 与全角标点
        or 0x20000 <= code <= 0x2FA1F  # CJK 扩展 B 及以后
    )


def truncate(text: str, limit: int) -> str:
    """超过 ``limit`` 个字符时截断，末尾用省略号表示；结果长度不超过 limit。None 视为空串。"""
    if text is None or limit <= 0:
        return ""
    return text if len(text) <= limit else text[:limit - 1] + "…"


def covers_terms(text: str, terms: list[str]) -> bool:
    """资料是否命中了问题的主题：至少包含一半的主题词（最多要求 2 个）。

    只有一两个主题词时命中一个即可；主题词多时要求命中两个——
    "齿轮断齿怎么诊断"不能只因为资料里有"诊断"两个字就算回答了问题。
    主题词的同义写法也算命中（"营收"对"营业收入"、"去年"对"2025"，见 ``lexicon``）。
    """
    if not terms:
        return True
    haystack = text.lower()
    hits = sum(1 for term in terms if lexicon.contains(haystack, term))
    return hits >= min(2, math.ceil(len(terms) / 2))


_TABLE_SEPARATOR = re.compile(r"^\|?\s*:?-{3,}")


def split_sentences(text: str) -> list[str]:
    """把切块拆成句子；Markdown 表格的每一行转成"表头：单元格"的一句话。

    离线抽取式回答（挑答案句）和本地重排（按最相关的一句给切块打分）共用，两边对"句子"的切法一致。

    制度文档的关键数字（住宿上限、审批权限、税率）大多写在表格里。原来表格行一律被当成碎片丢掉，
    离线回答就只能从正文里找，"上海住宿标准是多少"答不出"一线城市 600 元"。
    """
    sentences: list[str] = []
    header: list[str] | None = None
    # 表格行带上所在小节的标题（"四、住宿标准"）：行里只有"一线城市 600 元"，没有"住宿"两个字，
    # 不带标题时"上海住宿标准是多少"匹配不到这一行
    section = ""
    for raw in text.splitlines():
        line = raw.strip()
        if line.startswith("|"):
            cells = [cell.strip() for cell in line.strip("|").split("|")]
            if _TABLE_SEPARATOR.match(line):
                continue
            if header is None:
                header = cells
                continue
            pairs = [f"{h}：{c}" if h and h != c else c for h, c in zip(header, cells) if c]
            prefix = f"{section}——" if section else ""
            sentences.append(prefix + "；".join(pairs) + "。")
            continue
        header = None
        if line.startswith("#"):
            section = line.lstrip("#").strip()
            continue
        if not line:
            continue
        sentences.extend(part.strip() for part in _SENTENCE.split(line) if part.strip())
    return sentences
