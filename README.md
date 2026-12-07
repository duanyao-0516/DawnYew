# DawnYew

免费、完全离线的 Android 用途记账应用。Android 首发，Kotlin Multiplatform 共享账务规则与 Compose 界面；没有服务器、账号、广告或运行时网络权限。

支付宝自动扣款、银行与短信到账通知的离线去重与核对见[通知记账设计方案](docs/design/notification-booking.md)。

## 当前范围

当前工作区版本为 **0.1.22**。点击后小猫短暂隐去，让系统取得干净的截图。离线识别时，原位的小猫变为全不透明，旁边显示“识别中…”。核对、取消或识别结束后恢复点按。开启悬浮球且手机、账本均已解锁后，应用会提前加载离线识别模型。

识别时，应用先按字段和行位置区分实付、实收、优惠和商品标价，再单独核对资金状态。金额互相矛盾、待付款、退款中或仅付定金时，保留人工核对。已完成的门店订单会比对总价与支付方式中的金额，单独标明下单时间。先用后付页面支持跟踪订单、设置本地到期提醒、关联实际扣款和逐月查看待扣余额。[先用后付的记账口径](docs/design/deferred-payment.md)

普通悬浮球允许系统截图，账本与核对面板保留隐私保护。浮球核对面板用贴合文字行高的胶囊选择账本和分类。时间候选集中在一组，选中行深色显示。账单中的餐饮分类、商户或菜品可用于推荐分类。多个时间可点选，候选缺少的日期或时分秒按本机时间补齐，补入部分以琥珀色标明。悬浮球状态通知可单独划掉，在「我的 → 自动」可重新显示。两分钟内连续收到交易通知时，首次提醒，后续静默更新待核笔数。在「我的 → 自动 → 通知账单」可选择支付、银行或短信来源，离线核对扣款与到账，见[通知记账使用说明](docs/implementation/notification-booking.md)。在「我的 → 自动 → 悬浮球外观与操作」可预览和调整浮球半径、贴边展示比例、贴边不透明度、停靠位置以及截屏手势，也可开启沉浸全屏暂隐。普通页面缺少可信账单字段时，通过通知提示本次未记账。见[实现与验收记录](docs/implementation/2026-11-27-offline-floating-capture.md)。0.1.3 新增的离线 SBTI 测试见 [0.1.3 发布记录](docs/releases/0.1.3.md)。桌面图标与启动页沿用 [0.1.1 的树形 Logo](docs/releases/0.1.1.md)。此前功能和未完成项保留在[2026-10-24 开发交付说明](docs/implementation/2026-10-24-development-delivery.md)。

