plugins {
  id("java-multiversion")
  id("instrument-glue")
  id("instrument-testing")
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

tasks.jar {
  // DefineClassGlue only contains large string constants that get inlined into ClassInjector
  // - the inlining means we can safely drop DefineClassGlue from the final jar to save space
  excludes.add("datadog/instrument/glue/DefineClassGlue.class")
  excludes.add("datadog/instrument/glue/DefineHookGlue.class")
}
