"""把本地 JSON 索引（data/index/{kb}/{doc}.json）导入 Milvus。

用法（在 ai-service 目录下）::

    python -m app.workers.migrate_index            # 导入全部知识库
    python -m app.workers.migrate_index --dry-run  # 只统计，不写入

向量、切块原文、标题、向量空间原样搬过去，不重新调用向量模型，也不需要 Java 重新解析。
写入是 upsert，可以重复执行；本地文件不会被删除，确认无误后可以手动清理 data/index。
只导入 Java 侧仍然存在的文档需要另行核对：已删除文档的本地文件在删除事件里已经被移除。
"""
from __future__ import annotations

import argparse
import logging
import sys
from collections import defaultdict

from app.core.config import settings
from app.services.index_store import IndexStore
from app.services.milvus_store import MilvusIndexStore

logger = logging.getLogger("migrate_index")


def migrate(source: IndexStore, target: MilvusIndexStore, dry_run: bool = False) -> dict[str, int]:
    """逐个知识库、逐篇文档导入，返回统计。"""
    stats = {"kbs": 0, "documents": 0, "chunks": 0}
    root = settings.index_dir
    for kb_dir in sorted(p for p in root.iterdir() if p.is_dir()) if root.exists() else []:
        kb_id = kb_dir.name
        chunks = source.load_chunks(kb_id)
        if not chunks:
            continue
        stats["kbs"] += 1
        by_doc: dict[str, list] = defaultdict(list)
        for chunk in chunks:
            by_doc[chunk.doc_id].append(chunk)
        for doc_id, items in by_doc.items():
            items.sort(key=lambda c: c.index)
            stats["documents"] += 1
            stats["chunks"] += len(items)
            if dry_run:
                continue
            # 一篇文档的切块同属一个向量空间（入库时整批向量化）
            target.add_document(kb_id, doc_id, items[0].title,
                                [(c.text, c.tokens, c.vector) for c in items], items[0].space)
        logger.info("kb %s: %s documents", kb_id, len(by_doc))
    return stats


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="把本地 JSON 索引导入 Milvus")
    parser.add_argument("--dry-run", action="store_true", help="只统计，不写入")
    args = parser.parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")

    target = MilvusIndexStore(settings.milvus_uri, settings.milvus_token, settings.milvus_collection_prefix)
    if not args.dry_run and target.status() != "ok":
        logger.error("Milvus 不可用：%s", settings.milvus_uri)
        return 1
    stats = migrate(IndexStore(settings.index_dir), target, args.dry_run)
    logger.info("done: %s knowledge bases, %s documents, %s chunks%s", stats["kbs"], stats["documents"],
                stats["chunks"], " (dry run)" if args.dry_run else "")
    if not args.dry_run:
        logger.info("milvus now holds %s chunks", target.count())
    return 0


if __name__ == "__main__":
    sys.exit(main())
