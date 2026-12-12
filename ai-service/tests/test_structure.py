"""结构感知切分（structure.py）、PDF 版面清洗（layout.py）与切分策略入口（chunker.split_document）。"""
from app.services.chunker import prepare_text, split_document
from app.services.layout import clean_layout
from app.services.structure import parse, split_structured
from app.utils.text import normalize_text

PAGE = "\n\f\n"


def _titles(section, depth=0):
    out = []
    for child in section.children:
        out.append((depth, child.title))
        out += _titles(child, depth + 1)
    return out


# ====================================================================== 版面清洗


def _pdf_pages(*bodies: str) -> str:
    """模拟 PDF 抽取结果：每页带页眉、页脚和页码，页与页之间是换页符。"""
    pages = [f"云帆智造 内部制度 请勿外传\n{body}\n第 {i} 页 共 {len(bodies)} 页" for i, body in enumerate(bodies, 1)]
    return PAGE.join(pages)


def test_clean_layout_removes_header_footer_and_page_numbers():
    """每页都有的页眉、带页码的页脚被去掉，正文保留。"""
    text = clean_layout(_pdf_pages("第一条 目的\n为规范报销行为制定本制度。", "第二条 范围\n适用于全体员工。"))

    assert "请勿外传" not in text
    assert "第 1 页" not in text and "第 2 页" not in text
    assert "第一条 目的" in text and "适用于全体员工。" in text


def test_clean_layout_drops_toc_page():
    """目录页（标题 + 点线 + 页码占多数）整页去掉，不会被当成一串标题。"""
    toc = "目录\n第一章 总则........1\n第二章 报销流程........2\n第三章 差旅费........3\n第四章 招待费........5"
    text = clean_layout(PAGE.join([toc, "第一章 总则\n第一条 本制度适用于全体员工。"]))

    assert "........" not in text
    assert text.count("第一章 总则") == 1


def test_clean_layout_joins_wrapped_lines_without_breaking_numbers():
    """版面折行接回一行：排满且没有句末标点的行和下一行相连；数字被折开时不插空格，新条目不接到上一行。"""
    body = ("冬季车间温度低于十摄氏度时，主轴启动后低速空转预热 2\n"
            "0 分钟，再逐步提高转速至正常加工转速。\n"
            "3.2.2 运行中注意主轴有无异响和振动。")
    text = clean_layout(PAGE.join([body, "第二页正文。"]))

    assert "预热 20 分钟" in text
    assert "\n3.2.2 运行中注意" in text


def test_clean_layout_joins_sentence_across_pages_only_when_wrapped():
    """跨页的半句话接起来；上一页以短标题结尾时不接（标题不能和下一页正文粘在一起）。"""
    first = "员工出差住宿按城市类别实行限额报销，一线城市每人每晚不超过\n第九条 住宿标准"
    joined = clean_layout(PAGE.join(["第八条 交通\n员工出差乘坐交通工具按以下标准执行一线城市每人每晚不超过",
                                     "600 元。"]))
    kept = clean_layout(PAGE.join([first, "出差住宿实行限额报销。"]))

    assert "每人每晚不超过600 元。" in joined
    assert "第九条 住宿标准\n\n出差住宿" in kept


def test_clean_layout_leaves_text_without_page_breaks_untouched():
    """没有换页符（Markdown / Word / TXT）原样返回：作者写的换行不能拼。"""
    text = "第一行没有句号\n第二行"
    assert clean_layout(text) == text


def test_clean_layout_single_page_pdf_when_told_it_is_paged():
    """只有一页的 PDF 没有换页符，调用方说明是 PDF 时同样接回折行。"""
    text = "本制度适用于公司在经营活动中处理的全部个人信息，包括员工、求职者、客户联系人和\n平台用户的个人信息。"
    assert "客户联系人和平台用户" in clean_layout(text, paged=True)


def test_clean_layout_glue_depends_on_script():
    """中文排版按字符折行，英文单词被折断时直接接上（"Age" + "nt"）；英文排版在空格处折行，要补回空格。"""
    chinese = clean_layout("现象是问答报服务繁忙，处置时先确认熔断器状态，必要时在 Age\nnt 配置中切换到离线模式。", paged=True)
    english = clean_layout("The platform switches to offline mode when the model service is\nunavailable for users.", paged=True)

    assert "Agent 配置" in chinese
    assert "service is unavailable" in english


