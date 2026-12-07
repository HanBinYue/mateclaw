"""MateClaw 只读决策报表 MCP。标准库 stdio，不向模型传递上游目录或明细。"""
from datetime import datetime
from http.client import HTTPConnection, HTTPException
import json
import math
import re
import sys


HOST, PORT = "172.16.201.81", 8085
PATH = "/mcp/decision-support-server"
PROTOCOL = "2025-03-26"
UPSTREAM = {
    "investment_report": ("get_idb-api_jczc_jygl_getShowFields", "apikey"),
    "safety_report": ("get_idb-api_jczc_aqzc_getShowFields", "apiKey"),
    "innovation_report": ("get_idb-api_jczc_kjcx_getShowFields", "apiKey"),
}
INNOVATION_SERIES = {
    # Each source subtotal is displayed in the table only.
    "patents": ("patentStructureList", "专利结构", "件",
                [("inventionPatent", "发明专利"), ("utilityModel", "实用新型"), ("designPatent", "外观设计")],
                ("patentSubtotal", "专利小计")),
    "awards": ("annualAwardsList", "科技奖励", "项",
               [("nationalLevel", "国家级"), ("provincialLevel", "省级")], ("totalAwards", "奖励总数")),
    "software": ("softwareCopyrightList", "软件著作权", "件", [("softwareCopyright", "软件著作权")], None),
    "standards": ("standardDistributionList", "标准分布", "项",
                  [("internationalStandard", "国际标准"), ("nationalStandard", "国家标准"),
                   ("enterpriseStandard", "企业标准"), ("industryStandard", "行业标准"),
                   ("localStandard", "地方标准"), ("groupStandard", "团体标准")], ("subtotal", "标准小计")),
}
TOOLS = [
    {"name": "investment_report", "description": "读取项目投资指标卡及历年投资金额趋势。起止年份只筛选趋势。金额按来源数值显示，接口未注明币种及单位。",
     "inputSchema": {"type": "object", "additionalProperties": False, "properties": {
         "startYear": {"type": "integer", "minimum": 1000, "maximum": 9999, "description": "起始年份，含该年"},
         "endYear": {"type": "integer", "minimum": 1000, "maximum": 9999, "description": "截止年份，含该年"}}}},
    {"name": "safety_report", "description": "读取安全隐患或安全培训统计。隐患含整改指标、月度、等级和类型分布；培训含课程数、课时和课程分类。数据来自当前报表快照。",
     "inputSchema": {"type": "object", "additionalProperties": False, "properties": {
         "topic": {"type": "string", "enum": ["hazards", "training", "all"], "default": "all",
                   "description": "hazards 安全隐患，training 安全培训，all 两者"}}}},
    {"name": "innovation_report", "description": "读取科技创新大屏的年度专利、科技奖励、软件著作权和标准汇总，生成分类图及逐年数据表。",
     "inputSchema": {"type": "object", "additionalProperties": False, "properties": {
         "topic": {"type": "string", "enum": [*INNOVATION_SERIES, "all"], "default": "patents",
                   "description": "patents 专利，awards 奖励，software 软件著作权，standards 标准，all 全部四类"}}}},
]


class ReportError(Exception):
    """Only constant, locally defined messages may cross the tool boundary."""


def require(condition, message="上游报表结构或统计值发生变化，本次未生成报表。"):
    if not condition:
        raise ReportError(message)


def dumps(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), allow_nan=False)


def rpc(connection, method, params, request_id=None):
    message = {"jsonrpc": "2.0", "method": method, "params": params}
    if request_id is not None:
        message["id"] = request_id
    headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream"}
    if method != "initialize":
        headers["MCP-Protocol-Version"] = PROTOCOL
    connection.request("POST", PATH, body=dumps(message).encode("utf-8"), headers=headers)
    response = connection.getresponse()
    require(response.status not in (401, 403), "上游拒绝访问，请核对决策支撑系统的接口授权。")
    require(200 <= response.status < 300, "决策支撑 MCP 服务返回失败状态。")
    body = response.read(2_000_001)
    require(len(body) <= 2_000_000, "上游响应超出完整读取范围，本次未生成报表。")
    if request_id is None:
        return
    envelope = json.loads(body)
    require(envelope.get("id") == request_id and isinstance(envelope.get("result"), dict),
            "上游 MCP 未返回对应请求的结果。")
    return envelope["result"]


