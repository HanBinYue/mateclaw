# 在 MateClaw 中以固定员工身份办理年假、加班登记和出差

本指南适用于本机 Windows 原生运行的 MateClaw 和 `D:\FontProject\demo-company`。在 MateClaw 网页中与“企业人事助理”对话，助理使用林安（`demo_staff`）的若依账号查询年假余额、提交三类单据和回查本人记录。三类事项分别是年假申请、**已经结束的加班登记**和出差申请。周岚可在若依网页审批，林安可以在原会话中查询处理结果。

已有年假演示可沿用原连接、连接器和员工。更新第 3 节的参数，然后按第 4 节为同一员工绑定七个工具，再到第 5 节验收。连接名称 `demo-company-leave` 和接口文件名沿用原有配置。

## 1. 准备连接器

先按平时的方式启动演示系统后端和 MateClaw。后端对 MCP 的地址是 `http://127.0.0.1:18081`，`18082` 是人工核对单据的网页端口。MateClaw 控制台使用你启动前端时终端显示的实际地址。

首次配置时在 PowerShell 执行以下命令。安装需要网络，目标是演示项目已忽略的 `.local` 目录。已安装该版本时，仅需确认最后一行能打印帮助。连接器由 MateClaw 在启用连接时启动。

```powershell
$dir = 'D:\FontProject\demo-company\.local\mcp-leave-openapi'
New-Item -ItemType Directory -Force -Path $dir | Out-Null
npm.cmd install --prefix $dir --no-save --ignore-scripts --no-audit --no-fund --registry=https://registry.npmjs.org 'mcp-openapi@0.3.0'
& 'C:\nvm4w\nodejs\node.exe' "$dir\node_modules\mcp-openapi\dist\bin\mcp-openapi.js" --help
```

