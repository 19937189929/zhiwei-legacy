"""向量化与向量序列化。

链路位置：解析时把切块转成向量写入索引；检索时把问题转成向量与之做余弦相似度。
两侧必须使用同一套实现与维度，向量才可比。
"""
from __future__ import annotations

import base64
import hashlib
import logging

import numpy as np

from app.core.config import Settings
from app.services.http_pool import HttpPool
from app.services.provider import ProviderConfig, ProviderResolver
from app.utils.text import tokenize

logger = logging.getLogger(__name__)

#: 本地特征哈希向量的维度，固定不变，与远程模型无关。
LOCAL_DIM = 384
#: 本地哈希向量所属的向量空间标识。
LOCAL_SPACE = f"local-hash-{LOCAL_DIM}"
#: 远程向量接口每次请求的条数：先试 32，被拒就依次缩小
_BATCH_STEPS = (32, 10, 1)


class EmbeddingService:
    """向量化。

    - 当前企业填写了向量模型：调用企业的 OpenAI 兼容 /embeddings。向量服务可以和对话分开配置
      （中转站常常不提供向量接口，可以单独接阿里云百炼、硅基流动或本机 Ollama），没有单独配置时沿用对话服务；
    - 否则：使用特征哈希（字符 n-gram + 分词）生成本地向量。
      它不是语义模型，但与 BM25 混合后足以支撑检索，且完全离线、可复现。
    企业在控制台填上 bge / text-embedding-3 等向量模型即可切换，已有文档重新切片后才用新模型。

    向量空间：不同模型（以及本地哈希）产出的向量即使维度相同也不可比。
    每批向量都附带一个空间标识（``LOCAL_SPACE`` 或 ``remote:{模型名}``），
    入库时写进索引文件，检索时只在同一空间内计算相似度，见 ``RetrievalService``。

    协作对象：``IngestionService``（批量向量化切块）、``RetrievalService``（向量化问题）。
    输出向量均为 float32、L2 归一化，点积即余弦相似度。
    """

    def __init__(self, settings: Settings, provider: ProviderResolver | None = None):
        self._settings = settings
        # 接口地址、密钥、向量模型每批现取当前企业的配置：企业改了模型服务立即生效，不同企业互不串用
        self._provider = provider or ProviderResolver(settings)
        self._pool = HttpPool(settings.llm_timeout_seconds)
        # (向量地址, 模型) -> 已知能接受的单次条数
        self._batch_size: dict[tuple[str, str], int] = {}

    async def aclose(self) -> None:
        await self._pool.aclose()

    async def embed(self, texts: list[str]) -> np.ndarray:
        """批量向量化，只返回向量矩阵。需要知道向量空间时用 ``embed_with_space``。"""
        vectors, _ = await self.embed_with_space(texts)
        return vectors

    async def embed_with_space(self, texts: list[str]) -> tuple[np.ndarray, str]:
        """批量向量化。

        Returns:
            (形状 ``(len(texts), dim)`` 的 float32 矩阵（每行已归一化）, 向量空间标识)。
            同一批内的向量一定属于同一个空间。

        远程调用失败时记录告警并整批退回本地哈希向量，不抛异常，空间标识随之变为 ``LOCAL_SPACE``。
        """
        if not texts:
            return np.zeros((0, LOCAL_DIM), dtype=np.float32), LOCAL_SPACE
        provider = self._provider.current()
        if provider.remote_embedding:
            try:
                vectors = await self.remote_embed(texts, provider)
                if vectors is not None:
                    return vectors, f"remote:{provider.embedding_model}"
            except Exception as exc:  # noqa: BLE001
                logger.warning("remote embedding failed, fallback to local hash: %s", exc)
        local = np.vstack([self._local_embed(text) for text in texts]).astype(np.float32)
        return local, LOCAL_SPACE

    async def embed_query(self, text: str) -> tuple[np.ndarray, str]:
        """向量化单条查询，返回 (一维向量, 向量空间标识)。"""
        vectors, space = await self.embed_with_space([text])
        return vectors[0], space

    @property
    def remote_space(self) -> str:
        """远程模型的向量空间标识，按模型名区分；换模型后旧索引会被识别为另一个空间。"""
        return f"remote:{self._provider.current().embedding_model}"

    async def remote_embed(self, texts: list[str], provider: ProviderConfig,
                           timeout: float | None = None) -> np.ndarray | None:
        """调用 ``{embedding_base_url}/embeddings``，每批 32 条。连通性测试也直接调用它。

        没有向量密钥时不带 Authorization 头（本机 Ollama 等不需要认证的服务）。

        Raises:
            httpx.HTTPError: 网络错误或非 2xx 响应，由 ``embed`` 捕获后降级。
        """
        url = provider.embedding_base_url + "/embeddings"
        headers = {"Authorization": f"Bearer {provider.embedding_api_key}"} if provider.embedding_api_key else {}
        payload = {"model": provider.embedding_model, "input": texts}
        vector_rows: list[list[float]] = []
        client = self._pool.client()
        # 分批：各家单次条数上限不同（OpenAI 2048、阿里云百炼 text-embedding-v3/v4 只有 10），
        # 先按 32 条发，被拒（400）就缩到 10 条、再到 1 条，并记住这个服务能接受的批量
        key = (provider.embedding_base_url, provider.embedding_model)
        size = self._batch_size.get(key, _BATCH_STEPS[0])
        start = 0
        while start < len(texts):
            batch = texts[start:start + size]
            response = await client.post(url, json={**payload, "input": batch},
                                         headers=headers, timeout=timeout or self._settings.llm_timeout_seconds)
            if response.status_code == 400 and len(batch) > 1 and size > 1:
                size = next(step for step in _BATCH_STEPS if step < size)
                self._batch_size[key] = size
                logger.info("embedding service rejected a batch of %s, retry with %s per request", len(batch), size)
                continue
            response.raise_for_status()
            data = response.json()["data"]
            # 协议不保证返回顺序，按 index 排序后才能与输入一一对应
            data.sort(key=lambda item: item.get("index", 0))
            vector_rows.extend(item["embedding"] for item in data)
            start += len(batch)
        if not vector_rows:
            return None
        matrix = np.asarray(vector_rows, dtype=np.float32)
        return _normalize(matrix)

    def _local_embed(self, text: str) -> np.ndarray:
        """特征哈希（hashing trick）：把每个词项哈希到固定维度的某一位上累加。"""
        vector = np.zeros(LOCAL_DIM, dtype=np.float32)
        tokens = tokenize(text)
        # 中文单字信息量低，补充相邻二元组，提高词汇层面的区分度
        compact = "".join(token for token in tokens if len(token) == 1)
        bigrams = [compact[i:i + 2] for i in range(len(compact) - 1)]
        for token in tokens + bigrams:
            # blake2b 跨进程稳定（内置 hash() 有随机盐），保证入库与查询哈希到同一维
            digest = hashlib.blake2b(token.encode("utf-8"), digest_size=9).digest()
            # 前 8 字节决定落在哪一维
            index = int.from_bytes(digest[:8], "little") % LOCAL_DIM
            # 第 9 字节决定正负号：不同词撞到同一维时期望上相互抵消，而不是只增不减
            sign = 1.0 if digest[8] & 1 else -1.0
            # 单字权重 0.5；多字词随长度递减（2 字 0.33、3 字 0.25），避免长词主导向量
            weight = 1.0 / (1.0 + len(token)) if len(token) > 1 else 0.5
            vector[index] += sign * weight
        norm = np.linalg.norm(vector)
        return vector / norm if norm > 0 else vector


def _normalize(matrix: np.ndarray) -> np.ndarray:
    """按行 L2 归一化；零向量保持为零，避免除零。"""
    norms = np.linalg.norm(matrix, axis=1, keepdims=True)
    norms[norms == 0] = 1.0
    return matrix / norms


def encode_vector(vector: np.ndarray) -> str:
    """float32 向量 -> base64 字符串，写入索引 JSON 时比数字数组体积小、无精度损失。"""
    return base64.b64encode(vector.astype(np.float32).tobytes()).decode("ascii")


def decode_vector(value: str) -> np.ndarray:
    """base64 字符串 -> float32 向量，保持原始维度。

    不在这里补齐或截断：维度不同说明来自不同的向量空间，强行对齐只会得到无意义的相似度，
    是否参与计算由检索侧按空间标识判断。
    """
    raw = base64.b64decode(value.encode("ascii"))
    # frombuffer 返回只读视图，copy 后才能安全参与后续运算
    return np.frombuffer(raw, dtype=np.float32).copy()
