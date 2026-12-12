"""生成切片评测用的长文档（PyMuPDF 渲染 PDF；需要宿主机安装 pymupdf 和中文字体，生成结果已随仓库提交）。

源文件在 src/ 下，用 # 标出标题层级（只用于生成和标注，生成的 PDF / TXT 里没有 # 号，和真实文件一样）：
- 报销管理制度.pdf：第X章 / 第X条结构；封面页带目录；每页有页眉、页脚、页码；标题字号更大；长句会在行中间折行
- 机床维护保养规程.pdf：1 / 4.1 / 3.1.1 编号结构；每页有页眉页脚
- 软件许可合同.txt：第X条 + 1.1 / （1）编号，纯文本
- IT服务台常见问题.txt：问 / 答格式，带分类标题
- 经营分析会纪要.txt：没有任何标题的长段落

同时输出 headings.json：每篇文档的标准标题（层级 + 文字），用来计算结构识别的召回率与准确率。

用法：python tests/data/chunking/build.py [--font C:/Windows/Fonts/simhei.ttf]
"""
from __future__ import annotations

import argparse
import json
import re
from pathlib import Path

HERE = Path(__file__).resolve().parent
SRC = HERE / "src"
HEADING = re.compile(r"^(#{1,6})\s+(.*)$")


def _parse(src: Path) -> tuple[list[tuple[int, str]], list[tuple[int, str]]]:
    """返回 (逐行 [(标题层级或 0, 文字)], 标准标题 [(层级, 文字)])。"""
    lines, headings = [], []
    for raw in src.read_text(encoding="utf-8").split("\n"):
        match = HEADING.match(raw.strip())
        if match:
            level, text = len(match.group(1)), match.group(2).strip()
            lines.append((level, text))
            headings.append((level, text))
        else:
            lines.append((0, raw.rstrip()))
    return lines, headings


def build_pdf(src: Path, dest: Path, font: str, header: str, toc: bool) -> list[tuple[int, str]]:
    import fitz

    lines, headings = _parse(src)
    doc = fitz.open()
    width, height, margin = 595, 842, 64
    sizes = {1: 18, 2: 14, 3: 11.5}
    body_size, leading = 10.5, 17
    state = {"page": None, "y": 0.0}

    def new_page():
        page = doc.new_page(width=width, height=height)
        page.insert_font(fontname="cjk", fontfile=font)
        # 页眉、页脚：真实制度文件每页都有，抽取时会混进正文
        page.insert_text((margin, 36), header, fontname="cjk", fontsize=8.5)
        state["page"], state["y"] = page, margin + 10
        return page

    def write(text: str, size: float):
        per_line = int((width - 2 * margin) / size)
        for k in range(0, max(len(text), 1), per_line):
            if state["page"] is None or state["y"] > height - margin - 20:
                new_page()
            piece = text[k:k + per_line]
            if piece:
                state["page"].insert_text((margin, state["y"]), piece, fontname="cjk", fontsize=size)
            state["y"] += max(leading, size * 1.6)

    if toc:
        # 封面 + 目录页：章标题后面跟一串点和页码
        new_page()
        write(headings[0][1], 18)
        state["y"] += 20
        write("目  录", 14)
        for number, (level, text) in enumerate(h for h in headings if h[0] == 2):
            write(f"{text} {'.' * (40 - len(text) * 2)} {number + 2}", body_size)
        state["page"] = None
    for level, text in lines:
        if level:
            state["y"] += 6
            write(text, sizes.get(level, 11))
        elif text.strip():
            write(text.strip(), body_size)
        else:
            state["y"] += 6
    total = len(doc)
    for index, page in enumerate(doc):
        page.insert_text((width / 2 - 30, height - 30), f"第 {index + 1} 页 共 {total} 页", fontname="cjk",
                         fontsize=8.5)
    doc.set_metadata({"title": src.stem})
    doc.subset_fonts()
    doc.save(dest, garbage=4, deflate=True)
    return headings


def build_txt(src: Path, dest: Path) -> list[tuple[int, str]]:
    lines, headings = _parse(src)
    dest.write_text("\n".join(text for _, text in lines).strip() + "\n", encoding="utf-8")
    return headings


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--font", default="C:/Windows/Fonts/simhei.ttf")
    font = parser.parse_args().font
    gold = {
        "报销管理制度.pdf": build_pdf(SRC / "报销管理制度.md", HERE / "报销管理制度.pdf", font,
                                  "云帆智造科技有限公司　内部制度　请勿外传", toc=True),
        "机床维护保养规程.pdf": build_pdf(SRC / "机床维护保养规程.md", HERE / "机床维护保养规程.pdf", font,
                                    "云帆智造 设备管理部 受控文件", toc=False),
        "软件许可合同.txt": build_txt(SRC / "软件许可合同.md", HERE / "软件许可合同.txt"),
        "IT服务台常见问题.txt": build_txt(SRC / "IT服务台常见问题.md", HERE / "IT服务台常见问题.txt"),
        "经营分析会纪要.txt": build_txt(SRC / "经营分析会纪要.txt", HERE / "经营分析会纪要.txt"),
    }
    (HERE / "headings.json").write_text(json.dumps(gold, ensure_ascii=False, indent=1), encoding="utf-8")
    print({name: len(h) for name, h in gold.items()})


if __name__ == "__main__":
    main()
