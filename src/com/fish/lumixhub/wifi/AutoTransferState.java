package com.fish.lumixhub.wifi;

/**
 * 官方 AUTO_TRANSFER_START_NOTIFY(52f8c131-dd62-4e34-9283-3086db261fad) 的状态判定。
 *
 * 这是**状态机**，不是布尔开关 —— 依据 LUMIX Lab 3.1.0 反汇编（H5.d.onCharacteristicChanged）：
 *
 *   value 0 → 空操作：官方比较链只有 1/2/3/4/5 五个分叉，0 直接跳到分支结尾，既不置位也不清位
 *   value 1 → 启动自动待传
 *   value 2 → 相机要求读取 AUTO_TRANSFER_GET_SETTING(79780bf7-…)（y1(q=0)）
 *   value 3 → ready / 状态确认，官方同样读一次 AUTO_TRANSFER_GET_SETTING（y1(q=1)）
 *   value 4/5 → 错误 / 关闭
 *
 * 0.5.22 的错误实现是 `started = (v[0] & 255) == 1`，于是真机上相机下发 2 时
 * 被当成"停止"、同时也没去读设置，紧接着相机 status=19 主动断链。
 *
 * smali 依据（Lab-HDR-final102 解包，H5/d.smali）：:cond_268 起
 *   if-eq v9,v2(=1) → :cond_2b2；if-eq v9,v7(=2) → :cond_2a4；if-eq v9,v8(=3) → :cond_296；
 *   if-eq v9,v6(=4) → :cond_289；if-eq v9,v4(=5) → :cond_27c；其余 → :goto_39f（无动作）。
 *
 * 本类刻意不引用任何 Android 类型，方便在 PC 上用纯 Java 跑断言。
 */
public final class AutoTransferState {

    /**
     * 相机通知对应的处理动作。
     * STOP 保留给"显式停止"语义（用户关开关 / 掉线），相机通知 0 不使用它 —— 官方对 0 是空操作。
     */
    public enum Action { NOOP, STOP, START, REFRESH_SETTING, READY, ERROR, UNKNOWN }

    private AutoTransferState() { }

    /** 把通知原始值映射成动作。v 为空时报 -1，同样落到 UNKNOWN。 */
    public static Action actionFor(int notifyValue) {
        switch (notifyValue) {
            case 0:  return Action.NOOP;
            case 1:  return Action.START;
            case 2:  return Action.REFRESH_SETTING;
            case 3:  return Action.READY;
            case 4:  return Action.ERROR;
            case 5:  return Action.ERROR;
            default: return Action.UNKNOWN;
        }
    }

    /** 官方在状态 2 和状态 3 都会排一笔 AUTO_TRANSFER_GET_SETTING 读。 */
    public static boolean shouldReadSetting(int notifyValue) {
        return notifyValue == 2 || notifyValue == 3;
    }

    /** 中文标签，写日志用；不参与判定。 */
    public static String label(Action a) {
        if (a == null) return "未知";
        switch (a) {
            case NOOP:            return "空操作（官方对 0 不改状态）";
            case STOP:            return "停止/断开";
            case START:           return "启动";
            case REFRESH_SETTING: return "相机请求读取待传设置";
            case READY:           return "ready/状态确认";
            case ERROR:           return "错误/关闭";
            default:              return "未知状态";
        }
    }

    /**
     * 0.5.22 及之前的布尔判定：只要不是 1 就当"未启动"。
     * 只保留给测试证明它会把官方状态 2 误判成停止 —— 业务代码不得再调用。
     */
    public static boolean legacyStartedFlag(int notifyValue) {
        return notifyValue == 1;
    }
}
