"""本地分块索引的读写。

链路位置：解析流水线最后一步写入；检索时整库读入内存；文档删除事件触发删除。
索引不进 MySQL：Java 侧只记录 ``kb_document.chunk_count``，切块原文与向量只存在这里。
"""
from __future__ import annotations

import json
import logging
import os
import re
import threading
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from app.services.embedder import LOCAL_DIM, LOCAL_SPACE, decode_vector, encode_vector

logger = logging.getLogger(__name__)
# ID 用作目录名和文件名，白名单字符可以杜绝 "../" 之类的路径穿越
_SAFE_ID = re.compile(r"^[A-Za-z0-9_-]+$")


@dataclass
class ChunkRecord:
    """内存中的一个切块。

    Attributes:
        chunk_id: 切块 ID，格式 ``{doc_id}-{index}``，同一知识库内唯一；用于合并去重。
        doc_id: 所属文档 ID，对应 ``kb_document.id``。
        title: 文档标题，取自文件名去扩展名，用于引用展示与 prompt 中的《》标题。
        index: 块在文档内的序号，从 0 开始。
        text: 块原文，已清洗。
        vector: L2 归一化的 float32 向量，保持入库时的原始维度。
        tokens: 入库时预先分好的词，BM25 直接使用，查询时无需再对全库分词。
        space: 向量空间标识（见 ``EmbeddingService``），只有与查询向量同一空间时才计算相似度。
    """

    chunk_id: str
    doc_id: str
    title: str
    index: int
    text: str
    vector: np.ndarray
    tokens: list[str]
    space: str = LOCAL_SPACE


