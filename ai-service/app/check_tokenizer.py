"""命令行：验证 Milvus 的 jieba 分词器能否接受自定义词典（不建集合、不改线上配置）。

结论写进 docs/operations-manual.md 和 design-decisions.md 的已知限制。
"""
from __future__ import annotations

from pymilvus import MilvusClient

from app.utils.lexicon import lexicon_files


def words() -> list[str]:
    path = lexicon_files("user_dict.txt")[0]
    return [line.split()[0] for line in path.read_text(encoding="utf-8").splitlines()
            if line.strip() and not line.lstrip().startswith("#")]


def main() -> int:
    question = "幂等 key 多长时间内有效？"
    results = {}
    for name, params in {
        "默认 jieba": {"tokenizer": "jieba"},
        "自定义词典": {"tokenizer": {"type": "jieba", "dict": ["_default_"] + words(), "mode": "search", "hmm": False}},
    }.items():
        try:
            results[name] = MilvusClient("http://milvus:19530").run_analyzer([question], params)
        except Exception as exc:  # noqa: BLE001
            results[name] = f"失败：{exc}"
    for name, value in results.items():
        print(f"{name}: {value}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
