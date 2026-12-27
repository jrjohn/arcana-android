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
    private val stages: Map<String, String> = File("../Jenkinsfile").readText()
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
}
