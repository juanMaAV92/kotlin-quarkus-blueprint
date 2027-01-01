package com.juanmaav.blueprint

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.readText

/**
 * Rules of the code base, checked on the sources of `src/main`. They look at code only (see
 * [codeOnly]): a comment or a string that names a forbidden thing is fine. An exception to a
 * rule is listed by name with its reason, next to the rule.
 */
class ArchitectureTest {
    private val main = "src/main/kotlin/com/juanmaav/blueprint"
    private val persistencePackage = "$main/infra/persistence/"

    // The outbox is a table of the bus, not of the domain: its adapter lives with the bus.
    private val eventsPackage = "$main/infra/events/"

    // Prefixes, so wildcard imports, future entities and fully qualified usages are caught too.
    private val persistenceTypes = listOf("com.juanmaav.blueprint.infra.persistence.")
    private val jpa = listOf("jakarta.persistence", "javax.persistence", "org.hibernate", "io.quarkus.hibernate")

    private fun forbiddenIn(path: String): List<String> =
        when {
            path.startsWith(persistencePackage) -> emptyList()
            path.startsWith(eventsPackage) -> persistenceTypes
            else -> persistenceTypes + jpa
        }

    @Test
    fun `JPA stays in infra persistence and infra events, and persistence types in their package`() {
        val offenders =
            sources("src/main/kotlin").flatMap { source ->
                val forbidden = forbiddenIn(source.path)
                source.linesWhere { line -> forbidden.any { it in line } }
            }
        assertNone(offenders)
    }

    @Test
    fun `infra never depends on api`() {
        val offenders =
            sources("$main/infra").flatMap { source ->
                source.linesWhere { "com.juanmaav.blueprint.api." in it }
            }
        assertNone(offenders)
    }

    @Test
    fun `core does not depend on frameworks or infra`() {
        val forbidden =
            listOf("jakarta.ws.rs", "jakarta.persistence", "org.hibernate", "io.quarkus", "com.juanmaav.blueprint.infra")
        val offenders =
            sources("$main/core").flatMap { source ->
                source.linesWhere { line -> forbidden.any { it in line } }
            }
        assertNone(offenders)
    }

    @Test
    fun `forbidden constructs`() {
        // Blocking code on virtual threads, explicit transactions (see Transactions) and no unchecked nulls.
        val forbidden = Regex("""\bsuspend\b|\brunBlocking\b|\bUni\b|@(?:[\w.]+\.)?Transactional\b|!!""")
        val offenders = sources("src/main/kotlin").flatMap { source -> source.linesWhere { forbidden.containsMatchIn(it) } }
        assertNone(offenders)
    }

    @Test
    fun `the types the rules look for are not imported under another name`() {
        // The rules match names, so an alias would slip past them. Only the JAX-RS `Path` matters:
        // `java.nio.file.Path` may need one.
        val alias =
            Regex(
                """^\s*import\s+(?:jakarta\.ws\.rs\.Path|[\w.]*\b(?:RunOnVirtualThread|Scheduled|Transactional|""" +
                    """Thread|Executors|CompletableFuture|EventBus))\s+as\s""",
            )
        val offenders = sources("src/main/kotlin").flatMap { source -> source.linesWhere { alias.containsMatchIn(it) } }
        assertNone(offenders)
    }

    @Test
    fun `outside api only REST client interfaces have a Path`() {
        val client = Regex("""@(?:[\w.]+\.)?RegisterRestClient\b""")
        val offenders =
            sources("src/main/kotlin").filterNot { it.path.startsWith("$main/api/") }.flatMap { source ->
                val code = withoutAnnotationArguments(source.code)
                val types = declaration.findAll(code).filter { it.groupValues[2] != "fun" }.toList()
                // The braces of each type that has them.
                val bodies =
                    types.mapNotNull { type ->
                        typeBody.matchAt(code, type.range.last + 1)?.let { type to (it.range.last..closing(code, it.range.last)) }
                    }
                path
                    .findAll(code)
                    .map { it.range.first }
                    .filter { at ->
                        // The type it annotates, or else the innermost one around the method it annotates.
                        val owner =
                            types.firstOrNull { at in it.range }
                                ?: bodies.lastOrNull { (_, body) -> at in body }?.first
                        owner == null || owner.groupValues[2] != "interface" || !client.containsMatchIn(owner.groupValues[1])
                    }.map { source.at(it) }
                    .toList()
            }
        assertNone(offenders)
    }

