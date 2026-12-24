// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import com.bookedos.reader.data.Categories
import com.bookedos.reader.data.Subject
import org.junit.Assert.*
import org.junit.Test

class LibraryCategoriesTest {
    // Synthetic metadata only. These exercise the vocabulary, not real-world precision.
    @Test
    fun labelledSubjects() {
        val labels =
            listOf(
                "Fiction" to
                    "fiction|novels|classics|historical mystery|short stories|literary fiction|historical fiction|literature",
                "Fiction / Mystery" to "mystery|crime fiction|detective fiction|thriller|thrillers",
                "Fiction / Fantasy" to "fantasy|fantasy fiction|epic fantasy",
                "Fiction / Science fiction" to "science fiction|sci-fi|dystopian fiction",
                "Fiction / Romance" to "romance|romance fiction|love stories",
                "Biography & Memoir" to
                    "biography|autobiography|memoirs|memoir|biography & autobiography",
                "History" to "history|world history|ancient history|military history",
                "Science & Nature" to
                    "astronomy|nature|ecology|physics|chemistry|biology|mathematics|environment|natural history|science",
                "Science & Nature / Wildlife" to "birds|ornithology|animals|wildlife|zoology",
                "Technology" to
                    "technology|programming|computer science|software|engineering|computers",
                "Arts & Culture" to "art|architecture|photography|poetry|design|music|drama",
                "Business" to "economics|business|management|finance",
                "Society" to "social science|politics|philosophy|religion|sociology|education",
                "Travel" to "travel|guidebooks",
                "Health" to "medicine|nutrition|fitness|health|psychology",
                "Children & YA" to "young adult|juvenile fiction|children|young adult fiction",
                "Comics" to "comics|manga|graphic novels",
                "Reference" to "dictionaries|encyclopedias|reference",
                "Fiction" to "roman|romans",
                "History" to "histoire",
                "Arts & Culture" to "poésie",
                "Travel" to "voyages",
                "Technology" to "informatique",
                "Science & Nature / Wildlife" to "oiseaux",
                "Comics" to "bande dessinée",
                "Biography & Memoir" to "biographie",
                "Children & YA" to "jeunesse",
            )
        val subjects =
            labels.flatMap { (expected, terms) -> terms.split('|').map { it to expected } }
        val unknown =
            listOf(
                "ebook",
                "recent",
                "2022",
                "Favorites",
                "to read",
                "General",
                "New York",
                "recommended",
            )
        assertTrue(subjects.size + unknown.size >= 100)
        for ((term, name) in subjects) assertEquals(
            term,
            setOf(name),
            Categories.assign(listOf(Subject(" ${term.uppercase()} "))),
        )
        for (term in unknown) assertTrue(Categories.assign(listOf(Subject(term))).isEmpty())
    }

    @Test
    fun codedConflictAndMultipleBranches() {
        assertEquals(
            setOf("History"),
            Categories.assign(listOf(Subject("General", "BISAC", "HIS000000"))),
        )
        assertTrue(Categories.assign(listOf(Subject("Fiction", "BISAC", "HIS000000"))).isEmpty())
        assertEquals(
            setOf("Fiction", "History"),
            Categories.assign(listOf(Subject("History"), Subject("Fiction"))),
        )
    }
}
