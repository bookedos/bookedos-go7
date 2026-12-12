// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The installer's first-start check (the any-firmware design, "After the restart").
 *
 * The computer leaves a challenge in misc at [CHALLENGE_AT]: "BKOSCHL1", a 16-byte nonce, the build it installed
 * (64 bytes, zero padded), the slot suffix (4 bytes), then the SHA-256 of all of that. BookedOS answers once, at
 * [CHALLENGE_AT] + [ANSWER_OFFSET]: "BKOSRES1", the same nonce, the build and suffix this start runs, one health byte
 * (1 healthy; 0 not, or from 1.1.10 the reason's number, Health.code), a 6-digit code, then the SHA-256 of all of that. The code is HMAC-SHA256 keyed by the nonce over
 * build, suffix and health, so only this start of this build can produce it; the installer reads the answer back over
 * its own connection, or the person types the code the app shows.
 *
 * The same layout is written and read by bookedos-installer/install.py (challenge_block, answer_code).
 */
object InstallCheck {
    const val CHALLENGE_AT = 0x10000L
    const val REGION = 4096
    const val ANSWER_OFFSET = 0x800
    private val CHALLENGE_MAGIC = "BKOSCHL1".toByteArray()
    private val ANSWER_MAGIC = "BKOSRES1".toByteArray()
    private const val BUILD_LEN = 64
    private const val SUFFIX_LEN = 4
    private const val CHALLENGE_BODY = 8 + 16 + BUILD_LEN + SUFFIX_LEN
    private const val ANSWER_BODY = 8 + 16 + BUILD_LEN + SUFFIX_LEN + 1 + 6

    class Challenge(val nonce: ByteArray, val build: String, val suffix: String)

    class Answer(val build: String, val suffix: String, val healthy: Boolean, val code: String)

    private fun field(s: String, n: Int): ByteArray = s.toByteArray().copyOf(n)

    private fun text(b: ByteArray, at: Int, n: Int): String = String(b, at, n).trimEnd('\u0000')

    /** The challenge in a misc region read at [CHALLENGE_AT], or null when there is none (or it is damaged). */
    fun parse(region: ByteArray): Challenge? {
        if (region.size < REGION) return null
        if (!region.copyOfRange(0, 8).contentEquals(CHALLENGE_MAGIC)) return null
        val body = region.copyOfRange(0, CHALLENGE_BODY)
        if (!Bytes.sha256(body).contentEquals(region.copyOfRange(CHALLENGE_BODY, CHALLENGE_BODY + 32))) return null
        return Challenge(body.copyOfRange(8, 24), text(body, 24, BUILD_LEN), text(body, 24 + BUILD_LEN, SUFFIX_LEN))
    }

    fun code(nonce: ByteArray, build: String, suffix: String, healthy: Boolean): String = code(nonce, build, suffix, if (healthy) 1 else 0)

    /** [health]: 1 well, else why not (Health.code; 0 when not said). */
    fun code(nonce: ByteArray, build: String, suffix: String, health: Int): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(nonce, "HmacSHA256"))
        mac.update("BKOS-CODE".toByteArray())
        mac.update(field(build, BUILD_LEN)); mac.update(field(suffix, SUFFIX_LEN)); mac.update(byteArrayOf(health.toByte()))
        val d = mac.doFinal()
        val n = ((d[0].toLong() and 0xff) shl 24) or ((d[1].toLong() and 0xff) shl 16) or ((d[2].toLong() and 0xff) shl 8) or (d[3].toLong() and 0xff)
        return (n % 1_000_000).toString().padStart(6, '0')
    }

    /** The answer block (written at [ANSWER_OFFSET] of the region). */
    fun answer(c: Challenge, build: String, suffix: String, healthy: Boolean): ByteArray = answer(c, build, suffix, if (healthy) 1 else 0)

    fun answer(c: Challenge, build: String, suffix: String, health: Int): ByteArray {
        require(health in 0..255)
        val body = ANSWER_MAGIC + c.nonce + field(build, BUILD_LEN) + field(suffix, SUFFIX_LEN) +
            byteArrayOf(health.toByte()) + code(c.nonce, build, suffix, health).toByteArray()
        return body + Bytes.sha256(body)
    }

    /** The answer already in the region for this challenge, or null. */
    fun answered(region: ByteArray, c: Challenge): Answer? {
        val at = ANSWER_OFFSET
        if (region.size < at + ANSWER_BODY + 32) return null
        val body = region.copyOfRange(at, at + ANSWER_BODY)
        if (!body.copyOfRange(0, 8).contentEquals(ANSWER_MAGIC) || !body.copyOfRange(8, 24).contentEquals(c.nonce)) return null
        if (!Bytes.sha256(body).contentEquals(region.copyOfRange(at + ANSWER_BODY, at + ANSWER_BODY + 32))) return null
        val o = 24 + BUILD_LEN + SUFFIX_LEN
        return Answer(text(body, 24, BUILD_LEN), text(body, 24 + BUILD_LEN, SUFFIX_LEN), body[o] == 1.toByte(), String(body, o + 1, 6))
    }
}
