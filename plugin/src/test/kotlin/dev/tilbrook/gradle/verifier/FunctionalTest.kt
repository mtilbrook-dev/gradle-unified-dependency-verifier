package dev.tilbrook.gradle.verifier

import dev.tilbrook.gradle.verifier.model.ModuleLockfile
import dev.tilbrook.gradle.verifier.model.RepositoryKeys
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

@RunWith(Parameterized::class)
class FunctionalTest(private val gradleVersion: String) {
  @get:Rule val temp = TemporaryFolder()

  private lateinit var root: File
  private lateinit var repository: TestRepository
  private val prefix = "-Pdev.tilbrook.dependencyVerifier"

  // Fixed so that results do not depend on the machine that runs the tests.
  private var host = "macos-aarch64"

  // The CI environment variable of test builds. The one of the machine running the tests is never passed on.
  private var ci: String? = null

  companion object {
    private val key by lazy { TestRepository.Key() }
    private val otherKey by lazy { TestRepository.Key() }
    private val subkeyed by lazy { TestRepository.Key(subkey = true) }

    @JvmStatic
    @Parameterized.Parameters(name = "Gradle {0}")
    fun versions(): List<String> = System.getProperty("testedGradleVersions").split(',')
  }

  @Before
  fun setUp() {
    root = temp.newFolder("build")
    repository = TestRepository(temp.newFolder("repo"))
    repository.key = key
    repository.module("g:parent:1", packaging = "pom")
    repository.module("g:transitive:1.0", parent = "g:parent:1")
    repository.module("g:transitive:1.1", parent = "g:parent:1")
    repository.module("g:lib:1.0", listOf("g:transitive:1.0"), parent = "g:parent:1")
    repository.module("g:lib:2.0", listOf("g:transitive:1.0"), parent = "g:parent:1")
    repository.module("g:other:1.0", listOf("g:transitive:1.1"))
    repository.module("g:replacement:1.0")
    repository.key = null
    repository.module("g:unsigned:1.0")
    repository.key = key

    write("gradle/verification-keyring.keys", key.armoredPublicKey())
    settings("app")
    write("app/build.gradle.kts", javaModule("""implementation("g:lib:1.0")"""))
  }

  // region Infrastructure

  private fun write(path: String, content: String) = root.resolve(path).apply { parentFile.mkdirs() }.writeText(content)

  private fun edit(path: String, transform: (String) -> String) {
    val before = root.resolve(path).readText()
    val after = transform(before)
    assertNotEquals("the edit of $path had no effect", before, after)
    write(path, after)
  }

  private fun settings(vararg modules: String, extra: String = "", repositories: List<File> = listOf(repository.root)) {
    write(
      "settings.gradle.kts",
      """
      plugins { id("dev.tilbrook.unified-dependency-verifier") }
      $extra
      dependencyResolutionManagement {
        repositories { ${repositories.joinToString("; ") { "maven(url = uri(\"${it.toURI()}\"))" }} }
      }
      rootProject.name = "test"
      include(${modules.joinToString { "\"$it\"" }})
      """.trimIndent(),
    )
  }

  /** `resolve` prints what a classpath resolves to, after reading all of its files. */
  private fun javaModule(dependencies: String, extra: String = "") = """
    plugins { `java-library` }
    $extra
    dependencies {
      $dependencies
    }
    val resolved: FileCollection = configurations.runtimeClasspath.get()
    tasks.register("resolve") {
      inputs.files(resolved)
      val files = resolved
      doLast { println("resolved: " + files.files.map { it.name }.sorted()) }
    }
  """.trimIndent()

  private fun runner(vararg args: String): GradleRunner = GradleRunner.create()
    .withProjectDir(root)
    .withGradleVersion(gradleVersion)
    .withPluginClasspath()
    .withEnvironment(System.getenv() - "CI" + listOfNotNull(ci?.let { "CI" to it }))
    .withArguments(args.toList() + listOf("$prefix.host=$host", "$prefix.keyServers=", "--stacktrace"))

  private fun run(vararg args: String): BuildResult = runner(*args).build()

  private fun fail(vararg args: String, expected: String): BuildResult = runner(*args).buildAndFail().also {
    assertTrue("expected <$expected> in:\n${it.output}", expected in it.output)
  }

  private fun generate(vararg args: String) = run("generateModuleLockfile", *args)

  private fun lockfile(module: String): ModuleLockfile {
    val file = root.resolve("$module/module.lockfile")
    return ModuleLockfile.parse(file.readText(), file.path)
  }

  private fun ModuleLockfile.component(notation: String) = components.singleOrNull { it.id.toString() == notation }

  // endregion

  // region Generating

