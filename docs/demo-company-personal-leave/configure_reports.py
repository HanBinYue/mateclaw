"""在本机工作区 1 开通网页报表员工，并将登录人绑定到若依演示主管的只读报表入口。"""
import getpass
import json
from pathlib import Path
import sys
import time

from configure_agent import bind_web_user, call, SERVER, SERVER_ID, WORKSPACE


NAME = "企业经营分析员"
BASE = "demo-company-reports"
TOOLS = ("company_workforce_report", "company_operations_report")
PROMPT = """你负责生成若依的公司人员与年度经营报表。身份来自当前 MateClaw 网页登录。
查询人数、性别、年龄时使用 {company_workforce_report}。查询收入、成本、经营差额、产量和订单时使用 {company_operations_report}，按用户指定年份取数。综合问题两项分别查询。
每次依据本轮的真实数据回答，标明统计日期或所含年度、单位。经营差额是营业收入减经营成本。收入为零时差额率无法计算。没有记录的年份不得填零或编造。
工具已把图表和明细交给聊天界面，正文总结用户关心的数字；如需另外一种指定图形，再用合法的 echarts JSON 生成该图。权限不足或取数失败时直接说明。"""


def configure(token):
    server = call("GET", SERVER, token)
    if (server["name"] != "demo-company-personal-leave" or not server.get("enabled")
            or str(server["workspaceId"]) != WORKSPACE):
        raise ValueError("未找到本工作区已启用的若依演示连接。")
    if not set(TOOLS) <= {r["name"] for r in call("GET", SERVER + "/tools", token)}:
        call("PUT", SERVER, token, {})
    deadline = time.monotonic() + 45
    while True:
        names = {r["rawName"]: r["name"] for r in call("GET", "/tools/available", token)
                 if r.get("source") == "mcp" and str(r.get("providerId")) == SERVER_ID
                 and r.get("available") and not r.get("stale") and r.get("rawName") in TOOLS}
        if len(names) == len(TOOLS):
            break
        if time.monotonic() >= deadline:
            raise ValueError("若依 MCP 尚未发现两项报表工具，请检查当前连接的脚本路径与状态。")
        time.sleep(0.5)
    expected = set(names.values())
    prompt = PROMPT.format(**names)
    matches = [a for a in call("GET", "/agents", token) if a["name"] == NAME]
    if len(matches) > 1:
        raise ValueError("发现多个同名员工，请核对工作区。")
    if not matches:
        agent = call("POST", "/agents", token, {
            "name": NAME, "description": "查询若依员工统计、生产经营年度指标并绘图。",
            "agentType": "react", "runtimeType": "native", "workspaceBasePath": BASE,
            "runtimeConfig": json.dumps({"isolatedToolContext": True}), "systemPrompt": prompt,
            "skillsDisabled": True, "toolsDisabled": True, "wikiDisabled": True, "maxIterations": 12,
        })
    else:
        agent = matches[0]
    path = "/agents/" + str(agent["id"])
    current = call("GET", path, token)
    if (str(current["workspaceId"]) != WORKSPACE or current.get("workspaceBasePath") != BASE
            or json.loads(current.get("runtimeConfig") or "{}") != {"isolatedToolContext": True}
            or current.get("systemPrompt") != prompt or not current.get("enabled")
            or not current.get("skillsDisabled") or not current.get("wikiDisabled")):
        raise ValueError("同名员工已有其他配置，请在管理页核对，未覆盖。")
    bound = call("GET", path + "/tools", token)
    if any(not r.get("enabled") or r["toolName"] not in expected for r in bound):
        raise ValueError("该员工已有其他工具绑定，请在管理页核对，未覆盖。")
    if {r["toolName"] for r in bound} != expected or current.get("toolsDisabled"):
        call("PUT", path + "/tools", token, [names[k] for k in TOOLS])
    installed = call("GET", path, token)
    if (set(call("GET", path + "/tools/runtime", token)) != expected
            or json.loads(installed.get("runtimeConfig") or "{}") != {"isolatedToolContext": True}
            or installed.get("systemPrompt") != prompt or installed.get("toolsDisabled")):
        raise ValueError("运行时绑定、会话隔离或报表指令回读不符，请检查当前 MateClaw 版本。")


if __name__ == "__main__":
    try:
        config_path = Path(__file__).resolve().parents[3] / "demo-company" / ".local" / "company.yml"
        if not config_path.is_file():
            raise ValueError("未找到同一项目目录下若依的 .local/company.yml。")
        print("本机演示会将 MateClaw admin 绑定到杨一帆的若依报表查询权限。", flush=True)
        password = getpass.getpass("MateClaw admin 登录密码（输入不回显，按回车继续）：")
        auth = call("POST", "/auth/login", body={"username": "admin", "password": password})
        if auth.get("username") != "admin" or int(auth["id"]) <= 0:
            raise ValueError("未取得预期的本机登录账号。")
        configure(auth["token"])
        bind_web_user(config_path, int(auth["id"]), "reports")
        print("已核对企业经营分析员的两项工具及网页账号的若依映射。若依在加载本机配置后生效。")
    except (OSError, ValueError, TypeError, KeyError, EOFError) as exc:
        sys.exit(f"报表配置未完成：{exc}")
