package com.orientationlocker.core

import android.content.Context
import com.orientationlocker.service.OverlayLockService
import com.orientationlocker.shizuku.ShizukuHelper

/**
 * 锁定/解锁的统一编排层。
 *
 * 职责：
 * 1. 按优先级选择生效路径：Shizuku → 悬浮窗接管 → 系统设置。
 * 2. 在首次锁定时快照用户的自动旋转开关，解锁时精确还原。
 * 3. 维护 [LockStateRepository] 中的「用户意图」。
 *
 * 路径选择遵循「代价从低到高」：Shizuku 完全不产生常驻组件；悬浮窗需要一个
 * 极薄的前台服务保活；系统设置最轻但压不住写死方向的 App。能用上一档就不
 * 落到下一档，保证有 Shizuku 的用户不为降级方案付任何内存代价。
 *
 * 说明：所有方法都应在后台线程调用（涉及 binder IPC / 窗口操作），UI 层负责切线程。
 */
class LockManager(context: Context) {

    private val appContext = context.applicationContext
    private val repo = LockStateRepository(appContext)

    sealed class Outcome {
        /** 成功，附带生效路径。 */
        data class Success(val mode: LockStateRepository.Mode) : Outcome()

        /** 没有任何可用路径。 */
        data class Unavailable(
            val needShizuku: Boolean,
            val needWriteSettings: Boolean,
            val needOverlay: Boolean = false
        ) : Outcome()

        /** 已生效路径调用失败。 */
        data class Failed(val reason: String) : Outcome()
    }

    /** 当前是否有可用路径（按用户所选方案判定）。 */
    fun hasUsablePath(): Boolean = when (repo.scheme) {
        LockStateRepository.Scheme.SHIZUKU -> ShizukuHelper.isReady()
        LockStateRepository.Scheme.OVERLAY -> OverlayController.canDraw(appContext)
        LockStateRepository.Scheme.AUTO ->
            ShizukuHelper.isReady() ||
                OverlayController.canDraw(appContext) ||
                FallbackController.canWrite(appContext)
    }

    /** 当前选择的锁定方案。 */
    fun scheme(): LockStateRepository.Scheme = repo.scheme

    /** 修改锁定方案（只改意图，不触发重新锁定；重新锁定由 UI 层决定）。 */
    fun setScheme(scheme: LockStateRepository.Scheme) {
        repo.scheme = scheme
    }

    /**
     * 锁定到指定方向。
     */
    fun lock(rotation: Int): Outcome {
        if (!Rotations.isValid(rotation)) return Outcome.Failed("非法方向值")

        // 1. 首次锁定时快照用户原始自动旋转开关
        //    （必须在真正写入前读取：降级路径会顺手关掉自动旋转）
        val tookSnapshot = !repo.hasAutoRotateSnapshot
        if (tookSnapshot) {
            repo.originalAutoRotate = FallbackController.readAutoRotate(appContext)
            repo.originalUserRotation = FallbackController.readUserRotation(appContext)
            repo.hasAutoRotateSnapshot = true
            android.util.Log.i(
                "LockMgr",
                "snapshot ar=${repo.originalAutoRotate} ur=${repo.originalUserRotation} scheme=${repo.scheme}"
            )
        }

        // 2. 依次尝试 Shizuku → 悬浮窗 → 系统设置
        val outcome = applyLock(rotation)

        // 3. 所有路径都失败时回滚快照：
        //    否则用户从未成功锁定，后续 unlock 却会拿一个"并不存在的原值"去改系统开关。
        if (outcome !is Outcome.Success && tookSnapshot) {
            repo.clearSnapshot()
        }
        return outcome
    }

