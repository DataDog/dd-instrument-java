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
