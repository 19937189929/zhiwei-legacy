#!/usr/bin/env python3
"""演示数据初始化：模拟一家真实企业从入驻到日常使用的全过程。

只调用对外公开的 HTTP 接口（经 Nginx → 网关），和管理员、员工在页面上的操作完全一样，
不直接写数据库，所以生成的数据天然满足全部业务规则（权限、额度、计数、事件、向量与全文索引一致）。

前提：一个刚部署好的空系统（只有平台超管 admin）。脚本是幂等的：已经存在的企业、部门、账号、
知识库、文档会跳过，可以重复执行；但对话、反馈会追加，所以正式演示前请在空库上执行一次。

覆盖的场景：
  租户      云帆智造（主要数据，自己配置 Agent）、星河咨询（未接入模型，离线模式）、已到期企业、已停用企业
  组织      14 个部门三级树；内置 4 个角色 + 2 个自定义角色（自定义部门数据范围、密级上限）
  账号      30 余名员工，含停用账号、密码多次输错被锁定的账号
  额度      企业内部管控：企业总额度、部门额度、个人额度（含额度很低、接近用完的员工）；其余成员不限
  知识库    私有 / 部门共享 / 全公司共享；空知识库
  文档      Markdown / TXT（UTF-8 与 GBK）/ DOCX / PDF；公开 / 内部 / 机密三种密级；
            新版本取代旧版本；即将过期 / 已过期；内容重复上传；扫描件自动 OCR；加密 PDF 需要填写密码；空文件被拒绝
  对话      问答 / 分析 / 报告三种模式、多轮追问、自由对话、Agent 工具问题、知识库没有覆盖的问题
  反馈      点赞、点踩（带评论），运营处理部分反馈
  知识运营  修订任务扫描、知识缺口转任务 / 忽略、任务开始处理 / 完成
  其他      导出报表、企业的 Agent 配置新版本、通知已读

用法：
    docker compose --profile demo run --rm seed      # 推荐：在容器里执行，宿主机不需要 Python（start.sh 默认执行）
    python scripts/seed_demo.py                      # 宿主机执行：默认经 Nginx http://127.0.0.1:8686
    python scripts/seed_demo.py --base http://host:8686 --admin-password 'xxx' --if-empty
依赖：httpx。DOCX / PDF / GBK 等派生文件已随仓库提交在 deploy/demo/corpus/_built/，
修改语料后用 deploy/demo/build_corpus.py 重新生成（需要 python-docx、PyMuPDF）。
"""
from __future__ import annotations

import argparse
import json
import subprocess
import sys
import time
from dataclasses import dataclass, field
from datetime import datetime, timedelta
from pathlib import Path

import httpx

ROOT = Path(__file__).resolve().parents[1]
CORPUS = ROOT / "deploy" / "demo" / "corpus"
BUILT = CORPUS / "_built"
PASSWORD = "Demo@123456"

# ============================================================================ 企业与组织

YUNFAN = {"code": "yunfan", "name": "云帆智造科技有限公司", "contact": "宋婉清",
          "phone": "021-6888-0101", "admin": "zhou_my", "admin_nick": "周明远"}

# (部门名, 上级部门名或 None 表示根部门直属)
YUNFAN_DEPTS = [
    ("CEO办公室", None),
    ("研发中心", None), ("平台组", "研发中心"), ("算法组", "研发中心"), ("前端组", "研发中心"),
    ("边缘组", "研发中心"), ("测试组", "研发中心"),
    ("产品部", None),
    ("销售部", None), ("华东区", "销售部"), ("华南区", "销售部"),
    ("客户成功部", None),
    ("人力资源部", None), ("财务部", None), ("法务部", None), ("IT部", None),
]

# 自定义角色：(编码, 名称, 数据范围, 自定义部门, 最高密级, 菜单来源角色编码, 说明)
CUSTOM_ROLES = [
    # 内置"部门负责人"只能看到内部级文档；管理财务、薪酬、架构等机密资料的负责人另授这个角色
    ("SENIOR_MANAGER", "高管", "DEPT_AND_CHILD", [], 3, "DEPT_MANAGER",
     "公司高管与核心部门负责人：数据范围同部门负责人，可查看机密文档"),
    # 自定义数据范围只包含勾选的部门本身，不自动包含下级部门，所以研发中心的各个小组要逐个勾选
    ("HRBP", "HRBP", "CUSTOM", ["研发中心", "平台组", "算法组", "前端组", "边缘组", "测试组", "产品部"], 3,
     "DEPT_MANAGER", "人力业务伙伴：可查看并维护研发中心、产品部的成员信息"),
    ("FINANCE_AUDITOR", "财务审计员", "ALL", [], 3, "MEMBER", "只读审计角色，可查看全部机密资料"),
]


@dataclass
class Person:
    username: str
    nickname: str
    dept: str
    roles: list[str]
    email: str = ""
    leader: bool = False
    monthly_limit: int | None = None
    disabled: bool = False