- 五栏导航：首页、账户、统计、更多、我的；首页10类和统计16类面板支持开关、长按拖动与持久化顺序，主页立即按配置显示。
- 完整月份与自定义日期区间、独立月份日历和每日净收支；分类、趋势、账本、账户历史等统计与流水下钻。
- 单页记账：金额、分类、账户、标签、内联备注和保存；点击金额切计算键盘，备注切系统文本键盘，金额右侧编辑日期/时间。
- 八类本地资金账户、转账、项目/商家/标签、借入/借出/报销、八种频率周期交易、分类预算与额度调配、四类存钱计划及愿望记录。
- 完整JSON与口令加密 `.dwybak` 备份、旧v1兼容、预览/原子恢复与保护副本；DawnYew CSV交换普通收入/支出，保留导入预览、重复/冲突处理与批次撤销。
- 离线截图可从悬浮球、系统截图、快捷设置、分享图片或相册发起。悬浮球可拖至左右任一侧，贴边后默认露出一半，可在外观设置中调整。默认点一下展开，再点一下截屏；点窗外或闲置 4 秒后会收回。可切换为单次点击截屏。默认通过悬浮面板或待核对通知确认。金额或方向不明确时需手动选择；修改面板后，原通知不能覆盖修改。
- 截图记账优先使用交易或支付时间。已完成的账单只有创建时间时，核对框会说明来源。读不全的日期和时间可对照原图补齐，完整到秒才能保存。
- 可单独开启高置信自动入账。仅当成功状态、带符号金额、人民币实付或到账金额和时间相互印证，且没有疑似重复时才尝试自动保存。日常记账结果通知可查看、修改、撤销。识别置信分数不能代表所有支付截图的正确率。
- 开启悬浮球后，下拉通知栏可暂停、恢复或关闭。「我的 → 自动」可添加树形标志的「截屏记账」下拉按钮。下拉按钮每次向系统请求单次截屏授权，小猫暂停或服务未连接时也可使用。两个入口使用同一套离线识别与账单核对流程。也可开启「后台保护」，复用同一张静默状态通知。设备重启解锁后由 Android 按已有无障碍授权重新绑定服务。系统锁屏、强行停止及厂商后台限制仍由手机控制。截图仅在内存处理，手机可全程断网。
- 小米超级岛使用本地通知协议。组内默认构建使用 Android 高重要性待核对提醒；正式上岛需要小米批准包名、签名和业务场景。取得接入资料后，通过 Gradle 属性 `dawnyewXiaomiAppId` 和 `dawnyewXiaomiReviewBusiness` 配置客户端，并在获准的小米设备验收。[小米官方接入说明](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2132)
- 本地应用锁、后台遮盖、系统强生物识别/锁屏凭据与静态桌面快捷组件；没有登录、会员或云同步入口。
- “更多 / 我的 → 工具箱 → MBTI 测试”接入 MyMBTI 93 题，五档作答后完全离线显示类型与八项原始得分；答案与结果仅保留在本进程。该题库非官方 Global 量表，设备验收状态见 [93 题验证记录](docs/implementation/2026-10-27-mbti93-verification.md)。
- 同级新增“SBTI 测试”：按 [UnluckyNinja/SBTI-test](https://github.com/UnluckyNinja/SBTI-test) 的来源规则离线作答 31–32 题，包含随机题序、饮酒补充题、27 种原版结果图文和十五维评分，支持检查改答、重测及清除。仅供娱乐，进度仅保留在本进程；实现与验证见 [SBTI 接入记录](docs/implementation/2026-10-27-sbti-verification.md)。
- 离线小工具、聚会猜拳和长按「我的」进入 Debug 测试数据工具继续保留。个人小游戏及其运行依赖已移出，后续在独立项目 [XanaduYonder](https://github.com/duanyao-0516/XanaduYonder) 使用 Unity + C# 开发。调色盘、尺子、声级测量等仍遵循原校准/权限要求，不代表专业测量仪器。

**未实现范围：**分期、多人协作与信用卡账单周期不展示空壳入口；微信、支付宝与DawnYew Excel具体模板仍待样本；周期计划在授权前台处理。待扣订单的到期提醒支持本机后台通知。iOS/Harmony没有可交付工程或兼容性承诺。更多边界与验证状态以本轮交付说明为准。

## 工程

| 模块 | 职责 |
| --- | --- |
| `shared:core` | 金额、领域命令、退款/回收站、查询与平台契约 |
| `shared:storage` | Room KMP、Bundled SQLite、事务、迁移、分页与聚合 |
| `shared:protocol` | 版本化备份、规范摘要、模板扩展和导入预览 |
| `shared:presentation` | 完整草稿、导航、幂等提交及查询状态 |
| `shared:ui` | Compose Material 3 界面与图表 |
| `platform:android` | SAF、OCR、文件代际、加密、应用锁与 OOXML |
| `androidApp` | Android 生命周期与能力组合 |

最低 Android 11 / API 30；默认 arm64-v8a。iOS/Harmony 不参与构建。

## 构建

需要 JDK 17、Python 3.9+、Android SDK 37、Build Tools 35.0.0 或更新稳定版与项目内 NDK r28c。已固定依赖和 Gradle wrapper 校验值。可通过 `DAWNYEW_JAVA_HOME`、`ANDROID_HOME` 指向现有工具链；缓存和签名材料均放 `.local/`，不修改 Git 全局配置。

```sh
./dev.sh help                         # 查看全部命令
./dev.sh debug                        # Debug APK
./dev.sh init-release-key             # 首次创建本机正式签名密钥，已有密钥保持不变
./dev.sh release                      # 优化 Release + OCR JNI/Lint + 签名、校验、版本命名
./dev.sh test                         # 共享层和 Android 平台主机测试
./dev.sh check                        # 完整构建与自动化检查
./dev.sh clean                        # 清理构建目录，保留本地缓存和密钥
./dev.sh gradle tasks                 # 自定义 Gradle 任务
./dev.sh debug --offline --console=plain  # 透传 Gradle 参数
```

脚本可以从其他工作目录调用，所有构建仍定位到本项目。Debug 输出为 `androidApp/build/outputs/apk/debug/androidApp-debug.apk`。`./dev.sh release` 在 OCR JNI 和 Release Lint 通过后，用独立正式密钥签名，输出 `artifacts/releases/DawnYew-v<versionName>-<ABI>.apk` 和同名 `.sha256` 校验文件，例如 `DawnYew-v0.1.0-arm64-v8a.apk`。版本号读取本次 Gradle 构建元数据，架构读取实际 APK 中的原生库；多架构以 `+` 连接。签名前对齐、签名后验证签名及 16KB ZIP 对齐，任一步失败都不替换最终 APK。

正式签名仅用于 `./dev.sh release` 的交付步骤；Gradle 的 `assembleRelease` 和 `./dev.sh check` 保留未签名中间包 `androidApp/build/outputs/apk/release/androidApp-release-unsigned.apk`，供现有检查使用。本次 OCR JNI 报告写入 `build/reports/ocr-release-jni-verification.json`，不覆盖仓库中的历史验收证据。首次运行平台加密主机测试前，需要按[加密构建记录](docs/implementation/crypto-native-build.md)准备 `.local/crypto-work/host` 下的本机 JNI 库。

`release` 支持 `--offline`、`--console=plain` 等 Gradle 构建参数；`--help`、`--version`、`--dry-run`、`--task-graph` 只展示信息，不导出 APK；`--status`、`--stop` 也只执行 Gradle 管理操作。为确保检查的是本项目，禁止在 `release` 中切换 Gradle 工程或用 `-x/--exclude-task` 排除任务；这类自定义调用请使用 `./dev.sh gradle`。

正式密钥及随机密码保存在 `.local/signing/release/release.keystore` 与 `.local/signing/release/password.txt`，目录权限 0700、文件权限 0600，alias 为 `dawnyew-release`。**首次初始化后，务必将整个目录私密备份到安全位置。** 后续版本和换机器时恢复同一份材料；日常构建不会创建新密钥，也不会回退到 Debug 签名。文件部分缺失、权限不正确或密码错误会停止发布。密码通过文件传给签名工具，不写入源码、命令参数或日志。

发布新版本前更新 `androidApp/build.gradle.kts` 的 `versionName` 并递增 `versionCode`。同版本同架构再次运行会替换本地导出文件；已分享的正式版本应使用新的版本号。此前设备测试包使用开发签名，无法被新的正式签名直接覆盖；请先导出并验证数据备份，再自行安排迁移，构建脚本不会卸载应用或操作设备。

测试交付包的签名、SHA-256 和实际验证结果见设备验证报告。APK/AAB、APK 签名附属文件、`artifacts/releases/`、签名密钥和密码、缓存和设备数据均由 `.gitignore` 排除，不提交到 Git。手动发布 GitHub Release 时只上传最终 APK 及 `.sha256`，不要上传签名目录。OCR AAR/模型、JNI `.so`、Gradle wrapper、Room schema 和测试向量属于必要构建输入，随源码保留。

OCR 模型和自建无遥测 ORT/OpenCV AAR 随工程提供。来源、哈希、许可和重建命令见 [OCR 构建记录](docs/implementation/ocr-native-build.md)；libsodium JNI 见 [加密构建记录](docs/implementation/crypto-native-build.md)。所有本地原生库及最终 APK 均需检查 16KB 对齐；静态检查不等于在 16KB 真机完成加载验收。

## 验证与使用边界

[实现计划](docs/superpowers/plans/2026-10-18-dawnyew-android-implementation.md)记录范围；[技术方案](docs/superpowers/specs/2026-10-18-dawnyew-technical-design.md)记录账务和协议。Debug 工具与造数验证见 [测试数据工具记录](docs/implementation/2026-10-18-debug-tools-verification.md)。更多工具及人工校准流程见 [小工具验证记录](docs/implementation/2026-10-18-more-tools-verification.md)。首页与导航调整见 [构建与交叉检查记录](docs/implementation/2026-10-18-home-dashboard-verification.md)。此前实际操作证据见 [最终设备验收报告](docs/implementation/2026-10-18-device-acceptance.md)与[人工验收清单](docs/implementation/manual-acceptance-checklist.md)。

应用锁保护入口，不等于数据库本身加密。卸载会删除本机数据；请自行保存并验证导出的备份。加密备份口令不保存，遗失无法恢复。OCR 输出必须核对，设备上的合成样例通过不代表真实支付截图准确率已经验收。

## 截图识别回归

本机语料保存在 `.local/ocr-corpus/`。其中 `images/` 存原图，`manifest.json` 记录每张图的 SHA-256、来源分组和独立核对的预期字段。金额按分填写，无法判断的金额或方向用 JSON 的 `null` 表示。新图可以这样登记：

```sh
./dev.sh test-ocr --add /path/to/receipt.png --id ride-with-discount \
  --expect '{"amountMinor":1340,"direction":"EXPENSE","autoBookEligible":false}'
./dev.sh test-ocr --validate-only
./dev.sh test-ocr
```

连接一个 Android 真机或启动模拟器即可运行。有多个设备时用 `--serial` 指定。程序构建独立测试 APK，在设备上对每张图解码、执行离线 OCR 并运行账单解析。默认每张运行三次，第二次反向遍历。任何一轮字段不符、图片缺失或推理中断，命令都会返回失败。终端会打印本次私有报告目录，`summary.json` 列出每轮通过数、失败样本和字段差异。旧的按文件名核对金额字符的入口仍可用 `--input-dir` 运行。

换开发机时，把整份私有语料目录一并迁移。测试程序只操作独立测试应用，运行完成后清理设备上的临时样本。
