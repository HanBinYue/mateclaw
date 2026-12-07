# 企业人事助理

“企业人事助理”在 MateClaw 网页对话和钉钉单聊中办理年假、加班登记、出差申请和差旅补助报销。每类事项提供本人查询、草稿、确认三个工具，另有三项主管工具用于查本人待办、预览审批决定和确认审批。操作用语和预期结果见[四组功能演示验收手册](../archive/2026-11-26-四组功能演示验收.md)。

验收手册、盲测出题模板及评分脚本保存在演示工作区本地。该工作区的业务人员可按[手册中的盲测步骤](../archive/2026-11-26-四组功能演示验收.md#附件与制度例外盲测)出题、封存首答和评分。

## 本机账号与员工配置

1. 在测试团队通讯录核对成员的 **UserID** 及其本人对应的若依账号。可以先绑定一个人。杨一帆（原林安）对应 `demo_staff`，周岚对应 `demo_manager`。显示昵称不能作为绑定依据。
2. 杨一帆已完成绑定。若需在另一个环境配置，可在本机 PowerShell 执行下列命令，按隐藏提示输入杨一帆对应的钉钉 UserID。准备好第二位测试成员后，用 `--account demo_manager` 重复操作。

   ```powershell
   python -B D:\FontProject\demo-company\scripts\bind_dingtalk_leave.py --account demo_staff
   ```

3. 在已有 MateClaw 后端运行时执行下面的命令，在本机提示中输入 MateClaw `admin` 密码。脚本为现有「企业人事助理」开启网页会话，更新办理指令并核对十五项工具，将该演示网页账号绑定至若依的杨一帆。若依单独保存网页人事绑定和只读报表绑定。

   ```powershell
   python -B D:\FontProject\mateclaw\docs\demo-company-personal-leave\configure_agent.py
   ```

4. 看到网页人事绑定和十五项运行时工具核对完成后，让若依及 MateClaw 后端加载本次版本。在 MateClaw 网页用上述账号向「企业人事助理」发“有哪些出差申请等我审批？”。陈禾可以先用自己的若依网页账号提交一张出差单，按[网页申请和审批](../archive/2026-11-26-四组功能演示验收.md#在-mateclaw-网页申请和审批)核对结果。钉钉可用原单聊进行[单账号审批演示](../archive/2026-11-26-四组功能演示验收.md#用一个钉钉账号审批下属的新单)。

主管审批只读取当前审批人获指派的待办。核对审批摘要后独立回复“确认审批”；本人申请继续使用“确认提交”。

若依返回 401 时检查两端签名配置、时间、受众及渠道编号。返回 403 时检查 UserID 绑定、若依员工账号状态和对应事项的办理权限，例如 `company:trip:use`。MCP 卡片“测试连接”可验证工具发现。用户身份从真实钉钉私聊验证。

## 配置和范围

- MCP 连接用 Node.js 运行本目录的 `server.mjs`。依赖由 `pnpm-lock.yaml` 固定，换机时在本目录运行 `pnpm install --frozen-lockfile`。本机默认目标为 `http://127.0.0.1:18081`。
- MateClaw 按新 MCP 服务 ID 启用签名身份转发。若依用公钥校验签发方、受众、有效期、钉钉渠道类型及渠道编号，再将签名中的发送人映射到若依用户。身份签名配置保存在当前 Windows 用户的本地配置目录；公钥及映射由若依的 `.local/company.yml` 引用。更换组织或机器人时应重新核对渠道和成员绑定。
- 本机签名配置已将 `demo-company-personal-leave` 加入 `mateclaw.mcp.identity-forward.token.confirmation-audiences`。钉钉接收完整摘要后，同一员工下一条独立发送的“确认提交”会绑定该草稿。MateClaw 通过签名把内部编号传给对应连接器，若依在写入前再次检查员工、草稿和业务规则。
- 同一个钉钉应用按发送人建立独立会话。人事助理保留 `privateToolSession`，同时开启 `allowWebPrivateToolSession` 以接受已登录用户本人的网页会话。若依按 `company.hr.web-bindings` 查找当前用户的业务账号，再逐项核对办理或审批权限。网页与钉钉可查同一人的单据，各自在展示过摘要的原会话确认草稿。

## 网页经营报表

「企业经营分析员」供 MateClaw 登录用户查询若依员工构成与年度经营。两个报表工具随同一 MCP 连接发布，分析员只绑定这两项。「企业人事助理」仍绑定原有十五项人事工具。

本机先准备若依[报表名册及年度数据](../../../demo-company/sql/demo-reporting.sql)，然后运行 `python -B D:\FontProject\mateclaw\docs\demo-company-personal-leave\configure_reports.py`，在本机提示输入 MateClaw admin 密码。脚本从正常登录响应取得用户 ID，在若依本地报表配置中将其绑定到杨一帆。若依两个只读端点核验网页登录身份、绑定及报表查询权限，返回人员汇总或年度指标。聊天界面直接用工具结果绘制图表。操作及样例数值见[网页报表验收](../archive/2026-11-26-四组功能演示验收.md#在-mateclaw-网页对话中查看若依报表)。