YUNFAN_PEOPLE = [
    Person("lin_xf", "林晓峰（CTO）", "研发中心", ["DEPT_MANAGER", "SENIOR_MANAGER"], leader=True),
    Person("song_wq", "宋婉清（COO）", "CEO办公室", ["TENANT_ADMIN"], leader=True),
    Person("han_zq", "韩志强（销售VP）", "销售部", ["DEPT_MANAGER", "SENIOR_MANAGER"], leader=True),
    Person("xu_jn", "许佳宁（财务负责人）", "财务部", ["DEPT_MANAGER", "SENIOR_MANAGER"], leader=True),
    Person("chen_j", "陈静（知识管理员）", "IT部", ["KNOWLEDGE_ADMIN"]),
    Person("wang_lei", "王磊（平台组长）", "平台组", ["DEPT_MANAGER"], leader=True),
    Person("zhao_yu", "赵宇（后端工程师）", "平台组", ["MEMBER"]),
    Person("sun_hao", "孙浩（后端工程师）", "平台组", ["MEMBER"]),
    Person("qian_yi", "钱怡（算法组长）", "算法组", ["DEPT_MANAGER"], leader=True),
    Person("he_jia", "何佳（算法工程师）", "算法组", ["MEMBER"]),
    Person("liu_yang", "刘洋（前端组长）", "前端组", ["DEPT_MANAGER"], leader=True),
    Person("li_na", "李娜（前端工程师）", "前端组", ["MEMBER"]),
    Person("deng_chao", "邓超（前端实习生）", "前端组", ["MEMBER"], monthly_limit=8_000),
    Person("feng_tao", "冯涛（边缘组长）", "边缘组", ["DEPT_MANAGER"], leader=True),
    Person("guo_min", "郭敏（测试工程师）", "测试组", ["MEMBER"]),
    Person("ma_xiao", "马晓（产品总监）", "产品部", ["DEPT_MANAGER"], leader=True),
    Person("tang_yue", "唐悦（产品经理）", "产品部", ["MEMBER"]),
    Person("xie_fang", "谢芳（交互设计师）", "产品部", ["MEMBER"]),
    Person("luo_jun", "罗军（华东区总监）", "华东区", ["DEPT_MANAGER"], leader=True),
    Person("zhu_ting", "朱婷（销售经理）", "华东区", ["MEMBER"]),
    Person("hu_bin", "胡斌（销售经理）", "华南区", ["MEMBER"]),
    Person("yang_fan", "杨帆（华南区总监）", "华南区", ["DEPT_MANAGER"], leader=True),
    Person("xu_qing", "徐晴（客户成功总监）", "客户成功部", ["DEPT_MANAGER"], leader=True),
    Person("gao_peng", "高鹏（实施工程师）", "客户成功部", ["MEMBER"]),
    Person("lu_xin", "陆欣（客户支持）", "客户成功部", ["MEMBER"]),
    Person("zheng_li", "郑丽（HR总监）", "人力资源部", ["DEPT_MANAGER", "SENIOR_MANAGER"], leader=True),
    Person("wu_qian", "吴倩（HRBP）", "人力资源部", ["HRBP"]),
    Person("shen_yu", "沈宇（招聘专员）", "人力资源部", ["MEMBER"]),
    Person("jiang_hui", "蒋慧（会计）", "财务部", ["MEMBER"]),
    Person("cao_wei", "曹伟（审计）", "财务部", ["FINANCE_AUDITOR"]),
    Person("pan_yi", "潘毅（法务经理）", "法务部", ["DEPT_MANAGER", "SENIOR_MANAGER"], leader=True),
    Person("ye_lin", "叶琳（IT经理）", "IT部", ["DEPT_MANAGER"], leader=True),
    Person("bai_lu", "白露（已离职）", "产品部", ["MEMBER"], disabled=True),
]

XINGHE = {"code": "xinghe", "name": "星河管理咨询有限公司", "contact": "顾言",
          "phone": "0571-8866-2020", "admin": "gu_yan", "admin_nick": "顾言（合伙人）"}
XINGHE_DEPTS = [("咨询一部", None), ("咨询二部", None), ("运营支持部", None)]
XINGHE_PEOPLE = [
    Person("fang_rui", "方睿（项目经理）", "咨询一部", ["DEPT_MANAGER"], leader=True),
    Person("qiu_ning", "邱宁（顾问）", "咨询一部", ["MEMBER"]),
    Person("lv_chen", "吕晨（顾问）", "咨询二部", ["MEMBER"]),
]

# 到期 / 停用的企业：只开通，用来验证"企业到期 / 停用后员工无法登录"
LAPSED_TENANTS = [
    {"code": "beichen", "name": "北辰物流有限公司", "contact": "钟楠",
     "phone": "022-5566-7788", "admin": "zhong_nan", "admin_nick": "钟楠", "expired": True},
    {"code": "nanfeng", "name": "南风餐饮管理有限公司", "contact": "孔洁",
     "phone": "020-3355-1122", "admin": "kong_jie", "admin_nick": "孔洁", "disabled": True},
]

# ============================================================================ 知识库与文档


@dataclass
class Doc:
    path: str                     # 相对 corpus/（_built/ 下的为派生文件）
    level: int = 2                # 1 公开 2 内部 3 机密
    # 默认为知识库创建者。只有创建者、或编辑权限的数据范围覆盖知识库所属部门的人能上传——
    # 比如平台组长管不到研发中心级的知识库，这里由全公司范围的知识管理员（陈静）代为整理上传
    uploader: str | None = None
    expire_days: int | None = None
    replaces: str | None = None   # 新版本：取代同一知识库中这个文件名对应的文档
    expect: str = "READY"         # READY / FAILED（解析失败）/ REJECTED（上传即被拒绝）
    duplicate: bool = False       # 故意重复上传同一内容，验证去重（总是上传，返回已有文档）


@dataclass
class Base:
    name: str
    owner: str
    visibility: str
    description: str
    docs: list[Doc] = field(default_factory=list)


