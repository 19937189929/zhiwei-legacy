#!/usr/bin/env python3
"""端到端测试的固定夹具：开通两家测试企业，供 scripts/e2e_*.py 使用。

测试需要一个结构完全确定的组织（"研发负责人只能看到研发中心子树里的 4 个人"这类断言），
不能拿演示数据当测试数据——演示数据会随业务丰富而变化，测试断言也会跟着失效。
所以测试企业单独开通，和演示数据（scripts/seed_demo.py）互不干扰，也不会写进初始化脚本。

  acme     示例科技           组织：人力资源部、研发中心（前端组、后端组）、销售部
           账号：acme_admin 企业管理员、hr_lead / dev_lead 部门负责人、kb_owner 知识管理员、alice / bob 成员
           知识库：研发中心技术规范（部门共享）、员工手册（全公司）、我的前端笔记（alice 私有）
  partner  合作伙伴测试企业，管理员 partner_admin：用来验证跨企业隔离（数据、Agent 配置、模型服务互不可见）

全部通过公开接口创建，幂等，可以重复执行。密码统一 Demo@123456。

用法：python scripts/e2e_fixture.py [--base http://127.0.0.1:8090]
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from seed_demo import Api, Base, Person, Seeder, log  # noqa: E402
from _secrets import ADMIN_PASSWORD  # noqa: E402

ACME = {"code": "acme", "name": "示例科技有限公司", "contact": "王经理",
        "phone": "021-0000-0000", "admin": "acme_admin", "admin_nick": "王总（企业管理员）"}
ACME_DEPTS = [("人力资源部", None), ("研发中心", None), ("前端组", "研发中心"), ("后端组", "研发中心"), ("销售部", None)]
ACME_PEOPLE = [
    Person("hr_lead", "李娜（人力负责人）", "人力资源部", ["DEPT_MANAGER"], leader=True),
    Person("dev_lead", "张伟（研发负责人）", "研发中心", ["DEPT_MANAGER"], leader=True),
    Person("kb_owner", "陈静（知识管理员）", "研发中心", ["KNOWLEDGE_ADMIN"]),
    Person("alice", "Alice（前端工程师）", "前端组", ["MEMBER"]),
    Person("bob", "Bob（后端工程师）", "后端组", ["MEMBER"]),
]
ACME_BASES = [
    Base("研发中心技术规范", "dev_lead", "DEPT", "研发中心共享"),
    Base("员工手册", "kb_owner", "TENANT", "全公司共享"),
    Base("我的前端笔记", "alice", "PRIVATE", "个人笔记"),
]
PARTNER = {"code": "partner", "name": "合作伙伴测试企业", "contact": "测试",
           "phone": "000-0000-0000", "admin": "partner_admin", "admin_nick": "合作伙伴管理员"}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:8090")
    parser.add_argument("--admin-password", default=ADMIN_PASSWORD)
    args = parser.parse_args()
    api = Api(args.base)
    seeder = Seeder(api, args.admin_password)
    seeder.open_tenant(ACME)
    seeder.open_tenant(PARTNER)
    seeder.organization("acme", ACME["admin"], ACME_DEPTS, ACME_PEOPLE)
    seeder.knowledge("acme", ACME_BASES)
    log("测试夹具就绪：acme（示例科技）、partner（合作伙伴测试企业）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
