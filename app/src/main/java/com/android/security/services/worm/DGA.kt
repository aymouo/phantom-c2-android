package com.android.security.services.worm

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

class DGA(private val seed: Int = 0xDEAD_BEEF.toInt()) {

    private val tlds = listOf("com", "net", "org", "xyz", "top", "fun", "click", "live")
    private val consonants = "bcdfghjklmnpqrstvwxyz"
    private val vowels = "aeiou"
    private var domainIndex = 0

    fun generateDomain(date: Date = Date()): String {
        val df = SimpleDateFormat("yyyyMMdd", Locale.US)
        val dateStr = df.format(date)
        val daySeed = (dateStr.hashCode() * 31 + seed) and 0x7FFFFFFF
        val rng = Random(daySeed.toLong() + domainIndex)
        domainIndex++
        val len = 8 + (rng.nextInt(6) - 3)
        val name = StringBuilder()
        for (i in 0 until len.coerceAtLeast(6)) {
            name.append(if (i % 2 == 0) consonants[rng.nextInt(consonants.length)] else vowels[rng.nextInt(vowels.length)])
        }
        val tld = tlds[rng.nextInt(tlds.size)]
        return "${name}.$tld"
    }

    fun generateDomains(count: Int, date: Date = Date()): List<String> {
        val df = SimpleDateFormat("yyyyMMdd", Locale.US)
        val dateStr = df.format(date)
        val daySeed = (dateStr.hashCode() * 31 + seed) and 0x7FFFFFFF
        val rng = Random(daySeed.toLong())
        val result = mutableListOf<String>()
        for (i in 0 until count) {
            val r = Random(rng.nextLong())
            val len = 8 + (r.nextInt(6) - 3)
            val name = StringBuilder()
            for (j in 0 until len.coerceAtLeast(6)) {
                name.append(if (j % 2 == 0) consonants[r.nextInt(consonants.length)] else vowels[r.nextInt(vowels.length)])
            }
            val tld = tlds[r.nextInt(tlds.size)]
            result.add("${name}.$tld")
        }
        return result
    }

    fun updateSeed(newSeed: Int) {
        domainIndex = 0
    }
}