    @Test
    fun `every REST resource runs on virtual threads`() {
        val virtual = Regex("""@(?:[\w.]+\.)?RunOnVirtualThread\b""")
        var resources = 0
        val offenders =
            sources("$main/api").flatMap { source ->
                val code = withoutAnnotationArguments(source.code)
                val declarations = declaration.findAll(code).toList()
                val classes = declarations.filter { it.groupValues[2] != "fun" && path.containsMatchIn(it.groupValues[1]) }
                resources += classes.size
                val blocking = classes.filterNot { virtual.containsMatchIn(it.groupValues[1]) }.map { it.range.first }
                // A `@Path` on neither a class nor a function: better to fail than to overlook a resource.
                val unexplained =
                    path
                        .findAll(code)
                        .map { it.range.first }
                        .filter { at -> declarations.none { at in it.range } }
                (blocking + unexplained).map { source.at(path.find(code, it)!!.range.first) }
            }
        assertTrue(resources > 0, "no REST resource found: the rule would check nothing")
        assertNone(offenders)
    }

    @Test
    fun `every scheduled job can be switched off`() {
        val annotation = Regex("""@(?:[\w.]+\.)?Scheduled\b(?!\.)""")
        val switch = """\bskipExecutionIf\s*=\s*(?:com\.juanmaav\.blueprint\.api\.jobs\.)?"""
        val jobsSwitch = Regex("""${switch}JobsDisabled::class""")
        val relaySwitch = Regex("""${switch}OutboxRelayDisabled::class""")
        // The outbox jobs have a switch of their own: every service that publishes needs them, so
        // turning the other jobs off (app.jobs.enabled) must not stop the delivery of events.
        val relayJobs = setOf("$main/api/jobs/OutboxJobs.kt")

        val jobs =
            sources("src/main/kotlin").flatMap { source ->
                annotation.findAll(source.code).map { source to it }.toList()
            }
        assertTrue(jobs.isNotEmpty(), "no scheduled job found: the rule would check nothing")
        assertNone(
            jobs
                .filterNot { (source, match) ->
                    val arguments = argumentsAfter(source.code, match.range.last + 1)
                    jobsSwitch.containsMatchIn(arguments) ||
                        (source.path in relayJobs && relaySwitch.containsMatchIn(arguments))
                }.map { (source, match) -> source.at(match.range.first) },
        )
    }

    @Test
    fun `threads are only created by Parallel, the event bus and the log writer`() {
        // `Parallel` comes from kotlin-utils, so nothing here needs to create a thread for it.
        val creation =
            Regex(
                """\bThread\s*[({]|\bThread\s*(?:\.|::)\s*(?:ofVirtual|ofPlatform|startVirtualThread|Builder)\b|""" +
                    """::\s*Thread\b|\bthread\s*[({]|\bkotlin\.concurrent\.(?:thread\b|timer\b|fixedRateTimer\b|\*)|""" +
                    """\bExecutors\s*(?:\.|::)|\b(?:Scheduled)?ThreadPoolExecutor\b|""" +
                    """\bobject\s*:\s*(?:[\w.]+\.)?(?:Scheduled)?ExecutorService\b|\bManagedExecutor\b|""" +
                    """\bCompletableFuture\b|\bForkJoinPool\b|\bTimer\s*\(|\bparallelStream\b""",
            )
        // Only these constructs, and only in these files.
        val virtualThread = Regex("""Thread\s*\.\s*ofVirtual""")
        val accepted =
            mapOf(
                // The event bus delivers on virtual threads of its own, each with a bounded admission.
                "$main/infra/events/OutboxRelay.kt" to virtualThread,
                "$main/infra/events/ResultRecorder.kt" to virtualThread,
                "$main/infra/events/AfterCommitDispatcher.kt" to virtualThread,
                // The logs are written off the thread of the request, which must not wait for the output.
                "$main/infra/config/HttpLogWriter.kt" to Regex("""Thread\s*\.\s*ofVirtual|Executors\s*\."""),
                "$main/infra/config/LogSetup.kt" to virtualThread,
            )
        val offenders =
            sources("src/main/kotlin").flatMap { source ->
                creation
                    .findAll(source.code)
                    .filterNot { accepted[source.path]?.matches(it.value) == true }
                    .map { source.at(it.range.first) }
                    .distinct()
                    .toList()
            }
        assertNone(offenders)
    }

