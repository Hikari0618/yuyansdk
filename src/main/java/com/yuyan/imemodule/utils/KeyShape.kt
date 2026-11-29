package com.yuyan.imemodule.utils

/**
 * 键形状（圆角）换算。
 *
 * 主题里的 keyRadius 是固定像素值，而键宽高会随键盘尺寸变化：
 * 键盘缩小时同一个像素半径占比变大（键看起来更圆），悬浮/非悬浮两种尺寸下也不一致。
 *
 * 现在按「当前键区高度 / 该模式默认键区高度」等比缩放（默认 = 重置后的尺寸）：
 * 默认尺寸下半径等于主题设置值，缩小/放大时形状保持一致。
 */
object KeyShape {
    fun radius(baseRadiusPx: Int, sizeRatio: Float): Float {
        if (baseRadiusPx <= 0 || sizeRatio <= 0f) return 0f
        return baseRadiusPx * sizeRatio
    }
}
