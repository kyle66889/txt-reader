package app.tingshu.reader.core

/** 扫描文件夹时分辨日志和小说：手机里很多 .txt 其实是应用留下的日志。 */
object LogFilter {
    private const val Y = "(?:19|20)\\d{2}"
    private const val M = "(?:0?[1-9]|1[0-2])"
    private const val D = "(?:0?[1-9]|[12]\\d|3[01])"

    /** 2026-12-31、20261231_xx、2026年12月31日、[2026.12.31] 等开头 */
    private val DATE_NAME = Regex("^[\\[(（【]?(?:$Y[-_./ ]$M[-_./ ]$D(?!\\d)|$Y(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])(?!\\d{1,5}(?!\\d))|$Y\\s*年\\s*$M\\s*月\\s*$D\\s*日).*", RegexOption.IGNORE_CASE)
    /** 1700000000 / 1700000000000 这样的时间戳 */
    private val EPOCH_NAME = Regex("^1\\d{9}(?:\\d{3})?$")
    private val LOG_NAME = Regex("(?:^|[^a-z])(?:logs?|logcat|crash(?:es)?|stacktrace|anr)(?:[^a-z]|$)", RegexOption.IGNORE_CASE)
    private val LOG_DIR = Regex("^(?:\\..*|logs?|.*[_-]logs?|logcat|crash(?:es)?|cache)$", RegexOption.IGNORE_CASE)
    private val STAMP = Regex("^\\W{0,3}(?:\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}|\\d{1,2}[-/]\\d{1,2}\\s+\\d{1,2}:\\d{2}|\\d{1,2}:\\d{2}:\\d{2}|\\d{8}[ _T]\\d{4,6}|1\\d{9,12}\\b).*")

    fun isLogName(fileName: String): Boolean {
        val n = fileName.trim().replace(Regex("\\.txt$", RegexOption.IGNORE_CASE), "")
        return DATE_NAME.matches(n) || EPOCH_NAME.matches(n) || LOG_NAME.containsMatchIn(n)
    }

    fun isLogFolder(name: String) = LOG_DIR.matches(name.trim())

    /** 开头几十行里，多数都以日期或时间打头才算日志；日记体小说只有个别行是日期，不会误伤。 */
    fun isLogContent(head: String): Boolean {
        val lines = head.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.take(30).toList()
        return lines.size >= 3 && lines.count { STAMP.matches(it) } * 10 >= lines.size * 6
    }
}
