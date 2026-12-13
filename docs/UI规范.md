# LumixHub UI 规范（风格 B · 纯黑专业工作台）

本文件是 0.5.45 UI 重构的唯一视觉与组件约定。改页面时按这里写，不要再手写颜色常量、
GradientDrawable 和零散的 TextView 样式。

## 一、视觉方向

- 纯黑画布 + 分层深灰卡片 + 近白主操作色；**金色退场**，只保留一个语义暖色 `M3.WARM`
  用于闪光 / 曝光标记。
- 语义色只表示状态，不做装饰：`M3.OK` 已连接/成功、`M3.WARN` 进行中/注意、
  `M3.ERROR` 失败、`M3.TEXT_3` 未连接/占位/禁用。
- 界面语言：中文为主，术语沿用现有叫法（相机文件、实时取景、灯光控制…）。
- 设备：主力是 1200×2000 平板（sw800dp）。所有页面都要在宽屏（≥720dp）下利用好横向空间，
  窄屏（手机）不能崩、不能挤。

## 二、颜色（全部从 `com.fish.lumixhub.M3` 取，禁止写死色值）

| 角色 | 常量 | 用途 |
|---|---|---|
| 画布 | `M3.BG` #000000 | 页面底 |
| 栏 | `M3.SURFACE` #0A0B0D | 顶栏 / 导航栏 / 面板 |
| 卡片 | `M3.SURFACE_CONTAINER` #111214 | 主卡片 |
| 抬升 | `M3.SURFACE_CONTAINER_HIGH` #18191C | 次按钮 / 高亮卡片 |
| 输入 | `M3.SURFACE_CONTAINER_HIGHEST` #202226 | 图标底 / 输入框 |
| 描边 | `M3.OUTLINE_VARIANT` #1F2125 | 1dp 细线 |
| 强描边 | `M3.OUTLINE` #34373D | 未选中芯片 / 幽灵按钮 |
| 主文字 | `M3.ON_SURFACE` #F2F3F5 | |
| 次文字 | `M3.ON_SURFACE_VARIANT` #9DA2AB | |
| 三级文字 | `M3.TEXT_3` #6E747E | 占位 / 禁用 / 分组标签 |
| 主操作 | `M3.PRIMARY` / `M3.ON_PRIMARY` | 近白实心按钮 |
| 选中容器 | `M3.PRIMARY_CONTAINER` / `M3.ON_PRIMARY_CONTAINER` | 选中芯片 / 导航指示 |
| 危险 | `M3.ERROR` / `M3.ERROR_CONTAINER` / `M3.ON_ERROR_CONTAINER` | |
| 状态 | `M3.OK` / `M3.WARN` / `M3.WARM` | 只用于状态 |

旧页面里的 `com.fish.NativeRes.C_*` 与 `com.fish.UiKit` 仍然可用（它们同步 M3 色板），
但新改造的代码一律用 `M3` + `Ui`。

**例外一：信号可视化色板。** 取景页的假色（false color）色带这类「用固定颜色标出信号位置」的
色板不属于界面色，可以写死色值 —— 但必须集中定义在一处（现在是 `LiveAnalyze.FALSE_COLORS`）、
在注释里写明理由，不得散落到页面代码里。

**例外二：开屏品牌色。** 开屏的极光底（`SplashAurora`）用四个极光色（青 / 蓝 / 紫 / 品红），
它们取自 LumixFlash 时代的图标，不属于 M3 界面色板 —— 只允许出现在开屏这一屏，
色值集中定义在 `SplashAurora` 顶部，不得带进任何页面、卡片或图标。
改色板只改这一处。

## 三、刻度

- 间距：`Ui.S1`=4 `S2`=8 `S3`=12 `S4`=16 `S5`=20 `S6`=24 `S7`=32（dp）
- 圆角：`Ui.R_S`=8 `R_M`=12 `R_L`=16 `R_XL`=24
- 可点击最小高度：`Ui.TOUCH`=44dp；列表行 ≥ 52dp
- 字号：h1 30 / h2 22 / h3 17 / 正文 14 / 次级 12 / 分组标签 11
- 数值读数一律用 `Ui.num()`（等宽数字），避免数字跳动时抖动

## 四、组件（`com.fish.lumixhub.Ui`）

容器与骨架
- `Ui.page(ctx)` 页面根：纯黑 + **clickable**（必须，否则触摸会穿透到下层页面）
- `Ui.scaffold(act, title, back)` → `Scaffold{root, bar, scroll, body}`；内容 addView 到 `body`
- `Ui.appBar(act, title, back)` → `AppBar{view, actions, title}`；`addIcon(type, l)` / `addText(s, l)`
- `Ui.card(ctx)` 静态卡片；`Ui.clickCard(ctx, l)` 可点击卡片（带水波纹 + 按下缩放）
- `Ui.vbox / hbox / gap / hairline / vline / lp / lpMargin / sectionTitle / group`
- `Ui.wide(ctx)` 宽屏判定（≥720dp）；`Ui.panes(ctx, left, right, leftWeight)` 双栏

文本
- `Ui.h1 / h2 / h3 / body / caption / label / num / text(ctx,s,sp,color,bold) / oneLine(tv)`

按钮与选择
- `Ui.button(ctx, s, style, l)`，style：`BTN_PRIMARY`（每屏只用一个主操作）、
  `BTN_SECONDARY`、`BTN_GHOST`、`BTN_TEXT`、`BTN_DANGER`