    /** 按用户所选方案尝试生效路径。 */
    private fun applyLock(rotation: Int): Outcome {
        // 强制方案：只走指定路径，失败直接报错，绝不静默降级——
        // 否则真机 A/B 对比时你以为在测 A，实际跑的是 B。
        when (repo.scheme) {
            LockStateRepository.Scheme.SHIZUKU -> return applyShizukuOnly(rotation)
            LockStateRepository.Scheme.OVERLAY -> return applyOverlayOnly(rotation)
            LockStateRepository.Scheme.AUTO -> Unit
        }

        // ---- 自动模式：原优先级降级逻辑 ----
        // 1. Shizuku：系统级、不产生常驻组件，最省资源
        if (ShizukuHelper.isReady()) {
            when (val r = RotationController.freezeRotation(rotation)) {
                is RotationController.Result.Success -> {
                    // 关键一步：只有 freezeRotation 时，前台 Activity 若在 manifest 里
                    // 写死了 screenOrientation，WMS 会优先满足它，锁定被静默忽略
                    // （典型现象：锁了横屏，进某个 App 又变回竖屏）。
                    // 开启「忽略应用方向请求」后，display 的固定方向才具备最终决定权。
                    val ignore = RotationController.setIgnoreAppOrientation(true)
                    repo.ignoreAppOrientation = ignore is RotationController.Result.Success
                    repo.lockedRotation = rotation
                    repo.activeMode = LockStateRepository.Mode.SHIZUKU
                    repo.lastAppliedAt = System.currentTimeMillis()
                    return Outcome.Success(LockStateRepository.Mode.SHIZUKU)
                }
                is RotationController.Result.Failure -> {
                    // Shizuku 可用但调用失败 → 继续往下降级，不直接报错
                }
            }
        }

        // 2. 悬浮窗接管：无需 Shizuku，能压过写死方向的 App
        if (applyOverlay(rotation)) {
            return Outcome.Success(LockStateRepository.Mode.OVERLAY)
        }

        // 3. 系统设置：最轻，但压不住写死方向的 App
        if (applyFallback(rotation)) {
            return Outcome.Success(LockStateRepository.Mode.FALLBACK)
        }

        return Outcome.Unavailable(
            needShizuku = !ShizukuHelper.isBinderAlive(),
            needWriteSettings = !FallbackController.canWrite(appContext),
            needOverlay = !OverlayController.canDraw(appContext)
        )
    }

    /** 强制 Shizuku 路径。未就绪或调用失败都直接返回失败，不降级。 */
    private fun applyShizukuOnly(rotation: Int): Outcome {
        if (!ShizukuHelper.isReady()) {
            return Outcome.Failed("该方案需要 Shizuku：请先连接服务并授权")
        }
        return when (RotationController.freezeRotation(rotation)) {
            is RotationController.Result.Success -> {
                val ignore = RotationController.setIgnoreAppOrientation(true)
                repo.ignoreAppOrientation = ignore is RotationController.Result.Success
                repo.lockedRotation = rotation
                repo.activeMode = LockStateRepository.Mode.SHIZUKU
                repo.lastAppliedAt = System.currentTimeMillis()
                Outcome.Success(LockStateRepository.Mode.SHIZUKU)
            }
            is RotationController.Result.Failure -> Outcome.Failed("Shizuku 锁定失败，请检查服务状态")
        }
    }

    /** 强制悬浮窗路径。没有悬浮窗权限直接失败，不降级。 */
    private fun applyOverlayOnly(rotation: Int): Outcome {
        if (!OverlayController.canDraw(appContext)) {
            return Outcome.Failed("该方案需要「显示在其他应用上层」权限")
        }
        return if (applyOverlay(rotation)) {
            Outcome.Success(LockStateRepository.Mode.OVERLAY)
        } else {
            // 把 addView/updateViewLayout 抛出的真实异常带上——
            // 国产 ROM 的「后台弹出界面」管控、窗口类型被禁等都只在这里看得出来。
            val detail = OverlayController.lastError
            Outcome.Failed(if (detail.isNullOrBlank()) "悬浮窗未生效，请重试" else "悬浮窗未生效（$detail）")
        }
    }

    /**
     * 只释放「当前生效路径」，不动用户意图与快照。
     *
     * 专供「切换方案」使用：切换时不能走 [unlock]，因为 unlock 会清掉锁定意图
     * 并把自动旋转还原，紧接着 lock 又重新关闭一遍，中间那一瞬屏幕会跳方向；
     * 更关键的是 unlock 里的 stopService 与随后的 startForegroundService 会撞车，
     * 服务可能在新建后被旧的停止请求杀掉，保活就此丢失。
     */
    fun releasePath() {
        if (ShizukuHelper.isReady()) {
            RotationController.thawRotation()
            if (repo.ignoreAppOrientation) {
                RotationController.setIgnoreAppOrientation(false)
            }
        }
        OverlayLockService.stop(appContext)
        OverlayController.detach()
        repo.activeMode = LockStateRepository.Mode.NONE
        repo.ignoreAppOrientation = false
    }

