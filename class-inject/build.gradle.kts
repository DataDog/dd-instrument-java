plugins {
  id("java-multiversion")
  id("instrument-glue")
  id("instrument-testing")
}

dependencies {
  implementation(libs.asm)
  implementation(project(":utils"))
  // ClassFile.header is used internally by the class preloader; no class-match type is exposed
  implementation(project(":class-match"))

  testImplementation(sourceSets["glue"].output)
  testImplementation(libs.asm.util)
}

// class-inject generates glue bytecode at build-time to provide access to Unsafe.defineClass
// and to bridge ClassLoader.defineClass to the class preloader; we inline this glue as string
// constants, then install it at runtime using instrumentation
extra["glue"] = listOf("DefineClassGlue", "DefineHookGlue")

tasks.jar {
  // glue classes only contain large string constants that get inlined into their users
  // - the inlining means we can safely drop them from the final jar to save space
  excludes.add("datadog/instrument/glue/DefineClassGlue.class")
  excludes.add("datadog/instrument/glue/DefineHookGlue.class")
}

// preloading patches ClassLoader for the rest of the JVM, so isolate each test class
tasks.withType<Test>().configureEach {
  forkEvery = 1
}

// a second, tiny agent whose transformer loads a class while another class is being transformed
val otherAgent = sourceSets.create("otherAgent")
val otherAgentJar = tasks.register<Jar>("otherAgentJar") {
  archiveBaseName = "other-agent"
  destinationDirectory = layout.buildDirectory.dir("otherAgent")
  from(otherAgent.output)
  manifest {
    attributes("Premain-Class" to "datadog.instrument.otheragent.OtherAgent")
  }
}

class OtherAgentArguments(@get:Classpath val agentJar: FileCollection) : CommandLineArgumentProvider {
  override fun asArguments() = listOf("-javaagent:${agentJar.singleFile.absolutePath}")
}

val otherAgentTestName = "*OtherAgentNestedDefineTest"
val otherAgentTest = tasks.register<Test>("otherAgentTest") {
  description = "Runs the nested-define test with a second agent attached"
  group = "verification"
  testClassesDirs = sourceSets.test.get().output.classesDirs
  classpath = sourceSets.test.get().runtimeClasspath
  useJUnitPlatform()
  filter { includeTestsMatching(otherAgentTestName) }
  jvmArgumentProviders.add(OtherAgentArguments(files(otherAgentJar)))
}
// every forked JVM of a task gets the same agents, so other test tasks skip that test
tasks.withType<Test>().matching { it.name != "otherAgentTest" }.configureEach {
  filter {
    excludeTestsMatching(otherAgentTestName)
    isFailOnNoMatchingTests = false
  }
}
tasks.check { dependsOn(otherAgentTest) }

// transitive corpus for the preload ordering check (see the field-inject preload design)
val preloadCorpus = configurations.create("preloadCorpus") {
  isCanBeConsumed = false
}
dependencies {
  preloadCorpus("org.springframework:spring-webmvc:7.0.10")
  preloadCorpus("org.springframework:spring-webflux:7.0.10")
  preloadCorpus("org.springframework:spring-context:7.0.10")
  preloadCorpus("com.fasterxml.jackson.core:jackson-databind:2.23.0")
  preloadCorpus("io.projectreactor:reactor-core:3.8.8")
  preloadCorpus("org.apache.tomcat.embed:tomcat-embed-core:11.0.27")
  preloadCorpus("org.apache.httpcomponents.client5:httpclient5:5.6.5")
}
val preloadCorpusDir = layout.buildDirectory.dir("preloadCorpus")
val copyPreloadCorpus = tasks.register<Sync>("preloadCorpus") {
  into(preloadCorpusDir)
  from(preloadCorpus)
}
tasks.withType<Test>().configureEach {
  dependsOn(copyPreloadCorpus)
  systemProperty("preload.corpus", preloadCorpusDir.get().asFile.absolutePath)
}
