# 更新日志 (Changelog)

本文档记录 BTV 各版本的更新内容，供应用内「OTA 更新前说明」、「版本更新说明」以及 GitHub Releases 自动发布流水线读取。

> **发版维护说明**：
> - 发布新版本（如 `v0.4.12`）前，可将下方 `[Unreleased]` 标题改为 `## [v0.4.12] - YYYY-MM-DD`，CI 将优先提取该章节作为线上更新说明；
> - 若发版时未在本文档中添加对应版本的章节，GitHub Actions 会自动汇总上一版本 Tag 至当前版本之间的 Git 提交记录生成中文更新说明。

## [v0.6.3] - 2026-12-28

### 🐛 问题修复与稳定性加固
- **修复 OTA 更新包下载失败**：移除已失效/单点代理依赖（如 `gh-proxy.com` / `ghfast.top` DNS 解析失败导致直接报错），改为 **GitHub 官方地址直连优先**，失败时按顺序自动回退多个可用公开镜像节点（`gh-proxy.org` → `gh-proxy.com` → `ghproxy.net`）。
- **APK 完整性校验与原子写入**：下载过程写入同目录 `.part` 临时文件，完成后校验 ZIP/APK 文件头魔数（`PK\x03\x04`）与期望文件字节数，过滤代理返回的 HTML 错误页或截断包；校验通过后再原子替换目标 APK，无论成功、失败或取消均清理 `.part` 临时文件。
- **下载体验与缓存加固**：为 APK 下载拆分独立 OkHttp 客户端与超时配置（8s 连接 / 30s 读 / 15s 写，支持重定向，避免二进制流被额外压缩包装）；当镜像未返回 `Content-Length` 时自动使用 Release 元数据大小补全下载进度并将进度钳制在 `0%..100%`；复用本地缓存 APK 前先执行完整性校验并清理过期 `.part` 残留。
- 补充 `GithubApiDownloadTest` 9 项回归单元测试，覆盖直连优先、DNS 失败回退、HTML 错误页跳过、截断包拒绝、进度总量补全、聚合报错与取消即停清理。

## [v0.6.2] - 2026-12-28

### ✨ 功能改进
- **首页显式刷新入口与动效反馈**：主页顶部导航栏右侧新增轻量「刷新」按钮，支持遥控器在任意顶部 Tab 按「上」键直达（不经过后续 Tab 触发切换）、按「下」键返回当前 Tab，同时支持触屏与鼠标点击；刷新中图标旋转并显示「刷新中...」，保留原有再点 Tab 与菜单键刷新方式。
- **翻页刷新与末尾自动回绕**：推荐、热门、动态刷新均改为递增游标向后翻页获取新批次（不再重置回第 1 页反复拉取同一批卡片），到达末尾或空页时自动回绕第 1 页；刷新期间保留旧卡片不闪烁，成功后整批替换并自动滚回顶部/行首。

### 🐛 问题修复与稳定性加固
- 修复首页推荐/热门/动态网格页使用 `index` 作为 `key` 及 `LaunchedEffect` 捕获过时列表长度的问题，统一改为按 `aid` 去重并使用稳定 `aid` 作为 `key`。
- 修复触发过刷新后从播放页/详情页返回主页时被误滚回顶部、破坏 `FocusSaver` 焦点恢复的问题。
- 加固 `HomeViewModel` 协程取消状态守卫（请求序号隔离 `finally`）、登出时取消在途动态刷新、并发刷新失败 Toast 节流，以及动态刷新后同步更新源自「关注动态」的 Hero 看板。
- 补充首页刷新翻页/回绕/失败保旧/切号重置及 Toast 节流等回归单元测试，并完善 GitHub Actions 分支与 PR 构建触发及并发控制。

## [v0.6.1] - 2026-12-10

### 🐛 问题修复与稳定性加固
- 修复播放器快进、快退及媒体键操作的焦点和进度同步问题。
- 修复多 P 播放列表跨视频复用旧数据，以及详情请求竞态覆盖当前视频状态的问题。
- 修复测试环境中 DataStore 写入并发和临时作用域未清理导致的 Windows 文件替换冲突。
- 优化播放器测试的协程生命周期，避免永久等待拖慢完整测试。

### ⚡ 构建与测试优化
- 启用 `:bili-api` 并行测试，优化 `DanmakuMaskTest` 渲染开销并消除高频 MockK 类重定义，显著缩短单测耗时。
- 新增 `scripts/run_changed_tests.mjs` 增量测试脚本，并在 GitHub Actions 默认按改动执行受影响模块的单元测试与编译检查。

## [v0.6.0] - 2026-11-18

> 功能升级版本：全局防烧屏屏保体系、播放页切集竞态三重防护、用户锁安全旁路修复与数据库安全默认值收紧。

