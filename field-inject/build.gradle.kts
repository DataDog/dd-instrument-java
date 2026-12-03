plugins {
  id("java-common")
  id("instrument-glue")
  id("instrument-testing")
}

dependencies {

  testImplementation(sourceSets["glue"].output)
  testImplementation(project(":utils"))
  testImplementation(project(":class-inject"))
  testImplementation(libs.asm.commons)
  testImplementation(libs.asm.util)

  jmh("com.blogspot.mydailyjava:weak-lock-free:0.18")
  jmh(project(":testing"))
  jmh(project(":class-inject"))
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