YUNFAN_BASES = [
    Base("公司制度库", "chen_j", "TENANT", "全员适用的人事、行政、IT、财务制度，新员工优先在这里查", [
        Doc("special/员工手册-2025版.md"),
        Doc("hr/员工手册.md", replaces="special/员工手册-2025版.md"),
        Doc("hr/考勤与休假管理办法.md"),
        Doc("special/差旅与费用报销制度-V3旧版.md"),
        Doc("finance/差旅与费用报销制度.md", replaces="special/差旅与费用报销制度-V3旧版.md"),
        Doc("_built/行政办公管理规定-GBK.txt", level=1),
        Doc("_built/固定资产管理办法.docx"),
        Doc("it/信息安全管理规定.md"),
        Doc("it/IT服务指南.md", level=1),
        Doc("general/公司介绍与组织架构.md", level=1),
        Doc("general/新员工常见问题.md", level=1),
        Doc("special/年终奖发放通知.md", expire_days=5),
        Doc("_built/扫描件-设备巡检记录表.pdf"),              # 没有文字层：解析时自动 OCR 识别文字
        Doc("special/空白模板.txt", expect="FAILED"),        # 只有空白字符：上传成功，解析失败"文件没有内容"
        Doc("_built/空文件.txt", expect="REJECTED"),          # 0 字节：上传时直接拒绝
    ]),
    Base("人力资源库", "zheng_li", "DEPT", "人力资源部内部资料：招聘、绩效、薪酬", [
        Doc("_built/招聘与入职流程.docx"),
        Doc("hr/绩效考核管理办法.md"),
        Doc("hr/2026年度薪酬调整方案.md", level=3),
    ]),
    Base("财务管理库", "xu_jn", "DEPT", "财务部资料：预算、采购、开票", [
        Doc("_built/采购管理制度.docx"),
        Doc("finance/发票开具与收款流程.md"),
        Doc("finance/2025年度财务预算执行报告.md", level=3),
        # 设置了打开密码（yunfan2026）：解析失败并提示填写密码，演示"填写密码并重新解析"
        Doc("_built/加密-董事会材料.pdf", level=3, expect="FAILED"),
    ]),
    Base("研发技术规范", "lin_xf", "DEPT", "研发中心的流程、编码规范、架构与应急预案", [
        Doc("rd/研发流程与代码评审规范.md"),
        Doc("rd/Java后端开发规范.md", uploader="chen_j"),
        Doc("rd/前端开发规范.md", uploader="chen_j"),
        Doc("rd/API接口设计规范.md", uploader="chen_j"),
        Doc("rd/数据库变更管理规范.md", uploader="chen_j"),
        Doc("_built/线上故障应急预案.pdf"),
        Doc("rd/Git使用指南.txt", level=1, uploader="chen_j"),
        Doc("rd/系统架构设计说明.md", level=3),
    ]),
    Base("产品资料库", "ma_xiao", "TENANT", "对外产品资料与内部产品管理文档", [
        Doc("_built/云帆Insight产品白皮书.pdf", level=1),
        Doc("product/云帆Insight用户操作手册.md", level=1, uploader="chen_j"),
        Doc("product/产品需求文档模板与评审流程.md", uploader="chen_j"),
        Doc("product/2026产品路线图.md"),
    ]),
    Base("销售作战手册", "han_zq", "DEPT", "销售政策、客户管理与常见问题", [
        Doc("sales/销售政策与折扣审批.md"),
        Doc("sales/客户拜访与商机管理规范.md"),
        Doc("sales/销售常见问题答疑.md", uploader="chen_j"),
        Doc("special/2026年第一季度促销活动方案.md", expire_days=-30),
    ]),
    Base("客户成功知识库", "xu_qing", "TENANT", "SLA、投诉处理、实施交付与设备故障诊断经验", [
        Doc("_built/客户服务等级协议SLA.pdf", level=1),
        Doc("cs/客户投诉处理流程.md"),
        Doc("cs/设备故障诊断知识库-轴承.md", uploader="chen_j"),
        Doc("_built/实施交付手册.docx", uploader="chen_j"),
    ]),
    Base("法务合规库", "pan_yi", "DEPT", "合同、个人信息保护与案件处理", [
        Doc("_built/合同管理办法.docx"),
        Doc("_built/个人信息保护制度.pdf"),
        Doc("legal/诉讼与仲裁案件处理规程.md", level=3),
    ]),
    Base("管理层资料", "song_wq", "PRIVATE", "经营会议纪要等管理层资料", [
        Doc("general/2026年度经营会议纪要.md", level=3),
    ]),
    Base("我的学习笔记", "li_na", "PRIVATE", "个人收藏的前端资料", [
        Doc("rd/前端开发规范.md"),
        Doc("rd/前端开发规范.md", duplicate=True),   # 同一文件再传一次：命中去重，不重复解析
    ]),
    Base("待整理资料", "tang_yue", "PRIVATE", "还没开始整理", []),
]

XINGHE_BASES = [
    Base("咨询方法论", "gu_yan", "TENANT", "星河咨询的项目管理规范与方法论", [
        Doc("_built/咨询项目管理规范.docx"),
        Doc("xinghe/组织变革咨询方法论.md"),
        Doc("xinghe/顾问差旅与工时补贴.md"),
    ]),
]

# ============================================================================ 对话