### ✨ 新功能
- **全局防烧屏屏保 [P1]**：屏保从「仅播放页暂停时生效」升级为应用级全局能力——主页/搜索/详情/设置/个人中心/播放页（暂停·播放结束）在非播放状态下无操作超时后统一触发；新增 `ScreensaverCoordinator`（Hilt 单例）负责空闲计时与激活判定，`MainActivity` 根层 `GlobalScreensaverOverlay` 统一渲染，任意页面无需各自实现。
- 屏保计时基准改用 `SystemClock.elapsedRealtime()` 单调时钟，不受系统时间/时区修改影响；后台恢复（onResume）视为一次交互重新计时，避免回前台即被历史空闲时长误触发；任意按键/触屏立即唤醒并从零重计。
- 播放状态黑名单桥接：仅暂停/播放结束且非缓冲时允许屏保，播放/缓冲/加载/出错态一律抑制，避免全黑屏保遮挡错误提示与重试入口；页面转场采用 owner 引用计数聚合（`setContentPlaying`/`releaseContentPlaying`），新旧页注册互不覆盖，退出播放页后主页仍保有屏保能力。
- 屏保超时设置（关闭/1/3/5/10 分钟，默认 3 分钟）经 `SettingsRepository` 响应式生效，修改后无需重启页面。

### 🐛 问题修复
- **播放页切集竞态三重防护 [P0]**：`PlayerViewModel` 新增 `@Volatile playRequestId` 请求序号守卫，修复「同一视频切换分P」时旧详情协程以过期 cid 起播（播错分P）——aid 比对无法区分同视频换分P，序号快照可精准判定；cid!=0 路径详情加载协程（`detailJob`）与 `loadVideoJob` 一并纳入统一取消；`resolveUrlsAndPlay` 增加序号兜底校验，切集时先取消上一集心跳上报任务避免进度丢失。
- **用户锁安全旁路修复 [P0]**：状态机新增 `Initializing`/`InitFailed` 两相，堵住 Room 首查延迟窗口（100-300ms）内「空输入确认被误当清锁操作执行、绕过旧密码校验」的旁路；初始化查询失败时展示错误提示并支持确认键重试，期间拦截输入键防按键穿透。
- **数据库安全默认值收紧 [P0]**：`DatabaseModule` 移除 `fallbackToDestructiveMigration` 兕底，缺失迁移路径时直接抛异常暴露问题——静默破坏式降级会清空账户与搜索历史（含用户锁），且让「漏写迁移」类错误逃过开发与 CI 阶段。
- 播放器 UI 事件流 `_uiEffect` 增加缓冲容量（1），修复零缓冲 `MutableSharedFlow` 在无订阅者瞬间发射挂起导致事件丢失的问题。

### 🔧 优化与调整
- **屏保渲染组件瘦身**：`ScreensaverOverlay` 改为纯渲染组件（微光时钟+30秒防烧屏漂移），移除旧的页面局部状态机（`ScreensaverState`/`rememberScreensaverState`），同时移除屏保中的视频标题展示（全局能力不绑定具体播放内容）。
- `UserDao.upsert`（REPLACE 语义会连带清空用户锁字段）标记 `@Deprecated` 并指向 `upsertRemoteFields`，新代码误用可在编译期发现。
- 清理 `runSuspendCatching` 迁移后遗留的 14 处手工 `CancellationException` 重抛死代码（视频详情/个人中心/番剧详情/搜索/关于页）。
- 枚举持久化约定文档化：`PrefEnums` 明确 code 型与 ordinal 型两类持久化及对应解码函数清单，`intEnumFlow` KDoc 补充混用越界警示。
- `ExoMediaPlayer.reset` 标注 `@VisibleForTesting(NONE)` 防生产代码误用（生产路径切流走 release + 重建实例）。
- 屏保设置项补充说明文案（非播放态下无操作超时自动触发，全局生效）。

### 🧪 测试与文档
- 新增 `ScreensaverCoordinatorTest`；播放页切集竞态新增序号守卫/心跳取消/资源加载兜底等配套单测（+180 行）；用户锁状态机新增初始化与失败重试路径单测（+100 行）；删除旧的 `ScreensaverStateTest`。
- PRD 新增 §4.13「防烧屏屏保」章节（触发/抑制条件、计时重置、配置项与验收标准）；真机测试指南新增第 6 节屏保验收清单（12 个用例）。

## [v0.5.12] - 2026-11-12

> 稳定性修复版本：用户锁数据安全与保存失败重试、切集弹幕残留、接口日志体系升级与迁移幂等加固。

### 🐛 问题修复
- **用户锁写入数据安全 [P0]**：`AccountRepositoryImpl.upsertUser` 改用 `UserDao.upsertRemoteFields` 原子 UPSERT（`INSERT ... ON CONFLICT(uid) DO UPDATE`），消除旧 find→insert TOCTOU 竞态下 REPLACE 语义静默清空用户锁的风险；`updateUserLock` 用户不存在时显式抛错，杜绝安全功能假报保存成功。
- **用户锁保存失败状态机闭环**：`UserLockViewModel` 新增 `SaveFailed` 阶段，保存失败提示固定重试文案（异常详情仅记日志），确认键重试、返回键回退上一阶段；`isSaving` 在 `finally` 中无条件清除，异常不再卡死“保存中”。
- **切集弹幕/字幕残留修复 [P0]**：`PlayerViewModel` cid==0 延迟切集路径新增 `deferredDetailJob` 可取消协程，`VideoPlayerScreen` 引入 `pendingCidLoad`/`lastLoadedCid` 协调弹幕、字幕与蒙版加载，立即清空旧覆盖层并按 cid 补齐后精准加载，消除切集瞬间弹幕叠画与重复加载。
- **设置项枚举解码越界修复**：`SettingsRepositoryImpl.intEnumFlow` 移除按位置索引查表的 `entries[intValue]`（code 值远大于下标范围会越界），统一经 `fromInt` 解码器自带兜底。
- **Room 迁移 v4→v5 幂等加固**：`MIGRATION_4_5` 唯一索引创建改用 `IF NOT EXISTS`，空串重复值一并去重，避免历史 DB 升级时 `SQLiteConstraintException` 崩溃。

