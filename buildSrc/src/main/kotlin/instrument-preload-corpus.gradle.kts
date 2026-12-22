plugins {
  id("java-common")
}

// Keep the runtime closure: optional parents missing from non-transitive samples hide inversions.
val preloadCorpus = configurations.create("preloadCorpus") {
  isCanBeConsumed = false
  isTransitive = true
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
val corpusDirectory = layout.buildDirectory.dir("preloadCorpus")
val copyPreloadCorpus = tasks.register<Sync>("copyPreloadCorpus") {
  into(corpusDirectory)
  from(preloadCorpus)
}
tasks.withType<Test>().configureEach {
  dependsOn(copyPreloadCorpus)
  systemProperty("preload.corpus", corpusDirectory.get().asFile.absolutePath)
}
tasks.jmh {
  dependsOn(copyPreloadCorpus)
  jvmArgsAppend.add(corpusDirectory.map { "-Dpreload.corpus=${it.asFile.absolutePath}" })
}
