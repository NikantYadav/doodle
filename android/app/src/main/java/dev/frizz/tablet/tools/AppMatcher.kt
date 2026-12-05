package dev.frizz.tablet.tools

/** Fuzzy launcher-label matching for open_app. Pure Kotlin. */
object AppMatcher {
    data class Candidate(val label: String, val packageName: String)

    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()

    fun score(query: String, label: String): Int {
        val q = norm(query); val l = norm(label)
        if (q.isEmpty() || l.isEmpty()) return 0
        if (q == l) return 100
        if (l.replace(" ", "") == q.replace(" ", "")) return 95
        if (l.startsWith(q)) return 85
        if (q.startsWith(l)) return 80
        if (l.split(' ').any { it == q }) return 75
        if (l.contains(q)) return 70
        if (q.contains(l)) return 65
        val qt = q.split(' ').toSet(); val lt = l.split(' ').toSet()
        val overlap = qt.intersect(lt).size
        if (overlap > 0) return 40 + 20 * overlap / maxOf(qt.size, lt.size)
        val d = levenshtein(q.replace(" ", ""), l.replace(" ", ""))
        val maxLen = maxOf(q.length, l.length)
        val sim = 1.0 - d.toDouble() / maxLen
        return if (sim >= 0.6) (sim * 60).toInt() else 0
    }

    fun bestMatch(query: String, apps: List<Candidate>): Candidate? =
        apps.map { it to score(query, it.label) }
            .filter { it.second >= 40 }
            .maxWithOrNull(compareBy({ it.second }, { -it.first.label.length }))
            ?.first

    private fun levenshtein(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]; dp[0] = i
            for (j in 1..b.length) {
                val tmp = dp[j]
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return dp[b.length]
    }
}