### 🔧 优化与调整
- **接口日志体系升级**：`BiliLogger` 新增 `BiliLogLevel`/`BiliLogSink` 抽象与级别过滤，`bili-api` 模块全部裸 `println`/`printStackTrace` 收敛至统一日志入口；`BVApplication` 启动时接入 Logcat sink（分段输出防截断，release 包仅 INFO 及以上），接口层失败原因（签名过期、风控、gRPC 错误）在大屏端可观测。
- **直播 CDN 明文放行**：`network_security_config.xml` 放行 `alivecdn.com` 等直播流 CDN 域名明文流量，修复 HTTP 降级直播流起播失败。
- **Windows 构建修复**：`bili-api-grpc` JavaCompile 固定 UTF-8 编码，修复 protoc 生成源码中文注释在 GBK 平台编译报错。
- **播放器 reset 语义完善**：`ExoMediaPlayer.reset()` 复位 `playWhenReady` 与 BEHIND_LIVE_WINDOW 恢复状态，消除复用残留。
- **搜索历史写入收敛**：`SearchHistoryRepositoryImpl.insert` 改用 DAO `upsert`，配合唯一索引消除重复插入。

### 🧪 测试与文档
- 新增 `Migration4To5Test`（内存 SQLite 执行迁移 SQL）、`SettingsEnumRoundTripTest` 枚举往返、用户锁 ViewModel/Repository 失败重试路径测试，扩充 `BiliLoggerTest`/`UserDaoTest` 覆盖。
- AGENTS/PRD/开发计划文档代理功能描述与事实对齐。

## [v0.5.11] - 2026-11-11

> 紧急热修复：修复 Room 数据库迁移 v4→v5 缺失导致的 OTA 升级后闪退问题。

### 紧急修复
- **P0**: 修复 Room 数据库迁移 v4→v5 缺失导致的 OTA 升级后闪退问题
  - 新增 `MIGRATION_4_5`：清理重复数据后创建唯一索引
  - 添加 `fallbackToDestructiveMigration()` 兜底机制

## [v0.5.10] - 2026-11-10

> 审计修复 Batch 3 架构收敛收尾（23/24），完成 CI 全链路稳定性修复与代码规范清理。

### 审计修复 Batch 3 架构收敛（23/24）

- **FIX-19**: SettingsRepository 抽取 — 将 Prefs 单例的 22 个读写操作封装为 SettingsRepository 接口 + SettingsRepositoryImpl + SettingsViewModel
- **FIX-20**: DI @Binds 迁移 — RepositoryBindsModule、PlayerBindsModule 使用更高效的 @Binds 替代 @Provides

### CI 稳定性修复

- 修复 Entity 不可变性（FIX-17）导致的测试编译错误（test + androidTest）
- 修复 PrefDelegateTest 不稳定测试（delay → awaitPersistForTesting）
- 修复 LiveHomeViewModelTest mock 设置问题
- 修复 AccountRepositoryImplTest copy() 模式断言
- ktlint 自动格式化修复（29 个文件）
- detekt 静态分析修复（删除未使用的 flowOfInt 函数）
- 修复 @Binds 迁移导致的 Dagger MissingBinding（添加 @ApplicationContext 限定符）

### 审计进度

23/24 完成（96%），仅剩 FIX-18（UpdateViewModel 大型重构，留到下个版本）

## [v0.5.9] - 2026-11-10

> 审计修复 Batch 3 架构收敛（23/24），完成 SettingsViewModel 抽取与 DI @Binds 迁移。

### 审计修复 Batch 3 架构收敛（23/24）

- **FIX-19** SettingsViewModel：新建 SettingsRepository 接口 + SettingsRepositoryImpl + SettingsViewModel，4 个设置 Composable 全部改为通过 ViewModel 读写，Prefs 直接写入清零
- **FIX-20** DI @Binds 迁移：新建 RepositoryBindsModule + PlayerBindsModule，3 处 @Provides 改为 @Binds，OkHttpCdnSelector 因构造需自定义 SSL 保留 @Provides

## [v0.5.8] - 2026-11-10

> 审计修复 Batch 2 全部完成（20/24），重点加固 ViewModel 并发保护、TV 焦点全链路修复、播放器重组优化、触屏手势、底层并发安全与 Room 唯一索引。

### 🐛 问题修复

- **FIX-12 跨实体数据串扰**：6 个 ViewModel 补 loadJob 并发保护（UserSpace / Pgc / Ugc / LiveHome / Follow / Personal），防止快速切换时多协程并行写入导致数据覆盖。
- **FIX-13 TV 焦点全面修复**：FocusSaver 重试逻辑、LazyRow 去覆盖、弹窗初始焦点、fallbackRequester、菜单键门控、播放器焦点链路、OSD 暂停、业务 ID 焦点 key、直播错误态焦点回收。
- **FIX-14 播放器重组与蒙版解码优化**：BottomSubtitle remember + 二分查找、MaskModifiers Modifier.Node 迁移 + 安全保护 + Paint 缓存，降低每帧重建开销。
- **FIX-15 触屏与手势**：MainActivity dispatchTouchEvent 透传、PlayerGestureHandler 防除零 + rememberUpdatedState，修复触屏设备崩溃与手势状态过期。
- **FIX-16 底层并发安全**：BiliHttpApi client by lazy + @Volatile、AuthRepository / ChannelRepository @Volatile，保证多线程可见性与初始化安全。
- **FIX-17 Room 唯一索引**：UserEntity / SearchHistoryEntity 唯一约束 + Migration v4→v5 + DAO upsert，消除重复插入导致的数据冗余。