  @Test
  fun `records version, classpaths, checksum and signer of direct and transitive dependencies`() {
    generate()
    val lockfile = lockfile("app")
    assertEquals("java", lockfile.type)
    assertEquals(":app", lockfile.module)

    val direct = lockfile.component("g:lib:1.0")!!
    assertEquals(setOf("compileClasspath", "runtimeClasspath", "testCompileClasspath", "testRuntimeClasspath"), direct.direct.map { it.name }.toSet())
    assertTrue(direct.transitive.isEmpty())
    val jar = direct.files.single { it.name == "lib-1.0.jar" }
    assertEquals(TestRepository.sha256(repository.file("g", "lib", "1.0", ".jar")), jar.sha256)
    assertEquals(setOf(key.fingerprint), jar.pgp)

    val transitive = lockfile.component("g:transitive:1.0")!!
    assertTrue(transitive.direct.isEmpty())
    assertTrue("runtimeClasspath" in transitive.transitive.map { it.name })

    // Parents are verified by Gradle, so they need a checksum, but they are on no classpath.
    val parent = lockfile.component("g:parent:1")!!
    assertEquals(setOf(ModuleLockfile.METADATA), parent.tooling)
    assertEquals(listOf("parent-1.pom"), parent.files.map { it.name })
  }

  @Test
  fun `records what substitutions and constraints resolve to`() {
    write(
      "app/build.gradle.kts",
      javaModule(
        """
        implementation("g:original:1.0")
        implementation("g:lib:1.0")
        constraints { implementation("g:lib:2.0") }
        """,
        """
        configurations.configureEach {
          resolutionStrategy.dependencySubstitution {
            substitute(module("g:original")).using(module("g:replacement:1.0"))
          }
        }
        """,
      ),
    )
    generate()
    val lockfile = lockfile("app")
    assertNull(lockfile.component("g:original:1.0"))
    assertTrue(lockfile.component("g:replacement:1.0")!!.direct.isNotEmpty())
    assertTrue(lockfile.component("g:lib:2.0")!!.locked.isNotEmpty())
    assertTrue(lockfile.component("g:lib:1.0")?.locked.orEmpty().isEmpty())
    assertTrue("lib-2.0.jar, replacement-1.0.jar" in run("resolve").output)
  }

  @Test
  fun `changes made in afterEvaluate and by conflict resolution are recorded`() {
    write(
      "app/build.gradle.kts",
      javaModule(
        """implementation("g:lib:1.0")""",
        """afterEvaluate { dependencies.add("implementation", "g:other:1.0") }""",
      ),
    )
    generate()
    assertTrue(lockfile("app").component("g:transitive:1.1")!!.locked.isNotEmpty())
    assertTrue(lockfile("app").component("g:transitive:1.0")!!.locked.isEmpty())
    run("check", "resolve")
  }

  @Test
  fun `unsigned files, unknown keys and wrong signatures are told apart`() {
    repository.key = otherKey
    repository.module("g:stranger:1.0")
    val bad = repository.file("g", "replacement", "1.0", ".jar")
    bad.resolveSibling("${bad.name}.asc").writeText(key.sign("something else".toByteArray()))
    write("app/build.gradle.kts", javaModule("""implementation("g:unsigned:1.0"); implementation("g:stranger:1.0"); implementation("g:replacement:1.0")"""))
    val output = generate().output

    fun jar(name: String) = lockfile("app").component("g:$name:1.0")!!.files.single { it.name == "$name-1.0.jar" }
    assertEquals(emptySet<String>(), jar("unsigned").run { pgp + unknownPgp + failedPgp })
    assertEquals(setOf(otherKey.longId), jar("stranger").unknownPgp)
    assertEquals(setOf(key.fingerprint), jar("replacement").failedPgp)
    assertTrue(output, "1 PGP keys could not be obtained" in output)
    assertTrue(output, "signature of these files is WRONG" in output)
    // All three still have a checksum, which is what protects them.
    run("resolve")
  }

  @Test
  fun `output does not depend on which modules are generated together`() {
    settings("app", "lib")
    write("lib/build.gradle.kts", javaModule("""api("g:lib:1.0"); api("g:other:1.0")"""))
    write("app/build.gradle.kts", javaModule("""implementation(project(":lib")); implementation("g:lib:2.0")"""))
    generate()
    fun snapshot() = listOf("module.lockfile", "app/module.lockfile", "lib/module.lockfile").associateWith { root.resolve(it).readText() }
    val together = snapshot()
    run(":app:generateModuleLockfile")
    run(":lib:generateModuleLockfile")
    assertEquals(together, snapshot())
    generate("--parallel", "--rerun-tasks")
    assertEquals(together, snapshot())
  }

  @Test
  fun `the keyring does not depend on which key server answered`() {
    repository.key = subkeyed
    repository.module("g:lib:1.0")
    repository.key = key
    write("app/build.gradle.kts", javaModule("""implementation("g:lib:1.0")"""))
    val keyring = root.resolve("gradle/module-lock.keys")
    val contents = listOf("one <one@example.com>" to false, "two <two@example.com>" to true).map { (userId, unused) ->
      keyring.delete()
      write("gradle/verification-keyring.keys", subkeyed.armoredPublicKey(userId, unused))
      generate()
      keyring.readText()
    }
    assertTrue(contents[0].startsWith("pub ${subkeyed.primaryFingerprint}\n"))
    assertEquals(contents[0], contents[1])
    // Generating again keeps it as it is.
    generate()
    assertEquals(contents[0], keyring.readText())
  }