# (提问人, 知识库名或 None, 模式, [多轮问题], [(轮次下标, 评分, 评论)])
CONVERSATIONS = [
    ("li_na", "公司制度库", "QA", ["年假有多少天？", "我在公司干了 3 年，累计工作 6 年，今年有几天年假？",
                                   "没休完的年假能留到明年吗？"], [(0, 1, None), (1, 1, "算得很清楚")]),
    ("zhao_yu", "公司制度库", "QA", ["出差去上海住宿标准是多少？", "那餐补呢？", "报销多久能到账？"],
     [(0, 1, None), (2, 1, None)]),
    ("deng_chao", "公司制度库", "QA", ["新员工入职第一天要带什么材料？", "工资几号发？"], [(0, 1, None)]),
    ("hu_bin", "公司制度库", "QA", ["一线城市住宿每晚上限多少？"], [(0, -1, "我记得是 500 元，回答是 600 元？")]),
    ("sun_hao", "公司制度库", "QA", ["可以远程办公吗？一周几天？"], [(0, 1, None)]),
    ("guo_min", "公司制度库", "ANALYZE", ["分析一下公司的加班补偿规定，工作日加班和周末加班有什么区别？"], []),
    ("tang_yue", "公司制度库", "QA", ["电脑坏了找谁？多久能修好？", "VPN 怎么开通？"], [(0, 1, None)]),
    ("li_na", "公司制度库", "QA", ["公司有健身房吗？"], [(0, -1, "没有回答到")]),
    ("zhu_ting", "公司制度库", "QA", ["公司年会在哪里举办？"], []),
    ("deng_chao", "公司制度库", "QA", ["实习生有没有餐补？"], []),
    ("wang_lei", "研发技术规范", "QA", ["合并请求需要几个人评审？", "单个 MR 最多改多少行？"],
     [(0, 1, None), (1, 1, None)]),
    ("zhao_yu", "研发技术规范", "QA", ["事务里可以调用远程服务吗？"], [(0, 1, None)]),
    ("he_jia", "研发技术规范", "ANALYZE", ["P0 故障和 P1 故障的响应要求有什么不同？"], [(0, 1, None)]),
    ("sun_hao", "研发技术规范", "QA", ["不小心把密码提交到 Git 了怎么办？"], [(0, 1, None)]),
    ("liu_yang", "研发技术规范", "REPORT", ["整理一份前端开发规范要点，给新入职的前端同学看"], []),
    ("lin_xf", "研发技术规范", "QA", ["平台的告警端到端延迟实测是多少？"], [(0, 1, None)]),
    ("zhao_yu", "研发技术规范", "QA", ["平台的数据接入吞吐是多少？"], []),
    ("feng_tao", "研发技术规范", "QA", ["Kubernetes 集群怎么扩容？"], [(0, -1, "规范里没有 K8s 的内容")]),
    ("zhu_ting", "销售作战手册", "QA", ["客户要 8 折需要谁审批？", "提成怎么算？"], [(0, 1, None), (1, 1, None)]),
    ("hu_bin", "销售作战手册", "QA", ["竞品替换客户首年有什么优惠？"], [(0, 1, None)]),
    ("luo_jun", "销售作战手册", "ANALYZE", ["A 类客户和 B 类客户的拜访要求有什么区别？"], []),
    ("hu_bin", "销售作战手册", "QA", ["一季度促销活动的折扣还能用吗？"], []),
    ("gao_peng", "客户成功知识库", "QA", ["轴承外圈故障在频谱上有什么特征？", "早期故障应该怎么处置？"],
     [(0, 1, None), (1, 1, "现场很实用")]),
    ("lu_xin", "客户成功知识库", "QA", ["紧急工单的响应时效是多少？", "专业版 SLA 可用性承诺是多少？"], [(0, 1, None)]),
    ("xu_qing", "客户成功知识库", "REPORT", ["写一份客户投诉处理的流程说明"], []),
    ("gao_peng", "客户成功知识库", "QA", ["齿轮断齿怎么诊断？"], [(0, -1, "知识库里只有轴承")]),
    ("tang_yue", "产品资料库", "QA", ["Insight 专业版多少钱？", "边缘网关能接多少台设备？"], [(0, 1, None)]),
    ("xie_fang", "产品资料库", "QA", ["需求评审会前多久要发出 PRD？"], []),
    ("ma_xiao", "产品资料库", "QA", ["2026 年接入设备的目标是多少？"], []),
    ("zheng_li", "人力资源库", "QA", ["绩效 A 的季度奖金系数是多少？", "2026 年调薪总预算是多少？"], [(1, 1, None)]),
    ("shen_yu", "人力资源库", "QA", ["内推奖金是多少？"], [(0, 1, None)]),
    ("jiang_hui", "财务管理库", "QA", ["10 万元的采购需要几家比价？", "软件订阅发票税率是多少？"], [(0, 1, None)]),
    ("cao_wei", "财务管理库", "ANALYZE", ["2025 年各业务线收入构成和毛利率怎么样？"], []),
    ("pan_yi", "法务合规库", "QA", ["对方文本合同法务审核要几天？", "敏感个人信息包括哪些？"], [(0, 1, None)]),
    ("song_wq", "管理层资料", "QA", ["2026 年的收入目标是多少？"], []),
    ("li_na", None, "QA", ["我这个月的额度还剩多少？", "最近有哪些文档解析失败？"], []),
    ("chen_j", None, "QA", ["我有哪些知识库？", "有没有未读通知？"], []),
    ("zhao_yu", None, "QA", ["最近两周用了多少 token？"], []),
    ("wang_lei", None, "QA", ["帮我找一下《数据库变更管理规范》"], []),
    ("he_jia", None, "QA", ["最近有异地登录吗？"], []),
    ("tang_yue", None, "QA", ["帮我写一段产品周报的开头"], []),
    ("qiu_ning", "咨询方法论", "QA", ["咨询项目分哪几个阶段？", "驻场补贴多少钱一天？"], [(0, 1, None)]),
    ("lv_chen", "咨询方法论", "ANALYZE", ["组织变革中常见的问题模式有哪些？"], []),
]

# 同一个知识库里没有答案的问题被不同员工反复问到 → 知识缺口聚合
REPEATED_GAPS = [
    ("公司制度库", ["公司年会在哪里举办", "请问，公司年会在哪里举办？", "年会在哪个城市办"],
     ["zhao_yu", "sun_hao", "guo_min"]),
    ("公司制度库", ["公司有健身房吗", "办公楼里有健身房吗？"], ["deng_chao", "xie_fang"]),
]


# ============================================================================ HTTP