## [v0.5.7] - 2026-11-10

> 热修复版本：恢复详情页/UP空间返回续播，并修复单测卡死问题。

### 🐛 问题修复
- **详情页/UP空间返回播放器恢复播放失效**：
  - `hasInitializedSession` 自 v0.5.5 引入后从未被置为 true，导致从详情页或 UP 空间返回播放器时始终重新初始化（丢失播放进度与状态），`resumePlayback` 恢复分支不可达；
  - `init()` 完成初次初始化后正确置位，`detachPlayer()` 复位，恢复「返回即续播」的预期行为。
- **单元测试卡死与过期断言修复**：
  - 在线人数观察者 60s 周期轮询与 `advanceUntilIdle` 虚拟时间排空互斥导致部分测试挂起，测试收尾显式取消 `viewModelScope`，app 全量单测恢复通过（0 failures）；
  - 修复 `retryPlayback` 与 `ReleaseNotesParser` 因 FIX-11 与 v0.5.6 发版而过期的断言。

## [v0.5.6] - 2026-11-09

> 安全热修复版本：落地审计修复计划 Batch 1 剩余任务，重点加固凭证泄露防护与播放器生命周期管理。

### 🔒 安全加固
- **日志与崩溃报告敏感信息脱敏体系落地 [FIX-01]**：
  - 新增 `LogSanitizer`（core）与 `UrlSanitizer`（bili-api）工具类，支持 Cookie、URL 查询参数、JSON 三种格式的敏感字段自动脱敏；
  - `CrashHandler` 写入磁盘的日志、Logcat、异常堆栈全部经脱敏后落盘；`CrashUploader` 上报 JSON 中的 stackTrace、logcat 及整体内容同步脱敏；
  - `BiliUserAgent` 插件日志中的请求 URL 经 `UrlSanitizer` 过滤 access_key / SESSDATA 等敏感参数后再输出。
- **网络安全配置收紧 [FIX-01]**：
  - `network_security_config.xml` 默认禁止明文流量，仅对 B 站 CDN 域名（bilivideo.com / bilivideo.cn / hdslb.com）按需放行明文；
  - 调试模式仅信任用户安装的证书（便于抓包调试），正式包保持仅系统证书。

### 🐛 问题修复
- **用户锁依赖注入规范化 [FIX-02]**：
  - `AccountRepository` 接口补充 `updateUserLock` 方法，`UserLockViewModel` 注入参数由具体实现类 `AccountRepositoryImpl` 改为接口，消除对具体类的硬依赖。
- **ExoPlayer 实例重置能力补齐 [FIX-04]**：
  - `ExoMediaPlayer` 新增 `reset()` 方法（stop + clearMediaItems + 置空媒体源），消除实例复用残留状态；
  - 数据源工厂提取为可覆写方法，补齐 5 个 JVM 单元测试用例。
- **挂起函数异常处理全量收尾 [FIX-09]**：
  - 将 ViewModel、UI 组件、Repository 与 HTTP/WebSocket 层中残余的 `runCatching` 全部替换为协程安全的 `runSuspendCatching`，确保 `CancellationException` 不再被吞掉；
  - 移除调用点冗余的取消异常重抛样板代码，收敛异常处理职责。

## [v0.5.5] - 2026-11-05

### ⚠️ 不兼容变更 (Breaking Changes)
- **字幕实体模型完全不可变演进 (`Subtitle`)**：
  - 将 `Subtitle.type` 与 `Subtitle.aiStatus` 属性由 `var` 改为不可变 `val`，消除由于共享 `Subtitle.Empty` 单例可能引发的运行时状态污染风险。若外部模块存在旧字节码依赖，请执行全量清理并重新编译依赖。

### 🎨 播放器大屏视觉与遥控器焦点交互革新
- **快捷微菜单按键消费优先级规范落地与防逃逸加固**：
  - 落地 `handleQuickMenuKeyEvent` 遥控器事件分发机制：当微菜单 Popover 展开时，按下物理「菜单键（Menu / Key 763）」或「返回键（Back）」独占消费事件并平滑收起微菜单，焦点精准交还底栏对应按钮，彻底杜绝“微菜单收回的同时侧边抽屉抢先滑入”的双浮层竞态冲突；
  - 微菜单选项首项拦截向上方向键（防止焦点逃逸至背景进度条），尾项按下方向键顺畅触发 `onDismiss()` 收起并归还底栏焦点；
  - 调整播放器顶层控制器事件捕获层级，将全局业务按键移至冒泡阶段（`onKeyEvent`），赋予获得焦点的子组件最高事件消费优先级。