  @Test
  fun `generating again needs no key server for keys already in the keyring`() {
    repository.key = subkeyed
    repository.module("g:lib:1.0")
    repository.key = key
    write("app/build.gradle.kts", javaModule("""implementation("g:lib:1.0")"""))
    write("gradle/verification-keyring.keys", subkeyed.armoredPublicKey())
    generate()
    val before = root.resolve("app/module.lockfile").readText()
    assertTrue("pgp=${subkeyed.fingerprint}" in before)
    // Tests have no key server, so the keys can only come from the keyring the plugin wrote.
    root.resolve("gradle/verification-keyring.keys").delete()
    generate()
    assertEquals(before, root.resolve("app/module.lockfile").readText())
  }

  @Test
  fun `the keyring is all that is needed to check signatures made by subkeys`() {
    repository.key = subkeyed
    repository.module("g:lib:1.0")
    repository.key = key
    write("app/build.gradle.kts", javaModule("""implementation("g:lib:1.0")"""))
    write("gradle/verification-keyring.keys", subkeyed.armoredPublicKey())
    generate()
    assertEquals(setOf(subkeyed.fingerprint), lockfile("app").component("g:lib:1.0")!!.files.flatMap { it.pgp }.toSet())
    root.resolve("gradle/verification-keyring.keys").delete()
    run("check", "resolve")
    // The same bytes, signed by someone else.
    val jar = repository.file("g", "lib", "1.0", ".jar")
    jar.resolveSibling("${jar.name}.asc").writeText(otherKey.sign(jar.readBytes()))
    runner("resolve", "--refresh-dependencies").buildAndFail()
  }

  @Test
  fun `keys of earlier runs stay in the keyring and a damaged keyring is an error`() {
    generate()
    val keyring = root.resolve("gradle/module-lock.keys")
    val first = keyring.readText()
    repository.key = subkeyed
    repository.module("g:second:1.0")
    repository.key = key
    write("gradle/verification-keyring.keys", key.armoredPublicKey() + "\n" + subkeyed.armoredPublicKey())
    write("app/build.gradle.kts", javaModule("""implementation("g:second:1.0")"""))
    generate()
    val second = keyring.readText()
    assertTrue(first.trim() in second && "pub ${subkeyed.primaryFingerprint}\n" in second)
    keyring.writeText(second.replaceFirst(Regex("\\n\\n...."), "\n\n!!!!"))
    fail("generateModuleLockfile", expected = "module-lock.keys")
  }

  @Test
  fun `unresolvable classpaths fail generation and write nothing`() {
    write("app/build.gradle.kts", javaModule("""implementation("g:missing:1.0")"""))
    fail("generateModuleLockfile", expected = "cannot be locked")
    assertFalse(root.resolve("app/module.lockfile").exists())
  }

  @Test
  fun `ignored configurations are neither locked nor required to resolve`() {
    write("app/build.gradle.kts", javaModule("""testImplementation("g:missing:1.0"); implementation("g:lib:1.0")"""))
    val ignored = "$prefix.ignoredConfigurations=test.*"
    generate(ignored)
    assertEquals(setOf("annotationProcessor", "compileClasspath", "runtimeClasspath"), lockfile("app").configurations)
    run("resolve", ignored)
  }

  @Test
  fun `grouping directories get no lockfile and loose modules do`() {
    settings("group:app", "app")
    write("group/app/build.gradle.kts", javaModule("""implementation("g:lib:1.0")"""))
    generate()
    assertTrue(root.resolve("group/app/module.lockfile").exists())
    assertFalse(root.resolve("group/module.lockfile").exists())
  }

  @Test
  fun `files resolved by other tasks of the build are captured by the root module`() {
    write(
      "app/build.gradle.kts",
      javaModule("""implementation("g:lib:1.0")""") + """

      val tool: FileCollection = configurations.detachedConfiguration(dependencies.create("g:replacement:1.0"))
      tasks.register("useTool") { val files = tool; inputs.files(files); doLast { println("tool: " + files.files.map { it.name }) } }
      """.trimIndent(),
    )
    generate()
    fail("useTool", expected = "Dependency verification failed")
    generate("useTool")
    assertEquals(setOf(ModuleLockfile.CAPTURED), lockfile(".").component("g:replacement:1.0")!!.tooling)
    run("useTool")
    // Generating without the task has to keep what it captured.
    generate()
    run("useTool")
  }

