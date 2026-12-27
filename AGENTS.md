# Android Project Instructions

- 本目录是独立的 Android 构建根；允许跨仓库只读查阅 Amber 其他平台仓库以对齐功能与协议，但不得跨目录修改、构建或提交其他仓库的文件。
- UI、ViewModel、Room、WorkManager、Keystore、Compose 和 Android DI 留在本项目。
- 状态问题沿 `UI gate -> domain owner/CAS -> durable persistence` 核对，不用 UI 文案代替生产接线。
- 修改 Novel 时优先跑定点 JVM 测试，再按风险扩大到 app compile/assemble。
- Android 修改完成后，默认构建对应 APK、安装到已连接的真机并启动运行验证；若无可用真机或安装、启动失败，明确说明未完成的验证及原因。
- 只把稳定、平台无关且已有两端消费者的能力提议迁往版本化的 AmberAgent Core 制品；本仓 `core/` 仍是 Android 平台实现。
- 不把 iOS 过渡实现当作 Android 已验证行为；跨端契约任务必须分别给出两端证据。
- `origin` 指向 `soul99soul-glitch/AmberAgent`，主干为 `main`，没有 `master` 分支。经用户明确要求，可直接推送到 `origin/main`。严禁未授权推送或强推。
- 修改 Android 用户可见功能、默认参数或超时阈值、设置入口、跨端行为差异时，必须同步更新单源手册 `amber-macos/docs/skills/amber-manual/` 的 Android 说明，执行单源仓脚本 `scripts/sync_amber_manual.sh` 刷新本仓 `app/src/main/assets/builtin-skills/amber-manual/`。跨仓写入由单源仓负责人执行，本仓核对同步结果。