- **快捷微卡片左右平移丝滑淡入淡出**：
  - 在点播与直播控制器的快捷微卡片层引入 `AnimatedContent`，在左右切换相邻菜单项时提供 150ms 优雅淡入淡出动画，消除菜单瞬切造成的视觉闪烁跳变。
- **快捷菜单焦点精准捕获与长列表预滚动**：
  - 将 `PlayerQuickMenuPopover` 焦点挂载监听升级为基于 `visibleItemsInfo` 的精确可见判定，并在等待前先执行 `scrollToItem`，根除超长列表与低性能设备上的焦点静默失效；
  - 为微菜单锚点定位算法增加 `Float.NaN` 与非有限浮点数容错保护。

### 🐛 问题修复与稳定性加固
- **个人页收藏夹多文件夹快速切换竞态取消与平滑加载**：
  - 重构 `PersonalViewModel.loadFavoriteItems`，区分跨文件夹切换与单文件夹翻页，跨文件夹快速切换时自动取消前序未完成的网络请求 Job，解决 TopNav 快速连滑时请求被静默丢弃的问题。
- **直播线路空边界焦点死区修复**：
  - 直播间无备用线路时隐藏向右切换箭头并在按向右键时安全拦截，防止微菜单蒸发与焦点被困死胡同。
- **组件命名规范收敛与参数级 KDoc 补齐**：
  - 清理历史遗留命名，全面统一收敛至标准 `Button` 与 `Card` 体系；补齐核心控制器与实体参数级 KDoc 文档；测试辅助等待逻辑增加显式超时断言。

## [v0.5.4] - 2026-11-04

### 🐛 问题修复与稳定性加固
- **个人页一次性事件流防挂起加固**：
  - 为 `PersonalViewModel.effect` 配置 16 容量缓冲与 `DROP_OLDEST` 溢出策略，消除主线程重组繁忙或页面切换瞬间 `_effect.emit()` 挂起 `viewModelScope` 协程的风险。
- **个人页并发乐观删除精准回滚**：
  - 重构历史记录、收藏夹视频、追番列表的乐观删除回滚机制，摒弃整表快照替换，改为基于后继锚点按原相对位置单条精准恢复，并校验当前收藏夹 ID 与追番筛选快照，彻底解决连续快速删除时已成功删除项“复活”、分页新增数据被覆盖及跨列表回写污染问题。
- **网络延迟探测异常边界收敛**：
  - 将 `NetworkUtil.probeLatency` 与 `getLocalIpAddress` 的宽泛 `Exception` 捕获收敛为 `IOException` 与 `SecurityException`，保留网络容错的同时避免掩盖非法超时参数等编程错误。

### 🎨 大屏视觉与代码规范优化
- **精简首页泳道末尾「查看全部」卡片文案**：
  - 移除 `SeeAllShelfCard` 卡片下方重复的副标题与技术术语，仅保留卡片内圆环箭头与「查看全部」文案，降低大屏快速浏览时的视觉噪音，同时新增泳道重复数据去重 Debug 诊断日志。
- **播放器状态覆盖层语义化与互斥加固**：
  - 将 `PlayerErrorOverlay` 硬编码颜色统一迁移至 `MaterialTheme.colorScheme` 语义色；将 `PlayStateTips` 暂停/缓冲/错误三态收敛为单一 `when` 优先级分支（`error > buffering > paused`），防止后续演进出现多覆盖层叠加。

## [v0.5.3] - 2026-11-04

### 🎨 首页交互与焦点体验优化
- **重构首页精选泳道「查看全部」交互并消除标题栏焦点孤岛**：
  - 彻底根除每条横向泳道（为你推荐、关注动态、今日热门）标题栏右上角的“查看更多 >”按钮，标题栏回归纯净纯文本大标题展示，消除 2D 焦点寻址中因垂直上下对齐被卡片短路屏蔽的“焦点孤岛”死区；
  - 每条泳道末尾固定常驻大屏 **「查看全部」卡片**（与普通视频卡片等宽等高 260dp，基线严格像素级对齐），用户在任意泳道一路按右方向键滑到最末端即可直接选中，按确认键秒级直达对应单分类海量瀑布流；
  - 完善末尾卡片的焦点记忆恢复（`FocusSaver`）与顶部常驻 Hero Showcase 看板的平滑联动（停留不触发闪烁或黑屏）；
  - 补全纯 JVM 单元测试与 Compose UI 插桩测试，同步全面审核与更新《使用指南.md》和《README.md》。

## [v0.5.1] - 2026-10-30

### ✨ 稳定性增强与网络容错 (Phase 3)
- **播放器异常统一处理与一键恢复卡片**：
  - 针对电视 Wi-Fi 信号弱、断网或 CDN 节点偶发异常场景，新增统一轻量错误恢复覆盖层（`PlayerErrorOverlay`）；
  - 提供「重新重试」、「切换 CDN 节点」、「画质降级重试」等一键自救操作，杜绝异常直接黑屏或假死；
  - 集成**网络诊断弹窗（`NetworkDiagnosticsDialog`）**，支持一键探测局域网网关、DNS 解析、B 站核心 API 以及当前视频 CDN 节点的连通性与往返延迟（RTT），并给出大屏针对性排查建议。
- **18 秒缓冲看门狗（Buffering Watchdog）**：
  - 在播放器加载与缓冲过程中设立超时看门狗，缓冲超过 18 秒自动触发画质降级与 CDN 备用节点重试，解决长时间转圈问题；
  - 完善看门狗与播放器状态机（`Playing` / `Ended` / `Error`）的同步竞态防御。

