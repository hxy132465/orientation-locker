package com.orientationlocker.core

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 「无 Shizuku」时的系统级接管：一个 1×1 透明悬浮窗冒充方向请求。
 *
 * ## 为什么它能压过前台 App
 *
 * `WindowManagerService.getOrientationFromWindowsLocked()` 从窗口栈顶向下遍历，
 * 取第一个「可见且声明了 screenOrientation」的窗口作为屏幕方向；只有碰到带
 * `appToken` 的 Activity 窗口时才停止。`TYPE_APPLICATION_OVERLAY` 位于 Activity
 * 之上且没有 appToken，因此它的 screenOrientation 会被优先采用——这就是
 * 「App 自己写死竖屏也抢不走屏幕」的原因。
 *
 * ## 内存代价如何压到最低
 *
 * - 视图是裸 [View]：无布局、无背景、无资源 inflate，1×1 像素不产生有效绘制；
 * - 不注册任何监听器、广播、定时器：方向只由外部一次调用更新，零轮询；
 * - **不用 AccessibilityService**。同类 App（如 Rotation）用它做 per-app 识别，
 *   那才是它们内存高的主因；我们做的是全局锁定，根本不需要知道前台是谁；
 * - 无 binder、无子进程、无网络。
 */
object OverlayController {

    private const val TAG = "Overlay"

    /** 1×1。像素数越少，窗口的合成开销越接近 0。 */
    private const val SIZE_PX = 1

    @Volatile
    private var view: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var wm: WindowManager? = null

    /** 最近一次失败的真实原因，供 UI 原样展示，避免「失败了但不知道为什么」。 */
    @Volatile
    var lastError: String? = null
        private set

    /** applicationContext，仅用于窗口重建；不持有 Activity，不会泄漏。 */
    private var appContextRef: Context? = null

    /** 是否有权绘制悬浮窗（用户在系统设置里授予「显示在其他应用上层」）。 */
    fun canDraw(context: Context): Boolean = try {
        Settings.canDrawOverlays(context)
    } catch (t: Throwable) {
        false
    }

    /**
     * 窗口当前是否已由我们添加。
     *
     * 判据是「持有视图引用」而非 `isAttachedToWindow`：`addView` 返回到 View 真正
     * attach 之间有 1~2 帧窗口期（低速设备/软件渲染上可达数百毫秒），用它判断会
     * 在这段空档里误判为「窗口不存在」，进而把刚加上的窗口拆掉——实测现象就是
     * 屏幕刚转过去又弹回原位。
     *
     * 窗口被系统移除时 `onViewDetachedFromWindow` 会同步清空引用，所以这个判据
     * 依然能识别「窗口已失效」的情况。
     */
    fun isAttached(): Boolean = view != null

    /**
     * 添加接管窗口。已在则直接更新方向（幂等）。
     *
     * @param rotation 目标方向；窗口在这一刻就带着方向入栈，避免「先加一个
     *   UNSPECIFIED 的窗口、再 updateViewLayout」在部分 ROM 上不触发方向重算。
     *
     * 同步完成：调用返回后窗口即已进入 WMS 的窗口栈，方向请求立即生效。
     */
    fun attach(context: Context, rotation: Int = Rotations.AUTO): Boolean {
        if (isAttached()) return apply(rotation)
        if (!canDraw(context)) {
            lastError = "未授予「显示在其他应用上层」权限"
            return false
        }
        return runOnUiThread(false) { attachInternal(context, rotation) }
    }

