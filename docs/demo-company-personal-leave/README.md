# 钉钉企业人事助理

“企业人事助理”通过同一个钉钉机器人办理年假、加班登记、出差申请和差旅补助报销。每类事项提供本人查询、草稿、确认三个工具。操作用语和预期结果见[四组功能演示验收手册](../archive/2026-11-26-四组功能演示验收.md)。

同目录的 `policy-review.mjs` 是独立的只读实验连接器。需要验证智能体自行阅读制度、核查表单时，参见验收手册的“制度预审实验”。[验收手册](../archive/2026-11-26-四组功能演示验收.md)

## 本机账号与员工配置

1. 在测试团队通讯录核对成员的 **UserID** 及其本人对应的若依账号。可以先绑定一个人。林安对应 `demo_staff`，周岚对应 `demo_manager`。显示昵称不能作为绑定依据。
2. 林安已完成绑定。若需在另一个环境配置，可在本机 PowerShell 执行下列命令，按隐藏提示输入林安对应的钉钉 UserID。准备好第二位测试成员后，用 `--account demo_manager` 重复操作。

   ```powershell
   python -B D:\FontProject\demo-company\scripts\bind_dingtalk_leave.py --account demo_staff
   ```

3. 在 IDEA 中重新编译并启动若依及 MateClaw 后端，让若依提供逐项制度依据、MateClaw 向钉钉发送对应的初审结果。两个项目工作目录分别为 `D:\FontProject\demo-company`、`D:\FontProject\mateclaw`。
4. 运行下列命令，使用本机 MateClaw 管理员登录。脚本检查现有演示连接、员工绑定、办理指令，并通过员工运行时使用的工具过滤逻辑核对十二项绑定。如果只保存了绑定而运行时缺少工具，脚本会列出缺失项。

   ```powershell
   python -B D:\FontProject\mateclaw\docs\demo-company-personal-leave\configure_agent.py
   ```

5. 看到“十二项绑定、十二个运行时工具及直接回复‘确认提交’的办理指令”后，在林安原来的钉钉单聊里生成一份草稿，核对摘要并单独发“确认提交”，再到若依核对对应单号。

若依返回 401 时检查两端签名配置、时间、受众及渠道编号。返回 403 时检查 UserID 绑定、若依员工账号状态和对应事项的办理权限，例如 `company:trip:use`。MCP 卡片“测试连接”可验证工具发现。用户身份从真实钉钉私聊验证。

## 配置和范围

- MCP 连接用 Node.js 运行本目录的 `server.mjs`。依赖由 `pnpm-lock.yaml` 固定，换机时在本目录运行 `pnpm install --frozen-lockfile`。本机默认目标为 `http://127.0.0.1:18081`。
- MateClaw 按新 MCP 服务 ID 启用签名身份转发。若依用公钥校验签发方、受众、有效期、钉钉渠道类型及渠道编号，再将签名中的发送人映射到若依用户。身份签名配置保存在当前 Windows 用户的本地配置目录；公钥及映射由若依的 `.local/company.yml` 引用。更换组织或机器人时应重新核对渠道和成员绑定。
- 本机签名配置已将 `demo-company-personal-leave` 加入 `mateclaw.mcp.identity-forward.token.confirmation-audiences`。钉钉接收完整摘要后，同一员工下一条独立发送的“确认提交”会绑定该草稿。MateClaw 通过签名把内部编号传给对应连接器，若依在写入前再次检查员工、草稿和业务规则。
- 同一个钉钉应用按发送人建立独立会话。原固定员工渠道停用，历史保留。员工启用 `runtimeConfig.privateToolSession`，仅供钉钉 Stream 成员单聊使用。