### 🛡️ 焦点安全治理与全生命周期加固
- **全库焦点 API 规范化迁移**：
  - 全工程统一将分散各处的 `runCatching { xxx.requestFocus() }` 范式平滑迁移至统一的 `safeRequestFocus()` 扩展；
  - 严格保障异步焦点操作绑定 `Dispatchers.Main` 主线程调度，返回协程 `Job` 以支持页面离开时主动取消未完成重试；
  - 补全单测覆盖矩阵：未绑定节点安全调用、定时重试生命周期、首次成功提前退出、中途重试成功以及 `onSuccess = null` 默认路径。
- **遥控器光标防丢失兜底机制（`dpadFocusFallback`）**：
  - 新增 `Modifier.dpadFocusFallback`，并接入主界面内容区域根容器；
  - 当抽屉收起或子页重构未命中初始焦点时，用户按下遥控器 D-Pad 导航按键自动导回内容区入口，彻底杜绝光标丢失假死。

### 🎨 交互与细节体验优化
- **个人中心与连播体验**：
  - 优化稍后再看/收藏夹全部连播时的正向寻址逻辑与 -1 哨兵值处理；
  - 底部操作栏（`VideoCardActionDialog`）支持横向平滑滚动，防止选项过多时在大屏截断；
- **基础网络组件资源防泄漏**：
  - 规范 `NetworkUtil.probeLatency` 连接资源管理，消除极端异常下的网络句柄泄漏隐患，宽容处理 CDN 节点的 HTTP 403/405/412 状态码。

## [v0.5.0] - 2026-10-30

### ✨ 新增功能
- **画面比例与智能去黑边全功能套件**：
  - 扩展底层画面比例枚举至 6 档：`默认（原始）`、`去黑边（裁剪）`、`铺满（拉伸）`、`16:9`、`4:3`、`21:9`；
  - 裁剪模式利用 Media3 原生 `RESIZE_MODE_ZOOM` 硬件级等比放大居中，智能消除 2.35:1 宽荧幕电影上下黑边；拉伸模式采用 `RESIZE_MODE_FILL`，其余采用 `RESIZE_MODE_FIT`；
  - OSD 控制栏右侧新增「画面比例」快捷控制按钮，实时回显当前比例并在点击时顺次轮换；
  - 自定义快捷键系统新增「切换画面比例」动作（`switch_aspect_ratio`），支持遥控器数字键/功能键一键秒切。
- **杜比 / Hi-Res 高品质音频与独立声音菜单**：
  - 将音轨选择从原有二级「画质」菜单中彻底解耦，播放器设置抽屉中新增一级专属「声音」Tab；
  - 提供细致的音轨清晰度及高品质说明（杜比全景声、Hi-Res 无损音质、192K 高码率等）；
  - OSD 顶部标题栏与控制栏新增专属高光微徽标：视频支持杜比全景声（Dolby Atmos）、Hi-Res 无损、4K/8K/HDR/杜比视界（Dolby Vision）时高亮显现。
- **播毕沉浸连播倒计时微浮层 (Next-Up Overlay)**：
  - 视频播放至片尾（剩余 5 秒）或播毕时，在画面右下角平滑滑入精致推荐卡片；
  - 卡片集成 16:9 封面缩略图、分 P / 相关推荐动态角标、下一集大标题、UP 主姓名及 5 秒倒计时；
  - 遥控器【OK】键立即起播下一集，【返回】键一键取消浮层并保留播放画面，超时自动无缝续播。

### 🐛 问题修复与代码加固
- **连播倒计时状态隔离与竞态消除**：修复倒计时协程外部被取消时 `finally` 延迟覆写新视频 UI 状态的竞态风险；
- **控制器信息层架构对齐**：对齐 `ControllerVideoInfo` 与 `ControllerVideoInfoBottom` 参数签名与默认值顺序，补全 KDoc 规范与视听徽标透传；
- **主题语义化与代码规范**：收敛视听微标色板至 `BVColors` 语义常量，将 `Audio.detailedDisplayName` 收敛为私有扩展属性，恢复 `PlayerMenuViewModel` 三态焦点规范注释。

## [v0.4.14] - 2026-10-29

### ✨ 新增功能
- **播放器底部悬浮横向选集微轨 (P2-2)**：
  - 彻底废除原左侧 300dp 垂直全高遮挡面板（曾严重遮挡超 1/3 主画面），重构为底部悬浮横向胶囊微轨，占屏高度仅约 20%~25%，背景采用通透半透明黑夜渐变遮罩，主播放画面持续不暂停；
  - 采用统一的 `BVShape.pill` 胶囊，高亮「当前播放中」徽标，呼出时自动平滑横向居中对齐；
  - 超过 50 集的分 P 或番剧自动生成 `1-50`、`51-100` 等横向区间分组胶囊；单视频多 P 自动展平，UGC 合集内含多 P 时按需在下方展开紧凑二级分 P 胶囊轨；
  - 优化控制器协同：OSD 增加独立选集入口，主画面向上键呼出选集（单集轻提示），向下键展开选集，菜单键互斥切换设置。