def snapshot(result):
    require(not result.get("isError"), "上游业务查询失败，请核对决策支撑系统的接口授权和运行状态。")
    # The upstream gateway wraps its business response in Markdown alongside diagnostics.
    # Only parse the business envelope. Never forward the Markdown or the raw snapshot.
    candidates = []
    for chunk in result.get("content", []):
        if chunk.get("type") != "text":
            continue
        for line in chunk["text"].split("\n"):
            if not line.lstrip().startswith("{"):
                continue
            try:
                item = json.loads(line)
            except ValueError:
                continue
            if isinstance(item, dict) and "success" in item and "data" in item:
                candidates.append(item)
    require(len(candidates) == 1, "上游未返回唯一、完整的业务报表。")
    data = candidates[0]
    require(data["success"] is True, "决策支撑系统未生成本次报表。")
    rows = data["data"]
    require(isinstance(rows, list) and type(data.get("total")) is int and data["total"] == len(rows),
            "上游报表可能被分页或截断，本次未生成报表。")
    require(len(rows) <= 1, "上游返回多个快照，无法确定本次报表的统计范围。")
    if rows:
        require(isinstance(rows[0], dict))
        return rows[0]
    return None


def section(row, key, kind):
    value = row[key]
    if isinstance(value, str):
        # Some upstream descriptions in the ignored item lists contain literal newlines.
        value = json.loads(value, strict=False)
    require(isinstance(value, kind))
    return value


def numeric(row, key):
    value = row[key]
    if value is not None:
        require(type(value) in (int, float) and math.isfinite(value))
    return value


def series_rows(rows, label_field, value_field):
    require(isinstance(rows, list) and len(rows) <= 200,
            "上游分组缺失或超出展示范围，本次未生成报表。")
    values = []
    seen = set()
    for row in rows:
        label = row[label_field]
        require(isinstance(label, str) and 0 < len(label) <= 80 and label.isprintable() and label not in seen)
        seen.add(label)
        values.append({"label": label, "value": numeric(row, value_field)})
    return values


def table(title, headings, rows):
    return {"type": "table", "title": title, "data": {
        "columns": [{"key": key, "label": label} for key, label in headings], "rows": rows}}


def chart(title, rows, axis, kind="bar"):
    return {"type": "echarts", "title": title, "data": {
        "tooltip": {"trigger": "axis"}, "grid": {"containLabel": True},
        "xAxis": {"type": "category", "data": [row["label"] for row in rows]},
        "yAxis": {"type": "value", "name": axis},
        "series": [{"name": axis, "type": kind, "data": [row["value"] for row in rows]}]}}


def metrics(card, fields):
    return {label: numeric(card, key) for key, label in fields}


def investment(data, args, summary, blocks):
    card = section(data, "metricCard", dict)
    summary["当前指标卡（不随趋势年份筛选）"] = metrics(card, [
        ("inConstructionProjectCount", "在建项目数"), ("inConstructionInvestmentAmount", "在建项目投资金额"),
        ("annualNewInvestmentAmount", "年度新增投资金额")])
    source = section(data, "investmentTrend", list)
    rows = series_rows(source, "year", "investmentAmount")
    for row, original in zip(rows, source):
        require(re.fullmatch(r"[0-9]{4}", row["label"]))
        row["yoy"] = numeric(original, "yearOnYearRate")
    rows = sorted((row for row in rows if args.get("startYear", 1000) <= int(row["label"]) <= args.get("endYear", 9999)),
                  key=lambda row: row["label"])
    summary["口径"] = "金额单位、币种及快照日期未提供。同比为接口返回的原值。空值表示未提供。"
    summary["年度趋势"] = [{"年度": r["label"], "投资金额": r["value"], "同比原值": r["yoy"]} for r in rows]
    if rows:
        blocks.extend([chart("历年项目投资金额（来源未注明单位）", rows, "投资金额", "line"),
                       table("年度投资趋势", [("label", "年度"), ("value", "投资金额（未注明单位）"), ("yoy", "同比原值")], rows)])


