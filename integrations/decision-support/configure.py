"""在本机 MateClaw 工作区 1 创建决策支撑报表连接和数字员工。"""
import getpass
from http.client import HTTPConnection
import json
from pathlib import Path
import sys
import time


HERE = Path(__file__).resolve().parent
SERVER = "decision-support-reports"
AGENT = "决策支撑报表分析员"
PREVIOUS_TOOLS = ("investment_report", "safety_report")
TOOLS = (*PREVIOUS_TOOLS, "innovation_report")
SERVER_DESCRIPTION = "决策支撑系统的项目投资、安环管理与科技创新报表"
AGENT_DESCRIPTION = "查询决策支撑系统的项目投资、安全隐患、安全培训与科技创新数据并制作图表。"
WORKSPACE = "1"
RUNTIME = {"isolatedToolContext": True}
REPORT_GUIDANCE = """保留来源给出的字段含义、统计期间、范围和单位。区分计划与完成、个数与金额、培训场次与人次。来源未给出的口径标为未提供。只依据本轮工具返回的记录和汇总给出数字，查询失败、无数据或仅取得部分数据时如实说明，不把缺失值当零。
工具返回的图表供网页展示，正文简述结论和口径，不重复绘图。用户指定另一种图形时用工具返回的数据生成 echarts JSON 代码块。只有实际取得、单位可比的数据才能组成同一序列，不推测同比、完成率或趋势。"""
PREVIOUS_PROMPT = """你负责用决策支撑系统的实时查询结果制作投资和安环报表。
项目投资金额用 {investment_report}，安全隐患或安全培训用 {safety_report}。按用户指定的期间、范围和主题查询。用户要求两类主题时分别取数。
""" + REPORT_GUIDANCE
PROMPT = """你负责用决策支撑系统的实时查询结果制作投资、安环与科技创新报表。
项目投资用 {investment_report}，安全隐患或安全培训用 {safety_report}，科技创新用 {innovation_report}。按用户指定的期间、范围和主题查询，跨主题时分别取数。
""" + REPORT_GUIDANCE


def call(method, path, token=None, body=None):
    headers = {"Content-Type": "application/json", "X-Workspace-Id": WORKSPACE}
    if token:
        headers["Authorization"] = "Bearer " + token
    http = HTTPConnection("127.0.0.1", 18088, timeout=45)
    try:
        http.request(method, "/api/v1" + path,
                     body=json.dumps(body).encode() if body is not None else None, headers=headers)
        response = http.getresponse()
        if response.status != 200:
            raise ValueError(f"MateClaw {method} {path} 返回 HTTP {response.status}。")
        result = json.loads(response.read())
        if result.get("code") != 200:
            raise ValueError(f"MateClaw {method} {path} 返回业务码 {result.get('code')}。")
        return result["data"]
    finally:
        http.close()


def named(rows, name):
    matches = [row for row in rows if row.get("name") == name]
    if len(matches) > 1:
        raise ValueError(f"发现多个同名配置「{name}」，请核对工作区。")
    return matches[0] if matches else None


def catalog_names(token, server_id, live):
    return {tool["rawName"]: tool["name"] for tool in call("GET", "/tools/available", token)
            if tool.get("source") == "mcp" and str(tool.get("providerId")) == str(server_id)
            and (not live or (tool.get("available") and not tool.get("stale")))}


def connect(token, row):
    script = HERE / "server.py"
    if not script.is_file():
        raise ValueError(f"缺少本机报表连接器 {script}。")
    args = ["-B", str(script)]
    servers = "/mcp/servers"
    created = row is None
    if created:
        row = call("POST", servers, token, {
            "name": SERVER, "description": SERVER_DESCRIPTION,
            "transport": "stdio", "command": sys.executable, "argsJson": json.dumps(args),
            "cwd": str(HERE), "enabled": True, "disclosureTier": "core",
            "connectTimeoutSeconds": 30, "readTimeoutSeconds": 90,
        })
    path = servers + "/" + str(row["id"])
    current = call("GET", path, token)
    if (str(current.get("workspaceId")) != WORKSPACE or current.get("name") != SERVER
            or current.get("transport") != "stdio" or not current.get("enabled")
            or Path(current.get("command") or "") != Path(sys.executable)
            or Path(current.get("cwd") or "") != HERE or json.loads(current.get("argsJson") or "[]") != args
            or json.loads(current.get("envJson") or "{}")):
        raise ValueError("同名连接的归属、启用状态或启动配置不符，请在 MCP 服务页核对。")
    refreshed = created  # Creation already enqueued the first connection.
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        current = call("GET", path, token)
        if current.get("lastStatus") == "connected":
            names = catalog_names(token, row["id"], live=True)
            if names.keys() == set(TOOLS) and current.get("toolCount") == len(TOOLS):
                return str(row["id"]), names
            if names.keys() - set(TOOLS):
                raise ValueError("连接公开了预期之外的工具，请先核对本机连接器。")
        if not refreshed and (current.get("lastStatus") in ("error", "disconnected")
                              or (current.get("lastStatus") == "connected"
                                  and current.get("toolCount") == len(PREVIOUS_TOOLS))):
            call("PUT", path, token, {"description": SERVER_DESCRIPTION})
            refreshed = True
        time.sleep(1)
    raise ValueError("MCP 未就绪或未发现三项报表工具，请核对本机 Python 和连接器路径。")