- **首页 Hero Showcase 沉浸大看板 (P2-3)**：
  - 在「精选」综合视图顶部引入沉浸式背景看板，展示精选推荐视频的高清横版海报、大标题、UP 主、播放量与弹幕等宽统计及简介；
  - 零焦点劫持设计：看板本身不抢遥控器焦点，遥控器光标始终停留在下方卡片，上下键直接在卡片与顶部导航之间无缝穿梭；
  - 严格 400ms 获焦防抖机制（Debounce）结合 300ms 交叉淡入淡出（Crossfade），消除遥控器快速游走时的背景闪烁；
  - 引入 48 条容量的内存 LRU 缓存按需补全缺失的分区名与视频简介。
- **四档低配降级保护与自由设置开关**：
  - 在「设置 → 界面设置」新增「首页沉浸看板」选项，提供「自动 / 始终开启 / 静态省流 / 关闭看板」4 种模式；
  - 「自动」模式下精准检测 TV 设备低内存（RAM <= 1.6GB 或堆内存 <= 192MB 或系统 isLowRamDevice），自动降级为静态底板省流模式（关闭高频大图解码与动画）；
  - 支持「关闭看板」一键恢复全屏密集网格展示，满足偏好高密度浏览的用户。

### 🐛 问题修复与代码加固
- **选集轨切集状态机加固**：修复选集面板处于打开状态时外部切集导致的分组与焦点索引未重置问题，统一接入 `LaunchedEffect(show, trackState)` 自动平滑居中最新集。
- **按键消费盲区修复**：修复主选集轨在无子分 P 时向下键被消费但无响应的问题，改为返回 `false` 让外层系统自然传递。
- **选集轨关闭契约收敛**：移除 `onClose` 默认空实现，强制显式传递，防止静默失效。
- **设备内存检测兜底**：修复 `isDeviceLowSpecForHero` 对 `totalMem == 0L` 异常状态的漏判，安全兜底为低配保护模式。
- **并发与线程安全加固**：为 `heroMetaCache` 补充主线程约束注释并在异步网络回传写入处增加 `withContext(Dispatchers.Main.immediate)` 保护。

## [v0.4.13] - 2026-10-28

### ✨ 新增功能
- **搜索页双区接力协同、紧凑键盘与 3 列宽幅网格重构 (P2-1)**：
  - 搜索结果分类顶栏（视频 / 番剧 / 影视 / 用户 / 直播）全面接入全站统一的极简 `TopNav`（无背景框文字 + 单色黑白滑动指示条），并在顶栏右侧提供轻量筛选胶囊，解决卡片 `Menu` 键冲突；
  - 重构左右分栏比例（228dp 紧凑窄左栏 + 约 620dp 宽幅右栏）与扁平化 6×6 `SoftKeyboard`，彻底清除硬编码白色，完整适配深浅双主题；
  - 落地三阶段「双区接力协同」架构（`Discovery` 双列全站热搜榜 / `Suggests` 双列宽敞搜索建议面板 / `Results` 宽幅结果网格 + 左栏下部关联建议接力列表）；
  - 升级视频、用户、直播为 3 列宽幅瀑布流网格（番剧/影视 4 列海报网格），单激活分类按需加载 + 150ms 防抖秒切。

### 🐛 问题修复
- **OTA 设置跳转移出主线程**：将 `UpdateDialog` 中的 `openUnknownSourceSettings`、800ms 守护降级及 Activity `ON_RESUME` 空壳秒退降级链路全量调度至 `Dispatchers.IO`，彻底杜绝低配电视主线程卡顿（>16ms）与掉帧。
- **更新说明版本匹配严谨化**：修复 `resolveLocalVersionNotes` 在本地版本未命中任何发布记录时强行取文档最新条目的问题，改为返回空列表并记录 Warn 日志，避免错误展示无关版本。
- **更新说明长文本连按手感优化**：引入唯一的 `scrollJob` 与 `targetScrollY` 累加目标，根治快速连按时目标被提前截断的现象；长按重复时自动采用即时 `scrollTo` 降低开销。
- **构建期资产校验强化**：`SyncChangelogAssetTask` 增加对 `CHANGELOG.md` 存在性的强校验（`check(source.exists())`），杜绝资产文件静默缺失。
- **代码格式与规范清理**：修复 `GithubApi.checkErrorMessage` 缩进、`TvFocusFeedback` 注解与 KDoc 顺序及函数行宽超标，保持全仓规范整洁。

## [v0.4.12] - 2026-10-27

### ✨ 新增功能
- **OTA 更新前展示详细更新说明**：重构更新弹窗为 620dp 大屏宽版卡片，升级前清晰展示「当前版本 → 目标版本、安装包大小、发布日期」及格式化后的中文更新内容，支持跨多版本升级时合并展示中间版本全部变更。
- **遥控器长文本滚动与关于页随时查阅**：更新说明区域支持电视遥控器方向键上下平滑滚动；在「设置 → 关于」新增「版本更新说明」按钮，且在无新版本时也可直接查阅当前版本更新记录。
- **自动化 Release Notes 发布管线**：升级 GitHub Actions 发版流水线，支持优先读取 `CHANGELOG.md` 并在缺失时自动按提交类型聚合生成中文更新日志。

