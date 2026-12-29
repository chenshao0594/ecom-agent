# 项目系统审查与修复

基线为 `v1.0.0` 的 `f63832e`。基线共 325 个受版本控制的文件，含 108 个 Java、37 个 Python、37 个 Vue、10 个 TypeScript、80 个 SQL 文件。按模块核对功能入口、权限、数据来源、后台任务、失败恢复和演示脚本。检查了迁移顺序和权限标识，对涉及越权、金额、库存和外部执行的路径做了重点代码复查。

下表按业务影响归并为 20 组。最后一列给出相关自动化用例或复查方式。集成脚本覆盖关联流程，不能据此推断每个异常分支都经过故障注入。

## 访问控制和多人操作

| 编号 | 出现的问题和影响 | 修复位置与行为 | 复查依据 |
| --- | --- | --- | --- |
| 01 | 同店同 SKU、同规格重复选品会改写其他团队的商品来源，可能因此获得原档案访问权 | `Tasks.finish` 在更新语句中检查发起人商品范围。无权更新时只保留本次候选，不返回档案 ID，报告按实际归档数展示 | `OperationsTest`、`TaskDetail.vue` |
| 02 | 排队或执行中撤回报价、市场证据访问权，任务仍可继续 | `Tasks.permissionIssue` 复核原始资料的店铺、上传人数据范围。失权暂停，恢复前重新校验 | `OperationsTest`、`pilot.py` |
| 03 | 广告实验详情和操作申请未同时按来源商品、实验的数据范围检查 | `AdExperiments` 校验商品范围，`MerchantActions.sourceValid` 在审批与执行时重新检查申请人能否访问原单 | `OperationsTest`、`operating_cycle.py` |
| 04 | 一个请求跨越外部读取或图片上传，后续事务仍可能沿用撤权前的权限 | `PermissionService` 仅在当前事务复用授权。每个受控执行阶段由 `MerchantActions.ready` 再检查执行权 | `MerchantActionsTest` 模拟读取期间撤权，确认没有提交 |
| 05 | 切换用户时角色或店铺列表可能回填给错误用户，已停用角色不可见，保存可能覆盖其他管理员的更新 | `AdminPanel.vue` 限制重复打开与保存，角色选项和已选项一起读取。`PermissionController`、`Iam` 校验原分配，允许保留或移除旧停用角色 | `rbac.py` 验证已停用角色及旧分配冲突 |
| 06 | 权限信息失效后旧工作台仍可见，退出或切换企业时晚到的刷新、下载可能影响新会话 | `auth.ts`、`iam.ts` 失效时清理对应入口，退出期间拦截刷新，文件读取结束再核对会话 | `tenant_auth.py` 注入权限信息 403，复查异步返回路径 |
| 07 | 跨站打开商品链接或手动切店可能在错误站点下显示原商品或任务 | `Workspace.vue`、`Products.vue`、`TaskDetail.vue` 让详情跟随记录所属店铺，主动切店退出旧详情 | `cross_site.py` 验证英国站深链、刷新及切回美国站 |
| 08 | 任务首次加载或事件流短暂失败后不再更新，失权后可能保留旧画面 | `api.ts`、`TaskDetail.vue` 对临时故障重取快照并续接事件，401、403、404 停止重试，清理旧画面和延迟返回的票据 | `workspace_ui.py` 注入一次 503，`pilot.py` |

## TikTok Shop、桌面与任务执行

| 编号 | 出现的问题和影响 | 修复位置与行为 | 复查依据 |
| --- | --- | --- | --- |
| 09 | 同浏览器多企业登录覆盖桌面 Cookie，导致原标签页无法接管或重连 | `AuthController`、`LoginUser`、`SellerLoginApi`、`nginx.conf`、`desktop.py`、`SellerDesktop.vue` 使用分企业、用户和终端的路径，清理旧路径 Cookie，保留票据和会话校验 | `seller_desktop.py` 双标签页、验证码重试、实际 noVNC 和退出撤权 |
| 10 | 桌面尚未领取就按心跳过期，卖家配置替换后仍可能显示旧授权 | `SellerLogin` 排队只检查总时限，领取后检查心跳。正式授权须匹配当前配置指纹、店铺、站点与有效期 | `SellerLoginTest`、`runtime_recovery.py` |
| 11 | 跨 UTC 月份仍能使用上月预留的模型额度 | `ResearchBudget.authorize` 发放前复核预留账期，要求重新预留 | `ResearchBudgetTest`、`model_budget.py` |
| 12 | 分页不全、总数变化、重复编号或越界时间可能形成缺行快照。旧版游标缺少计数依据 | `TikTokShop` 校验分段总数、游标和更新时间。`PlatformSync` 拒绝同段重复订单和同批重复商品，允许下一段的新修订。旧游标停止并按原范围新建批次，失败不推进水位 | `PlatformSyncTest`、`tiktok_sync.py`、`runtime_recovery.py` |
| 13 | 失去操作权限的负责人仍占用自动对账扫描名额，停止跟踪后界面隐藏原因 | `PlatformAutoCheck` 停止不再获授权的跟踪，记录审计和原因。`ShopSync.vue` 单独展示原因。停用连接清除跟踪指针 | `PlatformSyncTest` 覆盖角色撤销与停用 |
| 14 | 台账自定义列可随对账差异明细返回，包括历史记录 | `PlatformReconciliation` 写入及读取时仅保留订单、库存对账所需字段。原始资料仍按原权限保存 | `PlatformSyncTest` 覆盖旧记录读取 |