class Api:
    def __init__(self, base: str):
        self.client = httpx.Client(base_url=base, timeout=120, trust_env=False)

    def call(self, method: str, path: str, token: str | None = None, body=None, params=None,
             files=None, data=None, ok=(200,)):
        headers = {"Authorization": f"Bearer {token}"} if token else {}
        for attempt in range(6):
            response = self.client.request(method, path, headers=headers, json=body, params=params,
                                           files=files, data=data)
            if response.status_code == 429:
                # 网关 / Nginx 按 IP 限流：初始化脚本请求密集，遇到限流按 Retry-After 退避
                time.sleep(float(response.headers.get("Retry-After", "2")) + attempt)
                continue
            break
        payload = response.json() if response.content else {}
        if response.status_code not in ok:
            raise RuntimeError(f"{method} {path} -> {response.status_code} {payload.get('message', payload)}")
        return response.status_code, payload.get("data") if isinstance(payload, dict) else payload

    def login(self, tenant: str, username: str, password: str = PASSWORD) -> str:
        _, data = self.call("POST", "/api/auth/login",
                            body={"tenantCode": tenant, "username": username, "password": password})
        return data["accessToken"]

    def try_login(self, tenant: str, username: str, password: str) -> tuple[int, str]:
        response = self.client.post("/api/auth/login",
                                    json={"tenantCode": tenant, "username": username, "password": password})
        return response.status_code, (response.json() or {}).get("message", "")

    def ask(self, token: str, question: str, kb_id: str | None, mode: str,
            conversation_id: str | None) -> dict:
        """流式提问，读到 done / error 为止。返回 {conversationId, messageId, ok, citations, answer}。"""
        body = {"question": question, "mode": mode, "conversationId": conversation_id,
                "kbId": None if conversation_id else kb_id}
        result = {"ok": False, "citations": 0, "answer": ""}
        for attempt in range(8):
            with self.client.stream("POST", "/api/chat/stream", json=body,
                                    headers={"Authorization": f"Bearer {token}",
                                             "Accept": "text/event-stream"}) as response:
                if response.status_code in (429, 409):
                    payload = json.loads(response.read() or b"{}")
                    if payload.get("code") == 42901:
                        # 额度用完是业务结果，不是限流：不重试，交给调用方记录
                        result["error"] = payload.get("message")
                        result["quotaExceeded"] = True
                        return result
                    # 42902 提问频率 / IP 限流；409 同一会话上一轮还在收尾：稍等重试
                    time.sleep(3 + attempt * 2)
                    continue
                if response.status_code != 200:
                    raise RuntimeError(f"ask -> {response.status_code} {response.read().decode()[:200]}")
                event = None
                for line in response.iter_lines():
                    if line.startswith("event:"):
                        event = line[6:].strip()
                    elif line.startswith("data:"):
                        data = json.loads(line[5:].strip())
                        if event == "meta":
                            result["conversationId"] = data["conversationId"]
                            result["messageId"] = data["messageId"]
                        elif event == "token":
                            result["answer"] += data.get("delta", "")
                        elif event == "citations":
                            result["citations"] = len(data)
                        elif event == "done":
                            result["ok"] = True
                            return result
                        elif event == "error":
                            result["error"] = data.get("message")
                            return result
                return result
        raise RuntimeError(f"ask '{question}' kept being rate limited")


def log(message: str) -> None:
    print(f"[{datetime.now():%H:%M:%S}] {message}", flush=True)


# ============================================================================ 步骤