def test_clean_layout_keeps_table_rows_with_codes_apart():
    """表格里以 P1 / P2 这类代号开头的行，即使上一行排满了也不接在一起。"""
    text = ("P1 核心功能部分不可用，或影响重点客户 30 分钟 4 小时 CTO、研发负责人\n"
            "P2 非核心功能异常 2 小时 1 个工作日 研发负责人")
    assert "研发负责人\nP2 非核心" in clean_layout(text, paged=True)


# ====================================================================== 结构识别


def test_parse_chinese_numbering_builds_hierarchy_in_order_of_appearance():
    """第X章 > 第X条 > （一），层级按编号格式第一次出现的先后确定；首行短标题是文档标题，不进入路径。"""
    text = ("费用报销管理制度\n\n第一章 总则\n第一条 目的\n为规范报销制定本制度。\n"
            "第二章 差旅费\n第二条 住宿标准\n标准如下：\n（一）一线城市 600 元；\n（二）其他城市 350 元。")
    titles = _titles(parse(text))

    assert titles[:2] == [(0, "第一章 总则"), (1, "第一条 目的")]
    assert (1, "第二条 住宿标准") in titles
    assert all(title != "费用报销管理制度" for _, title in titles)


def test_parse_numbered_items_with_sentence_end_are_not_headings():
    """"3.1.1 检查导轨……。"是条目不是标题；"3.1 开机前检查"这种短行才是标题。"""
    text = "3 日常点检\n3.1 开机前检查\n3.1.1 检查导轨表面有无异物和划伤。\n3.1.2 检查润滑油箱油位。"
    titles = [title for _, title in _titles(parse(text))]

    assert titles == ["3 日常点检", "3.1 开机前检查"]


def test_parse_markdown_headings():
    """Markdown 标题按 # 的个数分层；唯一的一级标题是文档标题。"""
    text = "# 员工手册\n\n## 第四章 休假\n\n### 4.1 年假\n\n年假 5 天。\n\n### 4.2 病假\n\n病假需证明。"
    assert _titles(parse(text)) == [(0, "第四章 休假"), (1, "4.1 年假"), (1, "4.2 病假")]


def test_parse_number_dot_headings():
    """"1.如何联系 IT"、"2、常见服务时效"这种数字加点 / 顿号的编号也是标题；"1.5 倍"不是。"""
    text = "IT 服务指南\n1.如何联系 IT\n拨打分机 8000。\n2、常见服务时效\n密码重置 30 分钟。\n1.5 倍报销的情形见下文。"
    assert [title for _, title in _titles(parse(text))] == ["1. 如何联系 IT", "2、 常见服务时效"]


def test_parse_plain_short_line_between_blank_lines_is_category_heading():
    """FAQ 的分类标题（前后是空行的短行，下面是问答）识别成一层。"""
    text = "IT 常见问题\n\n账号与密码\n\n问：密码多久改一次？\n答：每 90 天。\n\n邮件\n\n问：邮箱多大？\n答：50GB。"
    assert [title for _, title in _titles(parse(text))] == ["账号与密码", "邮件"]


# ====================================================================== 按节切分


def test_every_chunk_starts_with_markdown_path_and_articles_are_never_split():
    """每片第一行是 "# 章 > 条" 路径；放得下的条款整条在一片里，不会被切开。"""
    articles = "\n".join(f"第{n}条 规定{n}\n" + f"第{n}条的具体内容写在这里，共有若干句话。" * 6 for n in "一二三四五六")
    text = "第一章 总则\n" + articles
    chunks = split_structured(text, size=300, overlap=50)

    assert len(chunks) > 1
    assert all(chunk.startswith("# 第一章 总则") for chunk in chunks)
    for n in "一二三四五六":
        # 正文以"第一条的……"开头是在引用条款，不能被认成新的标题
        body = normalize_text(f"第{n}条的具体内容写在这里，共有若干句话。" * 6)
        assert any(f"第{n}条 规定{n}\n{body}" in chunk for chunk in chunks), n
    assert all(len(chunk) <= 300 for chunk in chunks)


def test_short_sibling_sections_are_packed_but_chapters_are_not_mixed():
    """同一章下的短条款打包成一片（各自保留标题）；不同章的内容不会拼进同一片。"""
    text = ("第一章 总则\n第一条 目的\n规范报销。\n第二条 范围\n适用于全体员工。\n"
            "第二章 差旅费\n第三条 住宿\n一线城市 600 元。\n第四条 交通\n高铁二等座。")
    chunks = split_structured(text, size=700)

    assert len(chunks) == 2
    assert chunks[0].startswith("# 第一章 总则\n") and "## 第一条 目的" in chunks[0] and "## 第二条 范围" in chunks[0]
    assert "差旅费" not in chunks[0] and "总则" not in chunks[1]