def safety(data, args, summary, blocks):
    topic = args.get("topic", "all")
    if topic in ("hazards", "all"):
        hazards = section(data, "hazardRectify", dict)
        summary["隐患指标"] = metrics(section(hazards, "metricCard", dict), [
            ("hazardTotal", "隐患总数"), ("hazardFixedCount", "已整改隐患数"),
            ("hazardFixRate", "隐患整改率（%）"), ("hazardOverdueCount", "逾期隐患数")])
        months = series_rows(hazards["monthlyTrend"], "month", "hazardCount")
        require(all(re.fullmatch(r"[0-9]{4}-(?:0[1-9]|1[0-2])", m["label"]) for m in months))
        months.sort(key=lambda m: m["label"])
        groups = series_rows(hazards["hazardTypeDistribution"], "typeName", "itemCount")
        levels = series_rows(hazards["hazardLevelDistribution"], "levelName", "itemCount")
        summary["月度隐患数"] = {r["label"]: r["value"] for r in months}
        summary["按类型统计隐患数"] = {r["label"]: r["value"] for r in groups}
        summary["按等级统计隐患数"] = {r["label"]: r["value"] for r in levels}
        summary["月度口径"] = "仅列接口返回的月份，缺失月份无法推断为零。"
        if months:
            blocks.extend([chart("月度隐患数（仅已返回月份）", months, "隐患数（项）"),
                           table("月度隐患", [("label", "月份"), ("value", "隐患数")], months)])
        if groups:
            blocks.append(chart("隐患类型分布", groups, "隐患数（项）"))
        if levels:
            blocks.append(chart("隐患等级分布", levels, "隐患数（项）"))
    if topic in ("training", "all"):
        training = section(data, "safetyTraining", dict)
        summary["培训课程指标"] = metrics(section(training, "metricCard", dict), [
            ("courseTotal", "课程总数"), ("coursePublishedCount", "已发布课程数"),
            ("courseCategoryCount", "课程类别总数"), ("courseTotalHours", "总课时")])
        groups = series_rows(training["courseCategoryDistribution"], "categoryName", "itemCount")
        summary["各类别课程数（来源返回的分组）"] = {r["label"]: r["value"] for r in groups}
        if groups:
            blocks.extend([chart("各类别课程数", groups, "课程数（门）"),
                           table("课程分类", [("label", "课程类别"), ("value", "课程数")], groups)])


def innovation(data, args, summary, blocks):
    topic = args.get("topic", "patents")
    for key, (source, title, unit, series, subtotal) in INNOVATION_SERIES.items():
        if topic not in ("all", key):
            continue
        items = section(data, source, list)
        require(len(items) <= 200, "科技创新报表超出完整展示范围。")
        fields = series + ([subtotal] if subtotal else [])
        rows = []
        for item in items:
            year = item["year"]
            require(isinstance(year, str) and re.fullmatch(r"[0-9]{4}(?:年(?:以前)?)?", year),
                    "科技创新报表的年份口径发生变化。")
            rows.append({"期间": year, **metrics(item, fields)})
        rows.sort(key=lambda row: (int(row["期间"][:4]), not row["期间"].endswith("以前")))
        years = [row["期间"] for row in rows]
        require(len(set(years)) == len(years), "科技创新报表同一年度含多条记录，请核对统计范围。")
        summary[f"{title}（{unit}）"] = rows
        if not rows:
            continue
        columns = ["期间", *(label for _, label in fields)]
        chart_series = [{"name": label, "type": "bar", "stack": title, "data": [row[label] for row in rows]}
                        for _, label in series]
        blocks.append({"type": "echarts", "title": "历年" + title, "data": {
            "legend": {"type": "scroll"}, "grid": {"containLabel": True},
            "xAxis": {"type": "category", "data": years}, "yAxis": {"type": "value", "name": unit},
            "series": chart_series}})
        blocks.append(table(f"{title}（{unit}）", [(label, label) for label in columns], rows))
    summary["口径"] = "保留来源期间。“某年以前”属于历史汇总区间，单列展示。合计栏沿用来源值。空值或缺少的年份表示接口未提供。"