  @Test
  fun `records the repository every component came from`() {
    val other = TestRepository(temp.newFolder("other"))
    other.key = key
    other.module("o:elsewhere:1.0")
    settings("app", repositories = listOf(repository.root, other.root))
    write("app/build.gradle.kts", javaModule("""implementation("g:lib:1.0"); implementation("o:elsewhere:1.0")"""))
    generate()
    val lockfile = lockfile("app")
    val main = RepositoryKeys.of(repository.root.toURI(), root)!!
    assertEquals(setOf(main), lockfile.component("g:lib:1.0")!!.repositories)
    assertEquals("parents too", setOf(main), lockfile.component("g:parent:1")!!.repositories)
    assertEquals(setOf(RepositoryKeys.of(other.root.toURI(), root)), lockfile.component("o:elsewhere:1.0")!!.repositories)
  }

  // endregion

  // region Enforcing

  @Test
  fun `accepts what it generated`() {
    generate()
    val result = run("check", "resolve")
    assertEquals(TaskOutcome.SUCCESS, result.task(":app:configureModuleLockValidation")!!.outcome)
    assertTrue(result.output, "resolved: [lib-1.0.jar, transitive-1.0.jar]" in result.output)
    assertFalse("Gradle's own files must not appear", root.resolve("app/gradle.lockfile").exists())
    assertFalse(root.resolve("gradle/verification-metadata.xml").exists())
  }

  @Test
  fun `a pinned component is not looked up in another repository, even one that serves the same files`() {
    generate()
    val mirror = temp.newFolder("mirror")
    repository.root.copyRecursively(mirror, overwrite = true)
    settings("app", repositories = listOf(mirror))
    fail("resolve", expected = "Could not find g:lib:1.0")
    // The mirror itself is fine.
    run("resolve", "$prefix.repositories=false")
  }

  @Test
  fun `a repository listed first cannot take over a pinned component`() {
    generate()
    val impostor = TestRepository(temp.newFolder("impostor"))
    impostor.module("g:lib:1.0", listOf("g:transitive:1.0"), parent = "g:parent:1")
    impostor.put(impostor.file("g", "lib", "1.0", ".jar"), impostor.jar("evil"))
    settings("app", repositories = listOf(impostor.root, repository.root))
    assertTrue(run("check", "resolve").output.contains("resolved: [lib-1.0.jar, transitive-1.0.jar]"))
    fail("resolve", "$prefix.repositories=false", expected = "Dependency verification failed")
  }

  @Test
  fun `buildscript classpaths are pinned to their repositories too`() {
    fun buildscript(repository: File) = """
      buildscript {
        repositories { maven(url = uri("${repository.toURI()}")) }
        dependencies { classpath("g:other:1.0") }
      }
    """.trimIndent() + "\n" + javaModule("""implementation("g:lib:1.0")""")
    write("app/build.gradle.kts", buildscript(repository.root))
    generate()
    val other = lockfile("app").component("g:other:1.0")!!
    assertEquals(setOf("buildscript"), other.tooling)
    assertEquals(setOf(RepositoryKeys.of(repository.root.toURI(), root)), other.repositories)
    run("check")

    val mirror = temp.newFolder("mirror")
    repository.root.copyRecursively(mirror, overwrite = true)
    write("app/build.gradle.kts", buildscript(mirror))
    fail("help", expected = "Could not find g:other:1.0")
  }

  @Test
  fun `rejects an artifact that was replaced`() {
    generate()
    val jar = repository.file("g", "transitive", "1.0", ".jar")
    jar.writeBytes(repository.jar("evil"))
    fail("resolve", expected = "Dependency verification failed")
  }

  @Test
  fun `rejects an artifact that was replaced and signed again by someone else`() {
    generate()
    repository.key = otherKey
    repository.put(repository.file("g", "transitive", "1.0", ".jar"), repository.jar("evil"))
    fail("resolve", expected = "Dependency verification failed")
  }

  @Test
  fun `rejects a signature by another key even if the checksum matches`() {
    generate()
    val jar = repository.file("g", "lib", "1.0", ".jar")
    jar.resolveSibling("${jar.name}.asc").writeText(otherKey.sign(jar.readBytes()))
    fail("resolve", expected = "Dependency verification failed")
    run("resolve", "$prefix.signatures=false")
  }

  @Test
  fun `rejects changed metadata and parents`() {
    generate()
    repository.file("g", "parent", "1", ".pom").appendText("<!-- changed -->")
    fail("resolve", expected = "Dependency verification failed")
  }