def test_single_section_chunk_path_goes_down_to_the_section():
    """一片只有一节时，路径一直写到这一节（"第二章 差旅费 > 第三条 住宿标准"）。"""
    long_body = "出差住宿按城市类别实行限额报销，一线城市每人每晚不超过 600 元。" * 8
    text = f"第一章 总则\n第一条 目的\n规范报销。\n第二章 差旅费\n第三条 住宿标准\n{long_body}\n第四条 交通\n" + "高铁二等座。" * 60
    chunks = split_structured(text, size=400)

    housing = next(chunk for chunk in chunks if "600 元" in chunk)
    assert housing.startswith("# 第二章 差旅费 > 第三条 住宿标准\n")


def test_long_section_is_split_with_path_on_every_piece():
    """一节太长时按句子往下切，每一片都带完整路径，不会出现"不知道自己属于哪一条"的后半段。"""
    text = "第一章 运维\n第一条 故障处置\n" + "".join(f"第 {i} 步检查第 {i} 项指标是否正常。" for i in range(60))
    chunks = split_structured(text, size=300, overlap=60)

    assert len(chunks) >= 3
    assert all(chunk.startswith("# 第一章 运维 > 第一条 故障处置\n") for chunk in chunks)
    assert all(len(chunk) <= 300 for chunk in chunks)


def test_long_table_pieces_repeat_header():
    """超长表格按行拆，每片都带表头和分隔行。"""
    rows = "\n".join(f"| P{i} | {i * 1000} 元 |" for i in range(60))
    text = f"## 职级薪酬\n\n| 职级 | 月薪 |\n| --- | --- |\n{rows}\n\n## 其他\n\n略。"
    chunks = [chunk for chunk in split_structured(text, size=300) if "职级薪酬" in chunk.split("\n", 1)[0]]

    assert len(chunks) > 1
    assert all("| 职级 | 月薪 |\n| --- | --- |" in chunk for chunk in chunks)


def test_qa_pairs_are_not_split_apart():
    """问答一问一答不拆开：问题和答案总在同一片里。"""
    pairs = "\n".join(f"问：第 {i} 个问题怎么处理？\n答：第 {i} 个问题请联系服务台分机 8000 处理。" for i in range(30))
    chunks = split_structured(f"常见问题\n\n账号\n\n{pairs}", size=300)

    for i in range(30):
        pair = normalize_text(f"第 {i} 个问题怎么处理？\n答：第 {i} 个问题")
        assert any(pair in chunk for chunk in chunks), i


def test_text_without_structure_has_no_path_line():
    """识别不出结构（会议纪要这类没有标题的文本）时按段落切，不加路径行。"""
    text = "\n\n".join("会议讨论了上半年经营情况，营业收入同比增长百分之十八。" * 4 for _ in range(6))
    chunks = split_structured(text, size=300)

    assert len(chunks) > 1
    assert not any(chunk.startswith("#") for chunk in chunks)


def test_pdf_headers_never_reach_chunks():
    """PDF 文本先清洗再切：页眉页脚、页码不会混进任何一片。"""
    chunks = split_structured(_pdf_pages("第一条 目的\n为规范报销行为制定本制度。", "第二条 范围\n适用于全体员工。"))

    assert chunks and not any("请勿外传" in chunk or "页 共" in chunk for chunk in chunks)


# ====================================================================== 策略入口


def test_split_document_dispatches_by_strategy():
    """structure 带章节路径；legacy 走旧的按字数切分，并去掉页间换页符。"""
    text = "第一章 总则\n第一条 目的\n规范报销。" + PAGE + "第二条 范围\n适用于全体员工。"

    assert split_document(text, strategy="structure")[0].startswith("# 第一章 总则")
    legacy = split_document(text, strategy="legacy")
    assert legacy and not any("\f" in chunk or chunk.startswith("#") for chunk in legacy)


def test_prepare_text_cleans_layout_only_for_structure():
    """回传 Java 的全文：structure 去掉页眉页脚；legacy 只去换页符。"""
    text = _pdf_pages("第一条 目的\n规范报销。", "第二条 范围\n适用于全体员工。")

    assert "请勿外传" not in prepare_text(text, "structure")
    legacy = prepare_text(text, "legacy")
    assert "请勿外传" in legacy and "\f" not in legacy