def inspect_agent(token, path, names):
    current = call("GET", path, token)
    prompts = {template.format(**names) for tools, template in ((PREVIOUS_TOOLS, PREVIOUS_PROMPT), (TOOLS, PROMPT))
               if all(tool in names for tool in tools)}
    if (current.get("name") != AGENT or str(current.get("workspaceId")) != WORKSPACE
            or current.get("workspaceBasePath") != SERVER
            or current.get("agentType") != "react" or current.get("runtimeType") != "native"
            or json.loads(current.get("runtimeConfig") or "{}").get("isolatedToolContext") is not True
            or current.get("systemPrompt") not in prompts
            or not all(current.get(key) for key in ("enabled", "skillsDisabled", "wikiDisabled"))):
        raise ValueError("同名员工的归属、能力或报表指令不符，请在员工页核对。")
    allowed = {name for raw, name in names.items() if raw in TOOLS}
    bound = call("GET", path + "/tools", token)
    if any(not tool.get("enabled") or tool["toolName"] not in allowed for tool in bound):
        raise ValueError("该员工已有不同的工具配置，请在员工页核对。")
    return current, {tool["toolName"] for tool in bound}


def configure(token):
    server = named(call("GET", "/mcp/servers", token), SERVER)
    target = named(call("GET", "/agents", token), AGENT)
    if target:
        if not server:
            raise ValueError("同名员工已存在但缺少原报表连接，请先核对工作区。")
        path = "/agents/" + str(target["id"])
        inspect_agent(token, path, catalog_names(token, server["id"], live=False))
    server_id, names = connect(token, server)
    prompt = PROMPT.format(**names)
    if not target:
        target = call("POST", "/agents", token, {
            "name": AGENT, "description": AGENT_DESCRIPTION,
            "workspaceBasePath": SERVER, "agentType": "react", "runtimeType": "native",
            "runtimeConfig": json.dumps(RUNTIME), "systemPrompt": prompt, "maxIterations": 12,
            "toolsDisabled": True, "skillsDisabled": True, "wikiDisabled": True,
        })
        path = "/agents/" + str(target["id"])
    current, bound = inspect_agent(token, path, names)
    # AgentEntity unconditionally writes these nullable columns on PUT.
    retained = {key: current.get(key) for key in ("workspaceBasePath", "runtimeConfig", "modelName", "primaryKbId")}
    expected = set(names.values())
    if current["systemPrompt"] != prompt:
        update = {**retained, "agentType": current["agentType"], "runtimeType": current["runtimeType"],
                  "enabled": current["enabled"], "systemPrompt": prompt}
        if current.get("description") == "查询决策支撑系统的项目投资、安全隐患与安全培训数据并制作图表。":
            update["description"] = AGENT_DESCRIPTION
        call("PUT", path, token, update)
    if current.get("toolsDisabled") or bound != expected:
        call("PUT", path + "/tools", token, [names[name] for name in TOOLS])
    installed = call("GET", path, token)
    if (set(call("GET", path + "/tools/runtime", token)) != expected or installed.get("toolsDisabled")
            or not installed.get("skillsDisabled") or not installed.get("wikiDisabled")
            or any(installed.get(key) != value for key, value in retained.items()) or installed.get("systemPrompt") != prompt):
        raise ValueError("员工运行时绑定或报表指令回读不符，请在本机员工页核对。")
    return server_id, str(target["id"])


def main():
    if not sys.stdin.isatty():
        raise ValueError("请在本机交互式 PowerShell 里运行。")
    password = getpass.getpass("本机 MateClaw admin 登录密码（输入不回显）：")
    auth = call("POST", "/auth/login", body={"username": "admin", "password": password})
    if auth.get("username") != "admin" or int(auth.get("id") or 0) <= 0:
        raise ValueError("未取得本机 MateClaw admin 身份。")
    server_id, agent_id = configure(auth["token"])
    print(f"已核对 MCP 连接 {server_id} 和「{AGENT}」{agent_id} 的三项报表工具。")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, TypeError, EOFError) as exc:
        sys.exit(f"决策支撑报表配置未完成：{exc}")
