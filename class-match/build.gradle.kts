plugins {
  id("java-common")
}

dependencies {
  implementation(project(":utils"))
  testImplementation(libs.asm)

  sampleBytecode(libs.asm.test)
  sampleBytecode("org.springframework:spring-web:7.1.1")
  sampleBytecode("org.springframework:spring-webmvc:7.1.1")
  sampleBytecode("org.springframework:spring-webflux:7.1.1")
  // other jars commonly found in Spring applications
  sampleBytecode("org.springframework:spring-core:7.1.1")
  sampleBytecode("org.springframework:spring-beans:7.1.1")
  sampleBytecode("org.springframework:spring-context:7.1.1")
  sampleBytecode("org.springframework:spring-aop:7.1.1")
  sampleBytecode("com.fasterxml.jackson.core:jackson-core:2.23.1")
  sampleBytecode("com.fasterxml.jackson.core:jackson-databind:2.23.1")
  sampleBytecode("io.projectreactor:reactor-core:3.9.1")
  sampleBytecode("org.apache.tomcat.embed:tomcat-embed-core:11.0.30")
  sampleBytecode("org.apache.httpcomponents.client5:httpclient5:5.7")
  sampleBytecode("org.apache.httpcomponents.core5:httpcore5:5.5.1")
  jmh(project(":testing"))
  jmh(libs.asm)
  jmh(libs.byte.buddy)
}