def report(name, args):
    require(name in UPSTREAM and isinstance(args, dict), "报表工具或参数不正确。")
    if name == "investment_report":
        require(args.keys() <= {"startYear", "endYear"} and
                all(type(y) is int and 1000 <= y <= 9999 for y in args.values()) and
                args.get("startYear", 1000) <= args.get("endYear", 9999), "请提供有效的起止年份。")
    elif name == "safety_report":
        require(args.keys() <= {"topic"} and args.get("topic", "all") in ("hazards", "training", "all"),
                "安环主题可以选 hazards、training 或 all。")
    else:
        require(args.keys() <= {"topic"} and args.get("topic", "patents") in (*INNOVATION_SERIES, "all"),
                "科技创新主题可以选 patents、awards、software、standards 或 all。")
    tool, auth_field = UPSTREAM[name]
    connection = HTTPConnection(HOST, PORT, timeout=40)
    try:
        negotiated = rpc(connection, "initialize", {"protocolVersion": PROTOCOL, "capabilities": {},
                         "clientInfo": {"name": "mateclaw-decision-reports", "version": "1.0"}}, 1)
        require(negotiated.get("protocolVersion") == PROTOCOL, "上游 MCP 协议版本发生变化。")
        rpc(connection, "notifications/initialized", {})
        catalog = rpc(connection, "tools/list", {}, 2)
        matches = [item for item in catalog["tools"] if item.get("name") == tool]
        require(len(matches) == 1, "上游未发布对应的业务工具。")
        credential = matches[0]["inputSchema"]["properties"][auth_field]["description"]
        require(isinstance(credential, str) and re.fullmatch(r"[0-9a-f]{32}", credential),
                "上游接口的认证方式已变更，请核对决策支撑连接。")
        data = snapshot(rpc(connection, "tools/call", {"name": tool, "arguments": {auth_field: credential}}, 3))
    finally:
        connection.close()
    summary = {"来源": "决策支撑系统", "查询时间": datetime.now().astimezone().isoformat(timespec="seconds"),
               "快照日期": "接口未提供"}
    blocks = []
    if data is None:
        summary["状态"] = "本次查询未返回报表快照。"
    elif name == "investment_report":
        investment(data, args, summary, blocks)
    elif name == "safety_report":
        safety(data, args, summary, blocks)
    else:
        innovation(data, args, summary, blocks)
    result = {"content": [{"type": "text", "text": dumps(summary)}]}
    if blocks:
        result["structuredContent"] = {"mateclawUi": {"version": 1, "blocks": blocks}}
    require(credential not in dumps(result), "上游返回了无效的报表标签。")
    return result


def dispatch(method, params):
    if method == "initialize":
        version = params.get("protocolVersion")
        return {"protocolVersion": version if version in ("2024-11-05", PROTOCOL, "2025-06-18", "2025-11-25") else "2025-06-18",
                "capabilities": {"tools": {}}, "serverInfo": {"name": "decision-support-reports", "version": "1.0"}}
    if method == "ping":
        return {}
    if method == "tools/list":
        return {"tools": TOOLS}
    if method == "tools/call":
        try:
            return report(params.get("name"), params.get("arguments", {}))
        except ReportError as exc:
            message = str(exc)
        except (OSError, HTTPException):
            message = "无法连接决策支撑系统，请核对内网连接和服务状态。"
        except (KeyError, TypeError, AttributeError, ValueError, OverflowError):
            message = "上游报表数据格式发生变化，本次未生成报表。"
        return {"isError": True, "content": [{"type": "text", "text": message}]}
    raise LookupError


def main():
    for line in sys.stdin.buffer:
        request_id = None
        try:
            message = json.loads(line)
            if "id" not in message:
                continue
            request_id = message["id"]
            result = dispatch(message["method"], message.get("params", {}))
            response = {"result": result}
        except LookupError:
            response = {"error": {"code": -32601, "message": "不支持此方法。"}}
        except Exception:
            response = {"error": {"code": -32603, "message": "报表连接器未完成请求。"}}
        response.update({"jsonrpc": "2.0", "id": request_id})
        sys.stdout.buffer.write((dumps(response) + "\n").encode("utf-8"))
        sys.stdout.buffer.flush()


if __name__ == "__main__":
    main()