## 经营、财务与演示

| 编号 | 出现的问题和影响 | 修复位置与行为 | 复查依据 |
| --- | --- | --- | --- |
| 15 | 账期可产生 1,000 行打款或银行记录，资料入口只收 500 行 | `Materials`、`WorkbookInput` 对两类资料统一 CSV 和 XLSX 上限为 1,000 行，仍限 1 MB，其余类型仍为 500 行 | `PlatformSyncTest` 覆盖 CSV 501、1,000、1,001 行，`finance_cycles.py` |
| 16 | 不同成员提交、审批仓库锁库申请时，重新加载分配清单可能触发 500 | `ListingInventory` 对重新解析的站点清单做独立复制，避免修改不可变集合 | `PlatformSyncTest` 双成员锁库、`allocation.py` |
| 17 | 过期或未来库存仍参与补货判断，缓存的每日清单不能随时间失效 | `StockPlanning`、`ListingInventory`、`DailyBriefs` 按 24 小时和最多 60 秒未来偏差判断，跨日或库存有效性改变后重新计算 | `PlatformSyncTest` 对同一快照调整时间复验 |
| 18 | 月末跨日采集只取部分仓库，容易把缺数解释成低库存 | `PeriodReviews.closingStock` 取当日最近一次整批处于日内的成功快照，无符合条件的批次时不填零 | `PlatformSyncTest` 跨日、回退与无可用批次，`period_review.py` |
| 19 | 报价过期、复查到期与界面默认日期混用 UTC 和店铺日期，夏令时附近可能差一天 | `Store.shopToday`、`Research`、`Operations` 与工作台统一店铺日历。模型账期及按 UTC 约定的财务窗口保持原口径 | 日期调用点复查、`operating_cycle.py`、`cross_site.py` |
| 20 | 已有连接起始日过晚或当天留下失败的同步、结算批次时，演示初始化无法生成昨日对账 | `infra/demo.py` 显式补拉昨日，复用覆盖完整的成功批次，旧失败或窗口不全时使用可重复的重试编号 | `test_demo.py`、连续运行两次演示初始化 |

## 升级和验证范围

- MySQL 的 Flyway V82 新增同步批次商品编号表，V83 只为应用账号授予该表的查询、插入权限。没有分仓行的商品也参与去重。V84 标记旧版刚读完订单、尚未开始读取库存的空游标批次，升级后按原范围重读。历史已完成批次不回填，原报告保留。
- 升级时一起更新 Web、Java 和桌面服务。旧页面如仍使用旧桌面路径，重新登录后再领取接管票据。
- 本机验证通过 JDK 21 和 H2 测试 121 项、Python unittest 17 项、前端类型检查和生产构建。分阶段执行了 23 个集成验收脚本，使用独立 MySQL、Redis、Chrome、noVNC、模拟卖家和仓库。分页和升级改动后重跑了同步与重启恢复，命令见 [README](README.md)。
- 默认 8780 演示保留原有数据升级至 V84，8 个 Compose 服务健康。Chrome 验证了工作台、管理端、商品草稿和资质预检、财务、评价、关键词、月报以及选品评测。固定回归集 20/20，另一个合成行业样例按设计保留一组排序差异，用于演示偏差定位。
- 未连接正式卖家账号或真实仓库，未发起付费模型调用、正式平台写入或银行交易。真实接口返回差异、跨地区授权、生产负载与历史数据影响尚需单独核验。代码修复不追溯修改历史归属、快照或原始资料。
