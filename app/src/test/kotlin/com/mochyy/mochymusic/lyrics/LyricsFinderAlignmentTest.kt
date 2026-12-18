package com.mochyy.mochymusic.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsFinderAlignmentTest {
    private val official = listOf(
        "Thành đô khác xưa nhiều",
        "Em cũng vậy",
        "Hàng cây đã thưa dần",
        "Anh vẫn đây",
        "Chờ em đến hoàng hôn cũng tắt",
        "Đêm xuống sắc",
        "Những cơn mưa buồn giăng kín lối anh đi",
        "Thật nhiều điều anh luôn giấu kín đợi một ngày được kể cho em nghe",
        "Chuyện tại nơi ta sinh ra việc mình làm chuyện hợp rồi lại tan",
        "Thánh nhân đâu đãi kẻ khù khờ",
        "Vì nếu thế anh đã có chuyện tình đẹp như ý thơ mà anh thường mộng mơ",
        "Ngày nào mà còn thiếu vắng bóng em thì ngày còn dài như đêm",
        "Chừng nào vẫn còn ai nhắc đến tên thì anh còn chưa thể quên",
        "Một mình chơ vơ giữa không gian trăm ngàn sắc màu",
        "Cớ sao anh chỉ một màu cô đơn",
        "Là tại anh luôn khóa trái con tim mình không để ai bước đến",
        "Vì chấp niệm trong lòng anh từ lâu vẹn nguyên với em",
        "Sâu trong vô thức anh ngỡ em đang nơi này",
        "Ký ức vấn vương về em vơi đầy",
        "Có nhiều người cạnh anh họ luôn muốn anh vui",
        "Nói anh buông bỏ thôi tìm cho mình ai kề bên mỗi tối",
        "Mà mấy đâu ai biết được chẳng đơn giản là chuyện yêu đương",
        "Nặng hơn cả yêu là thương lòng có thể nào dễ buông",
        "Ngày nào mà còn thiếu vắng bóng em thì ngày còn dài như đêm",
        "Chừng nào vẫn còn ai nhắc đến tên thì anh còn chưa thể quên",
        "Một mình chơ vơ giữa không gian trăm ngàn sắc màu",
        "Cớ sao anh chỉ một màu cô đơn",
        "Là tại anh luôn khóa trái con tim mình không để ai bước đến",
        "Vì chấp niệm trong lòng anh từ lâu vẹn nguyên với em",
        "Sâu trong vô thức anh ngỡ em đang nơi này",
        "Ký ức vấn vương về em vơi đầy",
        "Chắc có khi anh phải trông thấy ai đến bên cạnh em",
        "Yêu rất yêu và cho rằng em là cả thế giới",
        "Thì anh mới an lòng gạt đi hết mơ mộng",
        "Để anh tự tin rồi anh bước ra khỏi trói buộc mình lâu nay",
        "Liệu em có nhớ những kí ức ấm áp",
        "Khi nắng trong vòng tay ngắm nhìn trời mây nguyện sẽ cùng nhau đắp xây sau này",
        "Hay chỉ mỗi anh giữ lấy thôi",
        "Còn giấc mơ của em giờ đã khác rồi",
        "Ngày nào mà còn thiếu vắng bóng em thì ngày còn dài như đêm",
        "Là tại anh luôn khóa trái con tim mình không để ai bước đến",
        "Vì chấp niệm trong lòng anh từ lâu vẹn nguyên với em",
        "Sâu trong vô thức anh ngỡ em đang nơi này",
        "Ký ức vấn vương về em vơi đầy",
        "Sâu trong vô thức anh ngỡ em đang nơi này",
        "Ký ức về em vơi đầy",
    )

    // the recorded stretch opens at "Có nhiều người cạnh anh" and ends inside "Vì chấp niệm trong lòng anh"
    private val expectedStretch = official.subList(19, 29)

    private val heard = listOf(
        87_000L to "Bao nhiêu người cần anh họ nên muốn",
        88_600L to "anh vũ",
        89_160L to "non Anh buông bỏ thôi, tìm cho mình",
        91_200L to "ai kể kể bên bên đôi đôi tôi Mà nắng đâu",
        93_460L to "ai biết Tìm chẳng đến dành lá trường yêu",
        95_440L to "đương Ngặn đứng cả yêu là thương",
        97_460L to "Không có thể nào dễ buồn",
        99_720L to "Ngày nào mặt còn thiếu vắng bóng",
        101_240L to "em",
        103_180L to "Ngày nào mặt còn thiếu vắng bóng Thì",
        104_700L to "em ngày còn dài như đêm Chừng nào vẫn còn",
        107_540L to "ai ngắm ngán Thì",
        108_180L to "em anh còn chưa thể quên Một mình trở vỡ giữa",
        111_200L to "không gian trăm ngàn sắc ngủ Có sao",
        113_180L to "anh chỉ một màu cô đơn",
        116_640L to "Là tại anh muốn khó tránh",
        118_360L to "con tim mình không Đừng",
        119_480L to "ai bước đến Vì chắc ném trong lòng",
        121_680L to "anh tự nhiên",
    )

    private fun heardLine(start: Long, text: String): HeardLine {
        val words = text.split(Regex("\\s+")).mapIndexed { i, word ->
            HeardWord(word, start + i * 250L, start + i * 250L + 220L)
        }
        return HeardLine(words)
    }

    private fun assertAlignedTo(lines: List<HeardLine>, expected: List<String>) {
        val aligned = LyricsFinder.alignSection(CanonicalSong("Thành Đô", "Gurbane", official), lines)
        assertNotNull(aligned)
        aligned!!
        val texts = aligned.map { line -> line.joinToString(" ") { it.text } }
        assertEquals(expected, texts)

        var previousStart = Long.MIN_VALUE
        var previousEnd = Long.MIN_VALUE
        for (line in aligned) {
            assertTrue(line.isNotEmpty())
            for (word in line) {
                assertTrue("${word.text} start must be before end", word.startMs < word.endMs)
                assertTrue("${word.text} starts before the previous word", word.startMs >= previousStart)
                assertTrue("${word.text} ends before the previous word", word.endMs >= previousEnd)
                previousStart = word.startMs
                previousEnd = word.endMs
            }
        }
        assertTrue(aligned.first().first().startMs in 80_000L..90_000L)
        assertTrue(aligned.last().last().endMs in 121_000L..135_000L)
    }

    @Test
    fun titleCandidatesStripsBracketedRemixVersion() {
        val candidates = LyricsFinder.titleCandidates("Thành Đô (Tyon Remix)", "MeMe Media")
        println("CANDIDATES=$candidates")
        assertTrue("Thành Đô" in candidates)
        assertFalse("a remix artist inside brackets is not a song title", "Tyon" in candidates)
        assertTrue(LyricsFinder.titleMatches(CanonicalSong("Thành Đô", "Gurbane", official), "Thành Đô (Tyon Remix)"))
        assertFalse(
            LyricsFinder.titleMatches(
                CanonicalSong("Thành Đô [NVT Remix]", "MeMe Media", official),
                "Thành Đô (Tyon Remix)",
            ),
        )
    }

    @Test
    fun alignsMisheardChorusToOfficialLines() {
        val lines = heard.mapIndexed { index, (start, text) -> heardLine(start, text) }
        assertAlignedTo(lines, expectedStretch)
    }

    private val sawFromStored = listOf(
        87000L to "Bao nhiêu người cần",
        87760L to "anh họ nên muốn",
        88600L to "anh vũ",
        89160L to "non Anh buông bỏ thôi, tìm cho mình",
        91200L to "ai kể kể bên bên đôi đôi tôi Mà nắng đâu",
        93460L to "ai biết Tìm chẳng đến dành lá trường yêu",
        95440L to "đương Ngặn đứng cả yêu là thương",
        97460L to "Không có thể nào dễ buồn",
        99720L to "Ngày nào mặt còn thiếu vắng bóng",
        101240L to "em",
        103180L to "Ngày nào mặt còn thiếu vắng bóng Thì",
        104700L to "em ngày còn dài như đêm Chừng nào vẫn còn",
        107540L to "ai ngắm ngán Thì",
        108180L to "em anh còn chưa thể quên Một mình trở vỡ giữa",
        111200L to "không gian trăm ngàn sắc ngủ Có sao",
        113180L to "anh chỉ một màu cô đơn",
        116640L to "Là tại anh muốn khó tránh",
        118360L to "con tim mình không Đừng",
        119480L to "ai bước đến Vì chắc ném trong lòng",
        121680L to "anh tự nhiên",
    )

    @Test
    fun alignsRealStoredHeardLinesToGurbane() {
        val lines = sawFromStored.map { (start, text) -> heardLine(start, text) }
        val aligned = LyricsFinder.alignSection(CanonicalSong("Thành Đô", "Gurbane", official), lines)
        assertNotNull(aligned)
        aligned!!
        aligned.forEachIndexed { i, line ->
            println("REAL[$i ${line.first().startMs}] ${line.joinToString(" ") { it.text }}")
        }
        assertAlignedTo(lines, expectedStretch)
    }

    @Test
    fun doesNotForceUnrelatedHeardWordsOntoAnotherSong() {
        val lines = listOf(
            heardLine(10_000L, "hello world this is not the song"),
            heardLine(14_000L, "completely different words here"),
        )
        assertNull(LyricsFinder.alignSection(CanonicalSong("Thành Đô", "Gurbane", official), lines))
    }
}