    @Test
    fun `the Vertx EventBus is not used`() {
        // Events go through the `Events` port. The rest of Vert.x (HTTP filters) is fine.
        val forbidden = Regex("""\bio\.vertx\.[\w.]*eventbus\b|\.eventBus\s*\(|\bConsumeEvent\b""")
        val offenders = sources("src/main/kotlin").flatMap { source -> source.linesWhere { forbidden.containsMatchIn(it) } }
        assertNone(offenders)
    }

    @Test
    fun `comments and strings are not code, string templates are`() {
        val source =
            listOf(
                "a // !! one",
                "/** !! /* !! */ !! */ b",
                "c(\"// !! \\\" !!\", '\"', d)",
                "\"\"\"!!",
                "!! \"quoted\"\"\"\" + e",
                "\"x \${f!! + \"!!\" + g { \"}\" }} !! y\"",
            ).joinToString("\n")

        val code = codeOnly(source, "Fixture.kt")

        assertEquals(source.lines().map { it.length }, code.lines().map { it.length })
        assertEquals(
            listOf("a", "b", "c( , , d)", "", "+ e", "f!! + + g { }"),
            code.lines().map { it.trim().replace(Regex("""\s+"""), " ") },
        )
    }

    @Test
    fun `a source that ends inside a comment, a string or a template fails, naming the file`() {
        listOf("a /* b", "a /* /* b */", "\"b", "\"\"\"b\n", "'", "\"\${b", "\"\${f {", "`b").forEach { source ->
            val failure = assertThrows<IllegalStateException>(source) { codeOnly(source, "Broken.kt") }
            assertTrue(failure.message.orEmpty().startsWith("Broken.kt: unclosed "), "$source: ${failure.message}")
        }
    }

    // A declaration with the annotations and modifiers before it, once the annotations have lost their
    // arguments. `Foo::class` is not one.
    private val declaration = Regex("""((?:@[\w.:]+\s*|\b\w+\s+)*)(?<![:\w])(class|object|interface|fun)\b""")

    /** From the end of a type's keyword to the brace that opens its body. */
    private val typeBody = Regex("""[^{@]*\{""")
    private val path = Regex("""@(?:\w+:)?(?:[\w.]+\.)?Path\b""")

    private fun assertNone(offenders: List<String>) = assertEquals(emptyList<String>(), offenders)

    private class Source(
        val path: String,
        text: String,
    ) {
        private val lines = text.lines()
        val code = codeOnly(text, path)

        /** `path:line: text` of each line of code, `package` aside, that [offends]. */
        fun linesWhere(offends: (String) -> Boolean): List<String> =
            code
                .lines()
                .withIndex()
                .filter { (_, line) -> !line.trimStart().startsWith("package ") && offends(line) }
                .map { (i, _) -> line(i) }

        /** `path:line: text` of the line holding the character at [offset]. */
        fun at(offset: Int): String = line(code.substring(0, offset).count { it == '\n' })

        private fun line(index: Int) = "$path:${index + 1}: ${lines[index].trim()}"
    }

