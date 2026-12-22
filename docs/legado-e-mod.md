# legado-E 定制版交接说明（mod/legado-e）

本文件是给「接手继续开发的 AI / 人」看的。原始定制版说明见本仓库根目录 `docs/开发说明.md`（对应另一个基座 `mod/archive`，架构不同，**不能直接 cherry-pick**），本文件只讲 `mod/legado-e`。

## 1. 仓库与分支

- 仓库：https://github.com/550-q/legado-mod-ziyongxiugai
- 工作分支：`mod/legado-e`（唯一开发分支，所有改动都提交在这里）
- 上游：https://github.com/Luoyacheng/legado-E（阅读Sigma）
- 远端：`mine` 指向本仓库；**不要 force push，不向上游提 PR**
- 本地工作副本：`/home/user/Doubao/chats/<当前会话>/work/legado-e-mod`（若不存在可按第 2 节重新克隆）

## 2. 环境与构建

- 构建走 GitHub Actions，**不要本地编译**（本机没有 Android SDK / 只有 JDK 11）
- workflow：`.github/workflows/build-apk.yml`，push 到 `mod/legado-e` 自动触发，也可手动 dispatch
- 签名：仓库内 `.github/workflows/legado.jks`，alias `legado`，store/key 口令均 `gedoor_legado`
- 包名：`io.legado.app.release`（可与 legado-E 官方正式版覆盖安装）
- 版本号自动生成：versionName `3.YY.MMDDHH`，versionCode = Unix 分钟 + 10000000，**只增不减**

命令行流程（gh CLI 已登录 550-q）：

```bash
git add -A
git -c user.name="550-q" -c user.email="550-q@users.noreply.github.com" commit -m "改动说明"
git push mine HEAD:mod/legado-e          # 触发 Action
gh run list -R 550-q/legado-mod-ziyongxiugai --limit 1 --json databaseId,status,headSha
gh run view <id> -R 550-q/legado-mod-ziyongxiugai --json status,conclusion
gh run download <id> -R 550-q/legado-mod-ziyongxiugai -D apk/latest
```

构建约 8~12 分钟；轮询用短命令 + 等待，不要跑超长 sleep。`gh run download` 偶发 `unexpected EOF`，重试即可。

发正式版（Release）：

```bash
gh release create e-apk-<versionCode> <apk路径> -R 550-q/legado-mod-ziyongxiugai \
  --title "阅读 legado-E Mod <versionName> (<versionCode>)" --notes-file notes.md
```

发行说明只列新增功能，不列调试修复。

## 3. 架构要点（决定改动方式）

legado-E 与老基座是两个世代的代码：约 849 个 kt、0 个 Compose（全 View）、Room DB version=89；老基座约 1467 个 kt、202 个 Compose、DB 113。同名文件在 E 里普遍小得多（ReadBookActivity 651 行 vs 6513 行）。

因此：**所有移植都是「按老 View 架构重写」**，不能 cherry-pick，只参考 `mod/archive` 的实现思路。

## 4. 已交付功能（第一版 6 项已进入 updateLog 与 Release e-apk-39930787，第 7 项为 2026/12/06 补充）

1. 添加本地书籍先选分组 —— `ui/book/import/local/ImportBookActivity.kt`
2. 正文长按菜单编辑 —— `help/config/ContentSelectMenuConfig.kt`、`ui/book/read/config/ContentSelectMenuConfigDialog.kt`、`ui/book/read/TextActionMenu.kt`
3. 添加文本选择辅助放大镜（200%）—— `ui/book/read/SelectionMagnifierTouchHandler.kt`、`page/ReadView.kt`
4. 朗读定时（按秒/自定义、可暂停或停止、只对本次朗读生效）—— `service/BaseReadAloudService.kt`、`ui/book/read/config/ReadAloudDialog.kt`
5. 阅读跳转历史 —— `model/ReadJumpRecord.kt`、`model/JumpHistoryStore.kt`、`model/JumpHistoryFile.kt`、`model/ReadBook.kt`、`ui/book/info/BookInfoActivity.kt`、`ui/book/read/ReadBookActivity.kt`
6. 长按「浏览器」弹网页搜索窗口 —— `help/config/SelectionSearchEngineConfig.kt`、`ui/book/read/SelectionWebSearchDialog.kt`、`res/layout/dialog_selection_web_search.xml`
7. 朗读与跳转记录配合（2026/12/06 补充）——
   - 跳转记录按书持久化：`book_cache/<书>/jump_history.json`（`model/JumpHistoryFile.kt`），内存里 `ReadBook.jumpHistory` 只放当前书，进出书时从文件装载/写回，各书互不干扰
   - 朗读中点「恢复阅读位置」→「退出」：立即 `ReadAloud.stop` 并删除本书记录与文件
   - 朗读菜单「后台」：`ReadAloudDialog.CallBack.toBackstage()` → 阅读页 `keepJumpHistoryOnFinish`，直接 finish 回书架、不弹提示、不停止朗读，记录保留到下次打开本书再点「退出」
