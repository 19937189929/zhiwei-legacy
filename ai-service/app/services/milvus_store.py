"""Milvus 分块索引：稠密向量 + 内置 BM25，多个 ai-service 实例共享同一份索引。

链路位置：解析流水线最后一步写入；检索时两路召回；文档删除 / 被新版本取代时删除。
替代本地 JSON 索引（``IndexStore``）的原因：本地索引每个实例各存一份，Nacos 把请求负载到
没解析过这篇文档的实例上就检索不到；而且检索要把整库切块读进内存，规模受单机内存限制。

集合设计（每个向量空间一个集合，见 ``collection_name``）::

    chunk_id     VARCHAR  主键，``{doc_id}-{index}``
    kb_id        VARCHAR  分区键：按知识库哈希到不同分区，检索只扫目标知识库所在分区
    doc_id       VARCHAR  删除、密级排除都按它过滤
    chunk_index  INT32    重新解析后切块变少时，据此删掉多出来的旧切块
    title / text VARCHAR  text 开启中文分词（jieba），作为 BM25 函数的输入
    dense        FLOAT_VECTOR  L2 归一化向量，HNSW 索引，内积 = 余弦
    sparse       SPARSE_FLOAT_VECTOR  由 BM25 函数从 text 自动生成，写入时不需要提供

为什么每个向量空间一个集合：不同模型的向量维度不同、即使维度相同也不可比，
而 Milvus 一个向量字段只有一个固定维度。BM25 与模型无关，所以全文一路会查所有集合。
"""
from __future__ import annotations

import asyncio
import logging
import re
import threading
import time
from collections.abc import Sequence

import numpy as np

from app.services.retrieval import Candidate

logger = logging.getLogger(__name__)

_SAFE_ID = re.compile(r"^[A-Za-z0-9_-]+$")
#: VARCHAR 的 max_length 按字节计；切块默认 700 字（中文 3 字节/字），留足余量
TEXT_MAX_BYTES = 16384
TITLE_MAX_BYTES = 512
#: 集合列表的本地缓存时间。新向量空间的集合由别的实例创建时，最多这么久后被本实例看到
_COLLECTIONS_TTL_SECONDS = 30.0


def collection_name(prefix: str, space: str, dim: int) -> str:
    """向量空间 → 集合名：只保留字母数字下划线，并带上维度。

    ``local-hash-384`` → ``zw_chunks_local_hash_384``；``remote:bge-m3`` (1024 维) → ``zw_chunks_remote_bge_m3_1024``。
    """
    slug = re.sub(r"[^0-9a-zA-Z]+", "_", space).strip("_").lower()
    if not slug.endswith(f"_{dim}"):
        slug = f"{slug}_{dim}"
    return f"{prefix}_{slug}"


def _truncate_bytes(value: str, limit: int) -> str:
    """按 UTF-8 字节截断，不截断半个字符。"""
    raw = value.encode("utf-8")
    if len(raw) <= limit:
        return value
    return raw[:limit].decode("utf-8", errors="ignore")


def _quote(value: str) -> str:
    """过滤表达式里的字符串字面量。ID 已经过白名单校验，这里只做引号包裹。"""
    return f'"{value}"'


