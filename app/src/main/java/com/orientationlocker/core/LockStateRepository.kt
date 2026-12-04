package com.orientationlocker.core

import android.content.Context
import android.content.SharedPreferences

/**
 * 锁定状态仓库。只保存极少量标量，读写开销可忽略，符合"低占用"目标。
 *
 * 注意：这里只记录"用户意图"，真正的系统状态由 `IWindowManager.freezeRotation`
 * 或系统设置持有。进程被杀后方向是否保持取决于系统侧（实测 Android 10 上会丢失，
 * 见 TEST_REPORT 第七节），因此不能假设"杀进程不影响"。
 */
class LockStateRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 当前锁定的方向；[Rotations.AUTO] 表示未锁定。 */
    var lockedRotation: Int
        get() = prefs.getInt(KEY_LOCKED_ROTATION, Rotations.AUTO)
        set(value) = prefs.edit().putInt(KEY_LOCKED_ROTATION, value).apply()

    /** 当前生效路径（决定解锁时用哪条通道恢复）。 */
    var activeMode: Mode
        get() {
            val raw = prefs.getString(KEY_ACTIVE_MODE, Mode.NONE.name) ?: Mode.NONE.name
            // 防御：旧版本残留或 prefs 被写坏时，valueOf 会抛 IllegalArgumentException。
            // 这类数据不该让 App 启动即崩，回退为 NONE（等价于"未锁定"）。
            return runCatching { Mode.valueOf(raw) }.getOrDefault(Mode.NONE)
        }
        set(value) = prefs.edit().putString(KEY_ACTIVE_MODE, value.name).apply()

    /** 是否已经为当前锁定快照过用户的自动旋转开关（避免重复覆盖原值）。 */
    var hasAutoRotateSnapshot: Boolean
        get() = prefs.getBoolean(KEY_HAS_SNAPSHOT, false)
        set(value) = prefs.edit().putBoolean(KEY_HAS_SNAPSHOT, value).apply()

    /** 锁定发生前用户的自动旋转开关原值（1=开，0=关）。 */
    var originalAutoRotate: Int
        get() = prefs.getInt(KEY_ORIGINAL_AUTO_ROTATE, 1)
        set(value) = prefs.edit().putInt(KEY_ORIGINAL_AUTO_ROTATE, value).apply()

    /**
     * 锁定发生前系统的 USER_ROTATION 原值。
     *
     * 为什么也要快照：`freezeRotation` 会把锁定方向写进 USER_ROTATION 以便重启后保持，
     * 解锁时若只恢复自动旋转开关而不管它，一旦用户之后关闭自动旋转，屏幕会突然
     * 横过来——这就是典型的"方向残留"。
     */
    var originalUserRotation: Int
        get() = prefs.getInt(KEY_ORIGINAL_USER_ROTATION, 0)
        set(value) = prefs.edit().putInt(KEY_ORIGINAL_USER_ROTATION, value).apply()

    /** 上次生效时间戳（仅用于诊断/展示）。 */
    var lastAppliedAt: Long
        get() = prefs.getLong(KEY_LAST_APPLIED, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_APPLIED, value).apply()

    /**
     * 是否已开启「忽略应用自身方向声明」。
     *
     * 只有开了这个，manifest 里写死 `screenOrientation` 的 App 才会被强制跟随锁定方向；
     * 降级路径无法开启，所以降级模式下这类 App 依然会按自己的方向显示。
     */
    var ignoreAppOrientation: Boolean
        get() = prefs.getBoolean(KEY_IGNORE_APP_ORIENTATION, false)
        set(value) = prefs.edit().putBoolean(KEY_IGNORE_APP_ORIENTATION, value).apply()

    /**
     * 用户显式选择的锁定方案。
     *
     * [Scheme.AUTO] 保持原有「按能力自动降级」行为（Shizuku → 悬浮窗 → 系统设置）；
     * [Scheme.SHIZUKU] / [Scheme.OVERLAY] 强制只走指定路径，失败即报错、不做降级。
     *
     * 强制模式的意义：真机 A/B 对比时，若允许静默降级，用户以为在测方案 A，
     * 实际跑的却是方案 B，实测结论会失真。宁可报错，也不替用户换路。
     */
    var scheme: Scheme
        get() {
            val raw = prefs.getString(KEY_SCHEME, Scheme.AUTO.name) ?: Scheme.AUTO.name
            return runCatching { Scheme.valueOf(raw) }.getOrDefault(Scheme.AUTO)
        }
        set(value) = prefs.edit().putString(KEY_SCHEME, value.name).apply()

    val isLocked: Boolean
        get() = Rotations.isLocked(lockedRotation)

    /** 清除锁定意图，但保留快照以便解锁时恢复。 */
    fun clearLock() {
        prefs.edit()
            .putInt(KEY_LOCKED_ROTATION, Rotations.AUTO)
            .putString(KEY_ACTIVE_MODE, Mode.NONE.name)
            .putBoolean(KEY_IGNORE_APP_ORIENTATION, false)
            .apply()
    }

    /** 完成解锁恢复后，彻底清理快照。 */
    fun clearSnapshot() {
        prefs.edit()
            .putBoolean(KEY_HAS_SNAPSHOT, false)
            .apply()
    }

    enum class Mode {
        /** 未锁定 */
        NONE,

        /** 通过 Shizuku 的 freezeRotation 生效 */
        SHIZUKU,

        /** 通过 1×1 悬浮窗的 screenOrientation 生效（无需 Shizuku，可覆盖写死方向的 App） */
        OVERLAY,

        /** 通过 WRITE_SETTINGS 降级生效 */
        FALLBACK
    }

    /** 用户选择的锁定方案（决定 [com.orientationlocker.core.LockManager] 走哪条路径）。 */
    enum class Scheme {
        /** 自动：Shizuku → 悬浮窗 → 系统设置，逐级降级 */
        AUTO,

        /** 强制 Shizuku 系统级（freezeRotation + 忽略应用方向请求） */
        SHIZUKU,

        /** 强制悬浮窗接管（1×1 overlay 的 screenOrientation） */
        OVERLAY
    }

    private companion object {
        const val PREFS_NAME = "orientation_lock_state"
        const val KEY_LOCKED_ROTATION = "locked_rotation"
        const val KEY_ACTIVE_MODE = "active_mode"
        const val KEY_HAS_SNAPSHOT = "has_auto_rotate_snapshot"
        const val KEY_ORIGINAL_AUTO_ROTATE = "original_auto_rotate"
        const val KEY_ORIGINAL_USER_ROTATION = "original_user_rotation"
        const val KEY_LAST_APPLIED = "last_applied_at"
        const val KEY_IGNORE_APP_ORIENTATION = "ignore_app_orientation"
        const val KEY_SCHEME = "lock_scheme"
    }
}
