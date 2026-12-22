plugins {
  id("java-multiversion")
  id("instrument-glue")
  id("instrument-testing")
  id("instrument-preload-corpus")
}

dependencies {
  implementation(libs.asm)
  implementation(project(":utils"))
  implementation(project(":class-match"))

  testImplementation(sourceSets["glue"].output)
  testImplementation(libs.asm.util)
}

// class-inject generates glue bytecode at build-time to provide access to Unsafe.defineClass
// we inline this glue as a string constant, then install it at runtime using instrumentation
extra["glue"] = listOf("DefineClassGlue", "DefineHookGlue")

// The bootstrap hook and ClassLoader patch persist for the lifetime of a test JVM.
tasks.withType<Test>().configureEach { forkEvery = 1 }

val otherAgentSources = sourceSets.create("otherAgent")
val otherAgentJar = tasks.register<Jar>("otherAgentJar") {
  archiveClassifier = "other-agent"
  from(otherAgentSources.output)
  manifest.attributes["Premain-Class"] = "datadog.instrument.classinject.otheragent.OtherAgent"
}

// A separate JPLIS agent is necessary to test callbacks nested across agent boundaries.
tasks.withType<Test>().configureEach {
  if (name != "otherAgentTest") {
    exclude("**/OtherAgentOrderingTest.class")
  }
}
val otherAgentTest = tasks.register<Test>("otherAgentTest") {
  dependsOn(otherAgentJar)
  testClassesDirs = sourceSets.test.get().output.classesDirs
  classpath = sourceSets.test.get().runtimeClasspath
  useJUnitPlatform()
  include("**/OtherAgentOrderingTest.class")
  jvmArgumentProviders.add(CommandLineArgumentProvider {
    listOf("-javaagent:${otherAgentJar.get().archiveFile.get().asFile.absolutePath}")
  })
}
tasks.check { dependsOn(otherAgentTest) }

tasks.jar {
  // DefineClassGlue only contains large string constants that get inlined into ClassInjector
  // - the inlining means we can safely drop DefineClassGlue from the final jar to save space
  excludes.add("datadog/instrument/glue/DefineClassGlue.class")
  excludes.add("datadog/instrument/glue/DefineHookGlue.class")
}
