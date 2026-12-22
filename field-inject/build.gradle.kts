plugins {
  id("java-common")
  id("instrument-glue")
  id("instrument-testing")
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
tasks.jmh {
  dependsOn(benchmarkAgent)
  jvmArgsPrepend.add(benchmarkAgent.elements.map { "-javaagent:${it.single().asFile.absolutePath}" })
}

// field-inject generates dispatch + access glue for injection into the bootstrap classpath
extra["glue"] = listOf("ObjectStoreGlue")

tasks.jar {
  // ObjectStoreGlue only contains large string constants that get inlined into FieldInjector
  // - the inlining means we can safely drop ObjectStoreGlue from the final jar to save space
  excludes.add("datadog/instrument/glue/ObjectStoreGlue.class")
}

// preloading and the hook can only be enabled once per JVM, so isolate each test class
tasks.withType<Test>().configureEach { forkEvery = 1 }

// same transitive corpus as class-inject's ordering check (see the field-inject preload design)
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
tasks.jmh {
  dependsOn(copyPreloadCorpus)
  jvmArgsAppend.add(preloadCorpusDir.map { "-Dpreload.corpus=${it.asFile.absolutePath}" })
  // opt-in selection, e.g. -PjmhIncludes=PreloadCorpusBenchmark
  providers.gradleProperty("jmhIncludes").orNull?.let { includes.add(it) }
}

spotbugs {
  excludeFilter.set(file("spotbugs-exclude.xml"))
}