    /**
     * 解锁并恢复用户原始自动旋转状态。
     */
    fun unlock(): Outcome {
        val previousMode = repo.activeMode
        android.util.Log.i(
            "LockMgr",
            "unlock start mode=$previousMode origUR=${repo.originalUserRotation} origAR=${repo.originalAutoRotate} hasSnap=${repo.hasAutoRotateSnapshot}"
        )

        // 1. 先尝试解除 Shizuku 的旋转锁（无论上次走哪条路径都安全调用一次）
        if (ShizukuHelper.isReady()) {
            RotationController.thawRotation()
            // 恢复「尊重应用自身方向声明」，否则解锁后所有 App 仍被强行拉成锁定方向
            if (repo.ignoreAppOrientation) {
                RotationController.setIgnoreAppOrientation(false)
            }
        }

        // 2. 悬浮窗路径：先把窗口方向切回「锁定前的方向」，等屏幕真正转回去再移除。
        //
        //    为什么不能直接 detach：Android 在「自动旋转关闭」状态下，会把**当前**
        //    的 rotation 回写进 Settings.System.USER_ROTATION。窗口一撤，系统就用
        //    这一刻的横屏值覆盖掉用户原来的竖屏值，于是解锁后屏幕卡在横屏、
        //    而且没有任何权限能改回来（没有 WRITE_SETTINGS 时尤其明显）。
        //    先让窗口喊出原方向，屏幕转过去之后系统回写的就是正确值。
        if (previousMode == LockStateRepository.Mode.OVERLAY &&
            OverlayController.isAttached() &&
            repo.hasAutoRotateSnapshot
        ) {
            OverlayController.apply(repo.originalUserRotation)
            // 旋转动画 + WMS 稳定需要时间；这段在后台线程，不影响 UI
            try {
                Thread.sleep(ROTATE_SETTLE_MS)
            } catch (t: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        // 3. 悬浮窗路径：移除窗口并停掉保活服务，让进程立刻回落到普通优先级
        if (previousMode == LockStateRepository.Mode.OVERLAY) {
            OverlayLockService.stop(appContext)
        }
        // 兜底：无论记录的模式是什么，都确保没有残留窗口
        OverlayController.detach()

        // 3. 若上次走的是降级/悬浮窗路径，需要把自动旋转开关还原
        if (previousMode == LockStateRepository.Mode.FALLBACK ||
            previousMode == LockStateRepository.Mode.OVERLAY ||
            repo.hasAutoRotateSnapshot
        ) {
            if (FallbackController.canWrite(appContext)) {
                // 先还原 USER_ROTATION，再开自动旋转：顺序反了会在过渡瞬间闪一下错误方向
                val okUr = FallbackController.restoreUserRotation(appContext, repo.originalUserRotation)
                val okAr = FallbackController.restoreAutoRotate(appContext, repo.originalAutoRotate)
                android.util.Log.i("LockMgr", "restore ur=${repo.originalUserRotation}->$okUr ar=${repo.originalAutoRotate}->$okAr")
            } else {
                android.util.Log.i("LockMgr", "no WRITE_SETTINGS, skip restore")
            }
        }

        // 4. 清理意图与快照
        repo.clearLock()
        repo.clearSnapshot()
        return Outcome.Success(LockStateRepository.Mode.NONE)
    }

    /** 当前锁定状态。 */
    fun currentRotation(): Int = repo.lockedRotation

    fun isLocked(): Boolean = repo.isLocked

    fun activeMode(): LockStateRepository.Mode = repo.activeMode

    /** 当前是否已接管「应用自身方向声明」（仅 Shizuku 路径可能为 true）。 */
    fun ignoresAppOrientation(): Boolean = repo.ignoreAppOrientation

    /**
     * 开机/升级/回到前台后恢复：如果之前处于锁定状态且有可用路径，重新应用锁定。
     * @return true 表示已恢复
     */
    fun restoreIfNeeded(): Boolean {
        if (!repo.isLocked) return false
        val rotation = repo.lockedRotation
        if (!Rotations.isValid(rotation)) return false

        // 强制方案：恢复时也必须走同一条路，绝不能因为「另一条路恰好可用」就偷偷换掉，
        // 否则用户重启后测的其实是另一个方案，A/B 结论失效。
        when (repo.scheme) {
            LockStateRepository.Scheme.SHIZUKU -> {
                if (!ShizukuHelper.isReady()) return false
                val r = RotationController.freezeRotation(rotation)
                if (r !is RotationController.Result.Success) return false
                val ignore = RotationController.setIgnoreAppOrientation(true)
                repo.ignoreAppOrientation = ignore is RotationController.Result.Success
                repo.activeMode = LockStateRepository.Mode.SHIZUKU
                repo.lastAppliedAt = System.currentTimeMillis()
                return true
            }
            LockStateRepository.Scheme.OVERLAY -> {
                if (!OverlayController.canDraw(appContext)) return false
                if (repo.activeMode == LockStateRepository.Mode.OVERLAY &&
                    OverlayController.isAttached()
                ) return true
                return applyOverlay(rotation)
            }
            LockStateRepository.Scheme.AUTO -> Unit
        }

        // Shizuku 可用时优先走系统级（不占常驻内存）
        if (ShizukuHelper.isReady()) {
            val r = RotationController.freezeRotation(rotation)
            if (r is RotationController.Result.Success) {
                val ignore = RotationController.setIgnoreAppOrientation(true)
                repo.ignoreAppOrientation = ignore is RotationController.Result.Success
                repo.activeMode = LockStateRepository.Mode.SHIZUKU
                repo.lastAppliedAt = System.currentTimeMillis()
                return true
            }
        }

        // 上次走悬浮窗路径：必须判断「窗口在不在」，不能只看系统设置是否已对——
        // 窗口随进程消失，而 settings 里的 USER_ROTATION 还在，光看设置会误判为已恢复。
        if (repo.activeMode == LockStateRepository.Mode.OVERLAY && OverlayController.canDraw(appContext)) {
            if (OverlayController.isAttached()) return true
            return applyOverlay(rotation)
        }

        // 系统设置路径：已在目标状态就不重复写，避免无谓写入与用户手动调整打架
        val alreadyApplied = FallbackController.readUserRotation(appContext) == rotation &&
            FallbackController.readAutoRotate(appContext) == 0
        if (alreadyApplied) return true

        if (OverlayController.canDraw(appContext) && applyOverlay(rotation)) return true
        if (FallbackController.canWrite(appContext)) {
            if (FallbackController.lock(appContext, rotation)) {
                repo.activeMode = LockStateRepository.Mode.FALLBACK
                repo.lockedRotation = rotation
                repo.lastAppliedAt = System.currentTimeMillis()
                return true
            }
        }
        return false
    }

    /**
     * 悬浮窗接管路径。
     *
     * 窗口同步添加（状态可立即确认），随后启动一个极薄的前台服务保活。
     * 若还能写系统设置，再补一次 USER_ROTATION：窗口只表达「用哪个方向」，
     * 横向的具体角度（90°/270°）仍由 USER_ROTATION 决定；同时关掉自动旋转
     * 可防止传感器把方向拉回去。
     */
    private fun applyOverlay(rotation: Int): Boolean {
        if (!OverlayController.canDraw(appContext)) return false
        // 带方向入栈：一次 addView 就完成「挂窗口 + 声明方向」，不依赖后续 update
        if (!OverlayController.attach(appContext, rotation)) return false
        if (!OverlayController.apply(rotation)) {
            OverlayController.detach()
            return false
        }

        // 先落盘意图再启动服务：服务的 onCreate 会读 repo.isLocked 决定是否
        // 立即 startForeground + 重建窗口。顺序反了，冷启动时 onCreate 读到旧状态
        // 会空转，全靠 onStartCommand 补救，前台服务 5s 超时风险随之升高。
        repo.lockedRotation = rotation
        repo.activeMode = LockStateRepository.Mode.OVERLAY
        repo.ignoreAppOrientation = true
        repo.lastAppliedAt = System.currentTimeMillis()

        OverlayLockService.start(appContext, rotation)
        FallbackController.lock(appContext, rotation)
        return true
    }

    private fun applyFallback(rotation: Int): Boolean {
        if (!FallbackController.canWrite(appContext)) return false
        val ok = FallbackController.lock(appContext, rotation)
        if (ok) {
            repo.lockedRotation = rotation
            repo.activeMode = LockStateRepository.Mode.FALLBACK
            repo.lastAppliedAt = System.currentTimeMillis()
        }
        return ok
    }

    private companion object {
        /** 解锁时先让窗口把屏幕转回原方向，再移除；这段等待是必要的代价。 */
        const val ROTATE_SETTLE_MS = 500L
    }
}