class Seeder:
    def __init__(self, api: Api, admin_password: str):
        self.api = api
        self.admin = api.login("zhiwei", "admin", admin_password)
        self.tokens: dict[tuple[str, str], str] = {}
        self.stats: dict[str, int] = {}

    def bump(self, key: str, n: int = 1) -> None:
        self.stats[key] = self.stats.get(key, 0) + n

    def token(self, tenant: str, username: str) -> str:
        key = (tenant, username)
        if key not in self.tokens:
            self.tokens[key] = self.api.login(tenant, username)
        return self.tokens[key]

    # ------------------------------------------------------------------ 平台

    def platform(self) -> None:
        # 平台运营同事（平台租户的普通成员）
        _, depts = self.api.call("GET", "/api/system/depts", self.admin)
        ops = self._find_dept(depts, "运营部")
        self._ensure_user(self.admin, "zhiwei", Person("ops_amy", "艾米（平台运营）", "运营部", ["MEMBER"]),
                          {"运营部": ops["id"]}, self._role_ids(self.admin))

    def agent_config(self, tenant: str, admin_user: str) -> None:
        """企业管理员调整自己企业的 Agent 配置（检索 8 条、提示词加一条规则），保存为企业的新版本。
        演示环境不接入真实模型（没有 API 密钥），企业仍是离线模式。"""
        token = self.token(tenant, admin_user)
        _, current = self.api.call("GET", "/api/admin/agent-config", token)
        if "原样引用资料中的数字" not in current["systemPrompt"]:
            prompt = current["systemPrompt"] + ("\n6. 涉及金额、天数、比例等数字时，原样引用资料中的数字，"
                                                "不要自行换算或估计。")
            self.api.call("PUT", "/api/admin/agent-config", token,
                          {"systemPrompt": prompt, "model": current["model"], "temperature": 0.2, "topP": 0.9,
                           "maxSteps": 4, "topK": 8, "enabledTools": current.get("enabledTools") or []})

    def open_tenant(self, spec: dict) -> str:
        _, tenants = self.api.call("GET", "/api/system/tenants", self.admin, params={"page": 1, "size": 100})
        existing = next((t for t in tenants["records"] if t["code"] == spec["code"]), None)
        if existing:
            return existing["id"]
        expire = datetime.now() + timedelta(days=365)
        _, created = self.api.call("POST", "/api/system/tenants", self.admin, {
            "code": spec["code"], "name": spec["name"],
            "expireAt": expire.strftime("%Y-%m-%dT%H:%M:%S"), "contactName": spec["contact"],
            "contactPhone": spec["phone"], "adminUsername": spec["admin"], "adminPassword": PASSWORD,
            "adminNickname": spec["admin_nick"]})
        self.bump("企业")
        log(f"开通企业 {spec['name']}")
        return created["id"]

    # ------------------------------------------------------------------ 组织

    def organization(self, tenant: str, admin_user: str, depts: list, people: list[Person],
                     custom_roles: list = ()) -> dict[str, str]:
        token = self.token(tenant, admin_user)
        _, tree = self.api.call("GET", "/api/system/depts", token)
        root = tree[0]
        dept_ids = {root["name"]: root["id"]}
        for name, parent in depts:
            node = self._find_dept(tree, name)
            if node is None:
                parent_id = dept_ids[parent] if parent else root["id"]
                _, created = self.api.call("POST", "/api/system/depts", token,
                                           {"parentId": parent_id, "name": name, "sort": len(dept_ids)})
                dept_ids[name] = created["id"]
                self.bump("部门")
            else:
                dept_ids[name] = node["id"]

        roles = self._role_ids(token)
        for code, name, scope, scope_depts, level, menu_from, remark in custom_roles:
            if code in roles:
                continue
            _, template = self.api.call("GET", f"/api/system/roles/{roles[menu_from]}", token)
            _, created = self.api.call("POST", "/api/system/roles", token, {
                "code": code, "name": name, "dataScope": scope, "deptIds": [dept_ids[d] for d in scope_depts],
                "maxSecurityLevel": level, "sort": 10, "remark": remark})
            self.api.call("PUT", f"/api/system/roles/{created['id']}/menus", token,
                          {"menuIds": template["menuIds"]})
            roles[code] = created["id"]
            self.bump("自定义角色")

        for person in people:
            self._ensure_user(token, tenant, person, dept_ids, roles)
        return dept_ids

    def _ensure_user(self, token: str, tenant: str, person: Person, dept_ids: dict, roles: dict) -> None:
        _, found = self.api.call("GET", "/api/system/users", token,
                                 params={"page": 1, "size": 5, "keyword": person.username})
        user = next((u for u in found["records"] if u["username"] == person.username), None)
        if user is None:
            _, created = self.api.call("POST", "/api/system/users", token, {
                "username": person.username, "nickname": person.nickname,
                "email": person.email or f"{person.username}@{tenant}-demo.cn", "password": PASSWORD,
                "deptId": dept_ids[person.dept], "roleIds": [roles[r] for r in person.roles]})
            user_id = created["id"]
            self.bump("账号")
        else:
            user_id = user["id"]
            wanted = sorted(roles[r] for r in person.roles)
            if sorted(r["id"] for r in user.get("roles") or []) != wanted:
                self.api.call("PUT", f"/api/system/users/{user_id}/roles", token, {"roleIds": wanted})
        if person.leader:
            _, tree = self.api.call("GET", "/api/system/depts", token)
            node = self._find_dept(tree, person.dept)
            if node and node.get("leaderId") != user_id:
                self.api.call("PUT", f"/api/system/depts/{node['id']}", token, {
                    "parentId": node["parentId"], "name": node["name"], "sort": node["sort"], "leaderId": user_id})
        if person.monthly_limit is not None:
            self.api.call("PUT", f"/api/system/users/{user_id}/quota", token,
                          {"monthlyTokenLimit": person.monthly_limit})
        if person.disabled:
            self.api.call("PUT", f"/api/system/users/{user_id}", token, {"status": 0})

    def _role_ids(self, token: str) -> dict[str, str]:
        _, roles = self.api.call("GET", "/api/system/roles", token)
        return {r["code"]: r["id"] for r in roles}

    def _find_dept(self, nodes: list, name: str):
        for node in nodes:
            if node["name"] == name:
                return node
            found = self._find_dept(node.get("children") or [], name)
            if found:
                return found
        return None

    # ------------------------------------------------------------------ 额度

    def quotas(self, tenant: str, admin_user: str) -> None:
        token = self.token(tenant, admin_user)
        _, overview = self.api.call("GET", "/api/system/quota/overview", token)
        # 企业内部的预算上限：先设企业总额度（部门额度之和不能超过它），再往下分给部门
        if overview["tenant"]["unlimited"] or overview["tenant"]["limit"] != 20_000_000:
            self.api.call("PUT", "/api/system/quota/tenant", token, {"monthlyLimit": 20_000_000})
        limits = {"研发中心": 3_000_000, "前端组": 800_000, "销售部": 1_500_000, "客户成功部": 1_000_000,
                  "华南区": 600_000}
        for name, limit in limits.items():
            node = self._find_dept(overview["depts"], name)
            if node and node.get("limit") != limit:
                self.api.call("PUT", f"/api/system/quota/depts/{node['id']}", token, {"monthlyLimit": limit})

    # ------------------------------------------------------------------ 知识库

    def knowledge(self, tenant: str, bases: list[Base]) -> dict[str, str]:
        kb_ids: dict[str, str] = {}
        for base in bases:
            owner = self.token(tenant, base.owner)
            _, mine = self.api.call("GET", "/api/knowledge/bases", owner, params={"scope": "mine"})
            existing = next((b for b in mine if b["name"] == base.name), None)
            if existing:
                kb_id = existing["id"]
            else:
                _, created = self.api.call("POST", "/api/knowledge/bases", owner, {
                    "name": base.name, "description": base.description, "visibility": base.visibility})
                kb_id = created["id"]
                self.bump("知识库")
            kb_ids[base.name] = kb_id
            self._documents(tenant, base, kb_id)
        return kb_ids

    def _documents(self, tenant: str, base: Base, kb_id: str) -> None:
        owner = self.token(tenant, base.owner)
        by_file: dict[str, str] = {}
        # 已经上传过的文件（含已被新版本取代的历史版本）：重复执行脚本时跳过
        present: dict[str, dict] = {}
        for status in ("", "SUPERSEDED"):
            _, existing = self.api.call("GET", f"/api/knowledge/bases/{kb_id}/documents", owner,
                                        params={"page": 1, "size": 100, "status": status})
            for d in existing["records"]:
                present.setdefault(d["fileName"], d)
        for doc in base.docs:
            path = (BUILT / doc.path[len("_built/"):]) if doc.path.startswith("_built/") else CORPUS / doc.path
            uploader = self.token(tenant, doc.uploader or base.owner)
            params = {"securityLevel": doc.level}
            if doc.expire_days is not None:
                params["expireAt"] = (datetime.now() + timedelta(days=doc.expire_days)).strftime("%Y-%m-%dT%H:%M:%S")
            file_name = path.name
            if file_name in present and not doc.duplicate:
                by_file[doc.path] = present[file_name]["id"]
                continue
            if doc.replaces:
                previous = by_file.get(doc.replaces)
                if previous is None:
                    continue
                params["replaceDocumentId"] = previous
            status, data = self.api.call(
                "POST", f"/api/knowledge/bases/{kb_id}/documents", uploader, params=params,
                files={"file": (file_name, path.read_bytes(), "application/octet-stream")}, ok=(200, 400))
            if doc.expect == "REJECTED":
                if status != 400:
                    raise RuntimeError(f"{file_name} 应该被拒绝，实际 {status}")
                self.bump("被拒绝的上传")
                continue
            if status != 200:
                raise RuntimeError(f"上传 {file_name} 失败：{data}")
            if data.get("duplicated"):
                self.bump("去重命中")
            else:
                self.bump("文档")
            by_file[doc.path] = data["id"]
            present[file_name] = data
            if doc.replaces:
                # 新版本要等旧版本完成解析、新版本解析成功后才会取代旧版本；顺序等待，保证版本链干净
                self._wait_documents(owner, kb_id, {data["id"]})
            # 上传后立刻传下一个新版本时，前一版还在解析中；这里串行等待以保证版本取代顺序
            if any(d.replaces == doc.path for d in base.docs):
                self._wait_documents(owner, kb_id, {data["id"]})

    def wait_all_documents(self, tenant: str, bases: list[Base], kb_ids: dict[str, str]) -> None:
        for base in bases:
            owner = self.token(tenant, base.owner)
            self._wait_documents(owner, kb_ids[base.name], None)

    def _wait_documents(self, token: str, kb_id: str, ids: set[str] | None, timeout: int = 600) -> None:
        deadline = time.time() + timeout
        while time.time() < deadline:
            _, page = self.api.call("GET", f"/api/knowledge/bases/{kb_id}/documents", token,
                                    params={"page": 1, "size": 100})
            records = page.get("records") if isinstance(page, dict) else page
            pending = [d for d in records if (ids is None or d["id"] in ids)
                       and d["status"] in ("PENDING", "PROCESSING")]
            if not pending:
                return
            time.sleep(2)
        raise RuntimeError(f"知识库 {kb_id} 的文档超过 {timeout} 秒仍未解析完")

    # ------------------------------------------------------------------ 对话与反馈

    def conversations(self, tenant_of: dict[str, str], kb_ids: dict[str, str]) -> list[dict]:
        answered = []
        for user, kb_name, mode, questions, feedback in CONVERSATIONS:
            tenant = tenant_of[user]
            token = self.token(tenant, user)
            conversation_id = None
            message_ids = []
            for question in questions:
                result = self.api.ask(token, question, kb_ids.get(kb_name) if kb_name else None, mode,
                                      conversation_id)
                if not result.get("ok"):
                    if result.get("quotaExceeded"):
                        log(f"  {user} 的额度已用完，提问被拒绝：{question}")
                        self.bump("额度用完被拒")
                    else:
                        log(f"  提问失败 {user}：{question} -> {result.get('error')}")
                        self.bump("回答失败")
                    message_ids.append(None)
                    continue
                conversation_id = result["conversationId"]
                message_ids.append(result["messageId"])
                self.bump("问答轮次")
                answered.append({"user": user, "question": question, "kb": kb_name,
                                 "citations": result["citations"], "answer": result["answer"][:120]})
            self.bump("会话")
            for index, rating, comment in feedback:
                if index < len(message_ids) and message_ids[index]:
                    self.api.call("POST", "/api/feedback", token,
                                  {"messageId": message_ids[index], "rating": rating, "comment": comment})
                    self.bump("点赞" if rating > 0 else "点踩")
        for kb_name, questions, users in REPEATED_GAPS:
            for question, user in zip(questions, users):
                result = self.api.ask(self.token(tenant_of[user], user), question, kb_ids[kb_name], "QA", None)
                if result.get("ok"):
                    self.bump("问答轮次")
                    self.bump("会话")
        return answered

    # ------------------------------------------------------------------ 运营动作

    def operations(self, tenant: str, admin_user: str, kb_admin: str) -> None:
        admin = self.token(tenant, admin_user)
        kb = self.token(tenant, kb_admin)
        # 1. 运营处理一部分反馈
        _, feedback = self.api.call("GET", "/api/admin/feedback", admin, params={"page": 1, "size": 50})
        handled = 0
        notes = ["已核实：住宿标准以 2026 版报销制度为准（一线城市 600 元），旧版 500 元已作废",
                 "已转给 IT 部补充 K8s 运维文档"]
        for item in feedback["records"]:
            if not item.get("handled") and item.get("rating", 0) < 0 and handled < len(notes):
                self.api.call("PUT", f"/api/admin/feedback/{item['id']}/handle", admin, {"note": notes[handled]})
                handled += 1
        self.bump("已处理反馈", handled)
        # 2. 修订任务扫描（即将过期 / 已过期的文档生成任务）
        self.api.call("POST", "/api/knowledge/tasks/scan", kb)
        # 3. 知识缺口：被问得最多的转任务，另一个忽略
        deadline = time.time() + 60
        gaps = []
        while time.time() < deadline:
            _, page = self.api.call("GET", "/api/knowledge/gaps", kb, params={"page": 1, "size": 50, "status": "OPEN"})
            gaps = page["records"]
            if any(g["askCount"] >= 3 for g in gaps):
                break
            time.sleep(2)
        gaps.sort(key=lambda g: -g["askCount"])
        if gaps:
            self.api.call("POST", f"/api/knowledge/gaps/{gaps[0]['id']}/task", kb)
            self.bump("缺口转任务")
        for gap in gaps[1:]:
            if "健身房" in gap["question"]:
                self.api.call("PUT", f"/api/knowledge/gaps/{gap['id']}/ignore", kb)
                self.bump("缺口忽略")
                break
        # 4. 任务处理：负责人开始处理一个任务，完成另一个
        _, tasks = self.api.call("GET", "/api/knowledge/tasks", kb, params={"page": 1, "size": 50, "status": "OPEN"})
        for task in tasks["records"]:
            assignee = self._username_of(tenant, task["assigneeId"])
            if assignee is None:
                continue
            token = self.token(tenant, assignee)
            if task["reason"] == "EXPIRED":
                self.api.call("PUT", f"/api/knowledge/tasks/{task['id']}", token,
                              {"status": "CLOSED", "resolution": "活动已结束，无需更新"})
                self.bump("任务关闭")
            elif task["reason"] == "EXPIRING":
                self.api.call("PUT", f"/api/knowledge/tasks/{task['id']}", token,
                              {"status": "IN_PROGRESS", "resolution": "正在与薪酬组确认 2027 年的发放安排"})
                self.bump("任务处理中")
        # 5. 导出本月用量报表
        today = datetime.now()
        self.api.call("POST", "/api/admin/exports", admin,
                      {"start": today.replace(day=1).strftime("%Y-%m-%d"), "end": today.strftime("%Y-%m-%d")})
        self.bump("导出报表")
        # 6. 部分员工把通知标记为已读
        for user in ("li_na", "zhao_yu", "chen_j"):
            self.api.call("PUT", "/api/notifications/read-all", self.token(tenant, user))

    def _username_of(self, tenant: str, user_id: str) -> str | None:
        if not hasattr(self, "_users"):
            self._users = {}
        if tenant not in self._users:
            admin = self.token(tenant, YUNFAN["admin"])
            _, page = self.api.call("GET", "/api/system/users", admin, params={"page": 1, "size": 100})
            self._users[tenant] = {u["id"]: u["username"] for u in page["records"]}
        return self._users[tenant].get(user_id)

    # ------------------------------------------------------------------ 账号安全与企业状态

    def security(self) -> None:
        # 密码连续输错 5 次 → 账号锁定 10 分钟（登录审计里留下失败记录）
        for _ in range(5):
            self.api.try_login("yunfan", "hu_bin", "wrong-password")
        status, message = self.api.try_login("yunfan", "hu_bin", PASSWORD)
        log(f"  胡斌连续输错密码后再登录：{status} {message}")
        # 离职员工登录被拒绝
        status, message = self.api.try_login("yunfan", "bai_lu", PASSWORD)
        log(f"  离职员工白露登录：{status} {message}")

    def lapsed_tenants(self) -> None:
        for spec in LAPSED_TENANTS:
            tenant_id = self.open_tenant(spec)
            # 到期前先让管理员登录一次，留下真实的使用痕迹
            self.api.try_login(spec["code"], spec["admin"], PASSWORD)
            if spec.get("expired"):
                self.api.call("PUT", f"/api/system/tenants/{tenant_id}", self.admin,
                              {"expireAt": (datetime.now() - timedelta(days=3)).strftime("%Y-%m-%dT%H:%M:%S")})
            if spec.get("disabled"):
                self.api.call("PUT", f"/api/system/tenants/{tenant_id}/status", self.admin, {"status": 0})
            status, message = self.api.try_login(spec["code"], spec["admin"], PASSWORD)
            log(f"  {spec['name']} 管理员登录：{status} {message}")