8. WebDAV 阅读进度同步改造（2026/12/09 补充）——
   - 请求节流：`lib/webdav/WebDavThrottle.kt`，所有 `WebDav` 请求经 `WebDav.throttledCall()` 发出，全局串行 + 120ms 最小间隔 + 30 分钟滑动窗口配额（300 次）
   - 熔断：连续 2 次 5xx 或 429 → 冷却 20 分钟，冷却截止时间存 SharedPreferences，进程重启仍生效；冷却期内请求抛 `WebDavCooldownException`，上层整轮跳过
   - 增量：`AppWebDav.downloadAllBookProgress()` 用一次 PROPFIND 清单 + `webDavProgressMtimeIndex`（pref 里文件名→lastModify）判断远端是否变化，只 GET 变化的书
   - 启动同步推迟 8 秒（`AppWebDav.startupSync()`），`App.onCreate` 不再直接全量拉取
   - 上传去重：`uploadedFingerprints` 记录本进程内最近一次成功的 `章节:位置`，进度没变不再 PUT
   - 日志：批量同步失败不再逐条打堆栈，每轮输出一条「更新/跳过/失败 + 本轮请求数 + 窗口已用」，方便直接验证限流是否生效；新增文案 `webdav_sync_paused`
   - 恢复入口：设置里重新保存 WebDav 配置会 `WebDavThrottle.reset()` 清空冷却与窗口计数
   - 冷却期提示：`WebDav.upload()` 的 `onFailure` 不再把 `WebDavCooldownException` 包成 `WebDavException`，否则 `AppWebDav` 的冷却分支接不到、只能弹「上传失败」
   - 404 语义：`checkResult()` 对 404 抛 `ObjectNotFoundException`；批量拉取时 `getBookProgress(onNotFound)` 回调标记，算「跳过」而不是「失败」
   - 建目录日志：`makeAsDir()` 冷却期内入口直接返回 false，不记日志；冷却在请求途中被触发时（如旧冷却刚过期又吃到 503），`onFailure` 里对 `WebDavCooldownException` 直接 return，避免冷启动一次刷 5 条「创建目录失败」
   - 注意：进度增量依赖服务端返回 `getlastmodified`，取不到（lastModify<=0）时不写索引，避免永久跳过

9. 全文搜索跳转崩溃修复（2026/12/11 补充）——
   - 现象：本地 txt 含图片链接的书，搜索后逐条点开搜索结果加载图片时闪退回书架；崩溃栈 `IndexOutOfBoundsException: Index 0 out of bounds for length 0`，`ArrayList.get` ← `ReadBookActivity.k0`（jumpToPosition，R8 把 searchResultPositions 内联进来）
   - 根因：正文图片加载会触发整章重新排版，`ReadBook.curTextChapter` 已换成新的 `TextChapter` 但 `pages`（ArrayList）还是空的，此时 `ReadBookViewModel.searchResultPositions` 里 `pages[pageIndex]` 直接下标越界；旧版其余路径靠 `pages.isEmpty()` 兜底，只有全文搜索定位没有
   - 修复：`searchResultPositions` 返回类型改为 `Array<Int>?`，`pages` 为空、页面 `lines` 为空、搜索词在正文里定位不到（`index < 0`）都返回 null；`jumpToPosition` 对 null 只打日志不跳转
   - `jumpToPosition` 遇到 `pages` 为空时走 `waitLayoutThenJumpToSearch()`：主线程每 50ms 轮询一次，最多 5 秒，等当前章节产出页面后再定位，章节被切走（`chapter.index != searchResult.chapterIndex`）就放弃
   - `SearchMenu` 四个翻页按钮合并到 `jumpToSearchResult(step)`，列表为空直接 return；`updateSearchResultIndex` 也补了空列表保护（原来空列表会算出 -1）
   - 崩溃报告里的版本是 `3.26.112814 / 39930787`（第一版 11/28 包）、包名 `io.legado.app.releaseX`，和 WebDAV 两次提交（12/09）无关

