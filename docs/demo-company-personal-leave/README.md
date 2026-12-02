# 钉钉按员工身份查询本人假单

同一名“企业人事助理”接收钉钉私聊。用户可以说“查一下我提交的假单”。本阶段只接入若依的本人年假记录查询。

## 在这台电脑上验收

1. 在测试团队通讯录核对成员的 **UserID** 及其本人对应的若依账号。可以先绑定一个人。林安对应 `demo_staff`，周岚对应 `demo_manager`。显示昵称不能作为绑定依据。
2. 在本机 PowerShell 执行下列命令，按隐藏提示输入林安对应的钉钉 UserID。准备好第二位测试成员后，用 `--account demo_manager` 重复操作。脚本更新若依现有的本地配置，遇到冲突映射会停止。

   ```powershell
   python -B D:\FontProject\demo-company\scripts\bind_dingtalk_leave.py --account demo_staff
   ```

3. 由本机操作者按原方式启动新版若依和 MateClaw 后端。两端工作目录分别使用 `D:\FontProject\demo-company`、`D:\FontProject\mateclaw`，让 Spring 加载各自的本地配置。若依已在运行时，新增绑定后重新启动若依以加载映射。MateClaw 渠道页应只有一条启用的该钉钉机器人，新 MCP 连接 `demo-company-personal-leave` 应发现一个工具 `my_leave_records`。
4. 两个账号从各自手机**私聊同一个机器人**并查询本人假单，每人对照自己在若依网页“本人假单”里看到的单号和状态。两人交替发送一次。未绑定成员在渠道允许私聊的前提下应收到绑定或权限提示。群聊不提供个人查询。

若依返回 401 时检查两端签名配置、时间、受众及渠道编号。返回 403 时检查 UserID 绑定、若依员工账号状态和 `company:leave:use` 权限。MCP 卡片“测试连接”可验证工具发现，用户身份需要从真实钉钉私聊验证。

## 配置和范围

- MCP 连接用 Node.js 运行本目录的 `server.mjs`。依赖由 `pnpm-lock.yaml` 固定，换机时在本目录运行 `pnpm install --frozen-lockfile`。工具只接受运行时注入的短期签名凭证，调用若依固定的 `GET /company/integration/dingtalk/leave/mine`。本机默认目标为 `http://127.0.0.1:18081`。
- MateClaw 按新 MCP 服务 ID 启用签名身份转发。若依用公钥校验签发方、受众、有效期、钉钉渠道类型及渠道编号，再将签名中的发送人映射到若依用户。身份签名配置保存在当前 Windows 用户的本地配置目录；公钥及映射由若依的 `.local/company.yml` 引用。更换组织或机器人时应重新核对渠道和成员绑定。
- 本机将同一个钉钉应用切换到新的 MateClaw 渠道记录，让按发送人建立的私聊会话使用新的历史。原固定员工渠道停用，历史保留。当前员工只绑定本人假单查询，开启 `runtimeConfig.privateToolSession`。该模式只接受钉钉 Stream 的成员单聊，从网页聊天或定时任务调用该员工会被拒绝。年假提交、加班、出差和审批留到多用户写入阶段。