    private fun sources(root: String): List<Source> {
        val sources =
            Files.walk(Path.of(root)).use { paths ->
                paths
                    .filter { it.toString().endsWith(".kt") }
                    .toList()
                    .sorted()
                    .map { Source(it.invariantSeparatorsPathString, it.readText()) }
            }
        assertTrue(sources.isNotEmpty(), "no Kotlin file under $root: the rule would check nothing")
        return sources
    }

    /** What is between the parentheses opening at [from], or nothing if there are none. */
    private fun argumentsAfter(
        code: String,
        from: Int,
    ): String {
        val open = (from until code.length).firstOrNull { !code[it].isWhitespace() }
        if (open == null || code[open] != '(') return ""
        return code.substring(open + 1, closing(code, open))
    }

    /** [code] with the argument list of every annotation blanked, keeping every line and column. */
    private fun withoutAnnotationArguments(code: String): String {
        val out = StringBuilder(code)
        Regex("""@[\w.:]+\s*\(""").findAll(code).forEach { annotation ->
            val open = annotation.range.last
            for (i in open..closing(code, open)) {
                if (out[i] != '\n') out.setCharAt(i, ' ')
            }
        }
        return out.toString()
    }

    /** The index of what closes the parenthesis or brace at [open]. */
    private fun closing(
        code: String,
        open: Int,
    ): Int {
        val closer = if (code[open] == '(') ')' else '}'
        var depth = 0
        for (i in open until code.length) {
            if (code[i] == code[open]) depth++
            if (code[i] == closer && --depth == 0) return i
        }
        error("unbalanced ${code[open]}$closer")
    }
}

/**
 * [source] with comments, KDoc, strings and char literals blanked, keeping every line and column.
 * The expressions of a `${…}` template are code and stay. Fails, naming [file], if the source ends
 * inside a comment, a string or a template: what follows would have been blanked unchecked.
 */
private fun codeOnly(
    source: String,
    file: String,
): String {
    val out = StringBuilder(source)
    var i = 0

    fun at(token: String) = source.startsWith(token, i)

    fun blank(count: Int) {
        repeat(count) {
            if (i < source.length && source[i] != '\n') out.setCharAt(i, ' ')
            i++
        }
    }

    fun blockComment() {
        var depth = 0
        do {
            when {
                at("/*") -> {
                    depth++
                    blank(2)
                }
                at("*/") -> {
                    depth--
                    blank(2)
                }
                else -> blank(1)
            }
        } while (depth > 0 && i < source.length)
        check(depth == 0) { "$file: unclosed comment" }
    }

    // Reads code up to the end, or, inside a template, up to the brace that closes it.
    fun code(inTemplate: Boolean) {
        var braces = 0

        fun literal(quote: String) {
            val raw = quote.length == 3
            blank(quote.length)
            while (i < source.length && !at(quote)) {
                when {
                    !raw && source[i] == '\\' -> blank(2)
                    quote != "'" && at("\${") -> {
                        blank(2)
                        code(inTemplate = true)
                        blank(1)
                    }
                    else -> blank(1)
                }
            }
            // A raw string may end in quotes of its own: the last three close it.
            while (raw && source.startsWith("\"\"\"\"", i)) blank(1)
            check(at(quote)) { "$file: unclosed string" }
            blank(quote.length)
        }

        while (i < source.length) {
            when {
                at("//") -> while (i < source.length && source[i] != '\n') blank(1)
                at("/*") -> blockComment()
                at("\"\"\"") -> literal("\"\"\"")
                at("\"") -> literal("\"")
                at("'") -> literal("'")
                // A name between backticks may hold quotes: it is code, skipped as a whole.
                at("`") -> {
                    val end = source.indexOf('`', i + 1)
                    check(end >= 0) { "$file: unclosed backtick name" }
                    i = end + 1
                }
                inTemplate && braces == 0 && at("}") -> return
                else -> {
                    if (source[i] == '{') braces++
                    if (source[i] == '}') braces--
                    i++
                }
            }
        }
        check(!inTemplate) { "$file: unclosed template" }
    }

    code(inTemplate = false)
    return out.toString()
}