class IndexStore:
    """按知识库落盘的分块索引。

    目录结构：data/index/{kb_id}/{doc_id}.json
    选它而不是引入向量数据库的原因：演示环境零外部依赖、数据可读、删除逻辑直观。
    局限也明确：全量加载到内存，适合百万字以内；再大应替换为 Qdrant/Milvus。

    并发：解析任务与检索请求可能同时进行，用一把锁保护内存缓存的读写；
    文件本身不加锁，靠"先写临时文件再 os.replace 原子替换"保证读侧不会读到半截 JSON。

    单个文件格式::

        {"docId": "...", "title": "...", "embedding": "<向量空间标识>",
         "chunks": [{"chunkId": "...", "index": 0, "text": "...", "tokens": [...], "vector": "<base64>"}]}

    一篇文档的所有向量由同一批 embed 调用产生，属于同一个空间，所以空间标识记在文档级别。
    早期写入的文件没有 embedding 字段，按向量维度推断：384 维视为本地哈希，其他维度视为未知空间。

    协作对象：``IngestionService`` 写入/删除，``RetrievalService`` 读取。
    """

    def __init__(self, root: Path):
        self._root = root
        # kb_id -> (目录签名, 切块列表)；签名变化即视为缓存失效
        self._cache: dict[str, tuple[tuple, list[ChunkRecord]]] = {}
        # 当前没有重入调用路径，用 RLock 是为了后续在持锁方法内部互相调用时不会自锁
        self._lock = threading.RLock()

    def add_document(self, kb_id: str, doc_id: str, title: str,
                     entries: list[tuple[str, list[str], np.ndarray]],
                     space: str = LOCAL_SPACE) -> None:
        """entries: [(chunk_text, tokens, vector)]。整篇覆盖写入，重复解析不会产生双份数据。

        space: 这批向量的空间标识，取自 ``EmbeddingService.embed_with_space``。

        副作用：写 ``{root}/{kb_id}/{doc_id}.json``，并使该知识库的缓存失效。

        Raises:
            ValueError: kb_id 或 doc_id 含非法字符。
        """
        kb_dir = self._kb_dir(kb_id)
        kb_dir.mkdir(parents=True, exist_ok=True)
        chunks = []
        for index, (text, tokens, vector) in enumerate(entries):
            chunks.append({
                "chunkId": f"{doc_id}-{index}",
                "index": index,
                "text": text,
                "tokens": tokens,
                "vector": encode_vector(vector),
            })
        payload = {"docId": doc_id, "title": title, "embedding": space, "chunks": chunks}

        target = kb_dir / f"{self._safe(doc_id)}.json"
        temp = target.with_suffix(".json.tmp")
        temp.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
        # os.replace 在同一文件系统内是原子操作（Windows 上同样可覆盖已存在的目标），
        # 读侧要么看到旧文件，要么看到完整的新文件；.tmp 后缀不匹配 *.json，不会被加载
        os.replace(temp, target)

        with self._lock:
            self._cache.pop(kb_id, None)
        logger.info("index stored kb=%s doc=%s chunks=%s", kb_id, doc_id, len(chunks))

    def delete_document(self, kb_id: str, doc_id: str) -> None:
        """删除单篇文档的索引文件，文件不存在时静默成功。无论删除是否成功都使缓存失效。"""
        target = self._kb_dir(kb_id) / f"{self._safe(doc_id)}.json"
        try:
            target.unlink(missing_ok=True)
        finally:
            with self._lock:
                self._cache.pop(kb_id, None)

    def delete_kb(self, kb_id: str) -> None:
        """删除整个知识库的索引文件（保留空目录）。当前没有调用方。"""
        kb_dir = self._kb_dir(kb_id)
        if kb_dir.exists():
            for file in kb_dir.glob("*.json"):
                file.unlink(missing_ok=True)
        with self._lock:
            self._cache.pop(kb_id, None)

    def load_chunks(self, kb_id: str) -> list[ChunkRecord]:
        """读取知识库下全部切块，带缓存。

        缓存命中条件是目录签名未变；损坏的文件会被跳过并记录告警。
        知识库目录不存在时返回空列表。
        """
        kb_dir = self._kb_dir(kb_id)
        signature = self._signature(kb_dir)
        with self._lock:
            cached = self._cache.get(kb_id)
            if cached is not None and cached[0] == signature:
                return cached[1]

        # 读文件和反序列化放在锁外，避免一个大知识库的加载阻塞其他知识库的查询；
        # 并发未命中时可能重复加载一次，结果一致，可以接受
        chunks: list[ChunkRecord] = []
        if kb_dir.exists():
            for file in sorted(kb_dir.glob("*.json")):
                try:
                    payload = json.loads(file.read_text(encoding="utf-8"))
                except (json.JSONDecodeError, OSError) as exc:
                    logger.warning("skip broken index file %s: %s", file, exc)
                    continue
                title = payload.get("title", "")
                doc_id = str(payload.get("docId", file.stem))
                declared_space = payload.get("embedding")
                for item in payload.get("chunks", []):
                    text = item.get("text", "")
                    if not text.strip():
                        continue
                    vector = decode_vector(item.get("vector", ""))
                    chunks.append(ChunkRecord(
                        chunk_id=item.get("chunkId", f"{doc_id}-{item.get('index', 0)}"),
                        doc_id=doc_id,
                        title=title,
                        index=int(item.get("index", 0)),
                        text=text,
                        vector=vector,
                        tokens=list(item.get("tokens", [])),
                        space=declared_space or _legacy_space(vector),
                    ))

        # 存入的是加载前计算的签名：若加载期间文件又变了，下次调用签名不等会再加载一次
        with self._lock:
            self._cache[kb_id] = (signature, chunks)
        return chunks

    def _signature(self, kb_dir: Path) -> tuple:
        """目录签名：每个索引文件的 (文件名, 修改时间纳秒, 大小)。

        新增、删除、覆盖写任一发生，签名都会变化。比对签名只需 stat，不必读文件内容。
        """
        if not kb_dir.exists():
            return ()
        files = sorted(kb_dir.glob("*.json"))
        return tuple((f.name, f.stat().st_mtime_ns, f.stat().st_size) for f in files)

    def _kb_dir(self, kb_id: str) -> Path:
        """知识库索引目录 ``{root}/{kb_id}``，kb_id 会先经过合法性校验。"""
        return self._root / self._safe(kb_id)

    @staticmethod
    def _safe(value: str) -> str:
        """校验 ID 只含字母数字下划线和连字符，否则抛 ``ValueError``。"""
        if not value or not _SAFE_ID.match(value):
            raise ValueError(f"非法的索引标识: {value!r}")
        return value


def _legacy_space(vector: np.ndarray) -> str:
    """旧索引文件没有记录向量空间时的推断规则：384 维按本地哈希处理，其他维度无法判断来源。"""
    return LOCAL_SPACE if vector.size == LOCAL_DIM else f"unknown-{vector.size}"