    private fun attachInternal(context: Context, rotation: Int): Boolean {
        if (isAttached()) return applyInternal(rotation)
        // 残留引用：窗口可能已被系统清理（例如服务被判 idle 后 WMS 移除了它），
        // 但 View 对象还在。此时必须先丢掉旧引用，否则 addView 会重复添加。
        if (view != null) detachInternal()

        val app = context.applicationContext
        appContextRef = app
        val manager = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (manager == null) {
            lastError = "取不到 WindowManager"
            return false
        }
        val lp = newParams(rotation)
        val v = View(app)

        // 窗口被系统移除时（而非我们主动 detach），同步清空静态引用。
        // 否则 isAttached() 会一直为 true，恢复逻辑直接短路，锁定再也回不来。
        v.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit

            override fun onViewDetachedFromWindow(detached: View) {
                if (view === detached) {
                    view = null
                    params = null
                    wm = null
                }
            }
        })

        return try {
            manager.addView(v, lp)
            view = v
            params = lp
            wm = manager
            lastError = null
            true
        } catch (t: Throwable) {
            // 真机上这一句是唯一能说清「为什么加不上」的证据：ROM 权限管控
            // （国产系统的「后台弹出界面」）、窗口类型被禁、token 失效等，
            // 都会在这里抛出不同的 message。
            lastError = t.javaClass.simpleName + ": " + (t.message ?: "addView 失败")
            Log.w(TAG, "添加方向接管窗口失败", t)
            false
        }
    }

    /**
     * 更新窗口的方向请求。
     *
     * @param rotation 取值见 [Rotations]
     * @return true 表示系统已接受更新
     */
    fun apply(rotation: Int): Boolean {
        if (!isAttached()) return false
        val ok = runOnUiThread(false) { applyInternal(rotation) }
        if (ok) return true

        // updateViewLayout 失败（部分 ROM 在窗口尺寸未变时直接抛异常）：
        // 退回「拆掉重建」，用带方向的新窗口重新入栈，这条路径实测更稳。
        Log.w(TAG, "更新方向失败，改为重建窗口")
        runOnUiThread(Unit) { detachInternal() }
        return runOnUiThread(false) { attachInternal(appContextRef ?: return@runOnUiThread false, rotation) }
    }

    private fun applyInternal(rotation: Int): Boolean {
        val v = view ?: return false
        val lp = params ?: return false
        val manager = wm ?: return false

        lp.screenOrientation = toScreenOrientation(rotation)
        return try {
            manager.updateViewLayout(v, lp)
            lastError = null
            true
        } catch (t: Throwable) {
            lastError = t.javaClass.simpleName + ": " + (t.message ?: "updateViewLayout 失败")
            Log.w(TAG, "更新窗口方向失败", t)
            false
        }
    }

    /** 移除窗口。解锁时调用，进程退出前也由服务兜底调用。 */
    fun detach() {
        if (view == null) return
        runOnUiThread(Unit) { detachInternal() }
    }

    private fun detachInternal() {
        val v = view ?: return
        val manager = wm
        view = null
        params = null
        wm = null
        try {
            manager?.removeViewImmediate(v)
        } catch (t: Throwable) {
            Log.w(TAG, "移除窗口失败", t)
        }
    }

    /**
     * 窗口操作全部要求调用线程有 Looper（[ViewRootImpl] 内部要建 Handler），
     * 而锁定流程跑在后台线程，直接调用会抛
     * `Can't create handler inside thread that has not called Looper.prepare()`。
     * 这里统一抛到主线程执行，并同步等待结果，保持 [attach]/[apply] 的同步语义。
     */
    private fun <T> runOnUiThread(fallback: T, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val result = AtomicReference(fallback)
        val latch = CountDownLatch(1)
        val posted = mainHandler.post {
            try {
                result.set(block())
            } catch (t: Throwable) {
                Log.w(TAG, "窗口操作异常", t)
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return fallback
        return try {
            // 超时给足：模拟器/低端机上主线程可能正忙于绘制
            if (latch.await(5, TimeUnit.SECONDS)) result.get() else fallback
        } catch (t: InterruptedException) {
            Thread.currentThread().interrupt()
            fallback
        }
    }

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * 参数组合来自实测验证过的最小侵入档位：
     * 不可触摸（不抢输入）、不可获焦（不干扰输入法）、锁屏也保持（避免解锁瞬间方向跳动）。
     */
    private fun newParams(rotation: Int): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }
        return WindowManager.LayoutParams(
            SIZE_PX,
            SIZE_PX,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            // 入栈即携带目标方向：实测比「先 UNSPECIFIED 再 update」更可靠
            screenOrientation = toScreenOrientation(rotation)
        }
    }

    /**
     * Surface 旋转值 → ActivityInfo 方向常量。
     *
     * 注意 90°/270° 的区分：`SCREEN_ORIENTATION_LANDSCAPE` 只表达「某个横屏」，
     * 具体角度由系统的 USER_ROTATION 决定；反向横竖屏用 8/9 可以精确指定。
     * [LockManager] 在窗口生效后还会补写一次 USER_ROTATION 来消除歧义。
     */
    fun toScreenOrientation(rotation: Int): Int = when (rotation) {
        Rotations.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        Rotations.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        Rotations.REVERSE_PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
        Rotations.REVERSE_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
}
