package com.juanmaav.blueprint

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/** Two branches that each add the next migration merge without a conflict, and the app then does not start. */
class MigrationVersionsTest {
    private val versioned = Regex("""V(\d+(?:[._]\d+)*)__.+\.sql""")

    @Test
    fun `migration versions are unique`() {
        val root = Path.of("src/main/resources/db/migration")
        val files = Files.walk(root).use { paths -> paths.filter { it.isRegularFile() }.toList().sorted() }
        assertTrue(files.isNotEmpty(), "no migration under $root: the rule would check nothing")

        // Flyway skips a file it cannot name without a word, so it would escape the check below.
        val misnamed = files.filter { it.name.startsWith("V") && !versioned.matches(it.name) }
        assertEquals(emptyList<Path>(), misnamed, "not a migration name")

        val migrations = files.mapNotNull { file -> versioned.matchEntire(file.name)?.let { version(it.groupValues[1]) to file } }
        assertTrue(migrations.isNotEmpty(), "no versioned migration under $root: the rule would check nothing")
        val repeated =
            migrations
                .groupBy({ it.first }, { it.second.invariantSeparatorsPathString })
                .filterValues { it.size > 1 }
        assertEquals(emptyMap<List<BigInteger>, List<String>>(), repeated, "version used twice")
    }

    /** As Flyway compares them: `V2`, `V02` and `V2_0` are the same version. */
    private fun version(text: String): List<BigInteger> =
        text
            .split('.', '_')
            .map { it.toBigInteger() }
            .dropLastWhile { it == BigInteger.ZERO }
}