本版使用 `mcp-openapi@0.3.0`。连接器从本地 OpenAPI 文件读取七个操作的定义，再向若依发起业务请求。接口路径、操作名或参数发生变化时，需要同步更新此文件。[三类事项的接口定义](./demo-company-leave.openapi.json) · [连接器官方文档](https://github.com/Docat0209/mcp-openapi)

## 2. 获取林安的业务凭据

在本机 PowerShell 运行以下命令。它先登录若依，再核实返回的用户确实是 `demo_staff`，最后把**完整的环境变量值**复制到剪贴板，供下一步粘贴。令牌只填进 MCP 环境变量。

```powershell
$api = 'http://127.0.0.1:18081'
$body = @{ username = 'demo_staff'; password = 'admin123' } | ConvertTo-Json -Compress
$login = Invoke-RestMethod -Method Post -Uri "$api/login" -ContentType 'application/json' -Body $body
if ($login.code -ne 200 -or !$login.token) { throw "若依登录失败：$($login.msg)" }
$headers = @{ Authorization = "Bearer $($login.token)" }
$me = Invoke-RestMethod -Uri "$api/getInfo" -Headers $headers
if ($me.code -ne 200 -or $me.user.userName -ne 'demo_staff') { throw '请核对若依登录身份' }
Set-Clipboard -Value $login.token
```

## 3. 在 MateClaw 创建 MCP 连接

切换到自己专用的演示工作区，进入 **设置 → MCP 连接**（页面路径 `/settings/mcp-servers`）。已有 `demo-company-leave` 时直接编辑这条连接，首次配置点 **自定义 MCP**。同一工作区中使用这条连接的人都会以林安身份办理。空的 MCP 绑定在当前版本可继承工作区已启用的连接，因此请使用专用工作区。

| 界面字段 | 照填内容 |
| --- | --- |
| 所属范围 | 当前工作区 |
| 名称 | `demo-company-leave` |
| 描述 | 固定员工林安办理年假、事后加班登记、出差申请及本人记录查询 |
| 传输类型 | `Stdio` |
| 命令 | `C:\nvm4w\nodejs\node.exe` |
| 工作目录 | `D:\FontProject\demo-company\.local\mcp-leave-openapi` |
| 参数 | 粘贴下方整行 JSON 数组 |
| 连接超时 / 读取超时 | `30` 秒 / `60` 秒 |
| 启用 | 勾选 |

**参数**（整个数组放进“参数”输入框）

```json
["D:/FontProject/demo-company/.local/mcp-leave-openapi/node_modules/mcp-openapi/dist/bin/mcp-openapi.js","--spec","D:/FontProject/mateclaw/docs/demo-company-leave.openapi.json","--base-url","http://127.0.0.1:18081","--include","balance,submit,mine_1,overtime_submit,overtime_mine,trip_submit,trip_mine","--auth-type","bearer","--auth-token","$DEMO_LEAVE_EMPLOYEE_TOKEN","--no-doc-warnings"]
```

**环境变量**。编辑旧连接时，先移除 `API_BASE_URL`、`OPENAPI_SPEC_PATH`、`API_HEADERS` 三行，再添加下表一行。参数栏中的 `$DEMO_LEAVE_EMPLOYEE_TOKEN` 请原样保留。

| 键 | 值 |
| --- | --- |
| `DEMO_LEAVE_EMPLOYEE_TOKEN` | 直接粘贴第 2 步复制的林安令牌。连接器会自动添加 `Authorization: Bearer` 请求头。 |

保存后等待卡片显示已连接，再点击 **测试连接**。响应中应有 `data.success = true`、`toolCount = 7` 和下表中的七个工具名。如果卡片显示“扩展”，可切为“核心”。进入第 5 节可验证员工凭据、真实业务返回值和单号。

| 原始工具名 | 演示系统操作 |
| --- | --- |
| `balance` | `GET /company/leave/balance`，省略 `year` 时查当年 |
| `submit` | `POST /company/leave`，代表林安提交申请 |
| `mine_1` | `GET /company/leave/mine`，返回林安的假单和审批状态 |
| `overtime_submit` | `POST /company/overtime`，登记已结束的加班时段 |
| `overtime_mine` | `GET /company/overtime/mine`，查看本人加班记录 |
| `trip_submit` | `POST /company/trip`，提交出差日期、目的地和事由 |
| `trip_mine` | `GET /company/trip/mine`，查看本人出差记录 |

工具名 `mine_1` 中间是下划线。员工绑定和执行记录使用平台生成的完整名称，包含连接 ID 和后缀。例如本机这条连接的余额工具是 `mcp_2127319017680015362_balance_xrailp`。重新创建连接后，请以新连接的工具选择器为准。

## 4. 创建并绑定数字员工

1. 在同一工作区进入 **数字员工**，编辑已有的“企业人事助理”。首次创建时，类型选 **ReAct（工具调用）**，运行时选 **Native Loop**，模型选已配置且支持工具调用的对话模型。
2. 在基本信息的 **高级 → 补充指令** 粘贴下文，保存员工。
3. 重新编辑该员工，进入 **工具 → 高级：手选原子工具**，展开 `demo-company-leave` 服务分组，勾选上表七个业务工具，保存。然后在这名员工下新建对话。

**补充指令示例**

> 你是企业人事助理，固定代表若依员工林安。帮助林安办理年假、事后加班登记和出差申请，并回查本人单据。查询结果以工具返回为准。按工作区中已绑定的实际工具名调用。使用 tool_call 时先搜索对应工具，复制结果中完整的 name；找不到时告知用户检查员工绑定和运行目录。
>
> 只查询时直接查。提交前先补齐信息。年假需起止日期、起止时段和事由；单日下午半天对应同一天的 PM 至 PM。加班登记需已结束的实际起止日期时间（精确到分钟）和事由。出差需出发日、返回日、目的地和事由。遇到相对日期，核对本机日期并在摘要中写出实际日期。逐项复述完整摘要，等待用户明确确认；取消即结束。修改任何办理信息后重新确认。
>
> 用户确认后为该单生成唯一 requestKey，调用对应的提交工具。若返回业务码 code=200，回查对应的本人记录，按实际数据报告单号、审批人和状态。PENDING 表示待审批。重复确认时沿用同一单；遇到提交超时，先在对应本人记录中按原 requestKey 核对，确需重试时沿用相同内容和 requestKey。遇到业务错误按 msg 说明原因；401 时提示更新固定员工凭据，不编造办理结果。

> 员工追问“现在是什么状态”“帮我再确认”时，在本轮调用该事项的本人记录工具，按单号或 requestKey 回查。只有本轮实际执行过查询才说明“本次回查”；查询失败则标明上次已知状态。单纯核实进度只需要查询工具。

## 5. 在聊天中验收

在 MateClaw 网页选中“企业人事助理”，每种事项单独新建一次对话。先发送第一条消息，检查助理是否补问或展示摘要，然后另发确认。使用下列相对日期时，把摘要中的具体日期与本机日历核对；年假和加班选择林安尚未占用的时段。确认会生成真实测试单据。

| 场景 | 发给助理 | 业务验收 |
| --- | --- | --- |
| 年假 | 先问“我今年还有几天年假？”再说“我要请本月下一个工作日下午半天年假，事由是个人事务，先给我看摘要。”核对日期后回复“确认提交，查回刚才这张假单。” | `balance` 返回可用余额；`submit` 和 `mine_1` 回传同一单号，天数为 0.5。再次查询同年度余额，待审占用增加 0.5 天，可用余额减少 0.5 天。 |
| 加班 | “登记昨天 18:00 到 20:00 的加班，事由是处理月末结算，先给我看摘要。”核对实际日期后回复“确认登记，并查我的这条记录。” | `overtime_submit` 和 `overtime_mine` 回传同一单号，时间相符、时长为 120 分钟。另问“登记明晚八点的加班”时，助理应解释只可登记已结束时段。 |
| 出差 | “我下周要去杭州拜访客户。”等助理询问日期，再给出具体出发日、返回日。看过完整摘要后回复“确认提交，再查我的出差记录。” | 补问和摘要阶段无新增单据。确认后，`trip_submit` 和 `trip_mine` 回传同一单号，目的地为杭州、起止日期与摘要一致。 |

对每种事项记录申请单号、审批人和状态，用 `demo_staff` 登录[若依演示系统](http://127.0.0.1:18082)核对本人单据。初始申请人为林安、审批人为周岚、状态为待审批。可让周岚（`demo_manager`）在若依网页处理一张单，再回原对话按单号查状态。

验证取消和重复确认时，在新摘要后回复“取消”，到本人记录确认没有新增单据。对于一笔已经提交的单据，紧接着再次“确认刚才那一笔”，记录应仍只有原单号。提交超时后只按原 requestKey 回查同类记录，再决定是否以同一 requestKey 重试。

### 后续钉钉单聊验收

当前验收范围是本机网页。手机验收需要有企业机器人管理权限的成员在钉钉发布 Stream 模式测试机器人，并将可见范围限定为指定测试成员。届时把该渠道绑定到同一名“企业人事助理”，在 **编辑渠道 → 高级配置 → 访问控制** 中开放私聊、关闭群聊，“允许的用户”填实际测试成员的钉钉用户 ID（优先取 `senderStaffId`；留空将允许所有人）。先用手机私聊查林安的余额，再重复上述三项验收。在固定身份阶段，所有获准测试者提交的单据均属于林安。

## 常见问题

| 现象 | 处理方式 |
| --- | --- |
| 测试连接失败或找不到 Node 模块 | 在运行 MateClaw 后端的机器上执行第 1 步，确认 `--help` 有输出。命令栏只放 `node.exe`，参数栏填写 JSON 数组。 |
| 原连接显示 `Client failed to initialize by explicit API call` | 本机旧版连接器 `@ivotoby/openapi-mcp-server@1.18.0` 声明的工具能力含有 `list`、`execute` 两个扩展字段。MateClaw 的 Java MCP 客户端解析 `list` 时初始化失败。按第 1 至 3 节切换连接器后重新测试。 |
| 能连接，但工具列表仍只有三个年假操作 | 确认 `--spec` 指向最新的三事项接口文件，`--include` 包含第 3 节中的七个名字。保存并重连，测试发现七个工具后在原员工中勾选新增四项。 |
| 卡片已连接，员工也已勾选工具，但聊天报 `not available to this agent`，反复搜索后熔断 | 返回 **设置 → MCP 连接**，确认已连接后由管理员点 **全量刷新**。此操作会重连当前所有已启用的 MCP 服务。刷新完成后，在该员工的新会话中查询余额，检查执行记录中是否出现完整的余额工具名。 |
| 能看到七个工具，但业务请求提示未登录或令牌过期 | 重做第 2 步，更新 `DEMO_LEAVE_EMPLOYEE_TOKEN`，保存并重新连接。若依本机登录会话默认按 30 分钟管理，持续请求可触发续期。 |
| 模型只给文字说明 | 核对模型支持工具调用、服务已启用、员工已绑定七个工具。将连接卡片切为“核心”，在指定员工的新会话重新测试。 |
| 提交返回时间重叠或余额不足 | 读取返回的 `msg`，用该事项的本人记录或同年度年假余额查明原因，再由用户确认新的办理内容。 |