class MilvusIndexStore:
    """基于 Milvus 的分块索引，接口与 ``IndexStore`` 的写入 / 删除一致，另外实现 ``CandidateSource``。

    线程安全：pymilvus 的 ``MilvusClient`` 可以多线程共享；本类只在创建集合、刷新集合列表时加锁。
    客户端延迟到第一次使用时创建，Milvus 没启动不会影响 ai-service 启动（问答会在检索时报错并降级）。
    所有方法都是同步阻塞的，由调用方放进线程池（``asyncio.to_thread``）。
    """

    def __init__(self, uri: str, token: str = "", prefix: str = "zw_chunks", client=None):
        self._uri = uri
        self._token = token
        self._prefix = prefix
        self._client = client
        self._lock = threading.Lock()
        self._known: set[str] = set()
        self._known_at = 0.0

    # ------------------------------------------------------------------ 写入 / 删除

    def add_document(self, kb_id: str, doc_id: str, title: str,
                     entries: list[tuple[str, list[str], np.ndarray]], space: str) -> None:
        """整篇覆盖写入，重复解析不会产生双份数据。entries: [(切块原文, 分词(不使用), 向量)]。

        步骤：
        1. upsert 本次的全部切块（主键相同的覆盖）；
        2. 删除同一文档里序号 >= 本次切块数的旧切块（重新解析后切块变少）；
        3. 删除这篇文档在其他向量空间集合里的切块（换了向量模型后重新解析）。
        先写后删，重新解析期间旧切块一直可检索，不会出现空窗。
        """
        self._safe(kb_id)
        self._safe(doc_id)
        if not entries:
            self.delete_document(kb_id, doc_id)
            return
        dim = int(np.asarray(entries[0][2]).size)
        name = self._ensure_collection(space, dim)
        rows = [{
            "chunk_id": f"{doc_id}-{index}",
            "kb_id": kb_id,
            "doc_id": doc_id,
            "chunk_index": index,
            "title": _truncate_bytes(title, TITLE_MAX_BYTES),
            "text": _truncate_bytes(text, TEXT_MAX_BYTES),
            "dense": np.asarray(vector, dtype=np.float32).tolist(),
        } for index, (text, _tokens, vector) in enumerate(entries)]
        client = self._get_client()
        try:
            client.upsert(name, rows)
        except Exception as exc:  # noqa: BLE001
            if not _collection_missing(exc):
                raise
            # 集合在本进程缓存之后被删掉了（误删、数据卷重建）：作废缓存、重新建集合再写一次，
            # 否则这个进程里的每次写入都会失败，直到重启
            logger.warning("collection %s disappeared, recreating", name)
            self._forget(name)
            name = self._ensure_collection(space, dim)
            client.upsert(name, rows)
        doc_filter = f"kb_id == {_quote(kb_id)} and doc_id == {_quote(doc_id)}"
        client.delete(name, filter=f"{doc_filter} and chunk_index >= {len(rows)}")
        # 强制刷新集合列表：别的实例刚建的集合里也可能有这篇文档的旧切块，用缓存会漏删
        for other in self._collections(refresh=True):
            if other != name:
                client.delete(other, filter=doc_filter)
        logger.info("milvus stored kb=%s doc=%s chunks=%s collection=%s", kb_id, doc_id, len(rows), name)

    def delete_document(self, kb_id: str, doc_id: str) -> None:
        """从所有集合删除这篇文档的切块，不存在时静默成功。"""
        self._safe(kb_id)
        self._safe(doc_id)
        client = self._get_client()
        for name in self._collections(refresh=True):
            client.delete(name, filter=f"kb_id == {_quote(kb_id)} and doc_id == {_quote(doc_id)}")
        logger.info("milvus deleted kb=%s doc=%s", kb_id, doc_id)

    def delete_kb(self, kb_id: str) -> None:
        """删除整个知识库的切块。"""
        self._safe(kb_id)
        client = self._get_client()
        for name in self._collections(refresh=True):
            client.delete(name, filter=f"kb_id == {_quote(kb_id)}")

    # ------------------------------------------------------------------ 召回

    async def candidates(self, kb_ids: Sequence[str], query: str, query_vector: np.ndarray, query_space: str,
                         exclude: frozenset[str] | set[str] | None,
                         depth: int) -> tuple[list[Candidate], list[Candidate]]:
        """两路召回：向量一路只查与问题同一向量空间的集合；BM25 一路查所有集合后按分数合并。"""
        return await asyncio.to_thread(self._candidates_sync, list(kb_ids), query, query_vector, query_space,
                                       exclude, depth)

    def _candidates_sync(self, kb_ids: list[str], query: str, query_vector: np.ndarray, query_space: str,
                         exclude: frozenset[str] | set[str] | None,
                         depth: int) -> tuple[list[Candidate], list[Candidate]]:
        # kb_id 是分区键：按它过滤只扫这些分区，多个库时用 in
        scope = [_quote(self._safe(kb_id)) for kb_id in kb_ids]
        expr = f"kb_id == {scope[0]}" if len(scope) == 1 else "kb_id in [" + ", ".join(scope) + "]"
        # 排除列表是权限边界，必须"失败即拒绝"：原来静默丢掉不合法的 ID，等于把那篇文档放出来
        excluded = sorted(self._safe(d) for d in (exclude or ()))
        if excluded:
            # 标量过滤在 ANN 搜索之前生效：被排除的文档不占 depth 名额
            expr += " and doc_id not in [" + ", ".join(_quote(d) for d in excluded) + "]"
        client = self._get_client()
        collections = self._collections()
        fields = ["chunk_id", "doc_id", "title", "text"]

        dense: list[Candidate] = []
        if query_vector.size:
            name = collection_name(self._prefix, query_space, int(query_vector.size))
            if name in collections:
                hits = self._search_or_skip(
                    client, name, data=[query_vector.astype(np.float32).tolist()], anns_field="dense",
                    limit=depth, filter=expr, output_fields=fields,
                    search_params={"metric_type": "IP", "params": {"ef": max(64, depth)}})
                # 负相关在 RRF 中没有意义，与本地实现一致：只保留正相似度
                dense = [_to_candidate(h) for h in hits if h["distance"] > 0]
            elif collections:
                logger.warning("no collection for query space %s; vector route skipped, BM25 only", query_space)

        scored: list[tuple[float, Candidate]] = []
        for name in collections:
            hits = self._search_or_skip(client, name, data=[query], anns_field="sparse", limit=depth, filter=expr,
                                        output_fields=fields, search_params={"metric_type": "BM25"})
            scored.extend((h["distance"], _to_candidate(h)) for h in hits if h["distance"] > 0)
        scored.sort(key=lambda item: item[0], reverse=True)
        sparse = [candidate for _, candidate in scored[:depth]]
        return dense, sparse

    # ------------------------------------------------------------------ 运维

    def status(self) -> str:
        """健康检查用：``ok`` / ``unavailable``。"""
        try:
            self._get_client().list_collections()
            return "ok"
        except Exception:  # noqa: BLE001
            return "unavailable"

    def list_documents(self) -> dict[str, str]:
        """检索库里的全部文档：doc_id -> kb_id。对账用，按批迭代，不会一次把整库读进内存。"""
        client = self._get_client()
        documents: dict[str, str] = {}
        for name in self._collections(refresh=True):
            iterator = client.query_iterator(name, batch_size=1000, filter="chunk_index == 0",
                                             output_fields=["doc_id", "kb_id"])
            try:
                while True:
                    batch = iterator.next()
                    if not batch:
                        break
                    for row in batch:
                        documents[str(row["doc_id"])] = str(row["kb_id"])
            finally:
                iterator.close()
        return documents

    def count(self, kb_id: str | None = None) -> int:
        """切块总数（可按知识库），迁移与测试核对用。"""
        client = self._get_client()
        expr = f"kb_id == {_quote(self._safe(kb_id))}" if kb_id else ""
        total = 0
        for name in self._collections(refresh=True):
            rows = client.query(name, filter=expr, output_fields=["count(*)"])
            total += int(rows[0]["count(*)"]) if rows else 0
        return total

    # ------------------------------------------------------------------ 内部

    def _get_client(self):
        if self._client is None:
            with self._lock:
                if self._client is None:
                    from pymilvus import MilvusClient

                    self._client = MilvusClient(uri=self._uri, token=self._token or "", timeout=5)
        return self._client

    def _collections(self, refresh: bool = False) -> list[str]:
        """本前缀下的全部分块集合。带 30 秒本地缓存；删除类操作强制刷新，保证不漏删。"""
        now = time.monotonic()
        if refresh or now - self._known_at > _COLLECTIONS_TTL_SECONDS:
            names = {n for n in self._get_client().list_collections() if n.startswith(self._prefix + "_")}
            with self._lock:
                self._known = names
                self._known_at = now
        # 在锁内取快照：_ensure_collection 可能在别的线程里同时往集合里加名字
        with self._lock:
            return sorted(self._known)

    def _search_or_skip(self, client, name: str, **kwargs) -> list:
        """检索一个集合；集合已不存在（缓存过期前被删）时跳过它并作废缓存，不让整次检索失败。"""
        try:
            return client.search(name, **kwargs)[0]
        except Exception as exc:  # noqa: BLE001
            if not _collection_missing(exc):
                raise
            logger.warning("collection %s disappeared, skipped in search", name)
            self._forget(name)
            return []

    def _forget(self, name: str) -> None:
        """集合已不存在：从缓存里去掉，并让下次列集合时重新查询。"""
        with self._lock:
            self._known.discard(name)
            self._known_at = 0.0

    def _ensure_collection(self, space: str, dim: int) -> str:
        """集合不存在时创建（多实例并发创建时，后到的会因已存在而跳过）。"""
        name = collection_name(self._prefix, space, dim)
        if name in self._known:
            return name
        client = self._get_client()
        with self._lock:
            if not client.has_collection(name):
                self._create_collection(client, name, dim)
            self._known.add(name)
        return name

    @staticmethod
    def _create_collection(client, name: str, dim: int) -> None:
        from pymilvus import DataType, Function, FunctionType

        schema = client.create_schema(auto_id=False, enable_dynamic_field=False)
        schema.add_field("chunk_id", DataType.VARCHAR, is_primary=True, max_length=160)
        schema.add_field("kb_id", DataType.VARCHAR, max_length=32, is_partition_key=True)
        schema.add_field("doc_id", DataType.VARCHAR, max_length=32)
        schema.add_field("chunk_index", DataType.INT32)
        schema.add_field("title", DataType.VARCHAR, max_length=TITLE_MAX_BYTES)
        # chinese 分析器 = jieba 分词 + 只保留中英文与数字，与 Python 侧 tokenize 的口径一致；
        # 领域词典也带过去，否则 BM25 把"幂等"切成"幂/等"，与 Python 侧的主题词对不上
        schema.add_field("text", DataType.VARCHAR, max_length=TEXT_MAX_BYTES,
                         enable_analyzer=True, analyzer_params=_analyzer_params())
        schema.add_field("dense", DataType.FLOAT_VECTOR, dim=dim)
        schema.add_field("sparse", DataType.SPARSE_FLOAT_VECTOR)
        schema.add_function(Function(name=f"{name}_bm25", function_type=FunctionType.BM25,
                                     input_field_names=["text"], output_field_names=["sparse"]))
        index = client.prepare_index_params()
        index.add_index("dense", index_type="HNSW", metric_type="IP", params={"M": 16, "efConstruction": 200})
        # k1 / b 与本地 BM25 实现相同，两种后端的全文打分口径一致
        index.add_index("sparse", index_type="SPARSE_INVERTED_INDEX", metric_type="BM25",
                        params={"inverted_index_algo": "DAAT_MAXSCORE", "bm25_k1": 1.5, "bm25_b": 0.75})
        index.add_index("doc_id", index_type="INVERTED")
        # Strong：文档刚解析完（Java 已标记可检索）就能被问到，删除后立刻检索不到；单机部署代价很小
        client.create_collection(name, schema=schema, index_params=index, consistency_level="Strong")
        logger.info("milvus collection created %s dim=%s", name, dim)

    @staticmethod
    def _safe(value: str | None) -> str:
        if not value or not _SAFE_ID.match(value):
            raise ValueError(f"非法的索引标识: {value!r}")
        return value


