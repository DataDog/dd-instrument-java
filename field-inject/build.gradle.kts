plugins {
  id("java-common")
  id("instrument-glue")
  id("instrument-testing")
  id("instrument-preload-corpus")
}

dependencies {
  implementation(libs.asm)
  implementation(project(":class-inject"))
  implementation(project(":class-match"))
  implementation(project(":utils"))

  testImplementation(sourceSets["glue"].output)
  testImplementation(libs.asm.commons)
  testImplementation(libs.asm.util)

  jmh("com.blogspot.mydailyjava:weak-lock-free:0.18")
  jmh(project(":testing"))
  jmh(libs.asm.commons)
}

val benchmarkAgent = configurations["testAgent"]
tasks.withType<Test>().configureEach { forkEvery = 1 }
tasks.named<com.github.spotbugs.snom.SpotBugsTask>("spotbugsMain") {
  excludeFilter.set(layout.projectDirectory.file("config/spotbugs/exclude.xml"))
}
tasks.jmh {
  dependsOn(benchmarkAgent)
  jvmArgsPrepend.add(benchmarkAgent.elements.map { "-javaagent:${it.single().asFile.absolutePath}" })
}

val benchmarkSources = sourceSets.create("benchmark") {
  compileClasspath += sourceSets.main.get().output
  runtimeClasspath += sourceSets.main.get().output
}
configurations[benchmarkSources.implementationConfigurationName].extendsFrom(configurations.implementation.get())
configurations[benchmarkSources.compileOnlyConfigurationName].extendsFrom(configurations.compileOnly.get())
dependencies { add(benchmarkSources.implementationConfigurationName, project(":testing")) }

// Opt-in, fresh-JVM corpus/enable measurements. No benchmark execution is attached to check.
tasks.register<JavaExec>("preloadBenchmark") {
  dependsOn("copyPreloadCorpus", benchmarkAgent)
  mainClass = "datadog.instrument.fieldinject.PreloadHierarchyBenchmark"
  classpath = benchmarkSources.runtimeClasspath
  javaLauncher = javaToolchains.launcherFor {
    languageVersion = JavaLanguageVersion.of(
      providers.gradleProperty("preload.javaVersion").orElse("17").get().toInt())
  }
  jvmArgs("-Xms1g", "-Xmx1g", "-XX:+UseParallelGC")
  jvmArgumentProviders.add(CommandLineArgumentProvider {
    listOf("-javaagent:${benchmarkAgent.singleFile.absolutePath}")
  })
  systemProperty("preload.corpus", layout.buildDirectory.dir("preloadCorpus").get().asFile.absolutePath)
  args(
    providers.gradleProperty("preload.mode").orElse("on").get(),
    providers.gradleProperty("preload.delayMicros").orElse("0").get(),
    providers.gradleProperty("preload.forks").orElse("3").get(),
    providers.gradleProperty("preload.passes").orElse("8").get(),
    providers.gradleProperty("preload.omit").orElse("").get(),
    providers.gradleProperty("preload.startupOnly").orElse("false").get(),
    providers.gradleProperty("preload.histogram").orElse("false").get())
}

// field-inject generates dispatch + access glue for injection into the bootstrap classpath
extra["glue"] = listOf("ObjectStoreGlue")

tasks.jar {
  // ObjectStoreGlue only contains large string constants that get inlined into FieldInjector
  // - the inlining means we can safely drop ObjectStoreGlue from the final jar to save space
  excludes.add("datadog/instrument/glue/ObjectStoreGlue.class")
}