  @Test
  fun `a POM that only points to Gradle metadata cannot be used to change the graph`() {
    val marker = "<!-- do_not_remove: published-with-gradle-metadata -->"
    fun metadata(dependency: String) = repository.put(
      repository.file("g", "gmm", "1.0", ".module"),
      """{"formatVersion": "1.1", "component": {"group": "g", "module": "gmm", "version": "1.0"}, "variants": [{"name": "runtime",
        "attributes": {"org.gradle.usage": "java-runtime", "org.gradle.category": "library"},
        "dependencies": [{"group": "g", "module": "$dependency", "version": {"requires": "1.0"}}],
        "files": [{"name": "gmm-1.0.jar", "url": "gmm-1.0.jar"}]}]}""".toByteArray(),
    )
    repository.module("g:gmm:1.0", extra = marker)
    metadata("other")
    write("app/build.gradle.kts", javaModule("""implementation("g:gmm:1.0")"""))
    generate()
    assertTrue("other-1.0.jar" in run("resolve").output)

    // Gradle reads nothing but the marker from it, so like Gradle itself this does not object.
    repository.module("g:gmm:1.0", listOf("g:replacement:1.0"), extra = marker)
    run("resolve", "--refresh-dependencies").output.let { assertTrue(it, "other-1.0.jar" in it && "replacement" !in it) }
    // Without the marker the POM would count. Locking alone rejects that too, so it is off to test verification.
    repository.module("g:gmm:1.0", listOf("g:replacement:1.0"))
    fail("resolve", "--refresh-dependencies", "$prefix.locking=false", expected = "gmm-1.0.pom")
    repository.module("g:gmm:1.0", extra = marker)
    metadata("replacement")
    fail("resolve", "--refresh-dependencies", "$prefix.locking=false", expected = "gmm-1.0.module")
  }

  @Test
  fun `rejects a tampered lockfile`() {
    generate()
    edit("app/module.lockfile") { it.replace(Regex("(lib-1.0.jar sha256=)\\w+"), "$1" + "0".repeat(64)) }
    fail("resolve", expected = "Dependency verification failed")
  }

  @Test
  fun `rejects versions that are not locked`() {
    generate()
    edit("app/build.gradle.kts") { it.replace("g:lib:1.0", "g:lib:2.0") }
    fail("resolve", expected = "Dependency Locking")
  }

  @Test
  fun `rejects new dependencies`() {
    generate()
    edit("app/build.gradle.kts") { it.replace("implementation(\"g:lib:1.0\")", "implementation(\"g:lib:1.0\"); implementation(\"g:replacement:1.0\")") }
    fail("resolve", "$prefix.verification=false", expected = "not part of the dependency lock state")
  }

  @Test
  fun `rejects removed dependencies`() {
    generate()
    edit("app/build.gradle.kts") { it.replace("implementation(\"g:lib:1.0\")", "") }
    fail("check", expected = "is part of the dependency lock state")
  }

  @Test
  fun `a new classpath cannot escape locking`() {
    generate()
    edit("app/build.gradle.kts") { it + "\nsourceSets.create(\"extra\")\ndependencies { \"extraImplementation\"(\"g:lib:1.0\") }" }
    fail("compileExtraJava", "check", expected = "is not in module.lockfile")
  }

  @Test
  fun `a build script cannot switch locking off unnoticed`() {
    generate()
    edit("app/build.gradle.kts") {
      it.replace("g:lib:1.0", "g:lib:2.0") + "\nconfigurations.configureEach { resolutionStrategy.deactivateDependencyLocking() }"
    }
    fail("check", "$prefix.verification=false", expected = "resolved g:lib:2.0, which is not locked")
  }

  @Test
  fun `a build without any lockfile enforces nothing`() {
    val result = run("check", "resolve")
    assertTrue(result.output, "No module.lockfile exists yet" in result.output)
    assertEquals(TaskOutcome.SKIPPED, result.task(":app:configureModuleLockValidation")!!.outcome)
    assertTrue(result.output, "resolved: [lib-1.0.jar, transitive-1.0.jar]" in result.output)
  }

  @Test
  fun `a missing lockfile is an error when lockfiles are required`() {
    val required = "$prefix.requireLockfiles=true"
    fail("resolve", required, expected = "there is no module.lockfile")
    fail("resolve", required, "$prefix.locking=false", expected = "Dependency verification failed")
    fail("check", required, "$prefix.locking=false", expected = "has no module.lockfile")
  }

  @Test
  fun `lockfiles are required on CI`() {
    ci = "true"
    fail("resolve", expected = "there is no module.lockfile")
    run("resolve", "$prefix.requireLockfiles=false")
    ci = "false"
    run("resolve")
  }

  @Test
  fun `once a module has a lockfile every module needs one`() {
    settings("app", "lib")
    write("lib/build.gradle.kts", javaModule("""api("g:other:1.0")"""))
    generate()
    root.resolve("lib/module.lockfile").delete()
    fail(":lib:resolve", expected = "there is no module.lockfile")
    fail(":lib:resolve", "$prefix.locking=false", expected = "Dependency verification failed")
  }

  @Test
  fun `a module cannot rely on checksums of another module`() {
    settings("app", "lib")
    write("lib/build.gradle.kts", javaModule("""implementation("g:lib:1.0")"""))
    generate()
    edit("app/module.lockfile") { it.replace(Regex("file=lib-1.0.jar .*\n"), "") }
    fail(":app:check", expected = "g:lib:1.0 lib-1.0.jar has no checksum")
  }

  @Test
  fun `modules that disagree are an error`() {
    settings("app", "lib")
    write("lib/build.gradle.kts", javaModule("""implementation("g:lib:1.0")"""))
    generate()
    edit("app/module.lockfile") { it.replace(Regex("(lib-1.0.jar sha256=)\\w+"), "$1" + "0".repeat(64)) }
    fail("help", expected = "Modules disagree about g:lib:1.0")
  }

