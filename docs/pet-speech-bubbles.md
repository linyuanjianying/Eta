# Eta 桌宠任务气泡

完整实现已接入 Eta 的 `app` 模块。启用「设置 → 桌面宠物 → App 外显示」并选择已安装的宠物后，离开 Eta 即可使用。对话内宠物、拖拽、双击打开对话、长按半月轮保留原行为。不需要新增权限、服务或依赖。

## 源码入口

| 文件（`app/src/main/kotlin/io/github/mangi/eta/` 下） | 用途 |
| --- | --- |
| `pet/PetSpeechBubbleView.kt` | 原生 Canvas 卡片、尾巴、浅色/深色、最多 4 行及省略、进度条。无需 XML 布局。 |
| `pet/PetSpeechBubbleGeometry.kt` | 纯坐标计算：从左右半边向内展开，顶部下偏，按安全区域回退。 |
| `pet/PetSpeechBubbleWindow.kt` | 主线程拥有一个独立 `TYPE_APPLICATION_OVERLAY`，重用同一窗口，Scale + Alpha 入场/替换/退场。 |
| `pet/PetSpeechState.kt`、`pet/PetSpeechRuntime.kt` | 本进程 `StateFlow` 任务快照和通知归约器，管理并行任务、真实进度和期限。 |
| `pet/PetOverlayService.kt`、`pet/PetSpriteView.kt` | Overlay 生命周期、稳定的宠物坐标、手势分发和任务跳转。 |
| `agent/runtime/AgentRuntimeService.kt`、`pet/PetRuntime.kt` | 接入 Agent 已接纳运行、阶段事件和已提交终态。 |
| `pet/PetSpeechTaskNames.kt`、`data/db/ConversationDao.kt` | 外部归档标题或按 ID 查询现有对话标题，不读消息正文，不改表结构。 |

气泡文案在 `app/src/main/res/values*/pet_strings.xml`（英文、简中、繁中）。测试在 `app/src/test/kotlin/io/github/mangi/eta/pet/`。

## 已插入的调用位置

以下调用已经写入源码，不要重复添加。

### 现有悬浮窗

1. `PetOverlayService.onCreate()` 创建 `PetSpeechBubbleWindow(this, wm) { bound -> … }`，并通过 `scope.launch { PetSpeechRuntime.state.collect { render() } }` 接收状态变化。
2. `PetOverlayService.renderNow()` 创建 `PetSpriteView` 后写入单击回调；`PetSpriteView` 从原有 `GestureDetector.onSingleTapConfirmed` 调用 `performClick()`，因此拖动、长按和双击不会再触发查询。

   ```kotlin
   v.onSingleTap = {
       if (sprite === v && canInteract()) PetSpeechRuntime.tap()
   }
   ```

3. `renderSpeech(screen, pack, bubble)` 读取宠物身体及声明的触摸区域，调用 `speechWindow?.render(bubble, screen, body, protectedArea)`。气泡管理器从不接收或修改宠物的 `LayoutParams`。`removeAll()`、权限/锁屏/前台切换及服务销毁走 `hide(immediate = true)`。
4. 气泡点击只使用当时绑定的 `bound.target`（会话 ID 或归档 source/key），先 `PetSpeechRuntime.dismiss(bound.serial)`，再复用 `PetActions.open` 导航。提示文案更新或另一任务开始，不会把按到一半的点击转交给新气泡。不在桌面审批、恢复 GUI 或执行任务。

### Agent 后台服务

1. `AgentRuntimeService.admitRun()` 接纳运行并处理完后台执行租约后，调用 `beginPetRun(run, announceWhileRunning = !silentScheduledRun)`；其中调用 `PetRuntime.start(run.runId, target, archive?.title, announceWhileRunning)`。普通对话标题通过限定列和主键的异步查询补齐；取不到时用「后台任务」。
2. `handleAcceptedRunEvent()` 继续调用 `PetRuntime.event(run.runId, petTarget(run), event)`，由它同步更新桌宠场景和气泡快照。高频工具事件只更新实时阶段；上下文压缩等里程碑可以主动提示。已有 `GuiControlStatus.UserPaused` 会进入需确认状态，恢复操控会清除该提醒。其他明确需要用户确认的业务也可调用 `PetSpeechRuntime.confirmation(runId, target)`。
3. `beforeTerminalPublish` 调用 `PetRuntime.finish(…)`。只有 Host 已提交的终态才播报成功或异常，忽略 Provider 提前发出的 `RunFinished`，取消不庆祝。定时任务沿用其运行通知开关，结果通知继续由定时调度器根据送达策略决定，不重复播报。服务销毁清理未完成的快照，但不会抹掉刚提交的终态提示。

### 给有固定步骤的任务接入真实进度

在同一 `runId` 已由上述接入登记后，由执行器在**实际进度变化处**提供计数，例如负责 5 步计划的执行器在第 3 步时调用：

```kotlin
import io.github.mangi.eta.pet.PetSpeechRuntime
import io.github.mangi.eta.pet.PetSpeechStage

PetSpeechRuntime.updateProgress(
    runId = runId,
    currentStep = 3,
    totalSteps = 5,
    stage = PetSpeechStage.WRITING,
)
```

这会显示 `第 3/5 步 · 60%`。也可传 `progressPercent = percent`（执行器已经测得的百分比），或只传 `currentStep` 更新步号。`taskName` 可传用户可见的短标题；`stage` 是预定义枚举而不是工具输出文本。**通用 Agent 没有固定总步骤**，不把模型轮次、工具数或时间当作百分比分母；只展示真实阶段及不确定进度条。无需再调用模型来获取桌宠状态。

## 行为与边界

- 单击 App 外宠物：有任务时取最近活动任务快照；空闲时随机挑一句待机台词。同一条查询再次单击收起，下次再取最新快照。自动重要提醒不被普通自动进度覆盖。
- 普通气泡 5 秒，完成/失败/需确认 8 秒，随后淡出。完成保留之前的 1.5 秒续接去抖。同一根窗口替换文案并更新计时；换标题不额外续时。气泡存在时只临时改变动画情绪，收起后回到实时任务/待机状态。尊重系统关闭动画的设置。
- 气泡宽度最多 220 dp，总计最多 4 行；优先朝屏幕内侧，靠上时向下，安全区域太小且无法避开宠物时不画。拖拽、菜单、锁屏、熄屏、Eta 前台以及 GUI 操控占用期间不显示。
- 安静模式不自动弹气泡，仍可手动查进度。文案会包含现有对话标题；无标题时用通用名称。气泡不读取提示词、工具参数或结果正文，不显示异常堆栈。不可定位到持久会话或归档的历史入口回到 Eta 主页面。

## 构建与验收

在 Eta 项目根目录使用现有的 JDK 25 和 Android SDK 构建：

```sh
./gradlew :app:testDebugUnitTest --tests 'io.github.mangi.eta.pet.*'
./gradlew :app:assembleDebug
```

测试覆盖左右与顶部避让、窄屏、不挪动宠物锚点、同窗替换、点击路由竞态、5/8 秒截止、取消和手势分流。真机仍需验证悬浮窗权限、横竖屏和不同 ROM 的触摸区域，以及打开具体会话/归档。建议用测试任务在桌面分别验证开始、等确认、失败、完成，拖宠物至左右上角比较位置，并在关闭系统动画后复测。