10. 一键缓存本书图片（2026/12/11 新增）——
   - 入口：阅读页右上角更多选项 →「缓存本书图片」，紧跟「图片样式」下方（`res/menu/book_read.xml` 的 `menu_cache_book_images`）
   - 用途：导出 EPUB 时 `ExportBookService.fixPic()` 只打包 `BookHelp.getImage(book, src)` 已存在的缓存文件，以前必须逐章打开让阅读页按需缓存；现在一次跑完
   - 实现：`help/book/BookImageCache.kt`。按章 `BookHelp.getContent()` 取正文 → `ContentProcessor.getContent()` 做和阅读页/导出一样的替换处理 → `BookHelp.flowImages()` 提取 img 地址（相对地址按 `chapter.url` 转绝对，和导出 `fixPic` 一致）→ `ImageProvider.cacheImage()` 落盘到 `book_cache/<书>/images`，epub/pdf/mobi 从本地包内取图，网络图走 `BookHelp.saveImage`
   - 并发 3，图片地址全局去重，已存在的文件直接跳过计数；正文取不到（在线书没缓存正文）的章节跳过并在结果里提示
   - UI：`cacheAllBookImages()` 先确认弹窗 → `progressDialog` 横向进度（按章节数）+ 取消按钮；取消/离开阅读页会停止，已缓存的图片保留，再次执行只补漏
   - 结果 toast「新增 x 张，已有 y 张，失败 z 张」，同时写一条 AppLog

11. 图片样式不再改写翻页动画（2026/12/14 修复）——
   - 现象：阅读页「图片样式」选到 `SINGLE`（单图）后，本书翻页动画被强制改成「覆盖」(PageAnim.coverPageAnim=0)，再切回其它图片样式也不会恢复
   - 根因：上游两处在设置图片样式时顺手 `book.setPageAnim(0)`：`ReadBookActivity` 的 `menu_image_style` 选项回调、`ReadBook.upWebBook()` 首次打开从书源规则继承 `imageStyle=SINGLE` 时
   - 修复：两处都删掉对 `pageAnim` 的改写（连同 `binding.readView.upPageAnim()`），图片样式只影响排版；翻页动画完全由用户自己的设置决定
   - 排版层无依赖：`TextChapterLayout` 只在 `FULL` 分支里判断 `pageAnim != scrollPageAnim`，`SINGLE` 分支不依赖具体动画，滚动/覆盖/滑动/仿真都能正常翻页
   - 注意：已经被旧版本写成 0 的书（`config.pageAnim=0`）不会自动还原，需要用户手动再选一次翻页动画

12. 单图样式不再让标题固定独占一页（2026/12/14 优化）——
   - 上游行为：`SINGLE` 下标题排版完无条件 `prepareNextPageIfNeed()`，每章都会先来一页只有标题的扉页（标题水平居中、竖直居中）
   - 新行为：`TextChapterLayout.getTextChapter()` 先判断正文第一段是否「以图片开头」（`isFirstContentImage()`，支持 `<img>` 与 `<usehtml>` 块、`[newpage]`），只有紧跟图片时才保留标题独占一页（仍居中，图片仍单独成页）；后面是文字则标题按「标题位置」设置排在页首，正文接着排
   - `setTypeText()` 新增 `titleOwnPage` 参数：竖直居中与水平居中（原 `imageStyle == SINGLE` 条件）改为只看这个参数，标题隐藏（`titleMode=2`）或分卷名分支不变
   - 结果：图多章节仍旧 标题页 → 图1 → 图2…；普通文字章节不再多出标题页

