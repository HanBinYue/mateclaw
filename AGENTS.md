# Workspace Instructions

## Acceptance documentation

适用于每轮改动的验收文档和交付回复；输出前参考本节。

- 每轮改动结束后，关闭所有由模型创建的前端、后端、数据库等程序

- [四组功能演示验收手册](docs/archive/2026-11-26-四组功能演示验收.md)是本项目统一维护的验收文档。每轮新增或修订的验收操作直接写入该文件的对应场景，保留其他场景仍有效的操作。README 和旧验收入口直接链接这份手册。
- 改动说明只写本轮实际变化；验收指令给可直接使用的自然语言提示词、必要操作和简短预期结果。不要求用户补齐接口、字段协议或安全条款。
- 验收前提以用户已确认的实际状态为准，不能把“功能已实现/曾验收”当作“当前对象已创建/已绑定”。尚不存在的依赖须单独说明准备步骤，或将相关场景标为可选，不能混进默认提示词。
- 不附加“验证与边界”“本轮部署顺序”等章节。除下述库表变更提醒外，不默认输出 SQL、Nacos、环境变量、重启或部署命令。用户明确要求完整部署指引时，再单独按执行顺序提供。
- 本轮涉及数据库表、字段、索引或其他数据库迁移时，必须在当前验收文档“1 改动具体信息”开头醒目标注“验收前必须执行库表脚本”，不能只在正文中顺带提及。列明本轮脚本路径/链接、目标数据库及 schema、执行前提和必要顺序、简短用途及是否已由助手执行；目标位置不明确时须注明待确认，不能猜测。已确认成功执行同一版本时标明已执行，无需要求重复执行。交付回复也须简短提醒，不另增部署章节、不重复粘贴整份 SQL。
- 最终回复简洁说明结果并链接当前验收文档，不重复整份文档或历史信息。普通问答不强套文档标题结构。

## Information presentation

Applies to user interfaces, presentations (PPT), Word documents, Markdown, and other deliverables.

- Avoid unnecessary secondary labels and descriptions. Let the layout do the explaining.

## Frontend validation

- For changes under `ruoyi-cloud-plus-ui`, do not run `npm run build` or any `npm run build:*` command unless the user explicitly requests it.
- Prefer lightweight, targeted checks such as Vue SFC parsing/compilation, formatting checks, or checks scoped to the files changed.
- Temporary Vite validation servers must use an explicitly configured, isolated `cacheDir` outside the application's default `node_modules/.vite` cache. Never overwrite, clear, or force-rebuild the dependency cache used by a running user development server.

## Testing scope

- Keep validation proportional to the change. Prefer one or two lightweight checks that cover the changed path, and do not repeatedly run overlapping test suites after the same result has already been established.
- Reuse existing tests whenever possible. Do not create new test files, large generated fixtures, snapshots, test reports, or verification artifacts for routine changes.
- Add or expand automated tests only when the user explicitly requests them, or when a narrow test is necessary for high-risk security, concurrency, data-integrity, or confirmed regression behavior. Keep such tests minimal and colocated with the existing test suite.
- Do not generate standalone verification files unless they are required for a user-run acceptance process or explicitly requested by the user.

## Test process cleanup

- After each development iteration, stop all frontend and backend test processes started by the agent, including temporary development servers and their helper processes.
- Track the processes started during the iteration and verify their identity before stopping them. Do not stop pre-existing services or processes started by the user.

## Hashing prohibition

- Do not calculate or verify SHA-family hashes for files, code, requests, responses, drafts, deployment artifacts, or other data. Do not run commands such as `Get-FileHash -Algorithm SHA*`, `sha1sum`, `sha256sum`, or `sha512sum`.
- Do not introduce new SHA-based fingerprints, checksums, cache keys, integrity checks, comparison logic, or verification steps in generated code, scripts, documentation, or test cases.
- Existing repository SHA logic may be read when needed to understand surrounding code, but it must not be executed, extended, or used as part of the agent's validation workflow.

## Completion output

- After completing feature development, include one directly usable `git commit -m "..."` command in the final response by using Chinese. The command should be readable instead of obscure.

## Manual follow-up operations

- Database migrations are an exception: always include the prominent prerequisite notice specified above in acceptance documentation and a brief reminder in the delivery response. Do not execute database scripts merely because a notice is required. Otherwise, provide deployment instructions only when the user explicitly requests them and keep them separate from acceptance documentation. When requested, list every required manual operation separately, including SQL, Nacos configuration, environment variables, service restarts, and deployment steps.
- Present manual operations in their required execution order. For each operation, provide the exact command, SQL/configuration location or concrete action, followed by a plain-language explanation of its purpose and expected effect.
- Clearly identify prerequisites, environment-specific placeholders, and whether a restart or verification step is required. Never include real secrets in commands or configuration examples.