- `Ui.buttonRow(ctx, v...)` 等宽并排
- `Ui.chip(ctx, s, selected)` 筛选芯片；`Ui.Segmented(ctx, labels, sel, cb)` 互斥分段
- `Ui.iconButton(ctx, iconType, color, l)` / `Ui.textAction(ctx, s, l)` / `Ui.iconCircle(...)`

参数与开关
- `Ui.Slider(ctx, label, unit, min, max, step, value, cb)` → `view / setValue / value / setLabel / setMuted`
  （步长由调用方给，组件按 step 换算进度）
- `Ui.SwitchRow(ctx, title, sub, checked, listener)` → `view / sw / setChecked / setSub`

列表与状态
- `Ui.row(ctx, icon, title, sub, l)` 图标 + 主副文案 + 箭头
- `Ui.Kv(ctx, k, v)` 键值行；`Ui.dot(ctx, tone, sizeDp)` 状态点；
  `Ui.badge(ctx, s, tone)` 语义徽标
- `Ui.empty(ctx, icon, title, sub, actionText, l)` 空状态
- `Ui.progress(ctx, indeterminate)` 4dp 进度条

弹层（`com.fish.lumixhub.UiDialog`）
- `info(act, title, msg)` / `confirm(act, title, msg, pos, onPos, neg, onNeg)`
- `input(act, title, hint, def, onText)` / `sheet(act, title, items, icons, onPick)`
- `snack(act, msg)` 页内暗色提示条（**替代 Toast**）；`toast(ctx, msg)` 仅后台线程兜底

图标（`M3Icon`，24dp 线性，编号固定只增不改）
HOME PHOTO CAMERA BOLT SEARCH STACK FACE CHEVRON BACK REFRESH SETTINGS FOLDER CLOSE CHECK
PLUS MINUS INFO WARNING DOWNLOAD TRASH SHARE PLAY PAUSE GRID LIST FILTER STAR TIMER SUN LINK
WIFI BLUETOOTH BATTERY MORE EDIT CROP SLIDERS LAYERS EYE LOCK SORT QR SWAP ARROW_UP ARROW_DOWN
TARGET POWER SPARKLE CHEVRON_DOWN CHEVRON_UP

## 五、页面结构约定

1. 页面根用 `Ui.page()`，挂到 `android.R.id.content`，`MATCH_PARENT`；
   入场/退场沿用页面现有的 `M3Motion.pageIn` / `M3.exitAndRemove`。
2. 标准页：`Ui.scaffold` → 顶栏 + 滚动内容列；内容按「分组标签 + 卡片」组织。
3. 每屏最多一个 `BTN_PRIMARY`；危险操作必须先 `UiDialog.confirm`。
4. 状态优先用「状态点 + 一句话」表达，不要用大段文字。
5. 空列表给 `Ui.empty`，不要留白屏；加载中给 `Ui.progress` 或文案。
6. 宽屏：内容明显偏宽的页面（文件网格、参数表）用 `Ui.wide()` 切换列数或双栏。
7. **「画面 + 控制」类页面按朝向摆，不按宽度**（取景、遥控、编辑预览）：
   横屏（`Ui.sideMode()`）把控制放侧边，竖屏把控制放在画面下方。
   ★ 不要拿 `Ui.wide()` 当朝向用：主力平板竖屏就有 800dp，`wide()` 在竖屏同样为真，
   竖屏走侧栏会把画面挤成一条。判断朝向一律用 `Ui.landscape()` / `Ui.sideMode()`。
8. 侧栏宽度不写死：按屏宽取 28%，夹在 300–380dp 之间（`LivePage.sideWidth()`）。
9. 竖屏控制坞：画面下方先放**快捷读数条**（最常改的参数读数，横滑、不换行、
   每格 ≥52dp 且整格可点），再放主操作行（每屏唯一主操作 + 次要按钮）。
   完整面板收进弹窗，但最常用的几项必须常驻在画面下方，不能全藏进弹窗。
10. 相机预览（扫码页等任何 TextureView 预览）必须按传感器朝向转正：读
    `CameraCharacteristics.SENSOR_ORIENTATION` + `LENS_FACING`，后置 `(sensor − 屏幕旋转) mod 360`、
    前置 `(sensor + 屏幕旋转) mod 360`；转 90°/270° 时把预览 View 的布局宽高互换并绕中心旋转，
    预览框按「转正之后」的宽高比摆。拿不到传感器朝向就不转（保持原行为），不要猜方向。
11. 不要改：字段名、`public static` 入口（`open/isOpen/closePage/back` 等）、回调与线程模型、
   SharedPreferences 键、日志标签、协议/算法/时序相关代码。

## 六、验证

```powershell
powershell -ExecutionPolicy Bypass -File tools\check.ps1
```

- 只做编译验证（javac + android.jar），不打包、不签名、不装机。
- 退出码必须是 0。
- **不要**运行 `build.ps1`（它会清空 build/），不要安装到任何设备。
- 多个页面并行改造时，报错可能来自别人正在改的文件：只修自己负责的文件，
  其余等 30–60 秒后重跑。

## 七、当前状态

- 已完成：设计系统（`M3` 色板、`Ui`、`UiDialog`、`M3Icon`）、首页与导航外壳（`MainActivity`）。
- 待改造：各功能页面（见各批次任务说明）。