  @Test
  fun `merge conflicts and foreign lockfiles are an error`() {
    generate()
    val original = root.resolve("app/module.lockfile").readText()
    write("app/module.lockfile", "<<<<<<< HEAD\n$original")
    fail("help", expected = "module.lockfile:1:")
    write("app/module.lockfile", original.replace("module=:app", "module=:other"))
    fail("help", expected = "belongs to module :other")
  }

  /** A plugin build that has compiled against `g:lib:1.0` by the time projects are configured. */
  private fun pluginBuildUsingLib() {
    write("logic/settings.gradle.kts", """dependencyResolutionManagement { repositories { maven(url = uri("${repository.root.toURI()}")) } }""")
    write(
      "logic/build.gradle.kts",
      """
      plugins { `java-gradle-plugin` }
      dependencies { compileOnly("g:lib:1.0") }
      gradlePlugin { plugins { create("logic") { id = "logic"; implementationClass = "Logic" } } }
      """.trimIndent(),
    )
    write(
      "logic/src/main/java/Logic.java",
      "public class Logic implements org.gradle.api.Plugin<org.gradle.api.Project> { public void apply(org.gradle.api.Project p) {} }",
    )
    write("settings.gradle.kts", "pluginManagement { includeBuild(\"logic\") }\n" + root.resolve("settings.gradle.kts").readText())
    edit("app/build.gradle.kts") { it.replace("`java-library`", "`java-library`; id(\"logic\")") }
  }

  @Test
  fun `an artifact an included build resolved first is still recorded`() {
    pluginBuildUsingLib()
    generate()
    assertTrue(lockfile("app").component("g:lib:1.0")!!.files.any { it.name == "lib-1.0.jar" })
    run("check", "resolve")
  }

  @Test
  fun `an artifact an included build resolved first is still verified`() {
    generate()
    pluginBuildUsingLib()
    run("resolve")
    repository.file("g", "lib", "1.0", ".jar").writeBytes(repository.jar("evil"))
    fail("resolve", expected = "Dependency verification failed")
  }

  @Test
  fun `an existing verification-metadata file stays in effect`() {
    write(
      "gradle/verification-metadata.xml",
      """
      <?xml version="1.0" encoding="UTF-8"?>
      <verification-metadata>
        <configuration>
          <verify-metadata>true</verify-metadata>
          <verify-signatures>false</verify-signatures>
          <key-servers enabled="false"/>
          <trusted-artifacts><trust group="g" name="replacement"/></trusted-artifacts>
        </configuration>
        <components/>
      </verification-metadata>
      """.trimIndent(),
    )
    generate()
    write("app/build.gradle.kts", javaModule("""implementation("g:lib:1.0"); implementation("g:replacement:1.0")"""))
    run("resolve", "$prefix.locking=false")
    write("app/build.gradle.kts", javaModule("""implementation("g:lib:1.0"); implementation("g:unsigned:1.0")"""))
    fail("resolve", "$prefix.locking=false", expected = "Dependency verification failed")
  }

  // endregion

  // region Opting out

  @Test
  fun `can be disabled with properties`() {
    generate()
    edit("app/build.gradle.kts") { it.replace("g:lib:1.0", "g:lib:2.0") }
    val result = run("check", "resolve", "$prefix.enabled=false")
    assertEquals(TaskOutcome.SKIPPED, result.task(":app:configureModuleLockValidation")!!.outcome)
    assertTrue("lib-2.0.jar" in result.output)
    // Each half on its own.
    fail("resolve", "$prefix.verification=false", expected = "Dependency Locking")
    fail("resolve", "$prefix.locking=false", expected = "Dependency verification failed")
    run("check", "resolve", "$prefix.locking=false", "$prefix.verification=false")
  }

  @Test
  fun `a typo does not disable anything`() {
    generate()
    fail("help", "$prefix.enabled=flase", expected = "must be 'true' or 'false'")
  }

  @Test
  fun `gradle's own verification mode is respected`() {
    generate()
    repository.file("g", "lib", "1.0", ".jar").writeBytes(repository.jar("evil"))
    run("resolve", "--dependency-verification", "off")
    assertTrue("Dependency verification failed" in run("resolve", "--dependency-verification", "lenient").output)
  }

  // endregion

  // region Merging

  @Test
  fun `merges all modules into one native lockfile`() {
    settings("app", "lib")
    write("lib/build.gradle.kts", javaModule("""api("g:other:1.0")"""))
    generate("mergeModuleLockfiles")
    val merged = root.resolve("gradle.lockfile").readLines()
    assertTrue(merged.any { it.startsWith("g:lib:1.0=:app:compileClasspath,") })
    assertTrue(merged.any { it.startsWith("g:other:1.0=:lib:compileClasspath,") })
    assertTrue(merged.any { it.startsWith("empty=:app:annotationProcessor,") })
    // The merged file must not be mistaken for the root module's own lock state.
    run("check", "resolve")
    assertEquals(TaskOutcome.UP_TO_DATE, run("mergeModuleLockfiles").task(":mergeModuleLockfiles")!!.outcome)
  }