# ============================================================================ 入口

def ensure_corpus() -> None:
    if BUILT.exists() and any(BUILT.iterdir()):
        return
    log("生成 DOCX / PDF 演示文件")
    subprocess.run([sys.executable, str(ROOT / "deploy" / "demo" / "build_corpus.py")], check=True)


def wait_until_ready(api: Api, timeout: int = 600) -> None:
    """等网关和账号服务就绪：刚启动时 Nginx 会先于后端可用，登录接口返回 502 / 503。"""
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            response = api.client.post("/api/auth/login", json={"tenantCode": "zhiwei", "username": "-", "password": "-"})
            if response.status_code < 500:
                return
        except httpx.HTTPError:
            pass
        time.sleep(3)
    raise RuntimeError(f"{timeout} 秒内服务没有就绪，请检查 docker compose ps")


def main() -> int:
    parser = argparse.ArgumentParser(description="生成演示数据")
    parser.add_argument("--base", default="http://127.0.0.1:8686", help="Nginx 地址（默认本机 8686）")
    parser.add_argument("--admin-password", default="Admin@123456", help="平台超管 admin 的密码")
    parser.add_argument("--if-empty", action="store_true", help="已经有演示企业时直接退出（用于一键启动脚本）")
    args = parser.parse_args()
    ensure_corpus()

    api = Api(args.base)
    log(f"连接 {args.base}")
    wait_until_ready(api)
    seeder = Seeder(api, args.admin_password)
    if args.if_empty:
        _, tenants = api.call("GET", "/api/system/tenants", seeder.admin, params={"page": 1, "size": 100})
        if any(t["code"] == YUNFAN["code"] for t in tenants["records"]):
            log("已有演示数据，跳过")
            return 0

    log("1/9 平台：平台运营账号")
    seeder.platform()

    log("2/9 开通企业：云帆智造、星河咨询")
    seeder.open_tenant(YUNFAN)
    seeder.open_tenant(XINGHE)

    log("3/9 组织架构、自定义角色与员工账号")
    seeder.organization("yunfan", YUNFAN["admin"], YUNFAN_DEPTS, YUNFAN_PEOPLE, CUSTOM_ROLES)
    seeder.organization("xinghe", XINGHE["admin"], XINGHE_DEPTS, XINGHE_PEOPLE)

    log("4/9 企业自己的 Agent 配置、企业总额度与部门额度")
    seeder.agent_config("yunfan", YUNFAN["admin"])
    seeder.quotas("yunfan", YUNFAN["admin"])

    log("5/9 知识库与文档上传")
    kb_ids = seeder.knowledge("yunfan", YUNFAN_BASES)
    kb_ids.update(seeder.knowledge("xinghe", XINGHE_BASES))

    log("6/9 等待全部文档解析完成")
    seeder.wait_all_documents("yunfan", YUNFAN_BASES, kb_ids)
    seeder.wait_all_documents("xinghe", XINGHE_BASES, kb_ids)

    log("7/9 员工提问、多轮追问与反馈")
    tenant_of = {p.username: "yunfan" for p in YUNFAN_PEOPLE}
    tenant_of.update({p.username: "xinghe" for p in XINGHE_PEOPLE})
    tenant_of[YUNFAN["admin"]] = "yunfan"
    tenant_of[XINGHE["admin"]] = "xinghe"
    answered = seeder.conversations(tenant_of, kb_ids)

    log("8/9 知识运营：反馈处理、修订任务、知识缺口、导出")
    seeder.operations("yunfan", YUNFAN["admin"], "chen_j")

    log("9/9 账号安全、到期 / 停用企业")
    seeder.security()
    seeder.lapsed_tenants()

    cited = sum(1 for a in answered if a["citations"] > 0)
    log("完成。生成数据：" + "，".join(f"{k} {v}" for k, v in seeder.stats.items()))
    log(f"有引用的回答 {cited} / {len(answered)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