### 🐛 问题修复
- **修复电视端点击「去开启安装权限」无反应的问题**：移除下载完成后的前置权限拦截弹窗，未授予未知来源权限时直接通过已验证可用的 `ACTION_VIEW` 调起电视系统安装器完成一键升级。
- **新增定制 TV 系统设置空壳秒退检测与自动降级**：在安装超时兜底页点击「去开启安装权限」时，若检测到电视固件空壳 Activity 秒退或静默忽略，自动降级打开应用详情/系统设置页并展示手动开启指引。

## [v0.4.11] - 2026-10-27

### 🔧 优化与调整
- 发布 OTA 在线升级全链路真机验证版本，端到端验证 GitHub API 检查、ghfast 下载加速、系统安装器覆盖升级与公共 `Download/` 目录备份流程。

## [v0.4.10] - 2026-10-27

### 🐛 问题修复
- 将安装失败兜底分支的文件检查与 `ACTION_VIEW` 调起全链路移入 `Dispatchers.IO` 后台线程，规避低配电视设备主线程卡顿与 ANR 风险。
- 固化安装结果事件流（`installEvents`）订阅前清理契约，防止 `replay = 1` 重放上一次遗留的陈旧安装状态。

### 🔧 优化与调整
- 优化后台安装阶段的弹窗关闭按钮文案为「关闭（安装将继续）」，补充安装包路径与体积审计日志。

## [v0.4.9] - 2026-10-27

### ✨ 新增功能
- 重构双轨 OTA 安装引擎：支持 `PackageInstaller` Session 流式安装广播监听与传统 `FileProvider + ACTION_VIEW` 跨进程显式授权兜底。
- 新增免 U 盘公共目录备份：下载完成后自动导出安装包副本至电视公共 `Download/` 目录，极端锁死自升级的电视可直接通过系统自带「文件管理器 → 下载」一键安装。

### 🐛 问题修复
- 恢复 `REQUEST_INSTALL_PACKAGES` 权限声明并引入 8 秒安装看门狗守卫，彻底解决雷鸟/TCL 等电视系统静默拦截导致的「安装中」界面假死问题。

## [v0.4.8] - 2026-10-27

### 🐛 问题修复
- 修复多分 P 视频选集精准起播与播放完毕自动切集时的画质、编码及音质继承逻辑。
- 修复 `PlayerViewModelTest` 分 P 测试用例在虚拟时间调度下的后台协程死锁问题，打通 CI 全量自动化测试。

## [v0.4.7] - 2026-10-26

### ✨ 新增功能
- 换装全新大屏专属经典粉蓝渐变小电视应用图标与 16:9 Leanback 电视桌面横幅（640×360）。
- 修正 Adaptive Icon 默认底色，消除部分电视桌面出现的暗黑边框。

## [v0.4.6] - 2026-10-26

### 🐛 问题修复
- 移除过早执行的 `revokeUriPermission` 权限撤销逻辑，修复系统安装器读取更新包中途权限断开的问题。
- 将 OTA 更新包独立收敛至 `cacheDir/ota_packages` 专属目录，避免清理图片缓存时误删待安装包。

## [v0.4.5] - 2026-10-25

### 🔧 优化与调整
- 加固发布签名安全机制，将正式版签名证书迁移至 GitHub Secrets 托管。
- 在发布流水线新增 `apksigner` 证书校验与 `versionCode` 防回退门禁，保障 OTA 覆盖升级连续性。

## [v0.4.4] - 2026-10-25

### 🔧 优化与调整
- 发布应用内 OTA 自动覆盖升级验证版本，验证统一签名链路下的版本递增与覆盖安装。

## [v0.4.3] - 2026-10-25

### 🐛 问题修复
- 为 OTA 更新安装包补充全局可读标志，并通过 `grantUriPermission` 显式向系统包安装器授予跨进程读取权限。
- 完善 `file_paths.xml` 存储路径声明，提升跨 Android 版本的安装兼容性。

## [v0.4.2] - 2026-10-24

### 🔧 优化与调整
- 固化统一发布签名配置，解决应用内自更新签名冲突问题。
- 更新「设置 → 关于」页面的开源项目地址与展示说明。

## [v0.4.1] - 2026-10-24

### ✨ 新增功能
- 统一重构主页、个人页、分区页与番剧页顶部导航栏，去除胶囊背景框与粗边框，升级为极简文字搭配底部滑动指示条。

## [v0.4.0] - 2026-10-23

### ✨ 新增功能
- 落地大屏焦点微交互规范：全局视频卡片支持 1.06x 弹性获焦缩放与深浅双主题自适应高对比辉光/阴影反馈。
- 全面清理硬编码暗色文本与背景，修复浅色主题下抽屉与文本对比度不足的问题。

## [v0.3.0] - 2026-10-22

### ✨ 新增功能
- 收敛全局圆角规范（`BVShape`）与深浅双主题高对比色板，播放器时间码统一采用等宽数字排版（`tnum`）。

### 🐛 问题修复
- 修复多集视频自动连播时的状态同步问题。

## [v0.2.0] - 2026-10-21

### 🐛 问题修复
- 修复左侧可折叠导航抽屉在浅色主题下的文字与图标反色显示问题，优化顶部导航排版。

## [v0.1.0] - 2026-10-20

### ✨ 新增功能
- 完成 BTV 首个重构版本：基于单 Activity + Navigation-Compose + Hilt 依赖注入与纯 Media3 播放引擎架构，采用独立包名支持与原版应用共存。
