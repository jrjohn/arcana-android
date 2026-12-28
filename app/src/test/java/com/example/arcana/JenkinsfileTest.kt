package com.example.arcana

import java.io.File
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A stage inside `catchError` can fail while the build stays green. That is meant for optional
 * steps only: a failed lint, release bundle or Play upload has to turn the build red.
 */
class JenkinsfileTest {

    // The tests run in app/
    private val pipeline = File("../Jenkinsfile").readText()

    private val stages: Map<String, String> = pipeline
        .split(Regex("""(?=\bstage\(")""")).drop(1)
        .associateBy { it.substringAfter("stage(\"").substringBefore("\"") }

    @Test
    fun `only optional stages may fail without failing the build`() {
        assertEquals(setOf("Safe Qube", "Arch Qube Metrics"), stages.filterValues { "catchError(" in it }.keys)
    }

    @Test
    fun `lint, release bundle and Play upload are part of the pipeline`() {
        assertTrue(stages.keys.containsAll(setOf("Fastlane Lint", "Build Release AAB", "Deploy to Play (internal)")))
    }

    @Test
    fun `a missing release bundle fails its stage`() {
        val commands = stages.getValue("Build Release AAB").lines().filter { "bundle/release" in it }
        assertTrue(commands.any { it.trim() == "ls -l app/build/outputs/bundle/release/*.aab" })
        assertFalse(commands.any { "|| true" in it || "allowEmptyArchive" in it })
    }

    @Test
    fun `the coverage report keeps the results of the test run`() {
        val commands = File("../docker-compose.ci.yml").readLines().filter { "createDebugUnitTestCoverageReport" in it }
        assertTrue(commands.isNotEmpty() && commands.all { "-x testDebugUnitTest" in it }, "$commands")
    }

    /** The CI host is shared: a build without a limit, or next to another heavy one, can take it down. */
    @Test
    fun `heavy work has a memory limit and does not run next to another heavy build`() {
        val services = File("../docker-compose.ci.yml").readText()
            .substringAfter("\nservices:\n").substringBefore("\nvolumes:\n")
            .split(Regex("(?m)^(?=  [a-z-]+:$)")).filter { it.isNotBlank() }
        assertEquals(5, services.size)
        services.forEach { service ->
            val limit = Regex("(?m)^    mem_limit: (\\S+)$").find(service)?.groupValues?.get(1)
            assertTrue(limit != null && "    memswap_limit: $limit\n" in service, service)
        }
        val options = pipeline.substringAfter("options {").substringBefore("timeout(")
        assertTrue("\n        lock(resource: 'ci-heavy-build', priority: 1)\n" in options)
    }

    /** All builds share one Gradle cache. Under another name the clean-up works on a volume that no build uses. */
    @Test
    fun `the clean-up stage reaches the Gradle cache of the builds`() {
        val compose = File("../docker-compose.ci.yml").readText()
        val volume = Regex("(?m)^  gradle-cache:\\n    name: (\\S+)$").find(compose)?.groupValues?.get(1)
        val cleanup = stages.getValue("Cleanup Stale Gradle Locks")
        assertEquals(setOf(volume), Regex("""-v (\S+):/cache""").findAll(cleanup).map { it.groupValues[1] }.toSet())
        assertTrue("--filter volume=$volume |" in cleanup)
        assertFalse("network prune" in pipeline.lines().filterNot { it.trim().startsWith("#") }.joinToString("\n"))
    }

    /**
     * Jenkins traces shell commands and masks a secret only in its original form, so a part of it or
     * another encoding shows up in the log. Arguments are visible to every process on the host.
     */
    @Test
    fun `secrets reach neither a traced command nor an argument`() {
        val scripts = Regex("'''(.*?)'''|\"\"\"(.*?)\"\"\"", RegexOption.DOT_MATCHES_ALL).findAll(pipeline)
            .map { it.groupValues[1] + it.groupValues[2] }
        assertEquals(emptyList(), scripts.flatMap(::leaks).toList())
        // `docker inspect` shows what compose passes on
        assertFalse(Regex("PASSWORD|KEYSTORE|KEY_ALIAS").containsMatchIn(File("../docker-compose.ci.yml").readText()))
    }

    @Test
    fun `the check for secrets finds the ways they leaked`() {
        listOf(
            """KEY="$(base64 "${'$'}KEYSTORE_FILE")" docker compose run app""",
            "set +x\nset -x\nprintf '%s' \"${'$'}KEY_PASSWORD\" > file",
            "set +x\ndocker run -e PASSWORD=${'$'}KEY_PASSWORD app",
            "set +x\nCOPY=${'$'}{KEY_PASSWORD}\ncurl -u \"${'$'}COPY:\" https://example.com",
        ).forEach { assertEquals(1, leaks(it).size, it) }
    }

    /** The lines of a shell [script] that use a secret while tracing is on, or as an argument. */
    private fun leaks(script: String): List<String> {
        val files = Regex("""file\(credentialsId: '[^']+', variable: '(\w+)'""").findAll(pipeline).map { it.groupValues[1] }.toSet()
        val values = (Regex("""(?:string\(credentialsId: '[^']+', variable|passwordVariable): '(\w+)'""").findAll(pipeline)
            .map { it.groupValues[1] } + "SONAR_TOKEN" + "SONAR_AUTH_TOKEN").toMutableSet()
        assertTrue(files.isNotEmpty() && "KEY_PASSWORD" in values)
        var traced = true
        return script.lines().map(String::trim).filterNot { it.startsWith("#") }.filter { line ->
            if (line == "set +x") traced = false
            if (line == "set -x") traced = true
            val assigned = Regex("""^(\w+)=\S*$""").find(line)?.groupValues?.get(1)
            val usesValue = values.any { line.uses(it) }
            if (usesValue && assigned != null) values += assigned
            val isArgument = usesValue && assigned == null && "printf '" !in line
            (usesValue || files.any { line.uses(it) }) && traced || isArgument
        }
    }

    private fun String.uses(variable: String) = Regex("""\$\{?$variable\b""").containsMatchIn(this)
}