13. 正文文本选择放大镜尺寸调整、上移与跟随方式（2026/12/21）——
   - 尺寸与倍率：`ReadView` 中放大镜先由 200×72dp / 200% 加倍到 400×144dp / 400% 验证，再按用户要求把宽度减四分之一到 300dp、高度保持 144dp，倍率降到 280%（原 400% 的 70%），144dp / 280% 对应源高度约 51dp，约可显示三行正文；宽度仍按屏幕宽度减 8dp 兜底
   - 上移防遮挡：原来用系统默认纵向偏移（-42dp），72dp 高的放大镜底边只比源点高约 6dp，且改用 144dp 后默认偏移会让窗口盖到手指。现在通过 `setDefaultSourceToMagnifierOffset(0, offsetY)`（旧包名走 `setOffset` 反射）显式指定：上方显示时窗口底边距源点 48dp，下方显示（距顶部不足 高度+48dp+32dp 时翻转）时窗口顶边距源点 48dp；注意 `show(x, y)` 的窗口中心 = 源点 + offsetY，所以 offset = ±(48dp + 高度/2)
   - 跟随方式最终定为「放大镜窗口以手指位置为中心」：长按选词和松手后拖动手柄都传手指坐标（`ReadBookActivity.onTouch` 里 `readView.showSelectionMagnifierAt(event.rawX, event.rawY)`，`ReadView.showSelectionMagnifierAt()` 减去视图屏幕坐标后调用 `showSelectionMagnifier`）。曾尝试改用手柄尖端选区边界做锚点以让选区居中，但选区边界逐字跳变导致卡顿，且选到段落尾部时选区不再移动、放大镜停在段尾跟不上手指，观感差，已按用户要求回退为手指跟随并去掉平滑插值逻辑
   - 镜内内容垂直居中：手柄图标中心在手指按点上方约半个手柄高度（12dp），以手指为源点居中时镜内文字整体偏上。拖动手柄时在 `showSelectionMagnifier()` 里加 `sourceOffsetY = -magnifierContentLift`，把放大内容中心上移；该补偿量先取 12dp，用户实测拖到选区边缘时选区仍有部分露在镜外、仍偏上，调整为 22dp（约一行正文），使选区在镜内整体下移约半行并居中。窗口位置不变——Android 10+ 用四参数 `Magnifier.show(sourceX, sourceY, windowCenterX, windowCenterY)` 分别指定内容中心和窗口中心（窗口中心仍按手指 + ±(gap+height/2) 计算），Android 9 回退到两参数 `show(x, y + sourceOffsetY)`（窗口会随之上移同样距离）。长按选词不传偏移、保持原样
   - 长按选词与拖动手柄现在共用同一套 `showSelectionMagnifier()`，仅传入的手指坐标来源不同；输入框用的 `SelectionMagnifierTouchHandler` 未动

文案 key 已在 `values` / `values-zh` / `values-zh-rHK` / `values-zh-rTW` 四套同步。

14. 「恢复阅读位置」弹窗文字颜色自适应背景（2026/12/22 修复）——
   - 现象：白天主题下主色调偏深（共存版新装默认主题也是这种情况）时，「恢复阅读位置」弹窗的提示、时间、摘要和章节名为白色，而弹窗背景来自主题「背景色」的浅色，文字看不清
   - 根因：`ReadBookActivity.showJumpHistoryDialog()` / `createJumpHistoryRow()` 里自定义 TextView 使用 `primaryTextColor` / `secondaryTextColor`，它们按 `ThemeStore.primaryColor` 的明暗选色；而 `DialogExtensions.applyTint()` 给弹窗设置的 `filletBackground` 取 `ThemeStore.backgroundColor`，两者判断来源不一致
   - 修复：进入弹窗时用 `ColorUtils.isColorLight(ThemeStore.backgroundColor(this))` 判断弹窗背景明暗，提示、时间、摘要、章节名改用 `getPrimaryTextColor(...)` / `getSecondaryTextColor(...)` 按背景明暗取色；进度号和「退出 / 取消」按钮继续用 `accentColor`，弹窗标题继续走 AlertDialog 默认主题
   - 注意：只调整「恢复阅读位置」弹窗，不修改全局 `primaryTextColor` / `secondaryTextColor` 语义，避免影响其它界面

## 5. 硬性约定（沿用）
1. `app/src/main/assets/updateLog.md` 只在顶部追加新条目，不覆盖
2. 新增文案四语言包同步
3. `layout/` 与 `layout-land/` 有同名布局时两边一起改
4. Compose 属性用 `mutableStateOf`；函数类型参数放最后
5. 不提交构建产物、不提交签名口令
6. 不 force push，versionCode 只增不减
7. 只实现用户点名的功能，不顺手改别的

## 6. 已踩过的坑

- legado-E 的 `Magnifier.Builder` 在 compileSdk 36/37 下没有 `setZoom`/`setOffset`，只能用反射兼容
- 一个类只能有一个 `companion object`：给 `ContentTextView` 加静态字段时先看有没有已有 companion（曾因此编译失败）
- 阅读页重新分页会被状态栏显隐触发：用 `ContentTextView.suspendFormat` 在 onPause 挂起、onWindowFocusChanged(true) 先补排版再恢复，并在 onDraw 里对空 `visibleRect` 兜底 return，否则会 `IllegalStateException: visibleRect 为空`
- 长按菜单定位要用窗口坐标 + 真实宽高校正，否则压住选中文字
- BottomSheet 首次弹出只有一条高度：给根布局显式 90% 高度 + `post { behavior.setState(EXPANDED) }`
- `ReadBook.curTextChapter` 已存在不代表排版完成：图片加载/重新分页期间 `pages` 是空 `ArrayList`，任何 `pages[0]`、`pages[pageIndex]`、`lines[0]` 直接下标都会抛 `IndexOutOfBoundsException`，新增用到章节页面的代码必须先判 `pages.isEmpty()`