def _analyzer_params() -> dict:
    """BM25 的中文分析器参数：jieba 分词 + 领域词典（与 Python 侧用同一份词表）。

    词典写在集合定义里，改了词表后已有集合不会自动更新——需要重新切片重建集合才生效
    （python -m app.rechunk 在集合被删除后重建时会用新参数）。
    """
    from app.utils.lexicon import user_words

    # 只给 tokenizer，不写 type：type 只能取 fulltext 内置的分析器名（chinese / standard ...），
    # "jieba" 是 tokenizer 的名字。写成 type=chinese 时自定义 tokenizer 会被忽略（实测仍按默认词典切）
    return {"tokenizer": {"type": "jieba", "dict": ["_default_"] + [w for w, _ in user_words()],
                          "mode": "search", "hmm": False}, "filter": ["lowercase"]}


def _collection_missing(exc: Exception) -> bool:
    """Milvus 报"集合不存在"（错误码 100，消息 ``collection not found``）。"""
    return getattr(exc, "code", None) == 100 or "collection not found" in str(exc).lower()


def _to_candidate(hit) -> Candidate:
    entity = hit.get("entity") or {}
    return Candidate(
        chunk_id=str(hit.get("chunk_id") or entity.get("chunk_id")),
        doc_id=str(entity.get("doc_id", "")),
        title=entity.get("title", ""),
        text=entity.get("text", ""),
    )
