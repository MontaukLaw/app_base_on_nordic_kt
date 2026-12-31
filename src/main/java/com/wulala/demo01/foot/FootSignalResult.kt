package com.wulala.demo01.foot

/** The common, unscaled output of both pressure algorithms, in channel order. */
internal data class FootSignalResult(
    val raw: IntArray, val baseline: FloatArray, val signal: FloatArray,
    val valid: BooleanArray, val states: IntArray, val calibrated: Boolean,
)
