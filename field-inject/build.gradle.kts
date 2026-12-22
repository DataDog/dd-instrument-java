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
