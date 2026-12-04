package dev.southstar21.vectra.features.moodle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MoodleSyllabusFilesTest {
    private fun pdf(name: String, file: String = "$name.pdf") =
        MoodleMaterial(1, name, "resource", "https://m.test/mod/resource/view.php?id=1", file, 100, "https://m.test/webservice/pluginfile.php/1/$file", "application/pdf")

    @Test fun theSyllabusIsFoundByItsName() {
        val files = listOf(pdf("Week 1 slides"), pdf("Course syllabus 2026"), pdf("Tematika", "tantargyi_tematika.pdf"))
        val ranked = files.sortedByDescending(::syllabusScore)
        assertEquals("Course syllabus 2026", ranked.first().name)
        assertTrue(syllabusScore(files[2]) > 0)
        assertEquals(0, syllabusScore(files[0]))
    }

    @Test fun onlyDownloadablePdfsCount() {
        assertTrue(isPdf(pdf("Syllabus")))
        assertFalse(isPdf(pdf("Syllabus").copy(fileUrl = "")), "a cached material without its file link")
        assertFalse(isPdf(pdf("Syllabus", "syllabus.docx").copy(mimeType = "application/msword")))
        assertFalse(isPdf(pdf("Syllabus").copy(kind = "url")))
    }

    private val docxMime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

    @Test fun wordFilesCountToo() {
        val word = pdf("Syllabus", "Syllabus_Introduction_to_legal_studies_2026_27_I.docx").copy(mimeType = docxMime)
        assertEquals(SyllabusFormat.Docx, syllabusFormat(word))
        assertEquals(SyllabusFormat.Pdf, syllabusFormat(pdf("Syllabus")))
        assertEquals(null, syllabusFormat(pdf("Slides", "001_Introduction.pptx").copy(mimeType = "application/vnd.openxmlformats-officedocument.presentationml.presentation")))
        assertEquals(null, syllabusFormat(pdf("Old", "old.doc").copy(mimeType = "application/msword")), "only .docx, not the old binary format")
    }

    @Test fun lectureAndSeminarAreToldApartByTheirMoodleNames() {
        assertEquals("Lecture", coursePart(MoodleCourse(1, "PSGJ048NABB_Előadás:E01 (2026/27/1)", "Introduction to Legal Studies and Taxation (PSGJ048NABB) Előadás (E01)")))
        assertEquals("Seminar", coursePart(MoodleCourse(2, "PSGJ048NABB_Gyakorlat:G06 (2026/27/1)", "Introduction to Legal Studies and Taxation (PSGJ048NABB) Gyakorlat (G06)")))
        assertEquals("Lecture", coursePart(MoodleCourse(3, "293NMARK370B_Előadás:E01 (2026/27/1)", "Marketing lecture E01")))
        assertEquals("", coursePart(MoodleCourse(4, "ALG", "Algebra")))
        assertEquals("", coursePart(null))
    }

    @Test fun theLecturesWordSyllabusIsReadEvenWhenTheSeminarOnlyHasPdfs() {
        val lecture = SyllabusFile(pdf("Syllabus", "Syllabus_Law_2026.docx").copy(mimeType = docxMime, fileUrl = "https://m.test/a"), 1, "Lecture")
        val reading = SyllabusFile(pdf("Reading material - VAT").copy(fileUrl = "https://m.test/b"), 2, "Seminar")
        assertEquals(listOf(lecture), sureSyllabi(listOf(reading, lecture)))
    }

    @Test fun eachCoursesSyllabusIsReadTogetherLectureFirst() {
        val seminar = SyllabusFile(pdf("Seminar requirements").copy(fileUrl = "https://m.test/s"), 2, "Seminar")
        val lecture = SyllabusFile(pdf("Course syllabus").copy(fileUrl = "https://m.test/l"), 1, "Lecture")
        val slides = SyllabusFile(pdf("Week 1 slides").copy(fileUrl = "https://m.test/w"), 1, "Lecture")
        assertEquals(listOf(lecture, seminar), sureSyllabi(listOf(seminar, slides, lecture)))
    }

    @Test fun twoEquallyLikelyFilesInOneCourseAreLeftToTheStudent() {
        val a = SyllabusFile(pdf("Syllabus 2025").copy(fileUrl = "https://m.test/a"), 1, "Lecture")
        val b = SyllabusFile(pdf("Syllabus 2026").copy(fileUrl = "https://m.test/b"), 1, "Lecture")
        assertEquals(emptyList(), sureSyllabi(listOf(a, b)))
        assertEquals(emptyList(), sureSyllabi(listOf(SyllabusFile(pdf("Week 1 slides"), 1, ""))))
    }

    private val financeText = """
        Course requirements
        Assessment: midterm exam 40%, final exam 60%. Attendance: at most 3 absences.
        Grades: 5 from 85%, 4 from 75%, 3 from 65%, 2 from 50%.
    """.trimIndent()

    private fun text(title: String, body: String, course: Long = 1, part: String = "Lecture") =
        SyllabusFile(MoodleMaterial(0, title, "text", ""), course, part, body)

    @Test fun gradingTextOnTheCoursePageIsReadWhenThereIsNoFile() {
        val welcome = text("General", "Welcome to the course! Please read the slides before class.")
        val rules = text("General", financeText)
        val slides = SyllabusFile(pdf("Week 1 slides").copy(fileUrl = "https://m.test/w"), 1, "Lecture")
        assertTrue(gradingHits(financeText) >= 3)
        assertTrue(gradingHits(welcome.text!!) < 3)
        assertEquals(listOf(rules), sureSyllabi(listOf(slides, welcome, rules)))
    }

    @Test fun aSyllabusFileStillWinsOverGradingTextInTheSameCourse() {
        val file = SyllabusFile(pdf("Syllabus").copy(fileUrl = "https://m.test/s"), 1, "Lecture")
        assertEquals(listOf(file), sureSyllabi(listOf(text("General", financeText), file)))
    }

    @Test fun theLecturesTextAndTheSeminarsFileAreReadTogether() {
        val lecture = text("General", financeText)
        val seminar = SyllabusFile(pdf("Seminar syllabus").copy(fileUrl = "https://m.test/s"), 2, "Seminar")
        assertEquals(listOf(lecture, seminar), sureSyllabi(listOf(seminar, lecture)))
    }

    @Test fun shortGradingWordsCountOnlyAsWholeWords() {
        assertEquals(0, gradingHits("Zhang's lecture on jegyzet"))
        assertEquals(2, gradingHits("A ZH és a jegy"))
    }

    @Test fun moodlePagesCountWhenNamedLikeASyllabus() {
        val page = MoodleMaterial(5, "Course syllabus", "page", "https://m.test/mod/page/view.php?id=5", "index.html", 10, "https://m.test/webservice/pluginfile.php/5/mod_page/content/index.html", "text/html")
        assertEquals(SyllabusFormat.Html, syllabusFormat(page))
        assertEquals(null, syllabusFormat(page.copy(fileUrl = "")))
    }

    @Test fun aGradingTableOnTheCoursePageKeepsItsRows() {
        val html = "<h3>Assessment</h3><table><tr><td>Midterm</td><td>40&#37;</td></tr><tr><td>Final&nbsp;exam</td><td>60%</td></tr></table><p>Max. 3 hi&#225;nyz&aacute;s</p>"
        assertEquals("Assessment\nMidterm | 40%\nFinal exam | 60%\nMax. 3 hiányz&aacute;s", pageText(html))
    }

    @Test fun anOldCachedCoursePageWithoutTextsStillLoads() {
        val old = """{"name":"General","items":[]}"""
        val section = dev.southstar21.vectra.core.network.VectraJson.decodeFromString(MoodleSection.serializer(), old)
        assertEquals(emptyList(), section.texts)
    }

    @Test fun listItemsOnTheCoursePageKeepTheirOwnLines() {
        val html = "<p><strong>Grade composition:</strong>Seminar attendance is mandatory.</p><ul><li>Homeworks: 10 points</li><li>Midterm exams: 90 points<ul><li>Two midterms (2x45 points).</li></ul></li></ul>"
        assertEquals("Grade composition:Seminar attendance is mandatory.\nHomeworks: 10 points\nMidterm exams: 90 points\nTwo midterms (2x45 points).", pageText(html))
    }

    @Test fun aSyllabusPdfBeatsANoticeThatTalksAboutTheExam() {
        // Elements of Accounting: a weekly notice mentions the midterm, the exam and the syllabus.
        val notice = text(
            "_NO LECTURE THIS WEEK. INSTEAD OF THE LECTURE, YOU...",
            "No lecture this week. Instead of the lecture, you will have the midterm exam. Grades and points are in the syllabus; 40% of the final grade.",
        )
        val info = text("Course information", "Course information")
        val syllabus = SyllabusFile(pdf("Syllabus_2026_Fall semester", "Syllabus_EoA_2026_Fall.pdf").copy(fileUrl = "https://m.test/s"), 1, "Lecture")
        val notes = SyllabusFile(pdf("Lecture notes #1", "EoA_w1_lecture.pdf").copy(fileUrl = "https://m.test/n"), 1, "Lecture")
        val all = listOf(notice, info, syllabus, notes)
        assertEquals(listOf(syllabus), sureSyllabi(all))
        assertEquals(syllabus, all.sortedByDescending { it.score }.first(), "the list starts with it too")
    }
}
