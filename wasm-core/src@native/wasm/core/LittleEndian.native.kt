@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package io.heapy.kwasm

import kotlin.native.getIntAt
import kotlin.native.getLongAt
import kotlin.native.getShortAt
import kotlin.native.setIntAt
import kotlin.native.setLongAt
import kotlin.native.setShortAt

internal actual fun ByteArray.readHalfWord(p: Int): Int = getShortAt(p).toInt() and 0xffff
internal actual fun ByteArray.writeHalfWord(p: Int, bits: Int) = setShortAt(p, bits.toShort())
internal actual fun ByteArray.readWord(p: Int): Int = getIntAt(p)
internal actual fun ByteArray.writeWord(p: Int, bits: Int) = setIntAt(p, bits)
internal actual fun ByteArray.readDoubleWord(p: Int): Long = getLongAt(p)
internal actual fun ByteArray.writeDoubleWord(p: Int, bits: Long) = setLongAt(p, bits)