  @Test
  fun `merging nothing is an error`() {
    fail("mergeModuleLockfiles", expected = "There is no module.lockfile to merge")
  }

  // endregion

  // region Hosts

  private fun publishNatives() {
    listOf("macos-arm64", "macos-x64", "linux-x64", "linux-arm64", "windows-x64").forEach {
      repository.module("n:runtime-$it:1.0")
      repository.module("n:native-$it:1.0", listOf("n:runtime-$it:1.0"))
    }
    repository.module("n:tool:1.0", classifiers = listOf("osx-aarch_64", "osx-x86_64", "linux-x86_64", "windows-x86_64"))
  }

  private fun nativeModule(host: String, classifier: String) =
    javaModule("""implementation("n:native-$host:1.0"); runtimeOnly("n:tool:1.0:$classifier")""")

  @Test
  fun `locks and verifies the other hosts without running on them`() {
    publishNatives()
    write("app/build.gradle.kts", nativeModule("macos-arm64", "osx-aarch_64"))
    generate()
    val lockfile = lockfile("app")
    assertEquals(setOf("linux-aarch64", "linux-x86_64", "macos-aarch64", "macos-x86_64"), lockfile.hosts.map { it.toString() }.toSet())
    assertTrue(lockfile.component("n:native-linux-x64:1.0")!!.locked.all { "@linux-x86_64" in it.toString() })
    assertTrue("transitive dependencies of the other host", lockfile.component("n:runtime-linux-x64:1.0")!!.transitive.isNotEmpty())
    assertNull("Windows is off by default", lockfile.component("n:native-windows-x64:1.0"))
    val tool = lockfile.component("n:tool:1.0")!!.files
    assertEquals(
      setOf("tool-1.0-linux-x86_64.jar", "tool-1.0-osx-aarch_64.jar", "tool-1.0-osx-x86_64.jar"),
      tool.filter { it.host != null }.map { it.name }.toSet(),
    )
    assertTrue(tool.filter { it.host != null }.all { it.pgp == setOf(key.fingerprint) })
    run("check", "resolve")

    host = "linux-x86_64"
    write("app/build.gradle.kts", nativeModule("linux-x64", "linux-x86_64"))
    assertTrue("native-linux-x64-1.0.jar, runtime-linux-x64-1.0.jar, tool-1.0-linux-x86_64.jar" in run("check", "resolve").output)
    write("app/build.gradle.kts", nativeModule("macos-arm64", "osx-aarch_64"))
    fail("resolve", expected = "not part of the dependency lock state")
  }

  @Test
  fun `generating on linux and on mac gives the same result`() {
    publishNatives()
    write("app/build.gradle.kts", nativeModule("macos-arm64", "osx-aarch_64"))
    generate()
    val onMac = root.resolve("app/module.lockfile").readText()
    host = "linux-x86_64"
    write("app/build.gradle.kts", nativeModule("linux-x64", "linux-x86_64"))
    generate()
    assertEquals(onMac, root.resolve("app/module.lockfile").readText())
  }

  @Test
  fun `a module that depends on itself looks the same on every host`() {
    // What Android does: test classpaths contain the module under test as a dependency.
    publishNatives()
    fun module(host: String) = javaModule(
      """implementation("n:native-$host:1.0"); implementation("g:lib:1.0")""",
      """
      val self by configurations.creating
      val selfRuntimeClasspath by configurations.creating {
        extendsFrom(self)
        attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
      }
      dependencies { self(project(":app")) }
      """,
    )
    write("app/build.gradle.kts", module("macos-arm64"))
    generate()
    val onMac = root.resolve("app/module.lockfile").readText()
    val lib = lockfile("app").component("g:lib:1.0")!!
    assertTrue("$lib", "selfRuntimeClasspath" in lib.direct.map { it.toString() })
    assertFalse("$lib", lib.transitive.any { it.toString().startsWith("selfRuntimeClasspath") })
    val transitive = lockfile("app").component("g:transitive:1.0")!!
    assertTrue("$transitive", "selfRuntimeClasspath" in transitive.transitive.map { it.toString() })

    host = "linux-x86_64"
    write("app/build.gradle.kts", module("linux-x64"))
    run("check", "resolve")
    generate()
    assertEquals(onMac, root.resolve("app/module.lockfile").readText())
  }

  @Test
  fun `windows is resolved when asked to`() {
    publishNatives()
    write("app/build.gradle.kts", nativeModule("macos-arm64", "osx-aarch_64"))
    generate("$prefix.windows=true")
    val lockfile = lockfile("app")
    assertTrue(lockfile.hosts.any { it.toString() == "windows-x86_64" })
    assertTrue(lockfile.component("n:native-windows-x64:1.0")!!.locked.isNotEmpty())
    assertTrue(lockfile.component("n:tool:1.0")!!.files.any { it.name == "tool-1.0-windows-x86_64.jar" })
    host = "windows-x86_64"
    write("app/build.gradle.kts", nativeModule("windows-x64", "windows-x86_64"))
    run("check", "resolve")
  }

