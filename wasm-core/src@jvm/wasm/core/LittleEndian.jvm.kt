package io.heapy.kwasm

import java.lang.invoke.MethodHandles
import java.nio.ByteOrder

private val halves = MethodHandles.byteArrayViewVarHandle(ShortArray::class.java, ByteOrder.LITTLE_ENDIAN)
private val words = MethodHandles.byteArrayViewVarHandle(IntArray::class.java, ByteOrder.LITTLE_ENDIAN)
private val doubleWords = MethodHandles.byteArrayViewVarHandle(LongArray::class.java, ByteOrder.LITTLE_ENDIAN)

internal actual fun ByteArray.readHalfWord(p: Int): Int = (halves.get(this, p) as Short).toInt() and 0xffff
internal actual fun ByteArray.writeHalfWord(p: Int, bits: Int): Unit = halves.set(this, p, bits.toShort())
internal actual fun ByteArray.readWord(p: Int): Int = words.get(this, p) as Int
internal actual fun ByteArray.writeWord(p: Int, bits: Int): Unit = words.set(this, p, bits)
internal actual fun ByteArray.readDoubleWord(p: Int): Long = doubleWords.get(this, p) as Long
internal actual fun ByteArray.writeDoubleWord(p: Int, bits: Long): Unit = doubleWords.set(this, p, bits)
