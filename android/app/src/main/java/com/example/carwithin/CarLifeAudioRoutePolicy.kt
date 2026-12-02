/*
 * CarWithin - CarLife 音频输出路由策略
 * Copyright (C) 2026 xmz28
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * v18: 真机日志显示播放侧全部健康（headDelta≈expectedDelta、underruns=0、PCM 有内容），
 * 但人耳无声。最强假设是 AudioTrack 被路由到了非物理输出（CarLife 为采集系统声音
 * 而建立的 remote-submix / 虚拟设备），本端输出又被 CarLife 当成可采集源形成回环。
 *
 * 这里只放纯逻辑，不碰 Android API，方便 JVM 单测直接跑：
 *  - 设备类型 + 产品名 → 回环风险分类（TYPE_REMOTE_SUBMIX=25、名称含
 *    submix/remote/virtual 视为可疑）。
 */
package com.example.carwithin

/** 输出设备风险评估（纯逻辑）。 */
internal object CarLifeAudioRoutePolicy {

    /** AudioDeviceInfo.TYPE_REMOTE_SUBMIX（值为 25，避免纯逻辑文件依赖 Android API）。 */
    const val TYPE_REMOTE_SUBMIX = 25

    /** 路由风险评估结果。 */
    enum class Risk {
        /** 物理/常规输出，正常。 */
        NORMAL,

        /** 疑似采集用虚拟输出：输出被吃进采集链路，听不到声。 */
        LOOP_SUSPECT,
    }

    /** 产品名里出现这些片段（忽略大小写）即视为虚拟/采集设备。 */
    private val RISK_NAME_MARKERS = arrayOf("submix", "remote", "virtual")

    /**
     * 设备风险分类。
     *
     * @param type [android.media.AudioDeviceInfo.getType] 的数值。
     * @param productName [android.media.AudioDeviceInfo.getProductName]，可为 null。
     */
    fun riskOf(type: Int, productName: String?): Risk {
        if (type == TYPE_REMOTE_SUBMIX) return Risk.LOOP_SUSPECT
        val name = productName ?: return Risk.NORMAL
        return if (RISK_NAME_MARKERS.any { name.contains(it, ignoreCase = true) }) {
            Risk.LOOP_SUSPECT
        } else {
            Risk.NORMAL
        }
    }
}