  @Test
  fun `host variants selected by attributes are resolved`() {
    val targets = listOf("macos" to "aarch64", "macos" to "x86-64", "linux" to "x86-64", "linux" to "aarch64")
    targets.forEach { (os, arch) -> repository.module("n:dep-of-$os-$arch:1.0") }
    repository.module("n:variants:1.0", packaging = "pom", extra = "<!-- do_not_remove: published-with-gradle-metadata -->")
    val variants = targets.joinToString(",") { (os, arch) ->
      val file = repository.file("n", "variants", "1.0", "-$os-$arch.jar")
      repository.put(file, repository.jar("$os-$arch"))
      """{"name": "$os-$arch",
        "attributes": {"org.gradle.usage": "java-runtime", "org.gradle.native.operatingSystem": "$os", "org.gradle.native.architecture": "$arch"},
        "dependencies": [{"group": "n", "module": "dep-of-$os-$arch", "version": {"requires": "1.0"}}],
        "files": [{"name": "${file.name}", "url": "${file.name}"}]}"""
    }
    repository.put(
      repository.file("n", "variants", "1.0", ".module"),
      """{"formatVersion": "1.1", "component": {"group": "n", "module": "variants", "version": "1.0"}, "variants": [$variants]}""".toByteArray(),
    )
    fun module(os: String, arch: String) = javaModule(
      """runtimeOnly("n:variants:1.0")""",
      """
      configurations.matching { it.name == "runtimeClasspath" || it.name == "testRuntimeClasspath" }.configureEach {
        attributes.attribute(OperatingSystemFamily.OPERATING_SYSTEM_ATTRIBUTE, objects.named("$os"))
        attributes.attribute(MachineArchitecture.ARCHITECTURE_ATTRIBUTE, objects.named("$arch"))
      }
      """,
    )
    write("app/build.gradle.kts", module("macos", "aarch64"))
    generate()
    val onMac = root.resolve("app/module.lockfile").readText()
    val lockfile = lockfile("app")
    assertEquals(
      targets.map { (os, arch) -> "variants-1.0-$os-$arch.jar" }.toSet(),
      lockfile.component("n:variants:1.0")!!.files.map { it.name }.filter { it.endsWith(".jar") }.toSet(),
    )
    assertEquals(
      setOf("runtimeClasspath@linux-aarch64", "testRuntimeClasspath@linux-aarch64"),
      lockfile.component("n:dep-of-linux-aarch64:1.0")!!.transitive.map { it.toString() }.toSet(),
    )
    assertTrue("dep-of-macos-aarch64-1.0.jar, variants-1.0-macos-aarch64.jar" in run("check", "resolve").output)

    host = "linux-x86_64"
    write("app/build.gradle.kts", module("linux", "x86-64"))
    assertTrue("dep-of-linux-x86-64-1.0.jar, variants-1.0-linux-x86-64.jar" in run("check", "resolve").output)
    generate()
    assertEquals(onMac, root.resolve("app/module.lockfile").readText())
  }

  @Test
  fun `a host that was not resolved is an error`() {
    generate()
    host = "windows-x86_64"
    fail("check", expected = "host windows-x86_64 was not resolved")
  }

  @Test
  fun `modules that list every host explicitly are the same everywhere`() {
    publishNatives()
    write("app/build.gradle.kts", javaModule("""implementation("n:native-macos-arm64:1.0"); implementation("n:native-linux-x64:1.0")"""))
    generate()
    assertTrue(lockfile("app").component("n:native-linux-x64:1.0")!!.locked.all { it.hosts == null })
    host = "linux-x86_64"
    run("check", "resolve")
  }

  // endregion

  // region Configuration cache

  @Test
  fun `configuration cache is reused and invalidated by lockfiles`() {
    generate()
    run("resolve", "check", "--configuration-cache")
    val second = run("resolve", "check", "--configuration-cache").output
    assertTrue(second, "Reusing configuration cache" in second)
    edit("app/module.lockfile") { it.replace(Regex("(lib-1.0.jar sha256=)\\w+"), "$1" + "0".repeat(64)) }
    fail("resolve", "check", "--configuration-cache", expected = "Dependency verification failed")
  }

  @Test
  fun `generating works with the configuration cache on`() {
    generate("--configuration-cache")
    run("check", "--configuration-cache")
    generate("--configuration-cache")
  }

  @Test
  fun `works with isolated projects`() {
    settings("app", "lib")
    write("lib/build.gradle.kts", javaModule("""implementation("g:lib:1.0")"""))
    generate()
    run("check", "resolve", "-Dorg.gradle.unsafe.isolated-projects=true")
  }

  // endregion
}
