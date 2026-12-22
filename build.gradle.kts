plugins {
  java
  id("shader")
  `maven-publish`
  signing
  id("pl.allegro.tech.build.axion-release")
  id("io.github.gradle-nexus.publish-plugin")
  id("com.diffplug.spotless")
}

// predeclare formatter to workaround diffplug/spotless#2850
spotlessPredeclare {
  java {
    googleJavaFormat()
    tableTestFormatter()
  }
}

spotless {
  java {
    target("src/shadedTest/**/*.java")
    importOrder()
    removeUnusedImports()
    googleJavaFormat()
  }
}

scmVersion {
  versionCreator("simple")
}

group = "com.datadoghq"
version = scmVersion.version

repositories {
  mavenCentral()
}

java {
  withJavadocJar()
  withSourcesJar()
}

val embed = configurations.create("embed") {
  isTransitive = false
}

dependencies {
  embed(project(":utils"))
  embed(project(":class-inject"))
  embed(project(":class-match"))
  embed(project(":field-inject"))
  embed(libs.asm)

  // to satisfy javadoc
  compileOnly(libs.asm)
  compileOnly(libs.spotbugs.annotations)
}

// relocate embedded copy of asm to avoid clashes on classpath
shader {
  relocate("org/objectweb/" to "datadog/instrument/")
}

// collect all subproject output into a single jar
tasks.jar {
  dependsOn(embed)
  from(embed.map { zipTree(it) })
  // drop this file when embedding asm
  exclude("module-info.class")
}

// Exercise the distributable jar without the unshaded project modules on the classpath.
val shadedTestAgent = configurations.create("shadedTestAgent") { isTransitive = false }
dependencies { shadedTestAgent(project(":testing")) }
val shadedTestSources = sourceSets.create("shadedTest") {
  compileClasspath = files(tasks.jar, shadedTestAgent)
  runtimeClasspath = output + compileClasspath
}
tasks.named<JavaCompile>(shadedTestSources.compileJavaTaskName) {
  options.release = 8
  javaCompiler = javaToolchains.compilerFor { languageVersion = JavaLanguageVersion.of(17) }
}
for (javaVersion in listOf(8, 11, 17, 21, 25)) {
  val taskName = if (javaVersion == 17) "shadedJarTest" else "shadedJarTestOn$javaVersion"
  val shadedJarTest = tasks.register<JavaExec>(taskName) {
    dependsOn(tasks.jar, shadedTestAgent)
    classpath = shadedTestSources.runtimeClasspath
    mainClass = "datadog.instrument.ShadedFieldInjectionTest"
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(javaVersion) }
    jvmArgumentProviders.add(CommandLineArgumentProvider {
      listOf("-javaagent:${shadedTestAgent.singleFile.absolutePath}")
    })
  }
  tasks.check { dependsOn(shadedJarTest) }
}
fun allSources(): List<SourceDirectorySet> {
  return subprojects.filter { it.name != "testing" }.map { it.sourceSets.main.get().allSource }
}
tasks.javadoc {
  dependsOn(embed)
  setSource(allSources())
  exclude(
    "datadog/instrument/glue",
    "datadog/instrument/utils/JVM.java",
    "**/*.class")
  val javadocOptions = (options as StandardJavadocDocletOptions)
  if (JavaVersion.current().isJava9Compatible) {
    javadocOptions.addBooleanOption("html5", true)
  }
  javadocOptions.addStringOption("-source-path",
    allSources().joinToString(File.pathSeparator) { it.sourceDirectories.asPath })
}
tasks.named<Jar>("sourcesJar") {
  dependsOn(embed)
  from(allSources())
  exclude("**/*.class")
}

publishing {
  publications {
    create<MavenPublication>("maven") {
      from(components["java"])
      pom {
        name = project.name
        description = "Datadog Instrumentation Helpers for Java"
        url = "https://github.com/datadog/dd-instrument-java"
        licenses {
          license {
            name = "The Apache Software License, Version 2.0"
            url = "http://www.apache.org/licenses/LICENSE-2.0.txt"
            distribution = "repo"
          }
        }
        developers {
          developer {
            id = "datadog"
            name = "Datadog"
          }
        }
        scm {
          connection = "scm:https://datadog@github.com/datadog/dd-instrument-java"
          developerConnection = "scm:git@github.com:datadog/dd-instrument-java.git"
          url = "https://github.com/datadog/dd-instrument-java"
        }
      }
    }
  }
}

signing {
  isRequired = providers.environmentVariable("GPG_PRIVATE_KEY").isPresent && providers.environmentVariable("GPG_PASSWORD").isPresent
  useInMemoryPgpKeys(providers.environmentVariable("GPG_PRIVATE_KEY").orNull, providers.environmentVariable("GPG_PASSWORD").orNull)
  sign(publishing.publications["maven"])
}

nexusPublishing {
  repositories {
    // see https://github.com/gradle-nexus/publish-plugin#publishing-to-maven-central-via-sonatype-central
    // For official documentation:
    // staging repo publishing https://central.sonatype.org/publish/publish-portal-ossrh-staging-api/#configuration
    // snapshot publishing https://central.sonatype.org/publish/publish-portal-snapshots/#publishing-via-other-methods
    sonatype {
      nexusUrl = uri("https://ossrh-staging-api.central.sonatype.com/service/local/")
      snapshotRepositoryUrl = uri("https://central.sonatype.com/repository/maven-snapshots/")
      username = providers.environmentVariable("MAVEN_CENTRAL_USERNAME")
      password = providers.environmentVariable("MAVEN_CENTRAL_PASSWORD")
    }
  }
}
